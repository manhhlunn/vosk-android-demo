package com.example.aitranslator.translation

import android.util.Log
import com.example.aitranslator.settings.MovieGenre
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

class GoogleHttpTranslator internal constructor(
    private val executeHttpOverride: (suspend (String, SourceLanguage) -> String?)? = null
) {
    constructor() : this(executeHttpOverride = null)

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
        private val UNIVERSAL_LOANWORDS_AND_INTERJECTIONS = setOf(
            "ok", "okay", "taxi", "video", "email", "wifi", "cafe", "radio",
            "karaoke", "menu", "piano", "camera", "album", "studio",
            "hello", "hey", "wow", "haha", "hmm", "oh", "ah"
        )
        private val OBVIOUS_ENGLISH_WORD_REGEX = Regex(
            "(?i)\\b(?:is|are|was|were|you|your|this|that|what|where|when|why|who|how|have|has|had|with|from|they|them|their|there|here|don't|can't|won't|didn't|doesn't|isn't|aren't|i'm|you're|we're|they're|it's|that's|he's|she's|sorry|apologies|please|thank|thanks|because|should|would|could|will|just|very|really|about|into|over|after|before|never|always|hello|world)\\b"
        )
        private val ENGLISH_STOPWORD_IF_NO_VI_HINT_REGEX = Regex(
            "(?i)\\b(?:the|my|not|of|to|for|and|but|or|it)\\b"
        )
        private val WORD_STRIP_REGEX = Regex("[^\\p{L}\\p{N}]")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val EMBEDDED_NEWLINE_REGEX = Regex("[\\r\\n]+")

        /**
         * Kiểm tra bản dịch có thực sự là tiếng Việt hay không.
         * Từ chối mọi chuỗi còn chữ Trung/Nhật/Nga hoặc tiếng Anh chưa dịch, đồng thời chấp nhận
         * câu tiếng Việt ngắn không dấu và các từ mượn/thán từ quốc tế trùng nguyên bản ("OK", "taxi"...).
         */
        internal fun isValidVietnamese(source: String, translated: String, extraSource: String? = null): Boolean {
            val t = translated.trim()
            if (t.isEmpty()) return false
            if (NON_LATIN_SCRIPT_REGEX.containsMatchIn(t)) return false

            val normalizedTarget = t.trimEnd('.', '?', '!', '…', ',', ':', ';', ' ').lowercase(Locale.ROOT)
            val normalizedSource = source.trim().trimEnd('.', '?', '!', '…', ',', ':', ';', ' ').lowercase(Locale.ROOT)
            if (normalizedTarget in UNIVERSAL_LOANWORDS_AND_INTERJECTIONS && normalizedTarget == normalizedSource) {
                return true
            }

            if (t.equals(source.trim(), ignoreCase = true)) return false
            if (extraSource != null && t.equals(extraSource.trim(), ignoreCase = true)) return false
            if (VIETNAMESE_CHAR_REGEX.containsMatchIn(t)) return true

            val hasViHint = UNACCENTED_VI_HINT_REGEX.containsMatchIn(t)
            if (OBVIOUS_ENGLISH_WORD_REGEX.containsMatchIn(t)) return false
            if (!hasViHint && ENGLISH_STOPWORD_IF_NO_VI_HINT_REGEX.containsMatchIn(t)) return false

            val words = t.split(WHITESPACE_REGEX).filter { it.isNotBlank() }
            if (words.size <= 2) return true

            // Câu >= 3 từ không dấu: chấp nhận nếu có từ tiếng Việt phổ biến và ít trùng từ gốc
            if (!hasViHint) return false
            if (NON_LATIN_SCRIPT_REGEX.containsMatchIn(source)) {
                return true
            }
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

        val sanitizedLines = lines.map { line ->
            line.replace(EMBEDDED_NEWLINE_REGEX, " ").trim()
        }
        val combined = sanitizedLines.joinToString("\n")
        val rawCombined = executeHttpTranslate(combined, sourceLanguage) ?: return@withContext emptyMap()
        val splitLines = rawCombined.split("\n").map { it.trim() }
        if (splitLines.size != sanitizedLines.size) return@withContext emptyMap()

        val result = mutableMapOf<Int, String>()
        for (i in sanitizedLines.indices) {
            val src = sanitizedLines[i]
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
        executeHttpOverride?.let { return it(payloadText, sourceLanguage) }
        if (System.currentTimeMillis() < rateLimitedUntil) return null

        return semaphore.withPermit {
            currentCoroutineContext().ensureActive()
            if (System.currentTimeMillis() < rateLimitedUntil) return@withPermit null
            val encodedText = URLEncoder.encode(payloadText, "UTF-8")
            val url =
                "https://translate.googleapis.com/translate_a/single?client=dict-chrome-ex&sl=${sourceLanguage.googleTranslateCode}&tl=vi&dt=t&q=$encodedText"
            val request = Request.Builder().url(url).build()
            val call = client.newCall(request)
            val job = currentCoroutineContext()[Job]
            val cancelHandle = job?.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    call.cancel()
                }
            }
            try {
                call.execute().use { response ->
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
            } catch (e: IOException) {
                if (job?.isCancelled == true) {
                    throw CancellationException("Google HTTP translation cancelled", e)
                }
                Log.w(TAG, "Google HTTP translation failed: ${e.message}")
                null
            } catch (e: Exception) {
                Log.w(TAG, "Google HTTP translation failed: ${e.message}")
                null
            } finally {
                cancelHandle?.dispose()
            }
        }
    }
}
