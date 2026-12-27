package com.example.aitranslator.translation

import android.content.Context
import android.util.Log
import com.example.aitranslator.livecaption.CaptionData
import com.example.aitranslator.settings.AiProviderMode
import com.example.aitranslator.settings.MovieGenre
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.SubtitleDisplayMode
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class SubtitleDisplaySegment(
    val text: String,
    val isSettled: Boolean = true
)

data class FormattedSubtitleSpan(
    val text: String,
    val isSettled: Boolean
)

data class SubtitleState(
    val originalText: String = "",
    val translatedText: String = "",
    val isDraft: Boolean = true,
    val hasDraftLastLine: Boolean = false,
    val segments: List<SubtitleDisplaySegment> = emptyList()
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

private class BoundedKeyMap<V>(private val maxEntries: Int = 64) {
    private val map = object : LinkedHashMap<String, V>(maxEntries + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?): Boolean = size > maxEntries
    }

    @Synchronized
    operator fun get(key: String): V? = map[key]

    @Synchronized
    operator fun set(key: String, value: V) {
        map[key] = value
    }

    @Synchronized
    fun clear() {
        map.clear()
    }
}

private data class HistoryItem(
    val original: String,
    val translated: String,
    val isAiRefined: Boolean = false,
    val isSettled: Boolean = true
)

private data class FinalTranslationRequest(
    val text: String,
    val appendContext: Boolean,
    val draftFallback: String,
    val languageGeneration: Long,
    val ocrGeneration: Long = 0L,
    val audioDraftSeq: Long = 0L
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
        const val AI_TRANSLATED_PREFIX = "✦ "
        const val ROLLING_HISTORY_MAX_SENTENCES = 15

        private val SPEAKER_DASH_PREFIX_REGEX = Regex("^[-–—]\\s+")

        private val EN_STANDALONE_CONNECTORS = setOf(
            "then", "and", "or", "but", "so", "the", "a", "an",
            "to", "of", "in", "on", "at", "for", "with", "that", "as", "if",
            "uh", "um", "er", "ah", "eh", "hmm", "hm", "mm", "mhm", "huh"
        )
        private val ZH_STANDALONE_CONNECTORS = setOf(
            "嗯", "啊", "呃", "额", "哦", "噢", "呢", "吧", "嘛", "的", "了", "着", "和", "与", "或", "而"
        )
        private val JA_STANDALONE_CONNECTORS = setOf(
            "え", "えっと", "えー", "えーと", "あ", "あの", "うーん", "うん", "まあ", "その", "で", "と", "が", "を", "に", "は", "も"
        )

        internal fun formatDisplayTranslation(translated: String): String {
            return translated.trim().removePrefix(AI_TRANSLATED_PREFIX).trim()
        }

        /**
         * Ghép các câu dịch thành dòng chảy liên tục giống Google Live Caption:
         * - Các câu nối tiếp nhau bằng dấu cách trên cùng dòng (câu ngắn như "Ok.", "Hey." không bị mất nội dung cũ).
         * - Chỉ xuống dòng mới khi có dấu gạch đầu dòng đổi người nói ("- ", "– ", "— ").
         */
        internal fun joinRollingTranscript(segments: List<String>): String {
            val sb = StringBuilder()
            for (raw in segments) {
                for (sub in raw.split('\n')) {
                    val cleaned = formatDisplayTranslation(sub).trim()
                    if (cleaned.isEmpty()) continue
                    if (sb.isNotEmpty()) {
                        if (SPEAKER_DASH_PREFIX_REGEX.containsMatchIn(cleaned)) {
                            sb.append('\n')
                        } else {
                            sb.append(' ')
                        }
                    }
                    sb.append(cleaned)
                }
            }
            return sb.toString()
        }

        /**
         * Chia dòng chảy phụ đề thành các span sáng (đã chốt AI / câu ngắn / fallback) và mờ (nháp / đang chờ AI):
         * - Chế độ [aiOnlyMode] = true: chỉ hiển thị phần tiền tố đã chốt liên tiếp (giữ đúng thứ tự thoại, không nhảy chữ).
         * - Chế độ [aiOnlyMode] = false (Hybrid): phần đã chốt chảy liên tiếp ở trên; phần đang chờ AI / nháp luôn bắt đầu
         *   ở dòng mới bên dưới ranh giới để chữ đang đọc không bị xô lệch ngang khi AI cập nhật lô trên.
         */
        fun buildRollingDisplaySpans(
            segments: List<SubtitleDisplaySegment>,
            aiOnlyMode: Boolean = false
        ): List<FormattedSubtitleSpan> {
            val normalizedSegments = segments.mapNotNull { seg ->
                val cleaned = formatDisplayTranslation(seg.text)
                // Giữ lại placeholder đang chờ AI (text rỗng, isSettled = false) để bảo toàn thứ tự thoại
                if (cleaned.isEmpty() && seg.isSettled) null else SubtitleDisplaySegment(cleaned, seg.isSettled)
            }
            if (normalizedSegments.isEmpty()) return emptyList()

            val settledPrefixCount = normalizedSegments.indexOfFirst { !it.isSettled }
                .let { if (it < 0) normalizedSegments.size else it }

            val visibleSegments = if (aiOnlyMode) {
                normalizedSegments.take(settledPrefixCount)
            } else {
                normalizedSegments
            }
            if (visibleSegments.isEmpty()) return emptyList()

            val spans = mutableListOf<FormattedSubtitleSpan>()
            var hasAnyText = false
            var startedPendingBlock = false

            visibleSegments.forEachIndexed { segIndex, seg ->
                if (seg.text.isEmpty()) return@forEachIndexed
                val inSettledBlock = segIndex < settledPrefixCount
                val isFirstPendingText = !aiOnlyMode && settledPrefixCount > 0 && !inSettledBlock && !startedPendingBlock

                seg.text.split('\n').forEachIndexed { subIdx, rawSub ->
                    val sub = formatDisplayTranslation(rawSub).trim()
                    if (sub.isEmpty()) return@forEachIndexed

                    val separator = when {
                        !hasAnyText -> ""
                        isFirstPendingText && subIdx == 0 -> "\n"
                        SPEAKER_DASH_PREFIX_REGEX.containsMatchIn(sub) -> "\n"
                        else -> " "
                    }
                    val chunk = separator + sub
                    val last = spans.lastOrNull()
                    if (last != null && last.isSettled == inSettledBlock) {
                        spans[spans.lastIndex] = last.copy(text = last.text + chunk)
                    } else {
                        spans.add(FormattedSubtitleSpan(text = chunk, isSettled = inSettledBlock))
                    }
                    hasAnyText = true
                    if (!inSettledBlock) startedPendingBlock = true
                }
            }
            return spans
        }

        internal fun isStandaloneFillerOrConnector(text: String, language: SourceLanguage): Boolean {
            val normalized = text.trim()
                .trimEnd('.', '?', '!', '…', ',', ':', ';', ' ', '。', '？', '！', '，', '、', '：')
                .trimStart('-', ' ')
                .lowercase(java.util.Locale.ROOT)
            if (normalized.isEmpty()) return true
            return when (language) {
                SourceLanguage.ENGLISH -> normalized in EN_STANDALONE_CONNECTORS
                SourceLanguage.CHINESE -> normalized in ZH_STANDALONE_CONNECTORS
                SourceLanguage.JAPANESE -> normalized in JA_STANDALONE_CONNECTORS
            }
        }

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

    private class ManagedTranslator(val translator: Translator) {
        var inFlight: Int = 0
        var closeRequested: Boolean = false
    }

    private val translatorLock = Any()

    @Volatile
    var currentSourceLanguage: SourceLanguage = initialLanguage
        private set

    private var managedMlKitTranslator: ManagedTranslator? = null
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

    private val history = mutableListOf<HistoryItem>()
    private val historyMutex = Mutex()

    private fun effectiveMaxHistorySentences(): Int = ROLLING_HISTORY_MAX_SENTENCES

    @Volatile
    private var liveCaptionInputHandler: (suspend (CaptionData, Boolean) -> Unit)? = null

    @Volatile
    private var externalTranslationResolver: ((key: String) -> String?)? = null

    @Volatile
    private var externalAiBatchListener: (suspend (List<AiDialogueBatcher.RefinedItem>, Long) -> Unit)? = null

    @Volatile
    private var externalKeysSettledListener: (suspend (Set<String>) -> Unit)? = null

    private val directAiCurrentVi = BoundedKeyMap<String>(maxEntries = 64)
    private val directAiAppendContext = BoundedKeyMap<Boolean>(maxEntries = 64)

    @Volatile
    private var pendingDirectOcrSource: String = ""
    private val aiBatcher: AiDialogueBatcher by lazy {
        createAiBatcher()
    }

    private fun createAiBatcher(): AiDialogueBatcher = AiDialogueBatcher(
        scope = scope,
        cooldownRemainingMs = { aiCooldownRemainingMs() },
        isActive = { !isClosed },
        resolveCurrentTranslation = { key, _ ->
            externalTranslationResolver?.invoke(key) ?: directAiCurrentVi[key] ?: ""
        },
        refineBatch = { ctx, targets -> refineDialogueBatchWithAi(ctx, targets) },
        refineBatchStreaming = { ctx, targets, onPartial ->
            refineDialogueBatchWithAi(ctx, targets, onPartial)
        },
        onBatchRefined = { refinedItems, duration ->
            applyBatchTranslations(refinedItems, duration)
        },
        onBatchFallback = { fallbackItems ->
            val settings = SettingsRepository.settings.value
            val upgradedKeys = mutableSetOf<String>()
            if (settings.aiProviderMode != AiProviderMode.LOCAL_ONLY && fallbackItems.isNotEmpty()) {
                val t0 = System.currentTimeMillis()
                val sources = fallbackItems.map { it.second }
                val batchHttp = translateAccurateBatch(sources)
                val duration = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
                val upgraded = fallbackItems.mapIndexedNotNull { idx, (key, src) ->
                    val vi = batchHttp[idx] ?: translateAccurate(src)
                    if (!vi.isNullOrBlank()) {
                        upgradedKeys.add(key)
                        AiDialogueBatcher.RefinedItem(key, src, vi, engineTag = "GOOGLE_HTTP_FALLBACK")
                    } else {
                        null
                    }
                }
                if (upgraded.isNotEmpty()) {
                    aiBatcher.updateHistoryTranslations(upgraded)
                    applyBatchTranslations(upgraded, duration)
                }
            }
            val remainingKeys = fallbackItems.map { it.first }.filter { it !in upgradedKeys }.toSet()
            if (remainingKeys.isNotEmpty()) {
                markKeysSettledWithoutAi(remainingKeys)
            }
        },
        onItemsSettledWithoutAi = { keys ->
            markKeysSettledWithoutAi(keys)
        },
        batchConfigProvider = { effectiveAiBatchConfig() },
        isRefineEnabledProvider = { isAiRefineAvailable() }
    )

    private suspend fun markKeysSettledWithoutAi(keys: Set<String>) {
        if (keys.isEmpty()) return

        // Cứu hộ bằng ML Kit nếu câu đang ở chế độ 100% AI (chưa từng dịch ML Kit trước) mà AI + HTTP đều lỗi
        val missingSources = historyMutex.withLock {
            history
                .filter { !it.isSettled && it.translated.isBlank() && AiDialogueBatcher.normalizeCacheKey(it.original) in keys }
                .map { it.original }
                .distinct()
        }
        val emergencyTranslations = HashMap<String, String>()
        for (src in missingSources) {
            val fallbackVi = translateFast(src)
            if (!fallbackVi.isNullOrBlank()) {
                emergencyTranslations[src] = fallbackVi
            }
        }

        var changed = false
        val snapshot = historyMutex.withLock {
            for (i in history.indices) {
                val item = history[i]
                if (!item.isSettled && AiDialogueBatcher.normalizeCacheKey(item.original) in keys) {
                    val resolvedText = item.translated.ifBlank { emergencyTranslations[item.original] ?: "" }
                    history[i] = item.copy(translated = resolvedText, isSettled = true)
                    changed = true
                }
            }
            history.toList()
        }
        if (changed) {
            emitHistorySnapshot(snapshot, reason = "AI_SETTLED_FALLBACK")
        } else {
            val current = _subtitle.value
            val pendingOcr = pendingDirectOcrSource
            if (pendingOcr.isNotBlank() && AiDialogueBatcher.normalizeCacheKey(pendingOcr) in keys) {
                pendingDirectOcrSource = ""
                val emergencyOcr = translateFast(pendingOcr)
                if (!emergencyOcr.isNullOrBlank()) {
                    val formatted = formatDisplayTranslation(emergencyOcr)
                    emitSubtitle(
                        SubtitleState(
                            originalText = pendingOcr,
                            translatedText = formatted,
                            isDraft = false,
                            hasDraftLastLine = false,
                            segments = listOf(SubtitleDisplaySegment(formatted, isSettled = true))
                        ),
                        reason = "AI_SETTLED_FALLBACK"
                    )
                }
            } else if (
                !current.isDraft &&
                current.originalText.isNotBlank() &&
                AiDialogueBatcher.normalizeCacheKey(current.originalText) in keys &&
                current.segments.any { !it.isSettled }
            ) {
                emitSubtitle(
                    current.copy(
                        segments = listOf(SubtitleDisplaySegment(current.translatedText, isSettled = true))
                    ),
                    reason = "AI_SETTLED_FALLBACK"
                )
            }
        }
        externalKeysSettledListener?.invoke(keys)
    }

    private suspend fun applyBatchTranslations(
        refinedItems: List<AiDialogueBatcher.RefinedItem>,
        duration: Long
    ) {
        for (item in refinedItems) {
            val append = directAiAppendContext[item.key] ?: continue
            val isAi = item.engineTag != "GOOGLE_HTTP_FALLBACK"
            directAiCurrentVi[item.key] = item.translated
            if (append) {
                replaceHistoryTranslation(
                    original = item.sourceText,
                    upgradedTranslation = item.translated,
                    isAiRefined = isAi,
                    isSettled = true,
                    reason = "AI_REFINE:${item.engineTag}",
                    matchKey = item.key
                )
            } else {
                val current = _subtitle.value
                val pendingOcr = pendingDirectOcrSource
                val matchesCurrent =
                    (current.originalText.isNotBlank() && AiDialogueBatcher.normalizeCacheKey(current.originalText) == item.key) ||
                    (pendingOcr.isNotBlank() && AiDialogueBatcher.normalizeCacheKey(pendingOcr) == item.key)
                if (matchesCurrent) {
                    if (pendingOcr.isNotBlank() && AiDialogueBatcher.normalizeCacheKey(pendingOcr) == item.key) {
                        pendingDirectOcrSource = ""
                    }
                    val formatted = formatDisplayTranslation(item.translated)
                    emitSubtitle(
                        current.copy(
                            originalText = item.sourceText,
                            translatedText = formatted,
                            isDraft = false,
                            hasDraftLastLine = false,
                            segments = listOf(SubtitleDisplaySegment(formatted, isSettled = true))
                        ),
                        reason = "AI_REFINE:${item.engineTag}"
                    )
                }
            }
        }
        externalAiBatchListener?.invoke(refinedItems, duration)
    }

    fun attachLiveCaptionAdapter(
        onInput: suspend (CaptionData, Boolean) -> Unit,
        resolveTranslation: (key: String) -> String?,
        onAiBatchRefined: suspend (List<AiDialogueBatcher.RefinedItem>, Long) -> Unit,
        onKeysSettledWithoutAi: suspend (Set<String>) -> Unit = {}
    ) {
        liveCaptionInputHandler = onInput
        externalTranslationResolver = resolveTranslation
        externalAiBatchListener = onAiBatchRefined
        externalKeysSettledListener = onKeysSettledWithoutAi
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
                if (isStandaloneFillerOrConnector(input.text, lang)) return
                // Báo số từ đang nói dở cho AiDialogueBatcher (kể cả chế độ 100% AI) để cắt sớm các câu đã hoàn chỉnh khi pending + draft >= ngưỡng từ
                val draftSeq = audioDraftSeq.incrementAndGet()
                scope.launch {
                    if (!isClosed && draftSeq == audioDraftSeq.get()) {
                        aiBatcher.updateActiveDraft(input.text, lang)
                    }
                }
                // Ở chế độ 100% AI, bản nháp luôn bị ẩn -> bỏ qua dịch ML Kit để không tốn CPU
                if (isDirectAiOnlyActive()) return
                TranslationTraceLogger.logInput("AUDIO_DRAFT", mode, lang, input.text)
                translateDraft(input.text, appendContext = true)
            }
            is TranslationInput.AudioFinal -> {
                if (isStandaloneFillerOrConnector(input.text, lang)) return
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
    private val audioDraftSeq = AtomicLong(0L)
    private val draftLock = Any()
    private var draftTranslationJob: Job? = null
    private var ocrHttpUpgradeJob: Job? = null
    private val ocrGeneration = AtomicLong(0L)
    private var silenceAutoClearJob: Job? = null
    private val finalChannel = Channel<FinalTranslationRequest>(Channel.UNLIMITED)
    private val finalQueueJob: Job

    @Volatile
    private var lastDraftTranslated: String = ""

    @Volatile
    private var lastDraftInputText: String = ""

    @Volatile
    private var activeDraftOriginal: String = ""

    @Volatile
    private var activeDraftTranslated: String = ""

    @Volatile
    private var pendingDraftText: String? = null

    @Volatile
    private var pendingDraftAppendContext: Boolean = true

    init {
        if (fastTranslateOverride == null) {
            val translator = createTranslator(initialLanguage)
            managedMlKitTranslator = ManagedTranslator(translator)
            triggerModelDownload(translator, initialLanguage)
        }
        finalQueueJob = scope.launch {
            for (req in finalChannel) {
                processFinalRequest(req)
            }
        }
    }

    private fun releaseManagedTranslator(managed: ManagedTranslator) {
        val shouldCloseNow = synchronized(translatorLock) {
            managed.inFlight = (managed.inFlight - 1).coerceAtLeast(0)
            managed.closeRequested && managed.inFlight == 0
        }
        if (shouldCloseNow) {
            try {
                managed.translator.close()
            } catch (_: Exception) {}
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
        val toCloseNow: Translator?
        val newTranslator: Translator?
        synchronized(translatorLock) {
            if (isClosed || currentSourceLanguage == language) return
            currentSourceLanguage = language
            languageGeneration.incrementAndGet()
            val oldManaged = managedMlKitTranslator
            if (oldManaged != null) {
                oldManaged.closeRequested = true
                toCloseNow = if (oldManaged.inFlight == 0) oldManaged.translator else null
            } else {
                toCloseNow = null
            }
            newTranslator = if (fastTranslateOverride == null) createTranslator(language) else null
            managedMlKitTranslator = newTranslator?.let { ManagedTranslator(it) }
        }
        try {
            toCloseNow?.close()
        } catch (_: Exception) {}
        directAiCurrentVi.clear()
        directAiAppendContext.clear()
        audioDraftSeq.incrementAndGet()
        activeDraftOriginal = ""
        activeDraftTranslated = ""
        aiRefinerRouter.resetSession()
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
        val (managed, lang) = synchronized(translatorLock) {
            if (isClosed) return null
            val m = if (fastTranslateOverride == null) {
                managedMlKitTranslator?.also { it.inFlight++ }
            } else {
                null
            }
            m to currentSourceLanguage
        }
        val settings = SettingsRepository.settings.value
        val includeTech = settings.useTechGlossary
        val genre = settings.movieGenre

        val preprocessed = if (lang == SourceLanguage.ENGLISH) {
            TechGlossary.preprocessForMlKit(text, includeTechRules = includeTech, genre = genre)
        } else {
            text
        }

        val t0 = System.currentTimeMillis()
        return try {
            val mlResult = if (fastTranslateOverride != null) {
                fastTranslateOverride.invoke(preprocessed, lang) ?: return null
            } else {
                val activeTranslator = managed?.translator ?: return null
                activeTranslator.translate(preprocessed).awaitCancellable()
            }
            if (!isValidVietnamese(text, mlResult, preprocessed)) {
                TranslationTraceLogger.logStage("ML_KIT", settings.translationMode, System.currentTimeMillis() - t0, text, null)
                return null
            }
            val polished = if (lang == SourceLanguage.ENGLISH) {
                TechGlossary.postprocessTranslation(text, mlResult, includeTechRules = includeTech, genre = genre)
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
        } finally {
            if (managed != null) {
                releaseManagedTranslator(managed)
            }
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
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        silenceAutoClearJob?.cancel()

        val gen: Long
        synchronized(draftLock) {
            if (cleaned == lastDraftInputText && draftTranslationJob?.isActive == true) return
            lastDraftInputText = cleaned
            pendingDraftText = cleaned
            pendingDraftAppendContext = appendContext
            // Không hủy job dịch nháp đang chạy để tránh starvation khi Vosk bắn Partial liên tục mỗi 20-200ms
            if (draftTranslationJob?.isActive == true) return
            gen = languageGeneration.get()
            draftTranslationJob = scope.launch {
                val selfJob = coroutineContext[Job]
                try {
                    delay(120L)
                    while (true) {
                        val nextItem = synchronized(draftLock) {
                            val t = pendingDraftText
                            if (t == null) {
                                if (draftTranslationJob === selfJob) {
                                    draftTranslationJob = null
                                }
                                null
                            } else {
                                pendingDraftText = null
                                t to pendingDraftAppendContext
                            }
                        } ?: break
                        val (currentText, currentAppend) = nextItem
                        val draftId = draftTranslationId.get()

                        val translated = translateFast(currentText)
                        if (gen != languageGeneration.get()) return@launch
                        if (translated != null) {
                            lastDraftTranslated = translated
                            if (draftId == draftTranslationId.get()) {
                                activeDraftOriginal = currentText
                                activeDraftTranslated = translated
                                val maxKeep = (effectiveMaxHistorySentences() - 1).coerceAtLeast(1)
                                val recent = historyMutex.withLock {
                                    history.takeLast(maxKeep)
                                }
                                val formattedDraft = formatDisplayTranslation(translated)
                                val displayOriginal = if (currentAppend) {
                                    joinRollingTranscript(recent.map { it.original } + currentText)
                                } else {
                                    currentText
                                }
                                val displaySegments = if (currentAppend) {
                                    recent.map {
                                        SubtitleDisplaySegment(
                                            text = formatDisplayTranslation(it.translated),
                                            isSettled = it.isSettled
                                        )
                                    } + SubtitleDisplaySegment(formattedDraft, isSettled = false)
                                } else {
                                    listOf(SubtitleDisplaySegment(formattedDraft, isSettled = false))
                                }
                                val displayTranslated = if (currentAppend) {
                                    joinRollingTranscript(displaySegments.map { it.text })
                                } else {
                                    formattedDraft
                                }
                                emitSubtitle(
                                    SubtitleState(
                                        originalText = displayOriginal,
                                        translatedText = displayTranslated,
                                        isDraft = true,
                                        hasDraftLastLine = true,
                                        segments = displaySegments
                                    ),
                                    reason = "DRAFT_ML_KIT"
                                )
                            }
                        } else {
                            Log.d(TAG, "Draft rejected (not Vietnamese) for: $currentText")
                        }

                        val hasMore = synchronized(draftLock) {
                            if (pendingDraftText == null) {
                                if (draftTranslationJob === selfJob) {
                                    draftTranslationJob = null
                                }
                                false
                            } else {
                                true
                            }
                        }
                        if (!hasMore) break
                        delay(180L)
                    }
                } catch (_: CancellationException) {
                    // Bỏ qua khi bị hủy do có câu Final tới
                } catch (e: Exception) {
                    Log.d(TAG, "Draft translation skipped/error: ${e.message}")
                } finally {
                    synchronized(draftLock) {
                        if (draftTranslationJob === selfJob) {
                            draftTranslationJob = null
                        }
                    }
                }
            }
        }
    }

    fun translateFinal(text: String, appendContext: Boolean = true) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        // Chỉ hẹn giờ tự xóa khi im lặng cho chế độ Audio (OCR đã tự xóa qua OcrBlank; không xóa khi phim tạm dừng)
        if (appendContext) {
            scheduleSilenceAutoClear()
        } else {
            silenceAutoClearJob?.cancel()
            silenceAutoClearJob = null
        }

        synchronized(draftLock) {
            draftTranslationJob?.cancel()
            draftTranslationJob = null
            pendingDraftText = null
            lastDraftInputText = ""
        }
        activeDraftOriginal = ""
        activeDraftTranslated = ""
        pendingDirectOcrSource = ""
        draftTranslationId.incrementAndGet()
        val currentDraftSeq = audioDraftSeq.incrementAndGet()

        val draftFallback = lastDraftTranslated
        lastDraftTranslated = ""

        val currentOcrGen = if (!appendContext) {
            ocrHttpUpgradeJob?.cancel()
            ocrHttpUpgradeJob = null
            ocrGeneration.incrementAndGet()
        } else {
            ocrGeneration.get()
        }

        finalChannel.trySend(
            FinalTranslationRequest(
                text = cleaned,
                appendContext = appendContext,
                draftFallback = draftFallback,
                languageGeneration = languageGeneration.get(),
                ocrGeneration = currentOcrGen,
                audioDraftSeq = currentDraftSeq
            )
        )
    }

    private suspend fun processFinalRequest(req: FinalTranslationRequest) {
        if (isClosed || req.languageGeneration != languageGeneration.get()) return
        // Với OCR (appendContext=false), bỏ qua khung cũ nếu khung OCR mới hơn đã tới để không dồn backlog
        if (!req.appendContext && req.ocrGeneration != ocrGeneration.get()) return

        // Xóa số từ nháp của chính câu vừa kết thúc (nếu chưa có AudioDraft mới hơn cho câu kế tiếp) để tránh tính trùng từ
        if (req.audioDraftSeq == audioDraftSeq.get()) {
            aiBatcher.updateActiveDraft(null, currentSourceLanguage)
        }

        val text = req.text
        val appendContext = req.appendContext
        var committed = false
        var committedVi = ""

        // Chế độ 100% AI: đẩy thẳng câu gốc vào AI (không chạy ML Kit trước để tiết kiệm CPU, giảm trễ & token)
        if (isDirectAiOnlyActive() && willSentenceAwaitAi(text)) {
            draftTranslationId.incrementAndGet()
            if (appendContext) {
                updateFinalState(text, translated = "", appendContext = true, replaceExisting = false, reason = "AI_ONLY_PENDING")
            } else {
                pendingDirectOcrSource = text
            }
            enqueueDirectAiRefine(text, currentVi = "", appendContext = appendContext)
            return
        }

        // 1. Dịch nhanh qua ML Kit trước (10-30ms) để màn hình cập nhật ngay
        val quickMl = translateFast(text)
        if (req.languageGeneration != languageGeneration.get()) return
        if (!appendContext && req.ocrGeneration != ocrGeneration.get()) return
        if (quickMl != null) {
            draftTranslationId.incrementAndGet()
            updateFinalState(text, quickMl, appendContext, replaceExisting = false, reason = "FINAL_ML_KIT")
            committed = true
            committedVi = quickMl
        }

        // 2. Chỉ gọi Google HTTP trực tiếp khi người dùng chọn GOOGLE_HTTP / tắt AI / chưa có AI khả dụng.
        //    Khi Gemini hoặc AI Local đang sẵn sàng và ML Kit đã ra bản nháp -> đẩy thẳng vào AI (bớt ~0.5-1s trễ & tránh nháy chữ 3 lần).
        val useHttpDirectly = shouldUseGoogleHttpDirectly()

        if (!useHttpDirectly && committed) {
            enqueueDirectAiRefine(text, committedVi, appendContext = appendContext)
        } else if (!appendContext) {
            // OCR: nâng cấp Google HTTP bất đồng bộ để không chặn các khung OCR mới hơn (hủy nếu có khung mới)
            ocrHttpUpgradeJob?.cancel()
            ocrHttpUpgradeJob = scope.launch {
                val httpResult = translateAccurate(text)
                if (isClosed || req.languageGeneration != languageGeneration.get() || req.ocrGeneration != ocrGeneration.get()) {
                    return@launch
                }
                if (httpResult != null) {
                    draftTranslationId.incrementAndGet()
                    updateFinalState(text, httpResult, appendContext = false, replaceExisting = committed, reason = "FINAL_GOOGLE_HTTP")
                    enqueueDirectAiRefine(text, httpResult, appendContext = false)
                } else if (committed && committedVi.isNotBlank()) {
                    enqueueDirectAiRefine(text, committedVi, appendContext = false)
                } else if (req.draftFallback.isNotBlank()) {
                    draftTranslationId.incrementAndGet()
                    updateFinalState(text, req.draftFallback, appendContext = false, replaceExisting = false, reason = "FINAL_DRAFT_FALLBACK")
                    enqueueDirectAiRefine(text, req.draftFallback, appendContext = false)
                }
            }
        } else if (committed) {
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
                updateFinalState(text, httpResult, appendContext = true, replaceExisting = false, reason = "FINAL_GOOGLE_HTTP")
                committed = true
                committedVi = httpResult
            }

            // 3. Cả hai thất bại -> fallback sang bản nháp tiếng Việt gần nhất
            if (!committed && req.draftFallback.isNotBlank()) {
                draftTranslationId.incrementAndGet()
                updateFinalState(text, req.draftFallback, appendContext = true, replaceExisting = false, reason = "FINAL_DRAFT_FALLBACK")
                committed = true
                committedVi = req.draftFallback
            }

            if (committed && committedVi.isNotBlank()) {
                enqueueDirectAiRefine(text, committedVi, appendContext = true)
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
            alreadyRefined = false,
            immediateFlush = !appendContext
        )
    }

    suspend fun recordAndMaybeEnqueueAi(
        key: String,
        sourceText: String,
        currentVi: String,
        alreadyRefined: Boolean,
        immediateFlush: Boolean = false
    ) {
        aiBatcher.recordAndMaybeEnqueue(
            key = key,
            sourceText = sourceText,
            currentVi = currentVi,
            alreadyRefined = alreadyRefined,
            sourceLanguage = currentSourceLanguage,
            immediateFlush = immediateFlush
        )
    }

    suspend fun updateAiActiveDraft(draftText: String?) {
        aiBatcher.updateActiveDraft(draftText, currentSourceLanguage)
    }

    fun cancelAiBatchTimer() {
        aiBatcher.cancelTimer()
    }

    fun invalidateAiBatcherSync() {
        aiBatcher.invalidateGeneration()
    }

    fun resetAiSession() {
        aiRefinerRouter.resetSession()
    }

    suspend fun clearAiHistory() {
        directAiCurrentVi.clear()
        directAiAppendContext.clear()
        aiRefinerRouter.resetSession()
        aiBatcher.clear()
    }

    private fun emitHistorySnapshot(snapshot: List<HistoryItem>, reason: String) {
        val current = _subtitle.value
        val displayable = snapshot.filter { it.translated.isNotBlank() || !it.isSettled }
        if (!current.isDraft) {
            val segments = displayable.map {
                SubtitleDisplaySegment(
                    text = formatDisplayTranslation(it.translated),
                    isSettled = it.isSettled
                )
            }
            emitSubtitle(
                SubtitleState(
                    originalText = joinRollingTranscript(snapshot.map { it.original }),
                    translatedText = joinRollingTranscript(segments.map { it.text }),
                    isDraft = false,
                    hasDraftLastLine = false,
                    segments = segments
                ),
                reason = reason
            )
        } else if (activeDraftTranslated.isNotBlank()) {
            val draftOrig = activeDraftOriginal
            val draftTrans = formatDisplayTranslation(activeDraftTranslated)
            val maxKeep = (effectiveMaxHistorySentences() - 1).coerceAtLeast(1)
            val recent = displayable.takeLast(maxKeep)
            val segments = recent.map {
                SubtitleDisplaySegment(
                    text = formatDisplayTranslation(it.translated),
                    isSettled = it.isSettled
                )
            } + SubtitleDisplaySegment(draftTrans, isSettled = false)
            emitSubtitle(
                SubtitleState(
                    originalText = joinRollingTranscript(recent.map { it.original } + draftOrig),
                    translatedText = joinRollingTranscript(segments.map { it.text }),
                    isDraft = true,
                    hasDraftLastLine = true,
                    segments = segments
                ),
                reason = reason
            )
        }
    }

    private suspend fun replaceHistoryTranslation(
        original: String,
        upgradedTranslation: String,
        isAiRefined: Boolean = false,
        isSettled: Boolean? = null,
        reason: String = "HISTORY_UPGRADE",
        matchKey: String = AiDialogueBatcher.normalizeCacheKey(original)
    ) {
        val snapshot = historyMutex.withLock {
            val matchingIndices = history.indices.filter { idx ->
                AiDialogueBatcher.normalizeCacheKey(history[idx].original) == matchKey
            }
            if (matchingIndices.isEmpty()) return@withLock null

            val targetIndices = matchingIndices.filter { idx ->
                val existing = history[idx]
                !existing.isSettled || (!existing.isAiRefined && isAiRefined)
            }.ifEmpty { listOf(matchingIndices.last()) }

            for (idx in targetIndices) {
                val existing = history[idx]
                val nextAi = isAiRefined || existing.isAiRefined
                val nextSettled = isSettled ?: existing.isSettled || !willSentenceAwaitAi(existing.original, alreadyRefined = nextAi)
                history[idx] = existing.copy(
                    translated = upgradedTranslation,
                    isAiRefined = nextAi,
                    isSettled = nextSettled
                )
            }
            history.toList()
        } ?: return

        emitHistorySnapshot(snapshot, reason = reason)
    }

    private suspend fun updateFinalState(
        original: String,
        translated: String,
        appendContext: Boolean,
        replaceExisting: Boolean = false,
        reason: String = "FINAL"
    ) {
        val settledNow = !willSentenceAwaitAi(original, alreadyRefined = false)
        if (appendContext) {
            val maxKeep = effectiveMaxHistorySentences()
            val (displayOriginal, segments) = historyMutex.withLock {
                if (replaceExisting && history.isNotEmpty() && history.last().original == original) {
                    val prev = history.last()
                    history[history.size - 1] = HistoryItem(
                        original = original,
                        translated = translated,
                        isAiRefined = prev.isAiRefined,
                        isSettled = prev.isSettled || settledNow
                    )
                } else {
                    history.add(
                        HistoryItem(
                            original = original,
                            translated = translated,
                            isAiRefined = false,
                            isSettled = settledNow
                        )
                    )
                }
                while (history.size > maxKeep) {
                    history.removeAt(0)
                }
                joinRollingTranscript(history.map { it.original }) to
                    history.map {
                        SubtitleDisplaySegment(
                            text = formatDisplayTranslation(it.translated),
                            isSettled = it.isSettled
                        )
                    }
            }
            emitSubtitle(
                SubtitleState(
                    originalText = displayOriginal,
                    translatedText = joinRollingTranscript(segments.map { it.text }),
                    isDraft = false,
                    hasDraftLastLine = false,
                    segments = segments
                ),
                reason = reason
            )
        } else {
            historyMutex.withLock { history.clear() }
            val formatted = formatDisplayTranslation(translated)
            emitSubtitle(
                SubtitleState(
                    originalText = original,
                    translatedText = formatted,
                    isDraft = false,
                    hasDraftLastLine = false,
                    segments = if (formatted.isBlank()) {
                        emptyList()
                    } else {
                        listOf(SubtitleDisplaySegment(formatted, isSettled = settledNow))
                    }
                ),
                reason = reason
            )
        }
    }

    fun emitExternalSubtitle(state: SubtitleState, reason: String) {
        silenceAutoClearJob?.cancel()
        emitSubtitle(state, reason = reason)
    }

    fun updateDirectSubtitle(
        translatedText: String,
        hasDraftLastLine: Boolean = false,
        reason: String = "DIRECT_SUBTITLE",
        segments: List<SubtitleDisplaySegment>? = null
    ) {
        silenceAutoClearJob?.cancel()
        val effectiveSegments = segments ?: if (translatedText.isBlank()) {
            emptyList()
        } else {
            listOf(SubtitleDisplaySegment(translatedText, isSettled = !hasDraftLastLine))
        }
        emitSubtitle(
            SubtitleState(
                originalText = "",
                translatedText = translatedText,
                isDraft = false,
                hasDraftLastLine = hasDraftLastLine,
                segments = effectiveSegments
            ),
            reason = reason
        )
    }

    fun clearSubtitleAndHistory() {
        silenceAutoClearJob?.cancel()
        synchronized(draftLock) {
            draftTranslationJob?.cancel()
            draftTranslationJob = null
            pendingDraftText = null
            lastDraftInputText = ""
        }
        ocrHttpUpgradeJob?.cancel()
        ocrHttpUpgradeJob = null
        ocrGeneration.incrementAndGet()
        activeDraftOriginal = ""
        activeDraftTranslated = ""
        pendingDirectOcrSource = ""
        draftTranslationId.incrementAndGet()
        audioDraftSeq.incrementAndGet()
        lastDraftTranslated = ""
        scope.launch {
            aiBatcher.updateActiveDraft(null, currentSourceLanguage)
            historyMutex.withLock { history.clear() }
        }
        emitSubtitle(SubtitleState("", "", isDraft = false, hasDraftLastLine = false), reason = "CLEAR_HISTORY")
    }

    fun isAiRefineAvailable(): Boolean =
        isAiRefineAvailableOverride?.invoke() ?: aiRefinerRouter.isRefineAvailable()

    fun isDirectAiOnlyActive(): Boolean =
        SettingsRepository.settings.value.subtitleDisplayMode == SubtitleDisplayMode.AI_ONLY &&
            isAiRefineAvailable()

    /**
     * Câu đã hoàn tất này có đang chờ AI (Gemini / AI Local) tinh chỉnh hay không.
     * - Trả về false nếu AI tắt/chưa sẵn sàng/GOOGLE_HTTP, câu đã được tinh chỉnh, hoặc câu ngắn miễn AI ("Ok.", "Hey.").
     */
    fun willSentenceAwaitAi(sourceText: String, alreadyRefined: Boolean = false): Boolean {
        if (alreadyRefined || !isAiRefineAvailable()) return false
        val key = AiDialogueBatcher.normalizeCacheKey(sourceText)
        return AiDialogueBatcher.needsAiContextRefinement(
            sourceText = sourceText,
            key = key,
            alreadyRefined = false,
            sourceLanguage = currentSourceLanguage
        )
    }

    /**
     * Có gọi Google HTTP trực tiếp sau ML Kit hay không:
     * - GOOGLE_HTTP hoặc tắt AI -> gọi trực tiếp Google HTTP.
     * - GEMINI_ONLY / AUTO -> bỏ qua Google HTTP ở giữa để đẩy thẳng ML Kit -> AI (chỉ fallback HTTP khi AI lỗi/429 hoặc chưa có AI khả dụng).
     * - LOCAL_ONLY -> luôn offline, không gọi Google HTTP.
     */
    fun shouldUseGoogleHttpDirectly(): Boolean {
        val settings = SettingsRepository.settings.value
        if (!settings.aiRefineEnabled) return true
        return when (settings.aiProviderMode) {
            AiProviderMode.GOOGLE_HTTP -> true
            AiProviderMode.LOCAL_ONLY -> false
            AiProviderMode.GEMINI_ONLY, AiProviderMode.AUTO -> !isAiRefineAvailable()
        }
    }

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
        targets: List<AiTargetItem>,
        onPartialResult: (suspend (id: Int, translated: String, engineTag: String) -> Unit)? = null
    ): AiRefineResult {
        val lang = currentSourceLanguage
        if (refineBatchOverride != null) {
            return refineBatchOverride.invoke(context, targets, lang)
        }
        return aiRefinerRouter.refineDialogueBatch(context, targets, lang, onPartialResult)
    }

    fun close() {
        synchronized(draftLock) {
            draftTranslationJob?.cancel()
            draftTranslationJob = null
            pendingDraftText = null
        }
        ocrHttpUpgradeJob?.cancel()
        silenceAutoClearJob?.cancel()
        finalChannel.close()
        finalQueueJob.cancel()
        aiBatcher.cancelTimer()
        aiRefinerRouter.close()
        val toCloseNow: Translator?
        synchronized(translatorLock) {
            isClosed = true
            val managed = managedMlKitTranslator
            managedMlKitTranslator = null
            if (managed != null) {
                managed.closeRequested = true
                toCloseNow = if (managed.inFlight == 0) managed.translator else null
            } else {
                toCloseNow = null
            }
        }
        try {
            toCloseNow?.close()
        } catch (_: Exception) {}
    }
}
