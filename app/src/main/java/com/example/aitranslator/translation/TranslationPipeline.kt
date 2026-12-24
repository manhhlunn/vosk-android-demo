package com.example.aitranslator.translation

import android.content.Context
import android.util.Log
import com.example.aitranslator.livecaption.CaptionData
import com.example.aitranslator.settings.AiProviderMode
import com.example.aitranslator.settings.MovieGenre
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.TranslationMode
import com.google.android.gms.tasks.Task
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class SubtitleState(
    val originalText: String = "",
    val translatedText: String = "",
    val isDraft: Boolean = true,
    val hasDraftLastLine: Boolean = false
)

sealed interface TranslationInput {
    data class AudioDraft(val text: String) : TranslationInput
    data class AudioFinal(val text: String) : TranslationInput
    data class OcrText(val text: String) : TranslationInput
    data object OcrBlank : TranslationInput
    data class LiveCaption(val data: CaptionData, val skipDebounce: Boolean = false) : TranslationInput
}

sealed class ModelDownloadStatus {
    data object Idle : ModelDownloadStatus()
    data class Downloading(val language: SourceLanguage) : ModelDownloadStatus()
    data class Ready(val language: SourceLanguage) : ModelDownloadStatus()
    data class Error(val language: SourceLanguage, val message: String) : ModelDownloadStatus()
}

private data class HistoryItem(val original: String, val translated: String)

private data class FinalTranslationRequest(
    val text: String,
    val appendContext: Boolean,
    val draftFallback: String,
    val languageGeneration: Long
)

class TranslationPipeline internal constructor(
    private val scope: CoroutineScope,
    initialLanguage: SourceLanguage = SettingsRepository.settings.value.sourceLanguage,
    private val googleTranslator: GoogleHttpTranslator = GoogleHttpTranslator(),
    geminiRefiner: GeminiRefiner = GeminiRefiner(),
    private val aiRefinerRouter: AiRefinerRouter = AiRefinerRouter(geminiRefiner = geminiRefiner, localRefiner = null),
    private val fastTranslateOverride: (suspend (String, SourceLanguage) -> String?)? = null,
    private val accurateTranslateOverride: (suspend (String, SourceLanguage) -> String?)? = null,
    private val accurateBatchOverride: (suspend (List<String>, SourceLanguage) -> Map<Int, String>)? = null,
    private val refineBatchOverride: (suspend (List<AiContextPair>, List<AiTargetItem>, SourceLanguage) -> AiRefineResult)? = null,
    private val cooldownRemainingOverride: (() -> Long)? = null,
    private val isAiRefineAvailableOverride: (() -> Boolean)? = null,
    private val batchConfigOverride: (() -> AiBatchConfig)? = null
) {
    constructor(
        scope: CoroutineScope,
        initialLanguage: SourceLanguage = SettingsRepository.settings.value.sourceLanguage
    ) : this(
        scope = scope,
        initialLanguage = initialLanguage,
        googleTranslator = GoogleHttpTranslator(),
        geminiRefiner = GeminiRefiner()
    )

    constructor(
        scope: CoroutineScope,
        initialLanguage: SourceLanguage = SettingsRepository.settings.value.sourceLanguage,
        appContext: Context
    ) : this(
        scope = scope,
        initialLanguage = initialLanguage,
        googleTranslator = GoogleHttpTranslator(),
        geminiRefiner = GeminiRefiner(),
        aiRefinerRouter = createDefaultRouter(appContext)
    )

    companion object {
        private const val TAG = "AITranslator"
        private const val AUDIO_OCR_SILENCE_CLEAR_MS = 8_000L

        private fun createDefaultRouter(appContext: Context): AiRefinerRouter {
            val modelManager = LocalModelManager.getInstance(appContext)
            val adapter = LiteRtLmEngineAdapter(appContext)
            val localRefiner = LocalLlmRefiner(
                engineAdapter = adapter,
                activeModelPathProvider = {
                    modelManager.resolveActiveModelFile(SettingsRepository.settings.value)?.absolutePath
                },
                activeModelLabelProvider = {
                    modelManager.resolveActiveModelLabel(SettingsRepository.settings.value)
                }
            )
            return AiRefinerRouter(
                geminiRefiner = GeminiRefiner(),
                localRefiner = localRefiner
            )
        }

        internal fun supportsZeroThinkingBudget(modelId: String): Boolean =
            GeminiRefiner.supportsZeroThinkingBudget(modelId)

        internal fun isValidVietnamese(source: String, translated: String, extraSource: String? = null): Boolean =
            GoogleHttpTranslator.isValidVietnamese(source, translated, extraSource)

        internal fun buildGeminiDialoguePayload(
            context: List<AiContextPair>,
            targets: List<AiTargetItem>,
            sourceLanguage: SourceLanguage = SourceLanguage.ENGLISH,
            movieGenre: MovieGenre = MovieGenre.CASUAL,
            customNote: String = "",
            translationMode: TranslationMode = TranslationMode.AUDIO,
            includeThinkingBudgetZero: Boolean = false
        ): JSONObject = GeminiRefiner.buildDialoguePayload(
            context = context,
            targets = targets,
            sourceLanguage = sourceLanguage,
            movieGenre = movieGenre,
            customNote = customNote,
            translationMode = translationMode,
            includeThinkingBudgetZero = includeThinkingBudgetZero
        )

        internal fun parseGeminiBatchOutput(
            responseJson: String,
            targets: List<AiTargetItem>,
            sourceLanguage: SourceLanguage = SourceLanguage.ENGLISH,
            includeTechRules: Boolean = true
        ): Map<Int, String> = GeminiRefiner.parseBatchOutput(
            responseJson = responseJson,
            targets = targets,
            sourceLanguage = sourceLanguage,
            includeTechRules = includeTechRules
        )
    }

    private val translatorLock = Any()

    @Volatile
    var currentSourceLanguage: SourceLanguage = initialLanguage
        private set

    private var mlKitTranslator: Translator? = null
    private var isClosed = false
    private val languageGeneration = AtomicLong(0L)

    private val _modelStatus = MutableStateFlow<ModelDownloadStatus>(
        if (fastTranslateOverride == null) {
            ModelDownloadStatus.Downloading(initialLanguage)
        } else {
            ModelDownloadStatus.Ready(initialLanguage)
        }
    )
    val modelStatus: StateFlow<ModelDownloadStatus> = _modelStatus.asStateFlow()

    private val _subtitle = MutableStateFlow(SubtitleState())
    val subtitle: StateFlow<SubtitleState> = _subtitle.asStateFlow()

    val activeAiBackend: StateFlow<ActiveAiBackend>
        get() = aiRefinerRouter.activeBackend

    val localRuntimeStatus: StateFlow<LocalLlmRuntimeStatus>?
        get() = aiRefinerRouter.localRuntimeStatus

    private val maxSentences = 4
    private val history = mutableListOf<HistoryItem>()
    private val historyMutex = Mutex()

    @Volatile
    private var liveCaptionInputHandler: (suspend (CaptionData, Boolean) -> Unit)? = null

    @Volatile
    private var externalTranslationResolver: ((key: String) -> String?)? = null

    @Volatile
    private var externalAiBatchListener: (suspend (List<AiDialogueBatcher.RefinedItem>, Long) -> Unit)? = null

    private val directAiCurrentVi = ConcurrentHashMap<String, String>()
    private val directAiAppendContext = ConcurrentHashMap<String, Boolean>()
    private val aiBatcher = AiDialogueBatcher(
        scope = scope,
        cooldownRemainingMs = { aiCooldownRemainingMs() },
        isActive = { !isClosed },
        resolveCurrentTranslation = { key, sourceText ->
            externalTranslationResolver?.invoke(key) ?: directAiCurrentVi[key] ?: sourceText
        },
        refineBatch = { ctx, targets -> refineDialogueBatchWithAi(ctx, targets) },
        onBatchRefined = { refinedItems, duration ->
            for (item in refinedItems) {
                val append = directAiAppendContext[item.key] ?: continue
                directAiCurrentVi[item.key] = item.translated
                if (append) {
                    replaceHistoryTranslation(item.sourceText, item.translated, reason = "AI_REFINE:${item.engineTag}")
                } else {
                    val current = _subtitle.value
                    if (current.originalText == item.sourceText) {
                        emitSubtitle(
                            current.copy(
                                translatedText = item.translated,
                                isDraft = false,
                                hasDraftLastLine = false
                            ),
                            reason = "AI_REFINE:${item.engineTag}"
                        )
                    }
                }
            }
            externalAiBatchListener?.invoke(refinedItems, duration)
        },
        batchConfigProvider = { effectiveAiBatchConfig() },
        isRefineEnabledProvider = { isAiRefineAvailable() }
    )

    fun attachLiveCaptionAdapter(
        onInput: suspend (CaptionData, Boolean) -> Unit,
        resolveTranslation: (key: String) -> String?,
        onAiBatchRefined: suspend (List<AiDialogueBatcher.RefinedItem>, Long) -> Unit
    ) {
        liveCaptionInputHandler = onInput
        externalTranslationResolver = resolveTranslation
        externalAiBatchListener = onAiBatchRefined
    }

    private fun emitSubtitle(state: SubtitleState, reason: String) {
        _subtitle.value = state
        TranslationTraceLogger.logOutput(
            reason = reason,
            mode = SettingsRepository.settings.value.translationMode,
            state = state
        )
    }

    /**
     * Cổng đầu vào hợp nhất cho cả 3 chế độ: AUDIO, OCR và LIVE_CAPTION.
     */
    fun submitInput(input: TranslationInput) {
        val mode = SettingsRepository.settings.value.translationMode
        val lang = currentSourceLanguage
        when (input) {
            is TranslationInput.AudioDraft -> {
                TranslationTraceLogger.logInput("AUDIO_DRAFT", mode, lang, input.text)
                translateDraft(input.text, appendContext = true)
            }
            is TranslationInput.AudioFinal -> {
                TranslationTraceLogger.logInput("AUDIO_FINAL", mode, lang, input.text)
                translateFinal(input.text, appendContext = true)
            }
            is TranslationInput.OcrText -> {
                TranslationTraceLogger.logInput("OCR_TEXT", mode, lang, input.text)
                translateFinal(input.text, appendContext = false)
            }
            TranslationInput.OcrBlank -> {
                TranslationTraceLogger.logInput("OCR_BLANK", mode, lang, "")
                clearSubtitleAndHistory()
            }
            is TranslationInput.LiveCaption -> {
                TranslationTraceLogger.logInput(
                    "LIVE_CAPTION",
                    mode,
                    lang,
                    input.data.text,
                    extra = "visible=${input.data.isVisible}, skipDebounce=${input.skipDebounce}"
                )
                val handler = liveCaptionInputHandler ?: return
                scope.launch { handler(input.data, input.skipDebounce) }
            }
        }
    }

    /**
     * Biến thể suspend cho cổng đầu vào hợp nhất (giữ backpressure trực tiếp trong luồng collect của Live Caption).
     */
    suspend fun submitInputSuspend(input: TranslationInput) {
        when (input) {
            is TranslationInput.LiveCaption -> {
                TranslationTraceLogger.logInput(
                    "LIVE_CAPTION",
                    SettingsRepository.settings.value.translationMode,
                    currentSourceLanguage,
                    input.data.text,
                    extra = "visible=${input.data.isVisible}, skipDebounce=${input.skipDebounce}"
                )
                liveCaptionInputHandler?.invoke(input.data, input.skipDebounce)
            }
            else -> submitInput(input)
        }
    }

    private val draftTranslationId = AtomicInteger(0)
    private var draftTranslationJob: Job? = null
    private var silenceAutoClearJob: Job? = null
    private val finalChannel = Channel<FinalTranslationRequest>(Channel.UNLIMITED)
    private val finalQueueJob: Job

    @Volatile
    private var lastDraftTranslated: String = ""

    init {
        if (fastTranslateOverride == null) {
            val translator = createTranslator(initialLanguage)
            mlKitTranslator = translator
            triggerModelDownload(translator, initialLanguage)
        }
        finalQueueJob = scope.launch {
            for (req in finalChannel) {
                processFinalRequest(req)
            }
        }
    }

    private fun createTranslator(language: SourceLanguage): Translator {
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(language.mlKitCode)
            .setTargetLanguage(TranslateLanguage.VIETNAMESE)
            .build()
        return Translation.getClient(options)
    }

    private fun triggerModelDownload(translator: Translator, language: SourceLanguage) {
        _modelStatus.value = ModelDownloadStatus.Downloading(language)
        translator.downloadModelIfNeeded()
            .addOnSuccessListener {
                if (currentSourceLanguage == language && !isClosed) {
                    _modelStatus.value = ModelDownloadStatus.Ready(language)
                }
            }
            .addOnFailureListener { e ->
                if (currentSourceLanguage == language && !isClosed) {
                    val msg = e.message ?: "Không tải được model offline"
                    _modelStatus.value = ModelDownloadStatus.Error(language, msg)
                    Log.w(TAG, "ML Kit download failed ($language): $msg")
                }
            }
    }

    fun setSourceLanguage(language: SourceLanguage) {
        val oldTranslator: Translator?
        val newTranslator: Translator?
        synchronized(translatorLock) {
            if (isClosed || currentSourceLanguage == language) return
            currentSourceLanguage = language
            languageGeneration.incrementAndGet()
            oldTranslator = mlKitTranslator
            newTranslator = if (fastTranslateOverride == null) createTranslator(language) else null
            mlKitTranslator = newTranslator
        }
        try {
            oldTranslator?.close()
        } catch (_: Exception) {}
        directAiCurrentVi.clear()
        directAiAppendContext.clear()
        scope.launch {
            aiBatcher.clear()
            historyMutex.withLock { history.clear() }
        }
        if (newTranslator != null) {
            triggerModelDownload(newTranslator, language)
        }
    }

    private suspend fun <T> Task<T>.awaitCancellable(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { result ->
            if (cont.isActive) cont.resume(result)
        }
        addOnFailureListener { e ->
            if (cont.isActive) cont.resumeWithException(e)
        }
        addOnCanceledListener {
            cont.cancel()
        }
    }

    /**
     * Tầng 1 (nhanh ~10-30ms, offline): dịch bằng ML Kit kèm từ điển khẩu ngữ phim / CNTT tùy chế độ.
     */
    suspend fun translateFast(text: String): String? {
        if (text.isBlank()) return null
        val (translator, lang) = synchronized(translatorLock) {
            if (isClosed) return null
            mlKitTranslator to currentSourceLanguage
        }
        val includeTech = SettingsRepository.settings.value.useTechGlossary

        val preprocessed = if (lang == SourceLanguage.ENGLISH) {
            TechGlossary.preprocessForMlKit(text, includeTechRules = includeTech)
        } else {
            text
        }

        val t0 = System.currentTimeMillis()
        return try {
            val mlResult = if (fastTranslateOverride != null) {
                fastTranslateOverride.invoke(preprocessed, lang) ?: return null
            } else {
                val activeTranslator = translator ?: return null
                activeTranslator.translate(preprocessed).awaitCancellable()
            }
            if (!isValidVietnamese(text, mlResult, preprocessed)) {
                TranslationTraceLogger.logStage("ML_KIT", SettingsRepository.settings.value.translationMode, System.currentTimeMillis() - t0, text, null)
                return null
            }
            val polished = if (lang == SourceLanguage.ENGLISH) {
                TechGlossary.postprocessTranslation(text, mlResult, includeTechRules = includeTech)
            } else {
                mlResult.trim()
            }
            val valid = if (isValidVietnamese(text, polished, preprocessed)) polished else null
            TranslationTraceLogger.logStage("ML_KIT", SettingsRepository.settings.value.translationMode, System.currentTimeMillis() - t0, text, valid)
            valid
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "ML Kit translate error: ${e.message}")
            null
        }
    }

    /**
     * Tầng 2 (chính xác hơn ~200-500ms, online): dịch 1 câu qua Google HTTP.
     */
    suspend fun translateAccurate(text: String): String? {
        val lang = currentSourceLanguage
        val t0 = System.currentTimeMillis()
        val result = if (accurateTranslateOverride != null) {
            accurateTranslateOverride.invoke(text, lang)
        } else {
            googleTranslator.translate(text, lang, SettingsRepository.settings.value.useTechGlossary)
        }
        TranslationTraceLogger.logStage(
            stage = "GOOGLE_HTTP",
            mode = SettingsRepository.settings.value.translationMode,
            durationMs = System.currentTimeMillis() - t0,
            input = text,
            output = result
        )
        return result
    }

    /**
     * Dịch gộp nhiều dòng trong 1 request Google HTTP để tận dụng ngữ cảnh giữa các dòng & giảm HTTP 429.
     */
    suspend fun translateAccurateBatch(lines: List<String>): Map<Int, String> {
        val lang = currentSourceLanguage
        val t0 = System.currentTimeMillis()
        val result = if (accurateBatchOverride != null) {
            accurateBatchOverride.invoke(lines, lang)
        } else {
            googleTranslator.translateBatch(lines, lang, SettingsRepository.settings.value.useTechGlossary)
        }
        TranslationTraceLogger.logStageBatch(
            stage = "GOOGLE_HTTP_BATCH",
            mode = SettingsRepository.settings.value.translationMode,
            durationMs = System.currentTimeMillis() - t0,
            inputs = lines,
            outputs = result
        )
        return result
    }

    private fun scheduleSilenceAutoClear() {
        silenceAutoClearJob?.cancel()
        if (!SettingsRepository.settings.value.movieMode) return
        silenceAutoClearJob = scope.launch {
            delay(AUDIO_OCR_SILENCE_CLEAR_MS)
            historyMutex.withLock { history.clear() }
            emitSubtitle(SubtitleState("", "", isDraft = false, hasDraftLastLine = false), reason = "SILENCE_AUTO_CLEAR")
        }
    }

    fun translateDraft(text: String, appendContext: Boolean = true) {
        if (text.isBlank()) return
        silenceAutoClearJob?.cancel()

        draftTranslationJob?.cancel()
        val draftId = draftTranslationId.incrementAndGet()
        val gen = languageGeneration.get()

        draftTranslationJob = scope.launch {
            val debounceMs = if (SettingsRepository.settings.value.movieMode) 220L else 150L
            delay(debounceMs)

            try {
                val translated = translateFast(text)
                if (translated == null) {
                    Log.d(TAG, "Draft rejected (not Vietnamese) for: $text")
                    return@launch
                }
                if (gen != languageGeneration.get()) return@launch
                lastDraftTranslated = translated

                if (draftId == draftTranslationId.get()) {
                    val (histOrig, histTrans) = historyMutex.withLock {
                        history.map { it.original } to history.map { it.translated }
                    }
                    val displayOriginal = if (appendContext) {
                        (histOrig + text).joinToString("\n")
                    } else {
                        text
                    }
                    val displayTranslated = if (appendContext) {
                        (histTrans + translated).joinToString("\n")
                    } else {
                        translated
                    }
                    emitSubtitle(
                        SubtitleState(
                            originalText = displayOriginal,
                            translatedText = displayTranslated,
                            isDraft = true,
                            hasDraftLastLine = true
                        ),
                        reason = "DRAFT_ML_KIT"
                    )
                }
            } catch (_: CancellationException) {
                // Bỏ qua khi bị hủy do có text mới hơn
            } catch (e: Exception) {
                Log.d(TAG, "Draft translation skipped/error: ${e.message}")
            }
        }
    }

    fun translateFinal(text: String, appendContext: Boolean = true) {
        if (text.isBlank()) return
        scheduleSilenceAutoClear()

        draftTranslationJob?.cancel()
        draftTranslationId.incrementAndGet()

        val draftFallback = lastDraftTranslated
        lastDraftTranslated = ""

        finalChannel.trySend(
            FinalTranslationRequest(
                text = text,
                appendContext = appendContext,
                draftFallback = draftFallback,
                languageGeneration = languageGeneration.get()
            )
        )
    }

    private suspend fun processFinalRequest(req: FinalTranslationRequest) {
        if (isClosed || req.languageGeneration != languageGeneration.get()) return

        val text = req.text
        val appendContext = req.appendContext
        var committed = false
        var committedVi = ""

        // 1. Dịch nhanh qua ML Kit trước (10-30ms) để màn hình cập nhật ngay
        val quickMl = translateFast(text)
        if (req.languageGeneration != languageGeneration.get()) return
        if (quickMl != null) {
            draftTranslationId.incrementAndGet()
            updateFinalState(text, quickMl, appendContext, replaceExisting = false, reason = "FINAL_ML_KIT")
            committed = true
            committedVi = quickMl
        }

        // 2. Nâng cấp qua Google HTTP (bỏ chờ chặn HTTP nếu OCR đang ở chế độ LOCAL_ONLY và AI Local sẵn sàng)
        val skipBlockingHttpForLocalOnly = !appendContext &&
            committed &&
            SettingsRepository.settings.value.aiProviderMode == AiProviderMode.LOCAL_ONLY &&
            isAiRefineAvailable()

        if (skipBlockingHttpForLocalOnly) {
            enqueueDirectAiRefine(text, committedVi, appendContext = false)
        } else if (committed && appendContext) {
            scope.launch {
                val httpResult = translateAccurate(text)
                if (isClosed || req.languageGeneration != languageGeneration.get()) return@launch
                val bestVi = httpResult ?: committedVi
                if (httpResult != null) {
                    replaceHistoryTranslation(text, httpResult, reason = "FINAL_GOOGLE_HTTP")
                }
                enqueueDirectAiRefine(text, bestVi, appendContext = true)
            }
        } else {
            val httpResult = translateAccurate(text)
            if (req.languageGeneration != languageGeneration.get()) return
            if (httpResult != null) {
                draftTranslationId.incrementAndGet()
                updateFinalState(text, httpResult, appendContext, replaceExisting = committed, reason = "FINAL_GOOGLE_HTTP")
                committed = true
                committedVi = httpResult
            }

            // 3. Cả hai thất bại -> fallback sang bản nháp tiếng Việt gần nhất
            if (!committed && req.draftFallback.isNotBlank()) {
                draftTranslationId.incrementAndGet()
                updateFinalState(text, req.draftFallback, appendContext, replaceExisting = false, reason = "FINAL_DRAFT_FALLBACK")
                committed = true
                committedVi = req.draftFallback
            }

            if (committed && committedVi.isNotBlank()) {
                enqueueDirectAiRefine(text, committedVi, appendContext = appendContext)
            }
        }
    }

    private suspend fun enqueueDirectAiRefine(sourceText: String, currentVi: String, appendContext: Boolean) {
        val key = AiDialogueBatcher.normalizeCacheKey(sourceText)
        directAiCurrentVi[key] = currentVi
        directAiAppendContext[key] = appendContext
        recordAndMaybeEnqueueAi(
            key = key,
            sourceText = sourceText,
            currentVi = currentVi,
            alreadyRefined = false
        )
    }

    suspend fun recordAndMaybeEnqueueAi(
        key: String,
        sourceText: String,
        currentVi: String,
        alreadyRefined: Boolean
    ) {
        aiBatcher.recordAndMaybeEnqueue(
            key = key,
            sourceText = sourceText,
            currentVi = currentVi,
            alreadyRefined = alreadyRefined,
            sourceLanguage = currentSourceLanguage
        )
    }

    fun cancelAiBatchTimer() {
        aiBatcher.cancelTimer()
    }

    suspend fun clearAiHistory() {
        directAiCurrentVi.clear()
        directAiAppendContext.clear()
        aiBatcher.clear()
    }

    private suspend fun replaceHistoryTranslation(
        original: String,
        upgradedTranslation: String,
        reason: String = "HISTORY_UPGRADE"
    ) {
        val updatedState = historyMutex.withLock {
            val idx = history.indexOfLast { it.original == original }
            if (idx < 0) return@withLock null
            history[idx] = HistoryItem(original, upgradedTranslation)
            history.joinToString("\n") { it.original } to history.joinToString("\n") { it.translated }
        } ?: return

        val current = _subtitle.value
        if (!current.isDraft) {
            emitSubtitle(
                SubtitleState(updatedState.first, updatedState.second, isDraft = false, hasDraftLastLine = false),
                reason = reason
            )
        }
    }

    private suspend fun updateFinalState(
        original: String,
        translated: String,
        appendContext: Boolean,
        replaceExisting: Boolean = false,
        reason: String = "FINAL"
    ) {
        if (appendContext) {
            val (displayOriginal, displayTranslated) = historyMutex.withLock {
                if (replaceExisting && history.isNotEmpty() && history.last().original == original) {
                    history[history.size - 1] = HistoryItem(original, translated)
                } else {
                    history.add(HistoryItem(original, translated))
                }
                if (history.size > maxSentences) {
                    history.removeAt(0)
                }
                history.joinToString("\n") { it.original } to history.joinToString("\n") { it.translated }
            }
            emitSubtitle(
                SubtitleState(displayOriginal, displayTranslated, isDraft = false, hasDraftLastLine = false),
                reason = reason
            )
        } else {
            historyMutex.withLock { history.clear() }
            emitSubtitle(
                SubtitleState(original, translated, isDraft = false, hasDraftLastLine = false),
                reason = reason
            )
        }
    }

    fun updateDirectSubtitle(
        translatedText: String,
        hasDraftLastLine: Boolean = false,
        reason: String = "DIRECT_SUBTITLE"
    ) {
        silenceAutoClearJob?.cancel()
        emitSubtitle(
            SubtitleState(
                originalText = "",
                translatedText = translatedText,
                isDraft = false,
                hasDraftLastLine = hasDraftLastLine
            ),
            reason = reason
        )
    }

    fun clearSubtitleAndHistory() {
        silenceAutoClearJob?.cancel()
        draftTranslationJob?.cancel()
        draftTranslationId.incrementAndGet()
        lastDraftTranslated = ""
        scope.launch {
            historyMutex.withLock { history.clear() }
        }
        emitSubtitle(SubtitleState("", "", isDraft = false, hasDraftLastLine = false), reason = "CLEAR_HISTORY")
    }

    fun isAiRefineAvailable(): Boolean =
        isAiRefineAvailableOverride?.invoke() ?: aiRefinerRouter.isRefineAvailable()

    fun effectiveAiBatchConfig(): AiBatchConfig =
        batchConfigOverride?.invoke() ?: aiRefinerRouter.effectiveBatchConfig()

    suspend fun warmUpLocalAiIfNeeded() {
        aiRefinerRouter.warmUpLocalIfNeeded()
    }

    suspend fun unloadLocalAi() {
        aiRefinerRouter.unloadLocal()
    }

    fun aiCooldownRemainingMs(): Long =
        cooldownRemainingOverride?.invoke() ?: aiRefinerRouter.cooldownRemainingMs()

    suspend fun refineDialogueBatchWithAi(
        context: List<AiContextPair>,
        targets: List<AiTargetItem>
    ): AiRefineResult {
        val lang = currentSourceLanguage
        if (refineBatchOverride != null) {
            return refineBatchOverride.invoke(context, targets, lang)
        }
        return aiRefinerRouter.refineDialogueBatch(context, targets, lang)
    }

    fun close() {
        draftTranslationJob?.cancel()
        silenceAutoClearJob?.cancel()
        finalChannel.close()
        finalQueueJob.cancel()
        aiBatcher.cancelTimer()
        aiRefinerRouter.close()
        synchronized(translatorLock) {
            isClosed = true
            try {
                mlKitTranslator?.close()
            } catch (_: Exception) {}
            mlKitTranslator = null
        }
    }
}
