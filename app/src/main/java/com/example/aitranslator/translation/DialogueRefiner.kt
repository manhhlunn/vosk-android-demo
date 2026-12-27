package com.example.aitranslator.translation

import com.example.aitranslator.settings.SourceLanguage

data class AiBatchConfig(
    val minBatchWaitMs: Long,
    val fastBatchWaitMs: Long,
    val batchSize: Int,
    val contextWindow: Int,
    val triggerSentences: Int? = null,
    val triggerWords: Int = 10,
    val countActiveDraftTowardsWords: Boolean = true
)

enum class ActiveAiBackend {
    NONE,
    GEMINI,
    LOCAL_LOADING,
    LOCAL_READY,
    LOCAL_FALLBACK
}

sealed class LocalLlmRuntimeStatus {
    data object NotDownloaded : LocalLlmRuntimeStatus()
    data object Unloaded : LocalLlmRuntimeStatus()
    data class Loading(val modelName: String) : LocalLlmRuntimeStatus()
    data class Ready(val modelName: String, val backendName: String) : LocalLlmRuntimeStatus()
    data class Error(val message: String) : LocalLlmRuntimeStatus()
    data object UnsupportedDevice : LocalLlmRuntimeStatus()
}

interface DialogueRefiner {
    fun cooldownRemainingMs(): Long

    suspend fun refineDialogueBatch(
        context: List<AiContextPair>,
        targets: List<AiTargetItem>,
        sourceLanguage: SourceLanguage,
        onPartialResult: (suspend (id: Int, translated: String, engineTag: String) -> Unit)? = null
    ): AiRefineResult

    fun resetSession() {}

    fun close() {}
}
