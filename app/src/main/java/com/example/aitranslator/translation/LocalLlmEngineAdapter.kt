package com.example.aitranslator.translation

import android.content.Context
import android.os.Process
import android.util.Log
import com.example.aitranslator.settings.LocalLlmBackendPreference
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class LoadedBackendInfo(
    val backendName: String
)

interface LocalLlmEngineAdapter {
    fun isDeviceSupported(): Boolean

    fun cancelActiveGeneration() {}

    suspend fun ensureLoaded(
        modelPath: String,
        preferredBackend: LocalLlmBackendPreference
    ): LoadedBackendInfo

    suspend fun generate(
        systemInstruction: String,
        userPrompt: String,
        maxOutputTokens: Int,
        timeoutMs: Long
    ): String

    suspend fun unload()

    fun close()
}

class LiteRtLmEngineAdapter(context: Context) : LocalLlmEngineAdapter {
    companion object {
        private const val TAG = "AITranslator"
        private const val ENGINE_MAX_NUM_TOKENS = 1024
        private const val SAMPLER_TOP_K = 20
        private const val SAMPLER_TOP_P = 0.9
        private const val SAMPLER_TEMPERATURE = 0.2
    }

    private val cacheDirPath: String = File(context.applicationContext.cacheDir, "litertlm").apply {
        mkdirs()
    }.absolutePath

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "LiteRtLmEngineThread").apply { isDaemon = true }
    }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val engineMutex = Mutex()
    private val conversationLock = Any()
    private val closed = AtomicBoolean(false)
    private val inFlightGeneration = AtomicBoolean(false)

    private var engine: Engine? = null
    private var loadedModelPath: String? = null
    private var loadedPreference: LocalLlmBackendPreference? = null
    private var activeBackendName: String? = null
    private var activeConversation: Conversation? = null

    override fun isDeviceSupported(): Boolean = Process.is64Bit()

    override fun cancelActiveGeneration() {
        synchronized(conversationLock) {
            val conv = activeConversation ?: return
            try {
                if (conv.isAlive) {
                    conv.cancelProcess()
                }
            } catch (_: Exception) {}
        }
    }

    override suspend fun ensureLoaded(
        modelPath: String,
        preferredBackend: LocalLlmBackendPreference
    ): LoadedBackendInfo {
        if (closed.get()) throw CancellationException("LiteRtLmEngineAdapter is already closed")
        return engineMutex.withLock {
            withContext(dispatcher) {
                if (closed.get()) throw CancellationException("LiteRtLmEngineAdapter is closed")
                if (
                    engine != null &&
                    loadedModelPath == modelPath &&
                    loadedPreference == preferredBackend &&
                    activeBackendName != null
                ) {
                    return@withContext LoadedBackendInfo(activeBackendName!!)
                }

                releaseEngineOnOwnerThread()

                val firstChoice = if (preferredBackend == LocalLlmBackendPreference.GPU) {
                    Backend.GPU() to "GPU"
                } else {
                    Backend.CPU() to "CPU"
                }

                val (initializedEngine, resolvedBackendName) = try {
                    initEngineWithBackend(modelPath, firstChoice.first) to firstChoice.second
                } catch (e: LinkageError) {
                    throw e
                } catch (gpuError: Exception) {
                    if (preferredBackend == LocalLlmBackendPreference.GPU && !closed.get()) {
                        Log.w(TAG, "LiteRT-LM GPU init failed, falling back to CPU: ${gpuError.message}")
                        initEngineWithBackend(modelPath, Backend.CPU()) to "CPU (fallback)"
                    } else {
                        throw gpuError
                    }
                }

                if (closed.get()) {
                    try {
                        if (initializedEngine.isInitialized()) {
                            initializedEngine.close()
                        }
                    } catch (_: Exception) {}
                    throw CancellationException("LiteRtLmEngineAdapter closed during initialization")
                }

                engine = initializedEngine
                loadedModelPath = modelPath
                loadedPreference = preferredBackend
                activeBackendName = resolvedBackendName
                LoadedBackendInfo(resolvedBackendName)
            }
        }
    }

    override suspend fun generate(
        systemInstruction: String,
        userPrompt: String,
        maxOutputTokens: Int,
        timeoutMs: Long
    ): String {
        if (closed.get()) throw CancellationException("LiteRtLmEngineAdapter is already closed")
        return engineMutex.withLock {
            withContext(dispatcher) {
                if (closed.get()) throw CancellationException("LiteRtLmEngineAdapter is closed")
                val activeEngine = checkNotNull(engine) { "LiteRT-LM engine chưa được nạp" }
                val config = ConversationConfig(
                    systemInstruction = Contents.of(systemInstruction),
                    samplerConfig = SamplerConfig(
                        topK = SAMPLER_TOP_K,
                        topP = SAMPLER_TOP_P,
                        temperature = SAMPLER_TEMPERATURE
                    ),
                    maxOutputToken = maxOutputTokens,
                    thinkingConfig = ThinkingConfig(
                        enableThinking = false,
                        thinkingTokenBudget = 0
                    )
                )

                val conversation = activeEngine.createConversation(config)
                inFlightGeneration.set(true)
                synchronized(conversationLock) {
                    activeConversation = conversation
                }
                val sb = StringBuilder()
                try {
                    withTimeout(timeoutMs) {
                        conversation.sendMessageStream(userPrompt).collect { chunk ->
                            sb.append(chunk.toString())
                        }
                    }
                    sb.toString()
                } catch (e: CancellationException) {
                    cancelActiveGeneration()
                    throw e
                } finally {
                    withContext(NonCancellable) {
                        closeConversationSafely(conversation)
                        inFlightGeneration.set(false)
                        if (closed.get()) {
                            releaseEngineOnOwnerThread()
                            executor.shutdown()
                        }
                    }
                }
            }
        }
    }

    override suspend fun unload() {
        if (closed.get()) return
        cancelActiveGeneration()
        engineMutex.withLock {
            if (closed.get()) return
            withContext(dispatcher + NonCancellable) {
                releaseEngineOnOwnerThread()
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        cancelActiveGeneration()
        try {
            executor.execute {
                // Nếu generate() đang thoát dở, finally của generate() sẽ đóng conversation trước rồi đóng engine & shutdown
                if (!inFlightGeneration.get()) {
                    releaseEngineOnOwnerThread()
                    executor.shutdown()
                }
            }
        } catch (_: Exception) {
            executor.shutdown()
        }
    }

    private fun initEngineWithBackend(modelPath: String, backend: Backend): Engine {
        val config = EngineConfig(
            modelPath = modelPath,
            backend = backend,
            maxNumTokens = ENGINE_MAX_NUM_TOKENS,
            cacheDir = cacheDirPath
        )
        val candidate = Engine(config)
        candidate.initialize()
        return candidate
    }

    private fun closeConversationSafely(conversation: Conversation) {
        synchronized(conversationLock) {
            if (activeConversation === conversation) {
                activeConversation = null
            }
            try {
                if (conversation.isAlive) {
                    conversation.close()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Close LiteRT-LM conversation error: ${e.message}")
            }
        }
    }

    private fun releaseEngineOnOwnerThread() {
        synchronized(conversationLock) {
            val conv = activeConversation
            activeConversation = null
            if (conv != null) {
                try {
                    if (conv.isAlive) {
                        conv.cancelProcess()
                        conv.close()
                    }
                } catch (_: Exception) {}
            }
        }

        val currentEngine = engine
        engine = null
        loadedModelPath = null
        loadedPreference = null
        activeBackendName = null
        if (currentEngine != null) {
            try {
                if (currentEngine.isInitialized()) {
                    currentEngine.close()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Close LiteRT-LM engine error: ${e.message}")
            }
        }
    }
}
