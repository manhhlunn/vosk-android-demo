package com.example.aitranslator.translation

import com.example.aitranslator.settings.AiProviderMode
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class AiRefinerRouter(
    private val geminiRefiner: GeminiRefiner,
    private val localRefiner: LocalLlmRefiner? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : DialogueRefiner {
    companion object {
        internal val LOCAL_BATCH_CONFIG = AiBatchConfig(
            minBatchWaitMs = SettingsRepository.DEFAULT_LOCAL_IDLE_FLUSH_MS,
            fastBatchWaitMs = 50L,
            batchSize = SettingsRepository.DEFAULT_LOCAL_BATCH_SIZE,
            contextWindow = LOCAL_CONTEXT_WINDOW,
            triggerSentences = SettingsRepository.DEFAULT_LOCAL_BATCH_SIZE,
            triggerWords = SettingsRepository.DEFAULT_LOCAL_TRIGGER_WORDS,
            countActiveDraftTowardsWords = SettingsRepository.DEFAULT_LOCAL_COUNT_DRAFT
        )
        private const val LOCAL_CONTEXT_WINDOW = 6
        private const val GEMINI_CONTEXT_WINDOW = 8
        private const val GEMINI_TRANSIENT_BACKOFF_MS = 45_000L
    }

    private val _activeBackend = MutableStateFlow(ActiveAiBackend.NONE)
    val activeBackend: StateFlow<ActiveAiBackend> = _activeBackend.asStateFlow()

    @Volatile
    private var geminiTransientBackoffUntil: Long = 0L

    val localRuntimeStatus: StateFlow<LocalLlmRuntimeStatus>?
        get() = localRefiner?.runtimeStatus

    fun isRefineAvailable(): Boolean {
        val settings = SettingsRepository.settings.value
        if (!settings.aiRefineEnabled) return false
        val hasGemini = settings.effectiveGeminiApiKeys.isNotEmpty()
        val hasLocal = localRefiner?.hasReadyModelFile() == true
        return when (settings.aiProviderMode) {
            AiProviderMode.GEMINI_ONLY -> hasGemini
            AiProviderMode.GOOGLE_HTTP -> false
            AiProviderMode.LOCAL_ONLY -> hasLocal
            AiProviderMode.AUTO -> hasGemini || hasLocal
        }
    }

    fun hasReadyLocalModel(): Boolean = localRefiner?.hasReadyModelFile() == true

    private fun isGeminiEligibleInAuto(): Boolean =
        geminiRefiner.canAttemptNow() && clockMs() >= geminiTransientBackoffUntil

    private fun shouldPreferLocalNow(): Boolean {
        val settings = SettingsRepository.settings.value
        if (!settings.aiRefineEnabled) return false
        val hasLocal = localRefiner?.hasReadyModelFile() == true
        return when (settings.aiProviderMode) {
            AiProviderMode.GEMINI_ONLY -> false
            AiProviderMode.GOOGLE_HTTP -> false
            AiProviderMode.LOCAL_ONLY -> hasLocal
            AiProviderMode.AUTO -> hasLocal && !isGeminiEligibleInAuto()
        }
    }

    fun effectiveBatchConfig(): AiBatchConfig {
        val settings = SettingsRepository.settings.value
        if (shouldPreferLocalNow()) {
            val localBatchSize = settings.localBatchSize.coerceIn(1, 4)
            val localIdleMs = settings.localIdleFlushMs.coerceIn(50L, 1_500L)
            return AiBatchConfig(
                minBatchWaitMs = localIdleMs,
                fastBatchWaitMs = minOf(50L, localIdleMs),
                batchSize = localBatchSize,
                contextWindow = LOCAL_CONTEXT_WINDOW,
                triggerSentences = localBatchSize,
                triggerWords = settings.localTriggerWords.coerceIn(6, 24),
                countActiveDraftTowardsWords = settings.localCountDraftTowardsWords
            )
        }
        val geminiBatchSize = settings.geminiBatchSize.coerceIn(2, 6)
        return AiBatchConfig(
            minBatchWaitMs = settings.geminiIdleFlushMs.coerceIn(500L, 3_000L),
            fastBatchWaitMs = 0L,
            batchSize = geminiBatchSize,
            contextWindow = GEMINI_CONTEXT_WINDOW,
            triggerSentences = null,
            triggerWords = settings.geminiTriggerWords.coerceIn(6, 30),
            countActiveDraftTowardsWords = settings.geminiCountDraftTowardsWords
        )
    }

    override fun cooldownRemainingMs(): Long {
        val mode = SettingsRepository.settings.value.aiProviderMode
        if (mode == AiProviderMode.LOCAL_ONLY || shouldPreferLocalNow()) {
            return 0L
        }
        return geminiRefiner.cooldownRemainingMs()
    }

    override suspend fun refineDialogueBatch(
        context: List<AiContextPair>,
        targets: List<AiTargetItem>,
        sourceLanguage: SourceLanguage,
        onPartialResult: (suspend (id: Int, translated: String, engineTag: String) -> Unit)?
    ): AiRefineResult {
        if (targets.isEmpty()) return AiRefineResult.Skipped
        val settings = SettingsRepository.settings.value
        if (!settings.aiRefineEnabled) {
            _activeBackend.value = ActiveAiBackend.NONE
            return AiRefineResult.Skipped
        }

        return when (settings.aiProviderMode) {
            AiProviderMode.GEMINI_ONLY -> {
                val res = geminiRefiner.refineDialogueBatch(context, targets, sourceLanguage, onPartialResult)
                if (res is AiRefineResult.Success) {
                    _activeBackend.value = ActiveAiBackend.GEMINI
                }
                res
            }

            AiProviderMode.GOOGLE_HTTP -> {
                _activeBackend.value = ActiveAiBackend.NONE
                AiRefineResult.Skipped
            }

            AiProviderMode.LOCAL_ONLY -> {
                val local = localRefiner
                if (local == null || !local.hasReadyModelFile()) {
                    _activeBackend.value = ActiveAiBackend.NONE
                    AiRefineResult.Skipped
                } else {
                    runLocal(local, context, targets, sourceLanguage, isFallback = false, onPartialResult = onPartialResult)
                }
            }

            AiProviderMode.AUTO -> {
                val readyLocal = localRefiner?.takeIf { it.hasReadyModelFile() }
                if (isGeminiEligibleInAuto()) {
                    val geminiRes = geminiRefiner.refineDialogueBatch(context, targets, sourceLanguage, onPartialResult)
                    if (geminiRes is AiRefineResult.Success) {
                        geminiTransientBackoffUntil = 0L
                        _activeBackend.value = ActiveAiBackend.GEMINI
                        return geminiRes
                    }
                    if (readyLocal != null) {
                        if (geminiRes == AiRefineResult.TransientFailure) {
                            geminiTransientBackoffUntil = clockMs() + GEMINI_TRANSIENT_BACKOFF_MS
                        }
                        return runLocal(readyLocal, context, targets, sourceLanguage, isFallback = true, onPartialResult = onPartialResult)
                    }
                    geminiRes
                } else if (readyLocal != null) {
                    runLocal(readyLocal, context, targets, sourceLanguage, isFallback = true, onPartialResult = onPartialResult)
                } else {
                    geminiRefiner.refineDialogueBatch(context, targets, sourceLanguage, onPartialResult)
                }
            }
        }
    }

    override fun resetSession() {
        geminiRefiner.resetSession()
        localRefiner?.resetSession()
    }

    suspend fun warmUpLocalIfNeeded() {
        val settings = SettingsRepository.settings.value
        val local = localRefiner ?: return
        if (!settings.aiRefineEnabled || settings.aiProviderMode != AiProviderMode.LOCAL_ONLY) return
        if (!local.hasReadyModelFile()) return

        _activeBackend.value = ActiveAiBackend.LOCAL_LOADING
        try {
            val ok = local.warmUp()
            _activeBackend.value = if (ok) ActiveAiBackend.LOCAL_READY else ActiveAiBackend.NONE
        } catch (e: Throwable) {
            if (_activeBackend.value == ActiveAiBackend.LOCAL_LOADING) {
                _activeBackend.value = if (local.runtimeStatus.value is LocalLlmRuntimeStatus.Ready) {
                    ActiveAiBackend.LOCAL_READY
                } else {
                    ActiveAiBackend.NONE
                }
            }
            throw e
        }
    }

    suspend fun unloadLocal() {
        localRefiner?.unload()
        if (_activeBackend.value != ActiveAiBackend.GEMINI) {
            _activeBackend.value = ActiveAiBackend.NONE
        }
    }

    override fun close() {
        localRefiner?.close()
        _activeBackend.value = ActiveAiBackend.NONE
    }

    private suspend fun runLocal(
        local: LocalLlmRefiner,
        context: List<AiContextPair>,
        targets: List<AiTargetItem>,
        sourceLanguage: SourceLanguage,
        isFallback: Boolean,
        onPartialResult: (suspend (id: Int, translated: String, engineTag: String) -> Unit)?
    ): AiRefineResult {
        if (local.runtimeStatus.value !is LocalLlmRuntimeStatus.Ready) {
            _activeBackend.value = ActiveAiBackend.LOCAL_LOADING
        }
        val res = try {
            local.refineDialogueBatch(context, targets, sourceLanguage, onPartialResult)
        } catch (e: Throwable) {
            if (_activeBackend.value == ActiveAiBackend.LOCAL_LOADING) {
                _activeBackend.value = if (local.runtimeStatus.value is LocalLlmRuntimeStatus.Ready) {
                    if (isFallback) ActiveAiBackend.LOCAL_FALLBACK else ActiveAiBackend.LOCAL_READY
                } else {
                    ActiveAiBackend.NONE
                }
            }
            throw e
        }
        when (res) {
            is AiRefineResult.Success -> {
                _activeBackend.value = if (isFallback) {
                    ActiveAiBackend.LOCAL_FALLBACK
                } else {
                    ActiveAiBackend.LOCAL_READY
                }
            }
            AiRefineResult.Skipped -> {
                _activeBackend.value = ActiveAiBackend.NONE
            }
            AiRefineResult.TransientFailure, AiRefineResult.RateLimited -> {
                if (_activeBackend.value == ActiveAiBackend.LOCAL_LOADING) {
                    _activeBackend.value = ActiveAiBackend.NONE
                }
            }
        }
        return res
    }
}
