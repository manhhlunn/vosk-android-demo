package com.example.aitranslator

import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import android.util.Log

data class SubtitleState(
    val originalText: String = "",
    val translatedText: String = "",
    val isDraft: Boolean = true
)

class TranslationPipeline(private val scope: CoroutineScope) {
    private val options = TranslatorOptions.Builder()
        .setSourceLanguage(TranslateLanguage.ENGLISH)
        .setTargetLanguage(TranslateLanguage.VIETNAMESE)
        .build()
    
    private val mlKitTranslator = Translation.getClient(options)
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .build()

    private val _subtitle = MutableStateFlow(SubtitleState())
    val subtitle: StateFlow<SubtitleState> = _subtitle.asStateFlow()

    init {
        mlKitTranslator.downloadModelIfNeeded()
    }

    fun translateDraft(text: String) {
        if (text.isBlank()) return
        mlKitTranslator.translate(text)
            .addOnSuccessListener { translatedText ->
                Log.d("AITranslator", "Draft translation: $translatedText")
                _subtitle.value = SubtitleState(text, translatedText, true)
            }
            .addOnFailureListener { e ->
                Log.e("AITranslator", "Draft translation failed", e)
            }
    }

    fun translateFinal(text: String) {
        if (text.isBlank()) return
        scope.launch {
            try {
                val encodedText = URLEncoder.encode(text, "UTF-8")
                val url = "https://translate.googleapis.com/translate_a/single?client=dict-chrome-ex&sl=auto&tl=vi&dt=t&q=$encodedText"
                val request = Request.Builder().url(url).build()
                
                val response = client.newCall(request).execute()
                val jsonStr = response.body?.string() ?: ""
                
                val jsonArray = JSONArray(jsonStr)
                val sentences = jsonArray.getJSONArray(0)
                var result = ""
                for (i in 0 until sentences.length()) {
                    result += sentences.getJSONArray(i).getString(0)
                }
                
                Log.d("AITranslator", "Final HTTP translation: $result")
                _subtitle.value = SubtitleState(text, result, false)
            } catch (e: Exception) {
                Log.e("AITranslator", "HTTP translation failed, fallback to ML Kit", e)
                // Fallback to ML Kit
                mlKitTranslator.translate(text)
                    .addOnSuccessListener { translatedText ->
                        Log.d("AITranslator", "Fallback Final translation: $translatedText")
                        _subtitle.value = SubtitleState(text, translatedText, false)
                    }
            }
        }
    }

    fun close() {
        mlKitTranslator.close()
    }
}
