package com.example.aitranslator.translation

import android.util.Log
import com.example.aitranslator.settings.MovieGenre
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

class GoogleHttpTranslator {
    companion object {
        private const val TAG = "AITranslator"

        private val VIETNAMESE_CHAR_REGEX = Regex(
            "[àáạảãâầấậẩẫăằắặẳẵèéẹẻẽêềếệểễìíịỉĩòóọỏõôồốộổỗơờớợởỡùúụủũưừứựửữỳýỵỷỹđ]",
            RegexOption.IGNORE_CASE
        )
        private val NON_LATIN_SCRIPT_REGEX = Regex("[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsCyrillic}]")
        private val UNACCENTED_VI_HINT_REGEX = Regex(
            "(?i)\\b(?:anh|em|toi|ban|cho|xem|tin|sai|sao|ai|ta|ra|vo|xin|nghe|nhin|quen|con|me|ba|ong|co|chu|bac|chau|may|tao|khong|chua|roi|di|ve|len|xuong|qua|lai|noi|biet|muon|can|phai|thich|yeu|ghet|so|vui|buon|dau|ngoai|trong|tren|duoi|truoc|sau|ngay|dem|xe|phim|tien|tay|mat|tim|nguoi|im|thoi|nhe|nha|chao|cam|on)\\b"
        )
        private val WORD_STRIP_REGEX = Regex("[^\\p{L}\\p{N}]")
        private val WHITESPACE_REGEX = Regex("\\s+")

        /**
         * Kiểm tra bản dịch có thực sự là tiếng Việt hay không.
         * Từ chối mọi chuỗi còn chữ Trung/Nhật/Nga chưa dịch, đồng thời chấp nhận câu tiếng Việt ngắn không dấu.
         */
        internal fun isValidVietnamese(source: String, translated: String, extraSource: String? = null): Boolean {
            val t = translated.trim()
            if (t.isEmpty()) return false
            if (t.equals(source.trim(), ignoreCase = true)) return false
            if (extraSource != null && t.equals(extraSource.trim(), ignoreCase = true)) return false
            if (NON_LATIN_SCRIPT_REGEX.containsMatchIn(t)) return false
            if (VIETNAMESE_CHAR_REGEX.containsMatchIn(t)) return true

            val words = t.split(WHITESPACE_REGEX).filter { it.isNotBlank() }
            if (words.size <= 2) return true

            // Nguồn là chữ Trung/Nhật/Nga và bản dịch không còn ký tự phi Latin -> đã dịch
            if (NON_LATIN_SCRIPT_REGEX.containsMatchIn(source)) {
                return true
            }

            // Câu >= 3 từ không dấu: chấp nhận nếu có từ tiếng Việt phổ biến và ít trùng từ gốc tiếng Anh
            if (!UNACCENTED_VI_HINT_REGEX.containsMatchIn(t)) return false
            val srcTokens = source.lowercase(Locale.ROOT)
                .split(WHITESPACE_REGEX)
                .map { it.replace(WORD_STRIP_REGEX, "") }
                .filter { it.isNotEmpty() }
                .toSet()
            val targetTokens = words
                .map { it.lowercase(Locale.ROOT).replace(WORD_STRIP_REGEX, "") }
                .filter { it.isNotEmpty() }
            if (targetTokens.isEmpty()) return false
            val overlapCount = targetTokens.count { it in srcTokens }
            return overlapCount * 2 < targetTokens.size
        }
    }

    private val client = SharedHttpClient.base.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .build()

    private val semaphore = Semaphore(2)

    @Volatile
    private var rateLimitedUntil = 0L

    suspend fun translate(
        text: String,
        sourceLanguage: SourceLanguage,
        includeTechRules: Boolean,
        movieGenre: MovieGenre? = SettingsRepository.settings.value.movieGenre
    ): String? = withContext(Dispatchers.IO) {
        if (text.isBlank()) return@withContext null
        val raw = executeHttpTranslate(text, sourceLanguage) ?: return@withContext null
        if (!isValidVietnamese(text, raw)) return@withContext null
        val polished = if (sourceLanguage == SourceLanguage.ENGLISH) {
            TechGlossary.postprocessTranslation(text, raw, includeTechRules = includeTechRules, genre = movieGenre)
        } else {
            raw.trim()
        }
        if (isValidVietnamese(text, polished)) polished else null
    }

    suspend fun translateBatch(
        lines: List<String>,
        sourceLanguage: SourceLanguage,
        includeTechRules: Boolean,
        movieGenre: MovieGenre? = SettingsRepository.settings.value.movieGenre
    ): Map<Int, String> = withContext(Dispatchers.IO) {
        if (lines.isEmpty()) return@withContext emptyMap()
        if (lines.size == 1) {
            val single = translate(lines[0], sourceLanguage, includeTechRules, movieGenre)
            return@withContext if (single != null) mapOf(0 to single) else emptyMap()
        }

        val combined = lines.joinToString("\n")
        val rawCombined = executeHttpTranslate(combined, sourceLanguage) ?: return@withContext emptyMap()
        val splitLines = rawCombined.split("\n").map { it.trim() }
        if (splitLines.size != lines.size) return@withContext emptyMap()

        val result = mutableMapOf<Int, String>()
        for (i in lines.indices) {
            val src = lines[i]
            val raw = splitLines[i]
            if (!isValidVietnamese(src, raw)) continue
            val polished = if (sourceLanguage == SourceLanguage.ENGLISH) {
                TechGlossary.postprocessTranslation(src, raw, includeTechRules = includeTechRules, genre = movieGenre)
            } else {
                raw
            }
            if (isValidVietnamese(src, polished)) {
                result[i] = polished
            }
        }
        result
    }

    private suspend fun executeHttpTranslate(payloadText: String, sourceLanguage: SourceLanguage): String? {
        if (System.currentTimeMillis() < rateLimitedUntil) return null

        return semaphore.withPermit {
            if (System.currentTimeMillis() < rateLimitedUntil) return@withPermit null
            try {
                val encodedText = URLEncoder.encode(payloadText, "UTF-8")
                val url =
                    "https://translate.googleapis.com/translate_a/single?client=dict-chrome-ex&sl=${sourceLanguage.googleTranslateCode}&tl=vi&dt=t&q=$encodedText"
                val request = Request.Builder().url(url).build()

                client.newCall(request).execute().use { response ->
                    if (response.code == 429) {
                        rateLimitedUntil = System.currentTimeMillis() + 60_000L
                        Log.w(TAG, "Google HTTP 429 rate-limited, tạm dừng gọi HTTP 60s")
                        return@withPermit null
                    }
                    if (!response.isSuccessful) {
                        Log.w(TAG, "Google HTTP error code=${response.code}")
                        return@withPermit null
                    }
                    val jsonStr = response.body.string()
                    if (jsonStr.isBlank() || jsonStr.startsWith("<")) return@withPermit null

                    val jsonArray = JSONArray(jsonStr)
                    val sentences = jsonArray.optJSONArray(0) ?: return@withPermit null
                    val sb = StringBuilder()
                    for (i in 0 until sentences.length()) {
                        val segment = sentences.optJSONArray(i) ?: continue
                        if (!segment.isNull(0)) {
                            sb.append(segment.optString(0, ""))
                        }
                    }
                    sb.toString()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Google HTTP translation failed: ${e.message}")
                null
            }
        }
    }
}
