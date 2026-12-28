package com.example.aitranslator.translation

import android.app.ActivityManager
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

    fun canReuseConversation(
        systemInstruction: String,
        estimatedNextTurnTokens: Int = LiteRtLmEngineAdapter.DEFAULT_NEXT_TURN_TOKEN_ESTIMATE
    ): Boolean = false

    fun resetConversationCache() {}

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

    suspend fun generateStreaming(
        systemInstruction: String,
        userPrompt: String,
        maxOutputTokens: Int,
        timeoutMs: Long,
        reuseExistingConversation: Boolean = false,
        keepConversationAlive: Boolean = false,
        fallbackFullUserPrompt: String? = null,
        onTextDelta: (suspend (String) -> Unit)? = null
    ): String {
        val effectivePrompt = if (reuseExistingConversation) userPrompt else (fallbackFullUserPrompt ?: userPrompt)
        val raw = generate(systemInstruction, effectivePrompt, maxOutputTokens, timeoutMs)
        if (onTextDelta != null && raw.isNotEmpty()) {
            onTextDelta(raw)
        }
        return raw
    }

    suspend fun unload()

    fun close()
}

class LiteRtLmEngineAdapter(context: Context) : LocalLlmEngineAdapter {
    companion object {
        private const val TAG = "AITranslator"
        private const val ENGINE_MAX_NUM_TOKENS_DEFAULT = 1024
        private const val ENGINE_MAX_NUM_TOKENS_HIGH_RAM = 2048
        private const val HIGH_RAM_THRESHOLD_BYTES = 7L * 1024L * 1024L * 1024L
        private const val MAX_CACHED_TURNS = 6
        private const val KV_CACHE_HEADROOM_PERCENT = 78
        internal const val DEFAULT_NEXT_TURN_TOKEN_ESTIMATE = 160
        private const val TURN_OVERHEAD_TOKENS = 32
        private const val SAMPLER_TOP_K = 20
        private const val SAMPLER_TOP_P = 0.9
        private const val SAMPLER_TEMPERATURE = 0.2

        internal fun estimateTokenCount(text: String): Int {
            if (text.isEmpty()) return 1
            var asciiCount = 0
            var nonAsciiCount = 0
            for (i in text.indices) {
                if (text[i].code < 128) asciiCount++ else nonAsciiCount++
            }
            // Tiếng Việt có dấu & chữ CJK tốn nhiều token hơn ASCII (~1 token/ký tự phi ASCII, ~3 ký tự ASCII/token)
            val asciiTokens = if (asciiCount > 0) (asciiCount + 2) / 3 else 0
            return (asciiTokens + nonAsciiCount).coerceAtLeast(1)
        }

        internal fun estimateTurnTokens(userPrompt: String, maxOutputTokens: Int): Int =
            estimateTokenCount(userPrompt) + maxOutputTokens + TURN_OVERHEAD_TOKENS

        internal fun hasKvCacheBudget(
            cachedEstimatedTokens: Int,
            nextTurnTokens: Int,
            maxNumTokens: Int
        ): Boolean {
            val budgetLimit = (maxNumTokens * KV_CACHE_HEADROOM_PERCENT) / 100
            return cachedEstimatedTokens + nextTurnTokens < budgetLimit
        }

        private fun resolveMaxNumTokens(context: Context): Int {
            return try {
                val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val memInfo = ActivityManager.MemoryInfo()
                if (am != null) {
                    am.getMemoryInfo(memInfo)
                    if (memInfo.totalMem >= HIGH_RAM_THRESHOLD_BYTES) {
                        ENGINE_MAX_NUM_TOKENS_HIGH_RAM
                    } else {
                        ENGINE_MAX_NUM_TOKENS_DEFAULT
                    }
                } else {
                    ENGINE_MAX_NUM_TOKENS_DEFAULT
                }
            } catch (_: Exception) {
                ENGINE_MAX_NUM_TOKENS_DEFAULT
            }
        }
    }

    private val engineMaxNumTokens: Int = resolveMaxNumTokens(context)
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

    @Volatile
    private var cachedConversation: Conversation? = null

    @Volatile
    private var cachedSystemInstruction: String? = null

    @Volatile
    private var cachedTurnCount: Int = 0

    @Volatile
    private var cachedEstimatedTokens: Int = 0

    @Volatile
    private var pendingResetConversation: Boolean = false

    override fun isDeviceSupported(): Boolean = Process.is64Bit()

    override fun canReuseConversation(
        systemInstruction: String,
        estimatedNextTurnTokens: Int
    ): Boolean {
        val conv = cachedConversation ?: return false
        if (closed.get() || pendingResetConversation || !conv.isAlive) return false
        if (cachedSystemInstruction != systemInstruction) return false
        if (cachedTurnCount >= MAX_CACHED_TURNS) return false
        return hasKvCacheBudget(
            cachedEstimatedTokens = cachedEstimatedTokens,
            nextTurnTokens = estimatedNextTurnTokens,
            maxNumTokens = engineMaxNumTokens
        )
    }

    override fun resetConversationCache() {
        if (closed.get()) return
        pendingResetConversation = true
        try {
            executor.execute {
                if (!inFlightGeneration.get()) {
                    pendingResetConversation = false
                    closeCachedConversationOnOwnerThread()
                }
            }
        } catch (_: Exception) {}
    }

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
    ): String = generateStreaming(
        systemInstruction = systemInstruction,
        userPrompt = userPrompt,
        maxOutputTokens = maxOutputTokens,
        timeoutMs = timeoutMs,
        reuseExistingConversation = false,
        keepConversationAlive = false,
        onTextDelta = null
    )

    override suspend fun generateStreaming(
        systemInstruction: String,
        userPrompt: String,
        maxOutputTokens: Int,
        timeoutMs: Long,
        reuseExistingConversation: Boolean,
        keepConversationAlive: Boolean,
        fallbackFullUserPrompt: String?,
        onTextDelta: (suspend (String) -> Unit)?
    ): String {
        if (closed.get()) throw CancellationException("LiteRtLmEngineAdapter is already closed")
        return engineMutex.withLock {
            withContext(dispatcher) {
                if (closed.get()) throw CancellationException("LiteRtLmEngineAdapter is closed")
                val activeEngine = checkNotNull(engine) { "LiteRT-LM engine chưa được nạp" }

                val estimatedTurnTokens = estimateTurnTokens(userPrompt, maxOutputTokens)
                val existingCached = cachedConversation
                val reusingCached = !pendingResetConversation &&
                    reuseExistingConversation &&
                    existingCached != null &&
                    existingCached.isAlive &&
                    cachedSystemInstruction == systemInstruction &&
                    cachedTurnCount < MAX_CACHED_TURNS &&
                    hasKvCacheBudget(
                        cachedEstimatedTokens = cachedEstimatedTokens,
                        nextTurnTokens = estimatedTurnTokens,
                        maxNumTokens = engineMaxNumTokens
                    )

                // Nếu không thể tái sử dụng KV-cache (vd sát trần token), tự fallback về prompt đầy đủ (MOVIE NOTE + CONTEXT)
                val effectiveUserPrompt = if (reusingCached) {
                    userPrompt
                } else {
                    fallbackFullUserPrompt ?: userPrompt
                }

                val conversation = if (reusingCached) {
                    existingCached
                } else {
                    // Luôn đóng conversation cũ trước khi tạo conversation mới (kể cả khi keepConversationAlive = false)
                    closeCachedConversationOnOwnerThread()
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
                    activeEngine.createConversation(config)
                }

                pendingResetConversation = false
                inFlightGeneration.set(true)
                synchronized(conversationLock) {
                    activeConversation = conversation
                }
                val sb = StringBuilder()
                var succeeded = false
                try {
                    withTimeout(timeoutMs) {
                        conversation.sendMessageStream(effectiveUserPrompt).collect { chunk ->
                            val delta = chunk.toString()
                            if (delta.isNotEmpty()) {
                                sb.append(delta)
                                onTextDelta?.invoke(delta)
                            }
                        }
                    }
                    succeeded = true
                    sb.toString()
                } catch (e: CancellationException) {
                    cancelActiveGeneration()
                    throw e
                } finally {
                    withContext(NonCancellable) {
                        val resetRequestedDuringGen = pendingResetConversation
                        pendingResetConversation = false
                        val canKeepWarm = succeeded &&
                            keepConversationAlive &&
                            !resetRequestedDuringGen &&
                            !closed.get() &&
                            conversation.isAlive
                        if (canKeepWarm) {
                            synchronized(conversationLock) {
                                if (activeConversation === conversation) {
                                    activeConversation = null
                                }
                            }
                            cachedConversation = conversation
                            cachedSystemInstruction = systemInstruction
                            if (reusingCached) {
                                cachedTurnCount += 1
                                cachedEstimatedTokens += estimateTokenCount(effectiveUserPrompt) + estimateTokenCount(sb.toString()) + 24
                            } else {
                                cachedTurnCount = 1
                                cachedEstimatedTokens =
                                    estimateTokenCount(systemInstruction) +
                                        estimateTokenCount(effectiveUserPrompt) +
                                        estimateTokenCount(sb.toString()) + 64
                            }
                        } else {
                            if (cachedConversation === conversation) {
                                cachedConversation = null
                                cachedSystemInstruction = null
                                cachedTurnCount = 0
                                cachedEstimatedTokens = 0
                            }
                            closeConversationSafely(conversation)
                        }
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
            maxNumTokens = engineMaxNumTokens,
            cacheDir = cacheDirPath
        )
        val candidate = Engine(config)
        candidate.initialize()
        return candidate
    }

    private fun closeCachedConversationOnOwnerThread() {
        val cached = cachedConversation
        cachedConversation = null
        cachedSystemInstruction = null
        cachedTurnCount = 0
        cachedEstimatedTokens = 0
        if (cached != null) {
            closeConversationSafely(cached)
        }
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
        closeCachedConversationOnOwnerThread()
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
