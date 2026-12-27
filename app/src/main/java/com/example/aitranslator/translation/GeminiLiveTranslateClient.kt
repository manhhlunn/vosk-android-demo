package com.example.aitranslator.translation

import android.util.Log
import com.example.aitranslator.settings.MovieGenre
import com.example.aitranslator.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

sealed class LiveTranslateConnectionState {
    data object Idle : LiveTranslateConnectionState()
    data class Connecting(val maskedKey: String) : LiveTranslateConnectionState()
    data class Active(val maskedKey: String) : LiveTranslateConnectionState()
    data object Sleeping : LiveTranslateConnectionState()
    data class Reconnecting(val reason: String) : LiveTranslateConnectionState()
    data class Error(val message: String) : LiveTranslateConnectionState()
}

internal sealed interface LiveTranslateServerEvent {
    data object SetupComplete : LiveTranslateServerEvent
    data class GoAway(val timeLeft: String?) : LiveTranslateServerEvent
    data class Transcript(
        val text: String,
        val turnComplete: Boolean,
        val generationComplete: Boolean,
        val interrupted: Boolean
    ) : LiveTranslateServerEvent
    data class TurnBoundary(val interrupted: Boolean) : LiveTranslateServerEvent
    data object Ignored : LiveTranslateServerEvent
}

internal interface LiveTranslateSocket {
    fun sendText(text: String): Boolean
    fun close(code: Int, reason: String)
    fun cancel()
}

internal interface LiveTranslateSocketCallbacks {
    fun onOpen(socket: LiveTranslateSocket)
    fun onMessage(text: String)
    fun onClosing(code: Int, reason: String)
    fun onClosed(code: Int, reason: String)
    fun onFailure(httpCode: Int?, errorMessage: String)
}

internal fun interface LiveTranslateSocketFactory {
    fun open(
        url: String,
        apiKey: String,
        callbacks: LiveTranslateSocketCallbacks
    ): LiveTranslateSocket
}

/**
 * Ghép các mảnh `outputTranscription` streaming từ `gemini-4-live-translate` thành dòng phụ đề
 * cuộn mượt tương thích trực tiếp với [RollingSubtitleTextBox] (mọi đoạn đều `isSettled = true`
 * để hiển thị ngay ở cả chế độ Hybrid lẫn 100% AI).
 */
internal class LiveTranslateTranscriptAssembler(
    private val maxHistoryTurns: Int = TranslationPipeline.ROLLING_HISTORY_MAX_SENTENCES,
    private val autoSplitCharThreshold: Int = 140
) {
    private val completedTurns = ArrayDeque<String>()
    private val currentTurn = StringBuilder()

    @Synchronized
    fun appendDelta(rawDelta: String): SubtitleState? {
        if (rawDelta.isEmpty()) return null
        val normalized = rawDelta.replace("\r\n", "\n")
        if (currentTurn.isEmpty()) {
            val trimmedStart = normalized.trimStart()
            if (trimmedStart.isEmpty()) return null
            currentTurn.append(trimmedStart)
        } else {
            currentTurn.append(normalized)
        }
        splitLongTurnIfNeeded()
        return buildStateLocked()
    }

    @Synchronized
    fun commitTurn(): SubtitleState? {
        val finished = currentTurn.toString().trim()
        currentTurn.clear()
        if (finished.isNotEmpty()) {
            pushCompletedLocked(finished)
        }
        return if (completedTurns.isEmpty()) null else buildStateLocked()
    }

    @Synchronized
    fun clear(): SubtitleState {
        completedTurns.clear()
        currentTurn.clear()
        return SubtitleState(
            originalText = "",
            translatedText = "",
            isDraft = false,
            hasDraftLastLine = false,
            segments = emptyList()
        )
    }

    @Synchronized
    fun currentState(): SubtitleState = buildStateLocked()

    private fun splitLongTurnIfNeeded() {
        if (currentTurn.length < autoSplitCharThreshold) return
        val text = currentTurn.toString()
        val splitIdx = findLastSentenceBoundary(text)
        if (splitIdx <= 0 || splitIdx >= text.length) return
        val finishedPart = text.substring(0, splitIdx).trim()
        val tailPart = text.substring(splitIdx).trimStart()
        if (finishedPart.isNotEmpty()) {
            pushCompletedLocked(finishedPart)
            currentTurn.clear()
            currentTurn.append(tailPart)
        }
    }

    private fun findLastSentenceBoundary(text: String): Int {
        for (i in text.length - 1 downTo 1) {
            val c = text[i]
            val prev = text[i - 1]
            if ((c == ' ' || c == '\n') && (prev == '.' || prev == '!' || prev == '?' || prev == '…')) {
                return i
            }
        }
        return -1
    }

    private fun pushCompletedLocked(turn: String) {
        val cleaned = TranslationPipeline.formatDisplayTranslation(turn)
        if (cleaned.isEmpty()) return
        completedTurns.addLast(cleaned)
        while (completedTurns.size > maxHistoryTurns) {
            completedTurns.removeFirst()
        }
    }

    private fun buildStateLocked(): SubtitleState {
        val parts = ArrayList<String>(completedTurns.size + 1)
        completedTurns.forEach { parts.add(it) }
        val active = TranslationPipeline.formatDisplayTranslation(currentTurn.toString())
        if (active.isNotEmpty()) {
            parts.add(active)
        }
        if (parts.isEmpty()) {
            return SubtitleState(
                originalText = "",
                translatedText = "",
                isDraft = false,
                hasDraftLastLine = false,
                segments = emptyList()
            )
        }
        val segments = parts.map { SubtitleDisplaySegment(text = it, isSettled = true) }
        val joined = TranslationPipeline.joinRollingTranscript(parts)
        return SubtitleState(
            originalText = "",
            translatedText = joined,
            isDraft = false,
            hasDraftLastLine = false,
            segments = segments
        )
    }
}

/**
 * Client WebSocket thời gian thực cho `gemini-4-live-translate` (`BidiGenerateContent` v1beta):
 * - Thu trực tiếp 16 kHz / 16-bit LE Mono PCM (100 ms chunks), tự động nhận diện 70+ ngôn ngữ → Tiếng Việt.
 * - Chỉ lấy phụ đề chữ (`outputTranscription`), bỏ qua audio 24 kHz trả về.
 * - Tích hợp Energy/RMS VAD + bộ đệm pre-roll ~1s: tự ngủ khi im lặng ~35s để tiết kiệm quota & tránh timeout 120s.
 * - Tự động làm mới phiên khi nhận `goAway` (~60 phút), tự xoay nhiều API Key khi gặp 429/auth error, và backoff khi rớt mạng.
 */
class GeminiLiveTranslateClient internal constructor(
    private val scope: CoroutineScope,
    private val onSubtitleUpdate: (SubtitleState, String) -> Unit,
    private val socketFactory: LiveTranslateSocketFactory = defaultOkHttpSocketFactory(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val silenceSleepMs: Long = DEFAULT_SILENCE_SLEEP_MS,
    private val subtitleSilenceClearMs: Long = DEFAULT_SUBTITLE_SILENCE_CLEAR_MS,
    private val setupTimeoutMs: Long = DEFAULT_SETUP_TIMEOUT_MS
) {
    companion object {
        private const val TAG = "AITranslator"
        const val MODEL_ID = "gemini-4-live-translate"
        const val TARGET_LANGUAGE_CODE = "vi"
        const val WEBSOCKET_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

        internal const val PRE_ROLL_MAX_CHUNKS = 10 // ~1.0s ở chunk 100ms
        internal const val DEFAULT_SILENCE_SLEEP_MS = 35_000L
        internal const val DEFAULT_SUBTITLE_SILENCE_CLEAR_MS = 8_000L
        internal const val DEFAULT_SETUP_TIMEOUT_MS = 12_000L
        internal const val SPEECH_RMS_IMMEDIATE_THRESHOLD = 280.0
        internal const val SPEECH_RMS_SOFT_THRESHOLD = 160.0
        internal const val RATE_LIMIT_COOLDOWN_MS = 120_000L
        internal const val DAILY_RATE_LIMIT_COOLDOWN_MS = 3_600_000L
        internal const val AUTH_ERROR_COOLDOWN_MS = 300_000L
        internal const val INITIAL_BACKOFF_MS = 1_000L
        internal const val MAX_BACKOFF_MS = 15_000L
        private val HTTP_429_REGEX = Regex("\\b429\\b")

        private val wsHttpClient: OkHttpClient by lazy {
            SharedHttpClient.base.newBuilder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS) // Bắt buộc cho WebSocket dài hạn
                .writeTimeout(10, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }

        private fun defaultOkHttpSocketFactory(): LiveTranslateSocketFactory =
            LiveTranslateSocketFactory { url, apiKey, callbacks ->
                val request = Request.Builder()
                    .url(url)
                    .addHeader("x-goog-api-key", apiKey)
                    .build()
                val wrapperRef = java.util.concurrent.atomic.AtomicReference<LiveTranslateSocket?>(null)
                val ws = wsHttpClient.newWebSocket(
                    request,
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            val wrapper = wrapperRef.get() ?: object : LiveTranslateSocket {
                                override fun sendText(text: String): Boolean = webSocket.send(text)
                                override fun close(code: Int, reason: String) {
                                    webSocket.close(code, reason)
                                }
                                override fun cancel() {
                                    webSocket.cancel()
                                }
                            }
                            callbacks.onOpen(wrapper)
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            callbacks.onMessage(text)
                        }

                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                            // BidiGenerateContent thường gửi JSON qua binary frame -> đọc UTF-8
                            callbacks.onMessage(bytes.utf8())
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            callbacks.onClosing(code, reason)
                            try {
                                webSocket.close(1000, null)
                            } catch (_: Exception) {}
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            callbacks.onClosed(code, reason)
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            val code = response?.code
                            val bodyMsg = try {
                                response?.body?.string()?.take(200)
                            } catch (_: Exception) {
                                null
                            }
                            val msg = listOfNotNull(
                                bodyMsg?.takeIf { it.isNotBlank() },
                                response?.message?.takeIf { it.isNotBlank() },
                                t.message?.takeIf { it.isNotBlank() }
                            ).joinToString(" | ").ifBlank { t.javaClass.simpleName }
                            callbacks.onFailure(code, msg)
                        }
                    }
                )
                val wrapper = object : LiveTranslateSocket {
                    override fun sendText(text: String): Boolean = ws.send(text)
                    override fun close(code: Int, reason: String) {
                        ws.close(code, reason)
                    }
                    override fun cancel() {
                        ws.cancel()
                    }
                }
                wrapperRef.set(wrapper)
                wrapper
            }

        internal fun pcmShortsToLittleEndianBytes(
            samples: ShortArray,
            count: Int,
            target: ByteArray? = null
        ): ByteArray {
            val safeCount = count.coerceIn(0, samples.size)
            val byteCount = safeCount * 2
            val bytes = if (target != null && target.size >= byteCount) target else ByteArray(byteCount)
            for (i in 0 until safeCount) {
                val v = samples[i].toInt()
                bytes[i * 2] = (v and 0xFF).toByte()
                bytes[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
            }
            return bytes
        }

        internal fun computePcmRms(samples: ShortArray, count: Int): Double {
            val safeCount = count.coerceIn(0, samples.size)
            if (safeCount <= 0) return 0.0
            var sumSq = 0.0
            for (i in 0 until safeCount) {
                val s = samples[i].toDouble()
                sumSq += s * s
            }
            return sqrt(sumSq / safeCount.toDouble())
        }

        internal fun buildSystemInstructionText(
            movieGenre: MovieGenre
        ): String {
            return buildString {
                append("Translate spoken dialogue into natural, concise Vietnamese movie subtitles. ")
                append(movieGenre.promptGuidance)
                append(" Keep Vietnamese pronouns and character names consistent across speakers.")
            }
        }

        internal fun buildSetupMessageJson(
            movieGenre: MovieGenre = MovieGenre.CASUAL,
            targetLanguageCode: String = TARGET_LANGUAGE_CODE
        ): String {
            val instruction = buildSystemInstructionText(movieGenre)
            return JSONObject().apply {
                put("setup", JSONObject().apply {
                    put("model", "models/$MODEL_ID")
                    put("systemInstruction", JSONObject().apply {
                        put("parts", JSONArray().put(JSONObject().put("text", instruction)))
                    })
                    put("outputAudioTranscription", JSONObject())
                    put("generationConfig", JSONObject().apply {
                        put("responseModalities", JSONArray().put("AUDIO"))
                        put("translationConfig", JSONObject().apply {
                            put("targetLanguageCode", targetLanguageCode)
                            put("echoTargetLanguage", false)
                        })
                    })
                })
            }.toString()
        }

        internal fun buildAudioInputJson(pcmBytes: ByteArray, length: Int = pcmBytes.size): String {
            val safeLen = length.coerceIn(0, pcmBytes.size)
            val encoded = pcmBytes.toByteString(0, safeLen).base64()
            // Base64 chuẩn chỉ chứa A-Z, a-z, 0-9, +, /, = nên ghép JSON trực tiếp tránh tạo 3 JSONObject 10 lần/giây
            return """{"realtimeInput":{"audio":{"data":"$encoded","mimeType":"audio/pcm;rate=16000"}}}"""
        }

        internal fun buildAudioStreamEndJson(): String =
            JSONObject().apply {
                put("realtimeInput", JSONObject().apply {
                    put("audioStreamEnd", true)
                })
            }.toString()

        internal fun parseServerMessage(rawJson: String): LiveTranslateServerEvent {
            if (rawJson.isBlank()) return LiveTranslateServerEvent.Ignored
            return try {
                val root = JSONObject(rawJson)
                if (root.has("setupComplete")) {
                    return LiveTranslateServerEvent.SetupComplete
                }
                if (root.has("goAway")) {
                    val goAway = root.optJSONObject("goAway")
                    val timeLeft = goAway?.optString("timeLeft", "")?.takeIf { it.isNotBlank() }
                    return LiveTranslateServerEvent.GoAway(timeLeft)
                }
                val sc = root.optJSONObject("serverContent") ?: return LiveTranslateServerEvent.Ignored
                val turnComplete = sc.optBoolean("turnComplete", false)
                val generationComplete = sc.optBoolean("generationComplete", false)
                val interrupted = sc.optBoolean("interrupted", false)
                val outTranscript = sc.optJSONObject("outputTranscription")
                    ?.optString("text", "")
                    .orEmpty()

                if (outTranscript.isNotEmpty()) {
                    LiveTranslateServerEvent.Transcript(
                        text = outTranscript,
                        turnComplete = turnComplete,
                        generationComplete = generationComplete,
                        interrupted = interrupted
                    )
                } else if (turnComplete || generationComplete || interrupted) {
                    LiveTranslateServerEvent.TurnBoundary(interrupted = interrupted)
                } else {
                    LiveTranslateServerEvent.Ignored
                }
            } catch (e: Exception) {
                Log.w(TAG, "Parse Live Translate JSON error: ${e.message}")
                LiveTranslateServerEvent.Ignored
            }
        }

        internal fun isAuthFailure(httpCode: Int?, reason: String): Boolean {
            if (httpCode == 401 || httpCode == 403) return true
            if (GeminiQuotaChecker.isInvalidApiKeyBody(reason)) return true
            val lower = reason.lowercase(Locale.ROOT)
            return lower.contains("permission_denied") ||
                lower.contains("unauthenticated") ||
                lower.contains("invalid api key")
        }

        internal fun isRateLimitFailure(httpCode: Int?, reason: String): Boolean {
            if (httpCode == 429) return true
            val lower = reason.lowercase(Locale.ROOT)
            return lower.contains("resource_exhausted") ||
                lower.contains("quota") ||
                lower.contains("rate limit") ||
                lower.contains("too many requests") ||
                HTTP_429_REGEX.containsMatchIn(lower)
        }
    }

    private data class KeyCooldown(
        val untilMs: Long,
        val isAuthError: Boolean
    )

    private data class KeyPickResult(
        val apiKey: String?,
        val minWaitMs: Long,
        val allAuthErrors: Boolean
    )

    private data class KeyInspectionResult(
        val hasReadyKey: Boolean,
        val minWaitMs: Long,
        val allAuthErrors: Boolean
    )

    private val stateLock = Any()
    private val sendLock = Any()
    private val subtitleEmitLock = Any()
    private val sessionGen = AtomicLong(0L)
    private val keyRotationCursor = AtomicInteger(0)
    private val keyCooldowns = ConcurrentHashMap<String, KeyCooldown>()
    private val preRollBuffer = ArrayDeque<ByteArray>(PRE_ROLL_MAX_CHUNKS + 1)
    private val transcriptAssembler = LiveTranslateTranscriptAssembler()

    private val _connectionState = MutableStateFlow<LiveTranslateConnectionState>(LiveTranslateConnectionState.Idle)
    val connectionState: StateFlow<LiveTranslateConnectionState> = _connectionState.asStateFlow()

    private var activeSocket: LiveTranslateSocket? = null
    private var activeKeyFingerprint: String = ""
    private var activeApiKey: String = ""
    private var activeMaskedKey: String = ""
    private var isConnecting: Boolean = false
    private var setupCompleted: Boolean = false
    private var isStarted: Boolean = false
    private var isClosed: Boolean = false
    private var isSleeping: Boolean = false
    private var lastVoiceAtMs: Long = 0L
    private var consecutiveSoftSpeechChunks: Int = 0
    private var consecutiveFailures: Int = 0
    private var subtitleEmitSeq: Long = 0L
    private var reconnectSeq: Long = 0L
    private var reconnectJob: Job? = null
    private var setupTimeoutJob: Job? = null
    private var subtitleSilenceJob: Job? = null
    private var reusableSendPcmBytes: ByteArray = ByteArray(0)

    fun start() {
        val shouldConnect: Boolean
        synchronized(stateLock) {
            if (isClosed || isStarted) return
            isStarted = true
            isSleeping = false
            lastVoiceAtMs = clockMs()
            consecutiveSoftSpeechChunks = 0
            consecutiveFailures = 0
            preRollBuffer.clear()
            shouldConnect = true
        }
        if (shouldConnect) {
            connectLockedOrSchedule()
        }
    }

    fun stop() {
        val socketToClose: LiveTranslateSocket?
        val wasSetupDone: Boolean
        synchronized(stateLock) {
            if (!isStarted && activeSocket == null && !isConnecting) return
            isStarted = false
            isSleeping = false
            isConnecting = false
            sessionGen.incrementAndGet()
            cancelReconnectLocked()
            cancelSetupTimeoutLocked()
            subtitleSilenceJob?.cancel()
            subtitleSilenceJob = null
            subtitleEmitSeq++
            socketToClose = activeSocket
            wasSetupDone = setupCompleted
            activeSocket = null
            setupCompleted = false
            preRollBuffer.clear()
            _connectionState.value = LiveTranslateConnectionState.Idle
        }
        transcriptAssembler.commitTurn()
        closeSocketGracefully(socketToClose, sendStreamEnd = wasSetupDone, reason = "client_stop")
    }

    fun close() {
        synchronized(stateLock) {
            isClosed = true
        }
        stop()
    }

    /**
     * Mở lại phiên khi người dùng đổi Thể loại phim lúc đang chạy,
     * vì `gemini-4-live-translate` chỉ nhận `systemInstruction` tại khung `setup`.
     */
    fun restartSessionForConfigChange() {
        val socketToClose: LiveTranslateSocket?
        val wasSetupDone: Boolean
        val shouldReconnectNow: Boolean
        synchronized(stateLock) {
            if (!isStarted || isClosed) return
            if (isSleeping && activeSocket == null && !isConnecting) {
                return
            }
            sessionGen.incrementAndGet()
            cancelReconnectLocked()
            cancelSetupTimeoutLocked()
            socketToClose = activeSocket
            wasSetupDone = setupCompleted
            activeSocket = null
            isConnecting = false
            setupCompleted = false
            consecutiveFailures = 0
            shouldReconnectNow = true
            _connectionState.value = LiveTranslateConnectionState.Reconnecting("Áp dụng thể loại phim mới...")
        }
        transcriptAssembler.commitTurn()
        closeSocketGracefully(socketToClose, sendStreamEnd = wasSetupDone, reason = "config_updated")
        if (shouldReconnectNow) {
            connectLockedOrSchedule()
        }
    }

    /**
     * Gọi lại khi người dùng vừa thêm API Key mới lúc client đang báo lỗi thiếu/hết key.
     */
    fun retryIfInError() {
        val shouldRetry: Boolean
        synchronized(stateLock) {
            if (!isStarted || isClosed) return
            val cur = _connectionState.value
            shouldRetry = cur is LiveTranslateConnectionState.Error && activeSocket == null && !isConnecting
            if (shouldRetry) {
                cancelReconnectLocked()
                consecutiveFailures = 0
                isSleeping = false
                lastVoiceAtMs = clockMs()
            }
        }
        if (shouldRetry) {
            connectLockedOrSchedule()
        }
    }

    /**
     * Nạp từng chunk 100ms 16kHz 16-bit mono PCM từ [com.example.aitranslator.audio.AudioCaptureManager].
     */
    fun onAudioChunk(samples: ShortArray, count: Int) {
        if (count <= 0) return
        val safeCount = count.coerceIn(0, samples.size)
        val byteLen = safeCount * 2
        val rms = computePcmRms(samples, safeCount)
        val now = clockMs()

        var socketToSend: LiveTranslateSocket? = null
        var socketToSleepClose: LiveTranslateSocket? = null
        var wakeUpAndConnect = false

        synchronized(stateLock) {
            if (!isStarted || isClosed) return

            if (rms >= SPEECH_RMS_SOFT_THRESHOLD) {
                consecutiveSoftSpeechChunks++
            } else {
                consecutiveSoftSpeechChunks = 0
            }
            val speechDetected = rms >= SPEECH_RMS_IMMEDIATE_THRESHOLD || consecutiveSoftSpeechChunks >= 2
            if (speechDetected) {
                lastVoiceAtMs = now
            }

            val currentSocket = activeSocket
            if (currentSocket != null && setupCompleted) {
                if (now - lastVoiceAtMs >= silenceSleepMs) {
                    // Im lặng lâu -> chủ động gửi audioStreamEnd & ngủ để tiết kiệm quota + tránh 120s timeout
                    sessionGen.incrementAndGet()
                    cancelSetupTimeoutLocked()
                    socketToSleepClose = currentSocket
                    activeSocket = null
                    isConnecting = false
                    setupCompleted = false
                    isSleeping = true
                    preRollBuffer.clear()
                    _connectionState.value = LiveTranslateConnectionState.Sleeping
                } else {
                    socketToSend = currentSocket
                }
            } else {
                // Đang ngủ / đang kết nối / đang reconnect -> giữ pre-roll ~1s (bản sao độc lập) để không cắt mất đầu câu
                pushPreRollLocked(pcmShortsToLittleEndianBytes(samples, safeCount))
                if (isSleeping && speechDetected && activeSocket == null && !isConnecting && reconnectJob == null) {
                    isSleeping = false
                    consecutiveFailures = 0
                    wakeUpAndConnect = true
                }
            }
        }

        if (socketToSleepClose != null) {
            Log.d(TAG, "Live Translate sleeping after ${silenceSleepMs / 1000}s silence")
            transcriptAssembler.commitTurn()
            closeSocketGracefully(socketToSleepClose, sendStreamEnd = true, reason = "silence_sleep")
            return
        }

        if (socketToSend != null) {
            val sent = synchronized(sendLock) {
                val buf = if (reusableSendPcmBytes.size < byteLen) {
                    ByteArray(byteLen).also { reusableSendPcmBytes = it }
                } else {
                    reusableSendPcmBytes
                }
                pcmShortsToLittleEndianBytes(samples, safeCount, target = buf)
                val payload = buildAudioInputJson(buf, byteLen)
                try {
                    socketToSend.sendText(payload)
                } catch (_: Exception) {
                    false
                }
            }
            if (!sent) {
                Log.w(TAG, "Live Translate send audio chunk failed")
            }
            return
        }

        if (wakeUpAndConnect) {
            Log.d(TAG, "Live Translate VAD detected speech -> waking up socket")
            connectLockedOrSchedule()
        }
    }

    private fun pushPreRollLocked(chunk: ByteArray) {
        while (preRollBuffer.size >= PRE_ROLL_MAX_CHUNKS) {
            preRollBuffer.removeFirst()
        }
        preRollBuffer.addLast(chunk)
    }

    private fun pickEligibleApiKeyLocked(now: Long): KeyPickResult {
        val allKeys = SettingsRepository.settings.value.effectiveGeminiApiKeys
        if (allKeys.isEmpty()) return KeyPickResult(apiKey = null, minWaitMs = -1L, allAuthErrors = false)

        val readyKeys = allKeys.filter { key ->
            val fp = SettingsRepository.keyFingerprint(key)
            (keyCooldowns[fp]?.untilMs ?: 0L) <= now
        }
        if (readyKeys.isNotEmpty()) {
            val idx = (keyRotationCursor.getAndIncrement() and Int.MAX_VALUE) % readyKeys.size
            return KeyPickResult(apiKey = readyKeys[idx], minWaitMs = 0L, allAuthErrors = false)
        }

        var minWait = Long.MAX_VALUE
        var allAuth = true
        for (key in allKeys) {
            val fp = SettingsRepository.keyFingerprint(key)
            val cd = keyCooldowns[fp]
            val wait = ((cd?.untilMs ?: 0L) - now).coerceAtLeast(0L)
            if (wait < minWait) minWait = wait
            if (cd == null || !cd.isAuthError) {
                allAuth = false
            }
        }
        return KeyPickResult(
            apiKey = null,
            minWaitMs = if (minWait == Long.MAX_VALUE) RATE_LIMIT_COOLDOWN_MS else minWait,
            allAuthErrors = allAuth
        )
    }

    private fun inspectEligibleKeysLocked(now: Long): KeyInspectionResult {
        val allKeys = SettingsRepository.settings.value.effectiveGeminiApiKeys
        if (allKeys.isEmpty()) return KeyInspectionResult(hasReadyKey = false, minWaitMs = -1L, allAuthErrors = false)

        val hasReady = allKeys.any { key ->
            val fp = SettingsRepository.keyFingerprint(key)
            (keyCooldowns[fp]?.untilMs ?: 0L) <= now
        }
        if (hasReady) return KeyInspectionResult(hasReadyKey = true, minWaitMs = 0L, allAuthErrors = false)

        var minWait = Long.MAX_VALUE
        var allAuth = true
        for (key in allKeys) {
            val fp = SettingsRepository.keyFingerprint(key)
            val cd = keyCooldowns[fp]
            val wait = ((cd?.untilMs ?: 0L) - now).coerceAtLeast(0L)
            if (wait < minWait) minWait = wait
            if (cd == null || !cd.isAuthError) {
                allAuth = false
            }
        }
        return KeyInspectionResult(
            hasReadyKey = false,
            minWaitMs = if (minWait == Long.MAX_VALUE) RATE_LIMIT_COOLDOWN_MS else minWait,
            allAuthErrors = allAuth
        )
    }

    private fun buildAllKeysCooldownMessage(waitSec: Long, allAuthErrors: Boolean): String =
        if (allAuthErrors) {
            "API Key không hợp lệ hoặc bị từ chối — kiểm tra lại Key (thử lại sau ${waitSec}s)"
        } else {
            "Hết hạn mức tất cả key — tự thử lại sau ${waitSec}s"
        }

    private fun connectLockedOrSchedule() {
        val apiKey: String
        val masked: String
        val gen: Long

        synchronized(stateLock) {
            if (!isStarted || isClosed) return
            if (activeSocket != null || isConnecting) return

            SettingsRepository.refreshQuotaDateIfNeeded()
            val now = clockMs()
            val pick = pickEligibleApiKeyLocked(now)
            if (pick.apiKey == null) {
                if (pick.minWaitMs < 0L) {
                    _connectionState.value = LiveTranslateConnectionState.Error("Chưa cấu hình Gemini API Key")
                    return
                }
                val waitForCooldownMs = pick.minWaitMs.coerceAtLeast(1_000L)
                val waitSec = ((waitForCooldownMs + 999L) / 1_000L).coerceAtLeast(1L)
                _connectionState.value = LiveTranslateConnectionState.Error(
                    buildAllKeysCooldownMessage(waitSec, pick.allAuthErrors)
                )
                scheduleReconnectLocked(waitForCooldownMs)
                return
            }

            apiKey = pick.apiKey
            masked = SettingsRepository.maskApiKey(apiKey)
            activeApiKey = apiKey
            activeKeyFingerprint = SettingsRepository.keyFingerprint(apiKey)
            activeMaskedKey = masked
            isConnecting = true
            setupCompleted = false
            isSleeping = false
            gen = sessionGen.incrementAndGet()
            scheduleSetupTimeoutLocked(gen)
            _connectionState.value = LiveTranslateConnectionState.Connecting(masked)
        }

        val settings = SettingsRepository.settings.value
        val setupJson = buildSetupMessageJson(
            movieGenre = settings.movieGenre,
            targetLanguageCode = TARGET_LANGUAGE_CODE
        )

        val callbacks = object : LiveTranslateSocketCallbacks {
            override fun onOpen(socket: LiveTranslateSocket) {
                synchronized(stateLock) {
                    if (!isCurrentSessionLocked(gen)) return
                    if (activeSocket == null) {
                        activeSocket = socket
                    }
                    isConnecting = false
                }
                val sent = synchronized(sendLock) {
                    try {
                        socket.sendText(setupJson)
                    } catch (_: Exception) {
                        false
                    }
                }
                if (!sent) {
                    handleSessionDisconnect(gen, httpCode = null, wsCloseCode = null, reason = "Không gửi được gói setup")
                }
            }

            override fun onMessage(text: String) {
                handleServerMessage(gen, text)
            }

            override fun onClosing(code: Int, reason: String) {
                handleSessionDisconnect(gen, httpCode = null, wsCloseCode = code, reason = reason.ifBlank { "WS closing ($code)" })
            }

            override fun onClosed(code: Int, reason: String) {
                handleSessionDisconnect(gen, httpCode = null, wsCloseCode = code, reason = reason.ifBlank { "WS closed ($code)" })
            }

            override fun onFailure(httpCode: Int?, errorMessage: String) {
                handleSessionDisconnect(gen, httpCode = httpCode, wsCloseCode = null, reason = errorMessage)
            }
        }

        val openedSocket = try {
            socketFactory.open(WEBSOCKET_URL, apiKey, callbacks)
        } catch (e: Exception) {
            handleSessionDisconnect(gen, httpCode = null, wsCloseCode = null, reason = e.message ?: "Lỗi mở WebSocket")
            return
        }

        var staleOpenedSocket: LiveTranslateSocket? = null
        synchronized(stateLock) {
            if (!isCurrentSessionLocked(gen) || !isStarted || isClosed) {
                staleOpenedSocket = openedSocket
            } else if (activeSocket == null) {
                activeSocket = openedSocket
            }
        }
        if (staleOpenedSocket != null) {
            try {
                staleOpenedSocket.cancel()
            } catch (_: Exception) {}
        }
    }

    private fun handleServerMessage(gen: Long, rawJson: String) {
        val event = parseServerMessage(rawJson)
        when (event) {
            LiveTranslateServerEvent.SetupComplete -> {
                var connectedKey: String? = null
                var flushedCount = 0
                synchronized(sendLock) {
                    val preRollToFlush: List<ByteArray>
                    val socketToFlush: LiveTranslateSocket?
                    synchronized(stateLock) {
                        if (!isCurrentSessionLocked(gen)) return
                        cancelSetupTimeoutLocked()
                        setupCompleted = true
                        isConnecting = false
                        consecutiveFailures = 0
                        lastVoiceAtMs = clockMs()
                        socketToFlush = activeSocket
                        connectedKey = activeApiKey
                        preRollToFlush = preRollBuffer.toList()
                        preRollBuffer.clear()
                        _connectionState.value = LiveTranslateConnectionState.Active(activeMaskedKey)
                    }
                    flushedCount = preRollToFlush.size
                    if (socketToFlush != null && preRollToFlush.isNotEmpty()) {
                        for (chunk in preRollToFlush) {
                            try {
                                if (!socketToFlush.sendText(buildAudioInputJson(chunk))) {
                                    break
                                }
                            } catch (_: Exception) {
                                break
                            }
                        }
                    }
                }
                connectedKey?.let { SettingsRepository.tryConsumeAiDailyQuotaForKey(it) }
                Log.i(TAG, "Live Translate connected ($MODEL_ID), flushing $flushedCount pre-roll chunks")
            }

            is LiveTranslateServerEvent.GoAway -> {
                Log.i(TAG, "Live Translate received GoAway (timeLeft=${event.timeLeft}) -> rolling over session")
                val oldSocket: LiveTranslateSocket?
                synchronized(stateLock) {
                    if (!isCurrentSessionLocked(gen)) return
                    cancelSetupTimeoutLocked()
                    sessionGen.incrementAndGet()
                    oldSocket = activeSocket
                    activeSocket = null
                    isConnecting = false
                    setupCompleted = false
                    consecutiveFailures = 0
                    _connectionState.value = LiveTranslateConnectionState.Reconnecting("Làm mới phiên Live...")
                }
                transcriptAssembler.commitTurn()
                closeSocketGracefully(oldSocket, sendStreamEnd = true, reason = "go_away_rollover")
                connectLockedOrSchedule()
            }

            is LiveTranslateServerEvent.Transcript -> {
                synchronized(subtitleEmitLock) {
                    val emitPayload = synchronized(stateLock) {
                        if (!isCurrentSessionLocked(gen)) return@synchronized null
                        val appended = transcriptAssembler.appendDelta(event.text)
                        val result = if (event.turnComplete || event.generationComplete) {
                            val committed = transcriptAssembler.commitTurn()
                            (committed ?: appended)?.let { it to "LIVE_TRANSLATE_TURN" }
                        } else {
                            appended?.let { it to "LIVE_TRANSLATE_STREAM" }
                        }
                        if (result != null) {
                            scheduleSubtitleSilenceClearLocked()
                        }
                        result
                    }
                    if (emitPayload != null) {
                        onSubtitleUpdate(emitPayload.first, emitPayload.second)
                    }
                }
            }

            is LiveTranslateServerEvent.TurnBoundary -> {
                synchronized(subtitleEmitLock) {
                    val committed = synchronized(stateLock) {
                        if (!isCurrentSessionLocked(gen)) return@synchronized null
                        val state = transcriptAssembler.commitTurn()
                        if (state != null) {
                            scheduleSubtitleSilenceClearLocked()
                        }
                        state
                    }
                    if (committed != null) {
                        onSubtitleUpdate(committed, "LIVE_TRANSLATE_TURN")
                    }
                }
            }

            LiveTranslateServerEvent.Ignored -> Unit
        }
    }

    private fun handleSessionDisconnect(
        gen: Long,
        httpCode: Int?,
        wsCloseCode: Int?,
        reason: String
    ) {
        val now = clockMs()
        var rotateImmediately = false

        synchronized(stateLock) {
            if (!isCurrentSessionLocked(gen)) return
            val wasSetupDone = setupCompleted
            cancelSetupTimeoutLocked()
            sessionGen.incrementAndGet()
            activeSocket = null
            isConnecting = false
            setupCompleted = false

            if (!isStarted || isClosed) return

            val fp = activeKeyFingerprint
            val lowerReason = reason.lowercase(Locale.ROOT)
            val isAuthErr = isAuthFailure(httpCode, reason)
            val isRateErr = isRateLimitFailure(httpCode, reason)

            if (isAuthErr && fp.isNotEmpty()) {
                keyCooldowns[fp] = KeyCooldown(untilMs = now + AUTH_ERROR_COOLDOWN_MS, isAuthError = true)
                Log.w(TAG, "Live Translate auth error ($httpCode/$wsCloseCode) on $activeMaskedKey: ${reason.take(120)}")
                rotateImmediately = true
            } else if (isRateErr && fp.isNotEmpty()) {
                val cooldown = if (GeminiQuotaChecker.isDailyRateLimitBody(reason)) {
                    DAILY_RATE_LIMIT_COOLDOWN_MS
                } else {
                    RATE_LIMIT_COOLDOWN_MS
                }
                keyCooldowns[fp] = KeyCooldown(untilMs = now + cooldown, isAuthError = false)
                Log.w(TAG, "Live Translate rate/quota error on $activeMaskedKey -> cooldown ${cooldown / 1000}s")
                rotateImmediately = true
            } else if (httpCode == 404 || lowerReason.contains("not found")) {
                Log.w(TAG, "Live Translate model not found ($MODEL_ID): ${reason.take(120)}")
                _connectionState.value = LiveTranslateConnectionState.Error("Model $MODEL_ID không khả dụng (404)")
                transcriptAssembler.commitTurn()
                return
            } else if (httpCode == 400 || wsCloseCode == 1007) {
                val codeLabel = httpCode ?: wsCloseCode
                Log.w(TAG, "Live Translate invalid argument ($codeLabel): ${reason.take(160)}")
                _connectionState.value = LiveTranslateConnectionState.Error(
                    "Lỗi cấu hình Live ($codeLabel): ${reason.take(80)}"
                )
                transcriptAssembler.commitTurn()
                return
            } else if (
                wsCloseCode == 1008 &&
                (
                    !wasSetupDone ||
                        lowerReason.contains("not supported") ||
                        lowerReason.contains("not implemented") ||
                        lowerReason.contains("policy")
                )
            ) {
                Log.w(TAG, "Live Translate rejected (1008, setupDone=$wasSetupDone): ${reason.take(160)}")
                _connectionState.value = LiveTranslateConnectionState.Error(
                    "Phiên Live bị từ chối (1008): ${reason.take(80)}"
                )
                transcriptAssembler.commitTurn()
                return
            } else {
                // Nếu âm thanh đang im lặng kéo dài (ví dụ phim đã pause), chuyển sang ngủ thay vì reconnect liên tục
                if (now - lastVoiceAtMs >= silenceSleepMs) {
                    isSleeping = true
                    _connectionState.value = LiveTranslateConnectionState.Sleeping
                    transcriptAssembler.commitTurn()
                    return
                }
                consecutiveFailures++
                val backoffMs = computeBackoffMs(consecutiveFailures)
                val shortReason = if (wsCloseCode == 1008) {
                    "Hết thời gian chờ — đang nối lại..."
                } else {
                    "Mất kết nối — thử lại sau ${backoffMs / 1000}s"
                }
                Log.w(TAG, "Live Translate disconnected (http=$httpCode, ws=$wsCloseCode): ${reason.take(120)} -> retry in ${backoffMs}ms")
                _connectionState.value = LiveTranslateConnectionState.Reconnecting(shortReason)
                scheduleReconnectLocked(backoffMs)
                transcriptAssembler.commitTurn()
                return
            }

            if (rotateImmediately) {
                val inspection = inspectEligibleKeysLocked(now)
                if (inspection.hasReadyKey) {
                    _connectionState.value = LiveTranslateConnectionState.Reconnecting("Đổi sang API Key dự phòng...")
                } else if (inspection.minWaitMs > 0L) {
                    rotateImmediately = false
                    val waitSec = ((inspection.minWaitMs + 999L) / 1_000L).coerceAtLeast(1L)
                    _connectionState.value = LiveTranslateConnectionState.Error(
                        buildAllKeysCooldownMessage(waitSec, inspection.allAuthErrors)
                    )
                    scheduleReconnectLocked(inspection.minWaitMs.coerceAtLeast(1_000L))
                } else {
                    rotateImmediately = false
                    _connectionState.value = LiveTranslateConnectionState.Error("Chưa cấu hình Gemini API Key")
                }
            }
        }

        transcriptAssembler.commitTurn()
        if (rotateImmediately) {
            connectLockedOrSchedule()
        }
    }

    private fun computeBackoffMs(attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, 4)
        return (INITIAL_BACKOFF_MS shl shift).coerceAtMost(MAX_BACKOFF_MS)
    }

    private fun cancelSetupTimeoutLocked() {
        setupTimeoutJob?.cancel()
        setupTimeoutJob = null
    }

    private fun scheduleSetupTimeoutLocked(gen: Long) {
        setupTimeoutJob?.cancel()
        if (setupTimeoutMs <= 0L) {
            setupTimeoutJob = null
            return
        }
        setupTimeoutJob = scope.launch {
            try {
                delay(setupTimeoutMs)
            } catch (e: CancellationException) {
                throw e
            }
            val timedOutSocket: LiveTranslateSocket? = synchronized(stateLock) {
                if (isCurrentSessionLocked(gen) && !setupCompleted) {
                    activeSocket
                } else {
                    null
                }
            }
            val shouldDisconnect = synchronized(stateLock) {
                isCurrentSessionLocked(gen) && !setupCompleted
            }
            if (shouldDisconnect) {
                try {
                    timedOutSocket?.cancel()
                } catch (_: Exception) {}
                handleSessionDisconnect(
                    gen = gen,
                    httpCode = null,
                    wsCloseCode = null,
                    reason = "Quá thời gian chờ setupComplete (${setupTimeoutMs / 1000}s)"
                )
            }
        }
    }

    private fun cancelReconnectLocked() {
        reconnectSeq++
        reconnectJob?.cancel()
        reconnectJob = null
    }

    private fun scheduleReconnectLocked(delayMs: Long) {
        val seq = ++reconnectSeq
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            try {
                delay(delayMs)
            } catch (e: CancellationException) {
                throw e
            }
            val shouldRun = synchronized(stateLock) {
                if (reconnectSeq != seq) {
                    false
                } else {
                    reconnectJob = null
                    isStarted && !isClosed && !isSleeping && activeSocket == null && !isConnecting
                }
            }
            if (shouldRun) {
                connectLockedOrSchedule()
            }
        }
    }

    private fun scheduleSubtitleSilenceClearLocked() {
        subtitleSilenceJob?.cancel()
        subtitleSilenceJob = null
        val seq = ++subtitleEmitSeq
        if (!SettingsRepository.settings.value.movieMode) return
        subtitleSilenceJob = scope.launch {
            try {
                delay(subtitleSilenceClearMs)
            } catch (e: CancellationException) {
                throw e
            }
            synchronized(subtitleEmitLock) {
                val emptyToEmit = synchronized(stateLock) {
                    if (!isStarted || isClosed || subtitleEmitSeq != seq) {
                        null
                    } else {
                        subtitleSilenceJob = null
                        transcriptAssembler.clear()
                    }
                }
                if (emptyToEmit != null) {
                    onSubtitleUpdate(emptyToEmit, "LIVE_TRANSLATE_SILENCE_CLEAR")
                }
            }
        }
    }

    private fun isCurrentSessionLocked(gen: Long): Boolean =
        sessionGen.get() == gen && isStarted && !isClosed

    private fun closeSocketGracefully(
        socket: LiveTranslateSocket?,
        sendStreamEnd: Boolean,
        reason: String
    ) {
        if (socket == null) return
        if (sendStreamEnd) {
            synchronized(sendLock) {
                try {
                    socket.sendText(buildAudioStreamEndJson())
                } catch (_: Exception) {}
            }
        }
        try {
            socket.close(1000, reason)
        } catch (_: Exception) {
            try {
                socket.cancel()
            } catch (_: Exception) {}
        }
    }
}
