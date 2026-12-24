package com.example.aitranslator.audio

import android.content.Context
import android.util.Log
import com.example.aitranslator.BuildConfig
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService

class VoskSttManager(private val context: Context) {
    private val lock = Any()
    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var isClosed = false
    private var loadGeneration = 0L

    private val textRegex = "\"text\"\\s*:\\s*\"([^\"]*)\"".toRegex()
    private val partialRegex = "\"partial\"\\s*:\\s*\"([^\"]*)\"".toRegex()

    private val _sttState = MutableSharedFlow<SttResult>(extraBufferCapacity = 32)
    val sttState: SharedFlow<SttResult> = _sttState.asSharedFlow()

    fun initModel(modelName: String, onReady: () -> Unit) {
        if (BuildConfig.DEBUG) {
            Log.d("AITranslator", "Initializing Vosk model: $modelName")
        }
        stop()

        val myGen = synchronized(lock) {
            isClosed = false
            ++loadGeneration
        }

        StorageService.unpack(
            context,
            modelName,
            modelName,
            { m: Model ->
                var ready = false
                synchronized(lock) {
                    if (isClosed || loadGeneration != myGen) {
                        try { m.close() } catch (_: Exception) {}
                        return@unpack
                    }
                    try {
                        recognizer?.close()
                        recognizer = null
                        model?.close()
                        model = null

                        val rec = Recognizer(m, 16000.0f)
                        model = m
                        recognizer = rec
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
                    onReady()
                }
            },
            { exception ->
                synchronized(lock) {
                    if (isClosed || loadGeneration != myGen) return@unpack
                }
                Log.e("AITranslator", "Failed to init Vosk model", exception)
                _sttState.tryEmit(SttResult.Error(exception.message ?: "Unknown error"))
            }
        )
    }

    fun processAudio(data: ShortArray, size: Int) {
        synchronized(lock) {
            if (isClosed) return
            val rec = recognizer ?: return
            try {
                val isFinal = rec.acceptWaveForm(data, size)
                if (isFinal) {
                    val raw = rec.result
                    val result = extractText(raw)
                    if (result.isNotBlank()) {
                        if (BuildConfig.DEBUG) {
                            Log.d("AITranslator", "Vosk Final: $result (raw: $raw)")
                        }
                        _sttState.tryEmit(SttResult.Final(result))
                    }
                } else {
                    val raw = rec.partialResult
                    val partial = extractText(raw)
                    if (partial.isNotBlank()) {
                        if (BuildConfig.DEBUG) {
                            Log.d("AITranslator", "Vosk Partial: $partial (raw: $raw)")
                        }
                        _sttState.tryEmit(SttResult.Partial(partial))
                    }
                }
            } catch (e: Exception) {
                Log.e("AITranslator", "Error in processAudio", e)
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            isClosed = true
            loadGeneration++
            recognizer?.let { rec ->
                try {
                    val raw = rec.finalResult
                    val finalRes = extractText(raw)
                    if (finalRes.isNotBlank()) {
                        if (BuildConfig.DEBUG) {
                            Log.d("AITranslator", "Vosk Last Final: $finalRes (raw: $raw)")
                        }
                        _sttState.tryEmit(SttResult.Final(finalRes))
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

    private fun extractText(jsonStr: String): String {
        if (jsonStr.isBlank()) return ""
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
