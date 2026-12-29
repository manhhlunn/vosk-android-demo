package com.example.aitranslator.audio

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.aitranslator.BuildConfig
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService
import java.util.concurrent.Executors

class VoskSttManager(context: Context) {
    private val appContext: Context = context.applicationContext
    companion object {
        private const val MAX_PARTIAL_WORDS = 16
        private const val MAX_PARTIAL_CJK_CHARS = 28
        private val WHITESPACE_REGEX = Regex("\\s+")

        private fun isCjkChar(ch: Char): Boolean {
            val block = Character.UnicodeBlock.of(ch)
            return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
                block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
                block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_B ||
                block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS ||
                block == Character.UnicodeBlock.HIRAGANA ||
                block == Character.UnicodeBlock.KATAKANA ||
                block == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS
        }

        /**
         * Tự động ngắt câu khi người nói liên tục không nghỉ để tránh Vosk gom thành
         * một đoạn 35-50 từ dài ngoằng gây chậm và khó đọc phụ đề.
         */
        internal fun shouldForceFinalizePartial(partial: String): Boolean {
            val trimmed = partial.trim()
            if (trimmed.isEmpty()) return false
            val containsCjk = trimmed.any { isCjkChar(it) }
            if (containsCjk) {
                return trimmed.count { !it.isWhitespace() } >= MAX_PARTIAL_CJK_CHARS
            }
            val hasSpaces = trimmed.any { it.isWhitespace() }
            return if (hasSpaces) {
                trimmed.split(WHITESPACE_REGEX).count { it.isNotBlank() } >= MAX_PARTIAL_WORDS
            } else {
                trimmed.count { !it.isWhitespace() } >= MAX_PARTIAL_CJK_CHARS
            }
        }
    }

    private val stateLock = Any()
    private val nativeLock = Any()
    private val nativeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VoskNativeThread").apply { isDaemon = true }
    }
    private val mainHandler: Handler? by lazy {
        Looper.getMainLooper()?.let { Handler(it) }
    }

    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var activeGeneration = 0L

    @Volatile
    private var isClosed = false
    private var loadGeneration = 0L
    private var lastEmittedPartial: String = ""

    private val textRegex = "\"text\"\\s*:\\s*\"([^\"]*)\"".toRegex()
    private val partialRegex = "\"partial\"\\s*:\\s*\"([^\"]*)\"".toRegex()

    private val _sttState = MutableSharedFlow<SttResult>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val sttState: SharedFlow<SttResult> = _sttState.asSharedFlow()

    fun initModel(modelName: String, onReady: () -> Unit) {
        if (BuildConfig.DEBUG) {
            Log.d("AITranslator", "Initializing Vosk model: $modelName")
        }
        stop(emitFinal = false)

        val myGen = synchronized(stateLock) {
            isClosed = false
            ++loadGeneration
        }

        StorageService.unpack(
            appContext,
            modelName,
            modelName,
            { m: Model ->
                try {
                    nativeExecutor.execute {
                    var ready = false
                    synchronized(nativeLock) {
                        val stillValid = synchronized(stateLock) {
                            !isClosed && loadGeneration == myGen
                        }
                        if (!stillValid) {
                            try { m.close() } catch (_: Exception) {}
                            return@synchronized
                        }
                        try {
                            recognizer?.close()
                            recognizer = null
                            model?.close()
                            model = null

                            val rec = Recognizer(m, 16000.0f)
                            model = m
                            recognizer = rec
                            activeGeneration = myGen
                            lastEmittedPartial = ""
                            ready = true
                            if (BuildConfig.DEBUG) {
                                Log.d("AITranslator", "Vosk model initialized successfully: $modelName")
                            }
                        } catch (e: Exception) {
                            try { m.close() } catch (_: Exception) {}
                            model = null
                            recognizer = null
                            Log.e("AITranslator", "Failed to create Recognizer", e)
                            _sttState.tryEmit(SttResult.Error(e.message ?: "Failed to create Recognizer"))
                        }
                    }
                    if (ready) {
                        val notifyReady = Runnable {
                            val stillValid = synchronized(stateLock) {
                                !isClosed && loadGeneration == myGen
                            }
                            if (stillValid) {
                                onReady()
                            }
                        }
                        val handler = mainHandler
                        if (handler != null) {
                            handler.post(notifyReady)
                        } else {
                            notifyReady.run()
                        }
                    }
                    }
                } catch (e: java.util.concurrent.RejectedExecutionException) {
                    try { m.close() } catch (_: Exception) {}
                }
            },
            { exception ->
                val stillValid = synchronized(stateLock) {
                    !isClosed && loadGeneration == myGen
                }
                if (!stillValid) return@unpack
                Log.e("AITranslator", "Failed to init Vosk model", exception)
                _sttState.tryEmit(SttResult.Error(exception.message ?: "Unknown error"))
            }
        )
    }

    fun processAudio(data: ShortArray, size: Int) {
        if (isClosed) return
        synchronized(nativeLock) {
            if (isClosed) return
            val rec = recognizer ?: return
            try {
                val isFinal = rec.acceptWaveForm(data, size)
                if (isFinal) {
                    val raw = rec.result
                    val result = extractText(raw)
                    val hadPartial = lastEmittedPartial.isNotBlank()
                    lastEmittedPartial = ""
                    if (result.isNotBlank() || hadPartial) {
                        if (BuildConfig.DEBUG) {
                            Log.d("AITranslator", "Vosk Final: $result (raw: $raw)")
                        }
                        _sttState.tryEmit(SttResult.Final(result))
                    }
                } else {
                    val raw = rec.partialResult
                    val partial = extractText(raw)
                    if (partial.isNotBlank() && partial != lastEmittedPartial) {
                        if (shouldForceFinalizePartial(partial)) {
                            val forcedRaw = rec.finalResult
                            val forcedFinal = extractText(forcedRaw).ifBlank { partial }
                            lastEmittedPartial = ""
                            if (BuildConfig.DEBUG) {
                                Log.d("AITranslator", "Vosk Auto-Chunk Final: $forcedFinal")
                            }
                            _sttState.tryEmit(SttResult.Final(forcedFinal))
                        } else {
                            lastEmittedPartial = partial
                            if (BuildConfig.DEBUG) {
                                Log.d("AITranslator", "Vosk Partial: $partial")
                            }
                            _sttState.tryEmit(SttResult.Partial(partial))
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("AITranslator", "Error in processAudio", e)
            }
        }
    }

    /** Giải phóng thread native; gọi một lần khi service bị huỷ. Các tác vụ đang chờ vẫn chạy xong. */
    fun close() {
        stop(emitFinal = false)
        nativeExecutor.shutdown()
    }

    fun stop(emitFinal: Boolean = true) {
        val stopGeneration = synchronized(stateLock) {
            isClosed = true
            ++loadGeneration
        }
        try {
            nativeExecutor.execute {
            synchronized(nativeLock) {
                if (activeGeneration >= stopGeneration) return@synchronized
                val hadPartial = lastEmittedPartial.isNotBlank()
                lastEmittedPartial = ""
                recognizer?.let { rec ->
                    try {
                        if (emitFinal) {
                            val raw = rec.finalResult
                            val finalRes = extractText(raw)
                            if (finalRes.isNotBlank() || hadPartial) {
                                if (BuildConfig.DEBUG) {
                                    Log.d("AITranslator", "Vosk Last Final: $finalRes (raw: $raw)")
                                }
                                _sttState.tryEmit(SttResult.Final(finalRes))
                            }
                        }
                    } catch (e: Exception) {
                        Log.e("AITranslator", "Error getting finalResult on stop", e)
                    } finally {
                        try {
                            rec.close()
                        } catch (e: Exception) {
                            Log.e("AITranslator", "Error closing recognizer", e)
                        }
                    }
                }
                recognizer = null

                try {
                    model?.close()
                } catch (e: Exception) {
                    Log.e("AITranslator", "Error closing model", e)
                }
                model = null
            }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            // Executor đã shutdown (close()), không còn gì để dọn.
        }
    }

    internal fun extractText(jsonStr: String): String {
        if (jsonStr.isBlank()) return ""
        // Fast-path tránh cấp phát JSONObject ~10 lần/giây khi Vosk trả kết quả rỗng lúc im lặng
        if (
            jsonStr.length <= 36 &&
            (jsonStr.contains("\"partial\" : \"\"") ||
                jsonStr.contains("\"partial\":\"\"") ||
                jsonStr.contains("\"text\" : \"\"") ||
                jsonStr.contains("\"text\":\"\""))
        ) {
            return ""
        }
        return try {
            val json = org.json.JSONObject(jsonStr)
            when {
                json.has("text") -> json.optString("text", "").trim()
                json.has("partial") -> json.optString("partial", "").trim()
                else -> ""
            }
        } catch (_: Exception) {
            val textMatch = textRegex.find(jsonStr)
            if (textMatch != null) return textMatch.groupValues[1].trim()
            val partialMatch = partialRegex.find(jsonStr)
            if (partialMatch != null) return partialMatch.groupValues[1].trim()
            ""
        }
    }
}

sealed class SttResult {
    object Idle : SttResult()
    data class Partial(val text: String) : SttResult()
    data class Final(val text: String) : SttResult()
    data class Error(val msg: String) : SttResult()
}
