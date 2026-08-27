package com.example.aitranslator

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService
import android.util.Log

class VoskSttManager(private val context: Context) {
    private val lock = Any()
    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var isClosed = false
    
    private val textRegex = "\"text\"\\s*:\\s*\"([^\"]*)\"".toRegex()
    private val partialRegex = "\"partial\"\\s*:\\s*\"([^\"]*)\"".toRegex()

    private val _sttState = MutableStateFlow<SttResult>(SttResult.Idle)
    val sttState: StateFlow<SttResult> = _sttState.asStateFlow()

    fun initModel(modelName: String, onReady: () -> Unit) {
        Log.d("AITranslator", "Initializing Vosk model: $modelName")
        stop()

        isClosed = false
        StorageService.unpack(context, modelName, modelName,
            { m: Model ->
                synchronized(lock) {
                    if (isClosed) {
                        try { m.close() } catch (e: Exception) {}
                        return@unpack
                    }
                    try {
                        model = m
                        recognizer = Recognizer(model, 16000.0f)
                        Log.d("AITranslator", "Vosk model initialized successfully.")
                        onReady()
                    } catch (e: Exception) {
                        Log.e("AITranslator", "Failed to create Recognizer", e)
                        _sttState.value = SttResult.Error(e.message ?: "Failed to create Recognizer")
                    }
                }
            },
            { exception ->
                Log.e("AITranslator", "Failed to init Vosk model", exception)
                _sttState.value = SttResult.Error(exception.message ?: "Unknown error")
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
                        Log.d("AITranslator", "Vosk Final: $result (raw: $raw)")
                        _sttState.value = SttResult.Final(result)
                    }
                } else {
                    val raw = rec.partialResult
                    val partial = extractText(raw)
                    if (partial.isNotBlank()) {
                        Log.d("AITranslator", "Vosk Partial: $partial (raw: $raw)")
                        _sttState.value = SttResult.Partial(partial)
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
            recognizer?.let { rec ->
                try {
                    val raw = rec.finalResult
                    val finalRes = extractText(raw)
                    if (finalRes.isNotBlank()) {
                        Log.d("AITranslator", "Vosk Last Final: $finalRes (raw: $raw)")
                        _sttState.value = SttResult.Final(finalRes)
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
        } catch (e: Exception) {
            // Fallback parse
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
