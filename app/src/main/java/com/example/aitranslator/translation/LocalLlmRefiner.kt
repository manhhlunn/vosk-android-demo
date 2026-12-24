package com.example.aitranslator.translation

import android.util.Log
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

data class LocalSampleTestResult(
    val sourceText: String,
    val translatedText: String,
    val latencyMs: Long,
    val backendName: String,
    val modelName: String
)

class LocalLlmRefiner(
    private val engineAdapter: LocalLlmEngineAdapter,
    private val activeModelPathProvider: () -> String?,
    private val activeModelLabelProvider: () -> String = { "AI Local" },
    private val inferenceTimeoutMs: Long = DEFAULT_INFERENCE_TIMEOUT_MS
) : DialogueRefiner {
    companion object {
        private const val TAG = "AITranslator"
        const val ENGINE_TAG = "LOCAL_AI"
        private const val DEFAULT_INFERENCE_TIMEOUT_MS = 6_000L
    }

    private val opMutex = Mutex()
    private val closed = AtomicBoolean(false)
    private val nativeUnsupported = AtomicBoolean(!engineAdapter.isDeviceSupported())

    private val _runtimeStatus = MutableStateFlow<LocalLlmRuntimeStatus>(
        if (nativeUnsupported.get()) {
            LocalLlmRuntimeStatus.UnsupportedDevice
        } else if (activeModelPathProvider() != null) {
            LocalLlmRuntimeStatus.Unloaded
        } else {
            LocalLlmRuntimeStatus.NotDownloaded
        }
    )
    val runtimeStatus: StateFlow<LocalLlmRuntimeStatus> = _runtimeStatus.asStateFlow()

    fun hasReadyModelFile(): Boolean =
        !closed.get() &&
            !nativeUnsupported.get() &&
            engineAdapter.isDeviceSupported() &&
            !activeModelPathProvider().isNullOrBlank()

    override fun cooldownRemainingMs(): Long = 0L

    suspend fun warmUp(): Boolean {
        if (closed.get()) return false
        if (nativeUnsupported.get() || !engineAdapter.isDeviceSupported()) {
            nativeUnsupported.set(true)
            _runtimeStatus.value = LocalLlmRuntimeStatus.UnsupportedDevice
            return false
        }
        val modelPath = activeModelPathProvider()
        if (modelPath.isNullOrBlank()) {
            _runtimeStatus.value = LocalLlmRuntimeStatus.NotDownloaded
            return false
        }
        return opMutex.withLock {
            loadIfNeededLocked(modelPath) != null
        }
    }

    suspend fun unload() {
        if (closed.get()) return
        // Hủy ngay suy luận đang chạy trước khi chờ khóa để không bị chặn tới 6s
        engineAdapter.cancelActiveGeneration()
        opMutex.withLock {
            try {
                engineAdapter.unload()
            } catch (e: Exception) {
                Log.w(TAG, "Unload Local LLM error: ${e.message}")
            }
            refreshIdleStatus()
        }
    }

    override suspend fun refineDialogueBatch(
        context: List<AiContextPair>,
        targets: List<AiTargetItem>,
        sourceLanguage: SourceLanguage
    ): AiRefineResult {
        if (targets.isEmpty() || closed.get()) return AiRefineResult.Skipped
        val settings = SettingsRepository.settings.value
        if (!settings.aiRefineEnabled) return AiRefineResult.Skipped

        if (nativeUnsupported.get() || !engineAdapter.isDeviceSupported()) {
            nativeUnsupported.set(true)
            _runtimeStatus.value = LocalLlmRuntimeStatus.UnsupportedDevice
            return AiRefineResult.Skipped
        }

        val modelPath = activeModelPathProvider()
        if (modelPath.isNullOrBlank()) {
            _runtimeStatus.value = LocalLlmRuntimeStatus.NotDownloaded
            return AiRefineResult.Skipped
        }

        val prompt = LocalLlmPromptBuilder.build(
            context = context,
            targets = targets,
            sourceLanguage = sourceLanguage,
            movieGenre = settings.movieGenre,
            customNote = settings.movieContextNote,
            translationMode = settings.translationMode
        )

        return opMutex.withLock {
            if (closed.get() || nativeUnsupported.get()) return@withLock AiRefineResult.Skipped
            val loaded = loadIfNeededLocked(modelPath)
                ?: return@withLock if (nativeUnsupported.get() || _runtimeStatus.value == LocalLlmRuntimeStatus.UnsupportedDevice) {
                    AiRefineResult.Skipped
                } else {
                    AiRefineResult.TransientFailure
                }

            try {
                val rawOutput = engineAdapter.generate(
                    systemInstruction = prompt.systemInstruction,
                    userPrompt = prompt.userPrompt,
                    maxOutputTokens = prompt.maxOutputTokens,
                    timeoutMs = inferenceTimeoutMs
                )
                val parsed = LocalLlmOutputParser.parse(
                    rawOutput = rawOutput,
                    targets = targets,
                    sourceLanguage = sourceLanguage,
                    includeTechRules = settings.useTechGlossary
                )
                if (parsed.isNotEmpty()) {
                    _runtimeStatus.value = LocalLlmRuntimeStatus.Ready(
                        modelName = activeModelLabelProvider(),
                        backendName = loaded.backendName
                    )
                    AiRefineResult.Success(
                        translations = parsed,
                        engineTag = ENGINE_TAG,
                        modelDetail = "${activeModelLabelProvider()} [${loaded.backendName}]"
                    )
                } else {
                    Log.w(TAG, "Local LLM returned unparseable output: ${rawOutput.take(120)}")
                    AiRefineResult.TransientFailure
                }
            } catch (e: TimeoutCancellationException) {
                Log.w(TAG, "Local LLM timed out after ${inferenceTimeoutMs}ms: ${e.message}")
                AiRefineResult.TransientFailure
            } catch (e: CancellationException) {
                throw e
            } catch (e: LinkageError) {
                Log.e(TAG, "Local LLM native library unavailable: ${e.message}")
                nativeUnsupported.set(true)
                _runtimeStatus.value = LocalLlmRuntimeStatus.UnsupportedDevice
                AiRefineResult.Skipped
            } catch (e: Exception) {
                Log.w(TAG, "Local LLM inference failed: ${e.message}")
                _runtimeStatus.value = LocalLlmRuntimeStatus.Error(e.message ?: "Lỗi suy luận AI Local")
                AiRefineResult.TransientFailure
            }
        }
    }

    suspend fun testTranslateSample(
        sourceText: String,
        draftVietnamese: String,
        sourceLanguage: SourceLanguage = SourceLanguage.ENGLISH
    ): Result<LocalSampleTestResult> {
        if (nativeUnsupported.get() || !engineAdapter.isDeviceSupported()) {
            nativeUnsupported.set(true)
            _runtimeStatus.value = LocalLlmRuntimeStatus.UnsupportedDevice
            return Result.failure(IllegalStateException("Thiết bị 32-bit không hỗ trợ AI Local (yêu cầu arm64-v8a)."))
        }
        val modelPath = activeModelPathProvider()
        if (modelPath.isNullOrBlank()) {
            _runtimeStatus.value = LocalLlmRuntimeStatus.NotDownloaded
            return Result.failure(IllegalStateException("Chưa tải file model .litertlm."))
        }

        val settings = SettingsRepository.settings.value
        val targets = listOf(AiTargetItem(0, sourceText, draftVietnamese))
        val prompt = LocalLlmPromptBuilder.build(
            context = emptyList(),
            targets = targets,
            sourceLanguage = sourceLanguage,
            movieGenre = settings.movieGenre,
            customNote = settings.movieContextNote,
            translationMode = settings.translationMode
        )

        return opMutex.withLock {
            val modelName = activeModelLabelProvider()
            val loaded = loadIfNeededLocked(modelPath)
                ?: return@withLock Result.failure(
                    IllegalStateException(
                        (_runtimeStatus.value as? LocalLlmRuntimeStatus.Error)?.message
                            ?: "Không nạp được model AI Local."
                    )
                )

            val startedAt = System.currentTimeMillis()
            val sampleTimeoutMs = if (inferenceTimeoutMs < DEFAULT_INFERENCE_TIMEOUT_MS) {
                inferenceTimeoutMs
            } else {
                maxOf(inferenceTimeoutMs, 12_000L)
            }
            try {
                val rawOutput = engineAdapter.generate(
                    systemInstruction = prompt.systemInstruction,
                    userPrompt = prompt.userPrompt,
                    maxOutputTokens = prompt.maxOutputTokens,
                    timeoutMs = sampleTimeoutMs
                )
                val latency = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val parsed = LocalLlmOutputParser.parse(
                    rawOutput = rawOutput,
                    targets = targets,
                    sourceLanguage = sourceLanguage,
                    includeTechRules = settings.useTechGlossary
                )
                val translated = parsed[0]
                    ?: return@withLock Result.failure(
                        IllegalStateException("Model trả kết quả chưa hợp lệ: ${rawOutput.take(100)}")
                    )
                Result.success(
                    LocalSampleTestResult(
                        sourceText = sourceText,
                        translatedText = translated,
                        latencyMs = latency,
                        backendName = loaded.backendName,
                        modelName = modelName
                    )
                )
            } catch (e: TimeoutCancellationException) {
                Result.failure(IllegalStateException("Hết thời gian chờ dịch thử (${sampleTimeoutMs}ms).", e))
            } catch (e: CancellationException) {
                throw e
            } catch (e: LinkageError) {
                nativeUnsupported.set(true)
                _runtimeStatus.value = LocalLlmRuntimeStatus.UnsupportedDevice
                Result.failure(IllegalStateException("Thiết bị không hỗ trợ thư viện AI Local.", e))
            } catch (e: Throwable) {
                Result.failure(e)
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            engineAdapter.close()
        } catch (e: Exception) {
            Log.w(TAG, "Close LocalLlmRefiner error: ${e.message}")
        }
        refreshIdleStatus()
    }

    private suspend fun loadIfNeededLocked(modelPath: String): LoadedBackendInfo? {
        val modelName = activeModelLabelProvider()
        val preferredBackend = SettingsRepository.settings.value.localLlmBackend
        val prev = _runtimeStatus.value
        if (prev !is LocalLlmRuntimeStatus.Ready || prev.modelName != modelName) {
            _runtimeStatus.value = LocalLlmRuntimeStatus.Loading(modelName)
        }
        return try {
            val info = engineAdapter.ensureLoaded(modelPath, preferredBackend)
            _runtimeStatus.value = LocalLlmRuntimeStatus.Ready(modelName, info.backendName)
            info
        } catch (e: CancellationException) {
            refreshIdleStatus()
            throw e
        } catch (e: LinkageError) {
            Log.e(TAG, "LiteRT-LM native library missing: ${e.message}")
            nativeUnsupported.set(true)
            _runtimeStatus.value = LocalLlmRuntimeStatus.UnsupportedDevice
            null
        } catch (e: Exception) {
            Log.w(TAG, "Failed to initialize LiteRT-LM ($modelPath): ${e.message}")
            _runtimeStatus.value = LocalLlmRuntimeStatus.Error(e.message ?: "Không nạp được model AI Local")
            null
        }
    }

    private fun refreshIdleStatus() {
        _runtimeStatus.value = when {
            nativeUnsupported.get() || !engineAdapter.isDeviceSupported() -> LocalLlmRuntimeStatus.UnsupportedDevice
            !activeModelPathProvider().isNullOrBlank() -> LocalLlmRuntimeStatus.Unloaded
            else -> LocalLlmRuntimeStatus.NotDownloaded
        }
    }
}
