package com.example.aitranslator

import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

private data class HistoryItem(val original: String, val translated: String)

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

    private val maxSentences = 2
    private val history = mutableListOf<HistoryItem>()
    
    @Volatile
    private var currentTranslationId = 0
    private var finalTranslationJob: Job? = null

    init {
        mlKitTranslator.downloadModelIfNeeded()
    }

    fun translateDraft(text: String, appendContext: Boolean = true) {
        if (text.isBlank()) return
        
        val id = ++currentTranslationId
        
        val displayOriginal = if (appendContext) {
            (history.map { it.original } + text).joinToString("\n")
        } else {
            text
        }
        
        val currentDraftTranslation = _subtitle.value.translatedText.split("\n").lastOrNull() ?: text
        val displayTranslatedFallback = if (appendContext) {
            (history.map { it.translated } + currentDraftTranslation).joinToString("\n")
        } else {
            currentDraftTranslation
        }

        // Cập nhật text gốc ngay lập tức để người dùng thấy text live không bị delay
        _subtitle.value = SubtitleState(
            originalText = displayOriginal, 
            translatedText = displayTranslatedFallback, 
            isDraft = true
        )

        mlKitTranslator.translate(text)
            .addOnSuccessListener { translatedText ->
                if (id == currentTranslationId) {
                    val displayTranslated = if (appendContext) {
                        (history.map { it.translated } + translatedText).joinToString("\n")
                    } else {
                        translatedText
                    }
                    Log.d("AITranslator", "Draft translation: $translatedText")
                    _subtitle.value = SubtitleState(displayOriginal, displayTranslated, true)
                }
            }
            .addOnFailureListener { e ->
                if (id == currentTranslationId) {
                    Log.d("AITranslator", "Draft translation fallback to original: ${e.message}")
                    _subtitle.value = SubtitleState(displayOriginal, displayOriginal, true)
                }
            }
    }

    fun translateFinal(text: String, appendContext: Boolean = true) {
        if (text.isBlank()) return
        
        finalTranslationJob?.cancel()
        val id = ++currentTranslationId
        
        finalTranslationJob = scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val encodedText = URLEncoder.encode(text, "UTF-8")
                    val url = "https://translate.googleapis.com/translate_a/single?client=dict-chrome-ex&sl=auto&tl=vi&dt=t&q=$encodedText"
                    val request = Request.Builder().url(url).build()
                    
                    val response = client.newCall(request).execute()
                    val jsonStr = response.body.string()
                    
                    val jsonArray = JSONArray(jsonStr)
                    val sentences = jsonArray.getJSONArray(0)
                    var res = ""
                    for (i in 0 until sentences.length()) {
                        res += sentences.getJSONArray(i).getString(0)
                    }
                    res
                }
                
                if (id == currentTranslationId) {
                    Log.d("AITranslator", "Final HTTP translation: $result")
                    updateFinalState(text, result, appendContext)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e // Không catch lỗi bị cancel
            } catch (e: Exception) {
                Log.e("AITranslator", "HTTP translation failed, fallback to ML Kit", e)
                // Fallback to ML Kit
                mlKitTranslator.translate(text)
                    .addOnSuccessListener { translatedText ->
                        if (id == currentTranslationId) {
                            Log.d("AITranslator", "Fallback Final translation: $translatedText")
                            updateFinalState(text, translatedText, appendContext)
                        }
                    }
                    .addOnFailureListener {
                        if (id == currentTranslationId) {
                            Log.w("AITranslator", "ML Kit translation failed, displaying original text")
                            updateFinalState(text, text, appendContext)
                        }
                    }
            }
        }
    }
    
    private fun updateFinalState(original: String, translated: String, appendContext: Boolean) {
        if (appendContext) {
            history.add(HistoryItem(original, translated))
            if (history.size > maxSentences) {
                history.removeAt(0)
            }
            val displayOriginal = history.joinToString("\n") { it.original }
            val displayTranslated = history.joinToString("\n") { it.translated }
            _subtitle.value = SubtitleState(displayOriginal, displayTranslated, false)
        } else {
            history.clear()
            _subtitle.value = SubtitleState(original, translated, false)
        }
    }

    fun close() {
        mlKitTranslator.close()
        finalTranslationJob?.cancel()
    }
}
