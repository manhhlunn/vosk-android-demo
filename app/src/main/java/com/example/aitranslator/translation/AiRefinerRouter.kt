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
            minBatchWaitMs = 150L,
            fastBatchWaitMs = 50L,
            batchSize = 2,
            contextWindow = 6
        )
        private const val GEMINI_BATCH_SIZE = 4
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
        if (shouldPreferLocalNow()) {
            return LOCAL_BATCH_CONFIG
        }
        val profile = SettingsRepository.settings.value.aiSpeedProfile
        return AiBatchConfig(
            minBatchWaitMs = profile.minBatchWaitMs,
            fastBatchWaitMs = profile.fastBatchWaitMs,
            batchSize = GEMINI_BATCH_SIZE,
            contextWindow = GEMINI_CONTEXT_WINDOW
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
        sourceLanguage: SourceLanguage
    ): AiRefineResult {
        if (targets.isEmpty()) return AiRefineResult.Skipped
        val settings = SettingsRepository.settings.value
        if (!settings.aiRefineEnabled) {
            _activeBackend.value = ActiveAiBackend.NONE
            return AiRefineResult.Skipped
        }

        return when (settings.aiProviderMode) {
            AiProviderMode.GEMINI_ONLY -> {
                val res = geminiRefiner.refineDialogueBatch(context, targets, sourceLanguage)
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
                    runLocal(local, context, targets, sourceLanguage, isFallback = false)
                }
            }

            AiProviderMode.AUTO -> {
                val readyLocal = localRefiner?.takeIf { it.hasReadyModelFile() }
                if (isGeminiEligibleInAuto()) {
                    // Nếu Gemini chỉ đang chờ nhịp pacing giữa 2 lượt (key vẫn khỏe) -> không tự nạp 2.4GB Local
                    if (geminiRefiner.isInPacingCooldownOnly()) {
                        return AiRefineResult.RateLimited
                    }
                    val geminiRes = geminiRefiner.refineDialogueBatch(context, targets, sourceLanguage)
                    if (geminiRes is AiRefineResult.Success) {
                        geminiTransientBackoffUntil = 0L
                        _activeBackend.value = ActiveAiBackend.GEMINI
                        return geminiRes
                    }
                    if (readyLocal != null) {
                        if (geminiRes == AiRefineResult.TransientFailure) {
                            geminiTransientBackoffUntil = clockMs() + GEMINI_TRANSIENT_BACKOFF_MS
                        }
                        return runLocal(readyLocal, context, targets, sourceLanguage, isFallback = true)
                    }
                    geminiRes
                } else if (readyLocal != null) {
                    runLocal(readyLocal, context, targets, sourceLanguage, isFallback = true)
                } else {
                    geminiRefiner.refineDialogueBatch(context, targets, sourceLanguage)
                }
            }
        }
    }

    suspend fun warmUpLocalIfNeeded() {
        val settings = SettingsRepository.settings.value
        val local = localRefiner ?: return
        if (!settings.aiRefineEnabled || settings.aiProviderMode != AiProviderMode.LOCAL_ONLY) return
        if (!local.hasReadyModelFile()) return

        _activeBackend.value = ActiveAiBackend.LOCAL_LOADING
        val ok = local.warmUp()
        _activeBackend.value = if (ok) ActiveAiBackend.LOCAL_READY else ActiveAiBackend.NONE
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
        isFallback: Boolean
    ): AiRefineResult {
        if (local.runtimeStatus.value !is LocalLlmRuntimeStatus.Ready) {
            _activeBackend.value = ActiveAiBackend.LOCAL_LOADING
        }
        val res = local.refineDialogueBatch(context, targets, sourceLanguage)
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
