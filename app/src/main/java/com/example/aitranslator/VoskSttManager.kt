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
    private var model: Model? = null
    private var recognizer: Recognizer? = null

    private val _sttState = MutableStateFlow<SttResult>(SttResult.Idle)
    val sttState: StateFlow<SttResult> = _sttState.asStateFlow()

    fun initModel(modelName: String, onReady: () -> Unit) {
        Log.d("AITranslator", "Initializing Vosk model: $modelName")
        StorageService.unpack(context, modelName, "model",
            { m: Model ->
                model = m
                recognizer = Recognizer(model, 16000.0f)
                Log.d("AITranslator", "Vosk model initialized successfully.")
                onReady()
            },
            { exception ->
                Log.e("AITranslator", "Failed to init Vosk model", exception)
                _sttState.value = SttResult.Error(exception.message ?: "Unknown error")
            }
        )
    }

    fun processAudio(data: ShortArray, size: Int) {
        val rec = recognizer ?: return
        val isFinal = rec.acceptWaveForm(data, size)
        
        if (isFinal) {
            val result = extractText(rec.result)
            if (result.isNotBlank()) {
                Log.d("AITranslator", "Vosk Final: $result")
                _sttState.value = SttResult.Final(result)
            }
        } else {
            val partial = extractText(rec.partialResult)
            if (partial.isNotBlank()) {
                Log.d("AITranslator", "Vosk Partial: $partial")
                _sttState.value = SttResult.Partial(partial)
            }
        }
    }

    fun stop() {
        recognizer?.let { rec ->
            val finalRes = extractText(rec.finalResult)
            if (finalRes.isNotBlank()) {
                Log.d("AITranslator", "Vosk Last Final: $finalRes")
                _sttState.value = SttResult.Final(finalRes)
            }
            rec.close()
        }
        recognizer = null
        model?.close()
        model = null
    }

    private fun extractText(jsonStr: String): String {
        val startIndex = jsonStr.indexOf("\"text\"")
        if (startIndex == -1) return ""
        val colonIndex = jsonStr.indexOf(":", startIndex)
        if (colonIndex == -1) return ""
        val quote1 = jsonStr.indexOf("\"", colonIndex)
        if (quote1 == -1) return ""
        val quote2 = jsonStr.indexOf("\"", quote1 + 1)
        if (quote2 == -1) return ""
        return jsonStr.substring(quote1 + 1, quote2).trim()
    }
}

sealed class SttResult {
    object Idle : SttResult()
    data class Partial(val text: String) : SttResult()
    data class Final(val text: String) : SttResult()
    data class Error(val msg: String) : SttResult()
}
