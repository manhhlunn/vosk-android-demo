package com.example.aitranslator.translation

import android.util.Log
import com.example.aitranslator.settings.MovieGenre
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.TranslationMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

sealed class AiRefineResult {
    data class Success(
        val translations: Map<Int, String>,
        val engineTag: String = "GEMINI_AI",
        val modelDetail: String = ""
    ) : AiRefineResult()
    data object TransientFailure : AiRefineResult()
    data object RateLimited : AiRefineResult()
    data object Skipped : AiRefineResult()
}

data class AiContextPair(val sourceText: String, val vietnamese: String)
data class AiTargetItem(val id: Int, val sourceText: String, val currentVietnamese: String)

internal data class GeminiHttpResponse(
    val code: Int,
    val body: String,
    val retryAfterHeader: String? = null
)

internal data class GeminiStreamResult(
    val code: Int,
    val errorBody: String = "",
    val retryAfterHeader: String? = null,
    val streamedTranslations: Map<Int, String> = emptyMap(),
    val fullText: String = ""
)

class GeminiRefiner internal constructor(
    private val executeHttpOverride: (suspend (apiKey: String, modelId: String, payloadJson: String) -> GeminiHttpResponse)? = null,
    private val executeStreamOverride: (
        suspend (
            apiKey: String,
            modelId: String,
            payloadJson: String,
            onTextDelta: suspend (String) -> Unit
        ) -> GeminiHttpResponse
    )? = null
) : DialogueRefiner {
    constructor() : this(executeHttpOverride = null, executeStreamOverride = null)

    internal enum class ThinkingSetting {
        NONE,
        BUDGET_ZERO,
        LEVEL_MINIMAL,
        LEVEL_LOW
    }

    companion object {
        private const val TAG = "AITranslator"
        private const val DAILY_429_COOLDOWN_MS = 3_600_000L
        private const val UNAVAILABLE_MODEL_TTL_MS = 600_000L
        internal const val FAST_MODEL_READ_TIMEOUT_SECONDS = 6L
        internal const val EXTENDED_MODEL_READ_TIMEOUT_SECONDS = 15L
        private val GEMINI_LINE_REGEX = Regex("^\\s*\\[(\\d+)]\\s*(.+)$")

        internal fun readTimeoutSecondsFor(modelId: String): Long =
            when (GeminiModelFetcher.recommendModel(modelId)) {
                GeminiModelRecommendation.BEST_FOR_SUBTITLES -> FAST_MODEL_READ_TIMEOUT_SECONDS
                else -> EXTENDED_MODEL_READ_TIMEOUT_SECONDS
            }

        internal fun supportsZeroThinkingBudget(modelId: String): Boolean {
            val lower = modelId.lowercase(Locale.ROOT)
            if (!lower.contains("flash")) return false
            val (major, minor) = GeminiModelFetcher.parseGeminiVersion(lower)
            return major > 2 || (major == 2 && minor >= 5)
        }

        internal fun thinkingSettingFor(modelId: String): ThinkingSetting {
            val lower = modelId.lowercase(Locale.ROOT).trim()
            val (major, minor) = GeminiModelFetcher.parseGeminiVersion(lower)
            if (major == 2 && minor >= 5 && lower.contains("flash")) {
                return ThinkingSetting.BUDGET_ZERO
            }
            if (
                lower.contains("flash-lite") ||
                lower.startsWith("gemini-3-flash") ||
                lower.startsWith("gemini-3.6-flash")
            ) {
                return ThinkingSetting.LEVEL_MINIMAL
            }
            if (major >= 3 || lower.endsWith("-latest") || lower.contains("helium")) {
                return ThinkingSetting.LEVEL_LOW
            }
            return ThinkingSetting.NONE
        }

        internal fun supportsTemperatureParam(modelId: String): Boolean {
            val lower = modelId.lowercase(Locale.ROOT).trim()
            if (lower.endsWith("-latest") || lower.contains("helium")) return false
            val (major, minor) = GeminiModelFetcher.parseGeminiVersion(lower)
            return when {
                major >= 4 -> false
                major == 3 && minor >= 5 -> false
                else -> true
            }
        }

        internal fun buildDialoguePayload(
            context: List<AiContextPair>,
            targets: List<AiTargetItem>,
            sourceLanguage: SourceLanguage = SourceLanguage.ENGLISH,
            movieGenre: MovieGenre = MovieGenre.CASUAL,
            customNote: String = "",
            translationMode: TranslationMode = TranslationMode.AUDIO,
            includeThinkingBudgetZero: Boolean = false,
            thinkingLevel: String? = null,
            includeTemperature: Boolean = true,
            inlineSystemInstruction: Boolean = false,
            includeDraftHints: Boolean = false
        ): JSONObject {
            val sb = StringBuilder()
            val trimmedNote = customNote.trim().take(160)
            if (trimmedNote.isNotEmpty()) {
                sb.appendLine("MOVIE NOTE: $trimmedNote")
            }
            val validContext = context.filter { it.vietnamese.isNotBlank() }
            if (validContext.isNotEmpty()) {
                sb.appendLine("CONTEXT:")
                for ((src, vietnamese) in validContext) {
                    sb.appendLine("- \"$src\" => \"$vietnamese\"")
                }
            }
            val hasDraftHints = includeDraftHints && targets.any { it.currentVietnamese.isNotBlank() }
            sb.appendLine("TARGET:")
            for ((id, src, currentVietnamese) in targets) {
                if (hasDraftHints && currentVietnamese.isNotBlank()) {
                    sb.appendLine("[$id] \"$src\" (draft: \"$currentVietnamese\")")
                } else {
                    sb.appendLine("[$id] \"$src\"")
                }
            }

            val draftGuidance = if (hasDraftHints) {
                "Treat draft only as a rough reference—rewrite it completely if it is literal or wrong due to input errors, without fabricating extra meaning. "
            } else {
                ""
            }
            val systemText =
                "You translate ${sourceLanguage.promptLanguageName} movie dialogue subtitles into natural, vivid Vietnamese subtitles. " +
                    "${movieGenre.promptGuidance} " +
                    "Keep Vietnamese pronouns and character names strictly consistent across speakers using CONTEXT and MOVIE NOTE. " +
                    "Translate idioms, slang, and exclamations by natural meaning rather than word-for-word. " +
                    "Keep each subtitle concise and easy to read in 2-3 seconds; preserve leading '- ' ONLY if the TARGET source text starts with '- ', otherwise do not add '- '. " +
                    "${translationMode.inputCorrectionGuidance} " +
                    draftGuidance +
                    "Output ONLY '[id] vietnamese_line' for each TARGET item, one per line, no quotes or extra commentary."

            val userText = if (inlineSystemInstruction) {
                "$systemText\n\n${sb.toString().trim()}"
            } else {
                sb.toString().trim()
            }

            return JSONObject().apply {
                if (!inlineSystemInstruction) {
                    put("systemInstruction", JSONObject().apply {
                        put("parts", JSONArray().put(JSONObject().put("text", systemText)))
                    })
                }
                put("contents", JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("parts", JSONArray().put(JSONObject().put("text", userText)))
                }))
                put("generationConfig", JSONObject().apply {
                    if (includeTemperature) {
                        put("temperature", 0.25)
                    }
                    put("maxOutputTokens", maxOf(512, targets.size * 128).coerceAtMost(1024))
                    if (thinkingLevel != null) {
                        put("thinkingConfig", JSONObject().apply {
                            put("thinkingLevel", thinkingLevel)
                        })
                    } else if (includeThinkingBudgetZero) {
                        put("thinkingConfig", JSONObject().apply {
                            put("thinkingBudget", 0)
                        })
                    }
                })
            }
        }

        internal fun extractCandidateText(responseJson: String): String {
            return try {
                val root = JSONObject(responseJson)
                val candidates = root.optJSONArray("candidates") ?: return ""
                if (candidates.length() == 0) return ""
                val parts = candidates.getJSONObject(0)
                    .optJSONObject("content")
                    ?.optJSONArray("parts") ?: return ""
                if (parts.length() == 0) return ""
                buildString {
                    for (i in 0 until parts.length()) {
                        val part = parts.optJSONObject(i) ?: continue
                        if (part.optBoolean("thought", false)) continue
                        append(part.optString("text", ""))
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Parse Gemini JSON error: ${e.message}")
                ""
            }
        }

        internal fun parseBatchOutput(
            responseJson: String,
            targets: List<AiTargetItem>,
            sourceLanguage: SourceLanguage = SourceLanguage.ENGLISH,
            includeTechRules: Boolean = true,
            movieGenre: MovieGenre? = null
        ): Map<Int, String> {
            val rawText = extractCandidateText(responseJson)
            return parseBatchRawText(rawText, targets, sourceLanguage, includeTechRules, movieGenre)
        }

        internal fun parseBatchRawText(
            rawText: String,
            targets: List<AiTargetItem>,
            sourceLanguage: SourceLanguage = SourceLanguage.ENGLISH,
            includeTechRules: Boolean = true,
            movieGenre: MovieGenre? = null
        ): Map<Int, String> {
            if (rawText.isBlank() || targets.isEmpty()) return emptyMap()
            val out = mutableMapOf<Int, String>()
            val targetMap = targets.associateBy { it.id }
            for (rawLine in rawText.lines()) {
                val m = GEMINI_LINE_REGEX.find(rawLine.trim()) ?: continue
                val id = m.groupValues[1].toIntOrNull() ?: continue
                val target = targetMap[id] ?: continue
                var translated = m.groupValues[2].trim()
                if (translated.startsWith("\"") && translated.endsWith("\"") && translated.length > 2) {
                    translated = translated.substring(1, translated.length - 1).trim()
                }
                if (!target.sourceText.trimStart().startsWith("-") && translated.startsWith("- ")) {
                    translated = translated.removePrefix("- ").trim()
                }
                val polished = if (sourceLanguage == SourceLanguage.ENGLISH) {
                    TechGlossary.postprocessTranslation(
                        source = target.sourceText,
                        translated = translated,
                        includeTechRules = includeTechRules,
                        genre = movieGenre
                    )
                } else {
                    translated
                }
                if (GoogleHttpTranslator.isValidVietnamese(target.sourceText, polished)) {
                    out[id] = polished
                }
            }
            return out
        }
    }

    private val fastClient: OkHttpClient = SharedHttpClient.base.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(FAST_MODEL_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val extendedClient: OkHttpClient = SharedHttpClient.base.newBuilder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(EXTENDED_MODEL_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private fun clientForModel(modelId: String): OkHttpClient =
        if (readTimeoutSecondsFor(modelId) <= FAST_MODEL_READ_TIMEOUT_SECONDS) {
            fastClient
        } else {
            extendedClient
        }

    private suspend inline fun <T> executeCancellableCall(
        call: Call,
        block: (Response) -> T
    ): T {
        val job = coroutineContext[Job]
        val handle = job?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                call.cancel()
            }
        }
        return try {
            call.execute().use(block)
        } catch (e: IOException) {
            if (job?.isCancelled == true) {
                throw CancellationException("Gemini HTTP call cancelled", e)
            }
            throw e
        } finally {
            handle?.dispose()
        }
    }

    private val keyAuthCooldownUntil = ConcurrentHashMap<String, Long>()
    private val keyModelCooldownUntil = ConcurrentHashMap<String, Long>()
    private val unavailableModelUntil = ConcurrentHashMap<String, Long>()
    private val keyRotationCursor = AtomicInteger(0)

    private val callMutex = Mutex()

    private fun isModelTemporarilyUnavailable(modelId: String, now: Long = System.currentTimeMillis()): Boolean {
        val until = unavailableModelUntil[modelId] ?: return false
        if (until <= now) {
            unavailableModelUntil.remove(modelId, until)
            return false
        }
        return true
    }

    private fun candidateModelsFor(primaryModel: String, now: Long = System.currentTimeMillis()): List<String> = listOf(
        primaryModel.trim().ifEmpty { SettingsRepository.DEFAULT_GEMINI_MODEL },
        "gemini-3.1-flash-lite",
        "gemini-flash-lite-latest",
        "gemini-3.5-flash-lite"
    ).distinct().filterNot { isModelTemporarilyUnavailable(it, now) }

    override fun resetSession() {
        unavailableModelUntil.clear()
        keyAuthCooldownUntil.clear()
    }

    private fun cooldownUntilFor(fp: String, modelId: String): Long = maxOf(
        keyAuthCooldownUntil[fp] ?: 0L,
        keyModelCooldownUntil["$fp|$modelId"] ?: 0L
    )

    fun canAttemptNow(): Boolean {
        SettingsRepository.refreshQuotaDateIfNeeded()
        val settings = SettingsRepository.settings.value
        if (!settings.aiRefineEnabled) return false
        val now = System.currentTimeMillis()
        val keys = settings.effectiveGeminiApiKeys
        if (keys.isEmpty()) return false
        val models = candidateModelsFor(settings.geminiModel)
        if (models.isEmpty()) return false
        return models.any { modelId ->
            keys.any { key ->
                val fp = SettingsRepository.keyFingerprint(key)
                cooldownUntilFor(fp, modelId) <= now
            }
        }
    }

    override fun cooldownRemainingMs(): Long {
        SettingsRepository.refreshQuotaDateIfNeeded()
        val now = System.currentTimeMillis()
        val settings = SettingsRepository.settings.value
        val keys = settings.effectiveGeminiApiKeys
        val models = candidateModelsFor(settings.geminiModel)
        if (keys.isEmpty() || models.isEmpty()) return 0L

        var minPairCooldown = Long.MAX_VALUE
        for (modelId in models) {
            for (key in keys) {
                val fp = SettingsRepository.keyFingerprint(key)
                val wait = (cooldownUntilFor(fp, modelId) - now).coerceAtLeast(0L)
                if (wait < minPairCooldown) minPairCooldown = wait
                if (minPairCooldown == 0L) break
            }
            if (minPairCooldown == 0L) break
        }
        return if (minPairCooldown == Long.MAX_VALUE) 0L else minPairCooldown
    }

    private suspend fun executeGenerateContent(
        apiKey: String,
        modelId: String,
        payloadJson: String
    ): GeminiHttpResponse {
        executeHttpOverride?.let { return it(apiKey, modelId, payloadJson) }
        val requestBody = payloadJson.toRequestBody("application/json; charset=utf-8".toMediaType())
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent"
        val request = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(requestBody)
            .build()

        val call = clientForModel(modelId).newCall(request)
        return executeCancellableCall(call) { response ->
            GeminiHttpResponse(
                code = response.code,
                body = response.body.string(),
                retryAfterHeader = response.header("Retry-After")
            )
        }
    }

    private suspend fun executeStreamGenerateContent(
        apiKey: String,
        modelId: String,
        payloadJson: String,
        targets: List<AiTargetItem>,
        sourceLanguage: SourceLanguage,
        includeTech: Boolean,
        movieGenre: MovieGenre,
        onPartialResult: suspend (id: Int, translated: String, engineTag: String) -> Unit
    ): GeminiStreamResult {
        val parser = IncrementalIndexedLineParser(
            targets = targets,
            sourceLanguage = sourceLanguage,
            includeTechRules = includeTech,
            movieGenre = movieGenre
        )
        val streamedMap = linkedMapOf<Int, String>()
        val fullText = StringBuilder()

        suspend fun handleDelta(delta: String) {
            if (delta.isEmpty()) return
            fullText.append(delta)
            for ((id, translated) in parser.appendDelta(delta)) {
                streamedMap[id] = translated
                onPartialResult(id, translated, "GEMINI_AI")
            }
        }

        val streamOverride = executeStreamOverride
        if (streamOverride != null) {
            val response = streamOverride(apiKey, modelId, payloadJson) { delta -> handleDelta(delta) }
            if (response.code !in 200..299) {
                return GeminiStreamResult(
                    code = response.code,
                    errorBody = response.body,
                    retryAfterHeader = response.retryAfterHeader
                )
            }
            for ((id, translated) in parser.finish()) {
                streamedMap[id] = translated
                onPartialResult(id, translated, "GEMINI_AI")
            }
            return GeminiStreamResult(
                code = response.code,
                streamedTranslations = streamedMap,
                fullText = fullText.toString()
            )
        }

        val requestBody = payloadJson.toRequestBody("application/json; charset=utf-8".toMediaType())
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$modelId:streamGenerateContent?alt=sse"
        val request = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "text/event-stream")
            .post(requestBody)
            .build()

        val call = clientForModel(modelId).newCall(request)
        return executeCancellableCall(call) { response ->
            val retryAfter = response.header("Retry-After")
            if (response.code !in 200..299) {
                return@executeCancellableCall GeminiStreamResult(
                    code = response.code,
                    errorBody = response.body.string(),
                    retryAfterHeader = retryAfter
                )
            }
            val source = response.body.source()
            while (true) {
                val line = source.readUtf8Line() ?: break
                val trimmed = line.trim()
                if (!trimmed.startsWith("data:")) continue
                val dataPayload = trimmed.removePrefix("data:").trim()
                if (dataPayload.isEmpty() || dataPayload == "[DONE]") continue
                val delta = extractCandidateText(dataPayload)
                handleDelta(delta)
            }
            for ((id, translated) in parser.finish()) {
                streamedMap[id] = translated
                onPartialResult(id, translated, "GEMINI_AI")
            }
            GeminiStreamResult(
                code = response.code,
                retryAfterHeader = retryAfter,
                streamedTranslations = streamedMap,
                fullText = fullText.toString()
            )
        }
    }

    /**
     * Tầng 3 (tinh chỉnh ngữ cảnh hội thoại phim):
     * - Hỗ trợ streaming SSE từng dòng (`:streamGenerateContent?alt=sse`) để cập nhật câu [0] ngay khi sinh xong.
     * - Hỗ trợ nhiều Gemini API Key: tự động chuyển sang key khả dụng kế tiếp khi gặp 429 hoặc 401/403.
     * - Tự fallback khi 404 hoặc khi model từ chối thinkingConfig (400).
     */
    override suspend fun refineDialogueBatch(
        context: List<AiContextPair>,
        targets: List<AiTargetItem>,
        sourceLanguage: SourceLanguage,
        onPartialResult: (suspend (id: Int, translated: String, engineTag: String) -> Unit)?
    ): AiRefineResult = withContext(Dispatchers.IO) {
        if (targets.isEmpty()) return@withContext AiRefineResult.Skipped
        SettingsRepository.refreshQuotaDateIfNeeded()
        val settings = SettingsRepository.settings.value
        if (!settings.aiRefineEnabled) return@withContext AiRefineResult.Skipped

        val allKeys = settings.effectiveGeminiApiKeys
        if (allKeys.isEmpty()) return@withContext AiRefineResult.Skipped

        val primaryModel = settings.geminiModel.trim().ifEmpty { SettingsRepository.DEFAULT_GEMINI_MODEL }
        val candidateModels = candidateModelsFor(primaryModel)
        if (candidateModels.isEmpty()) return@withContext AiRefineResult.Skipped

        val eligibleKeys: List<String> = callMutex.withLock {
            val now = System.currentTimeMillis()
            val ready = allKeys.filter { key ->
                val fp = SettingsRepository.keyFingerprint(key)
                candidateModels.any { modelId -> cooldownUntilFor(fp, modelId) <= now }
            }
            if (ready.isEmpty()) {
                return@withContext AiRefineResult.RateLimited
            }
            if (ready.size > 1) {
                val start = (keyRotationCursor.getAndIncrement() and Int.MAX_VALUE) % ready.size
                List(ready.size) { idx -> ready[(start + idx) % ready.size] }
            } else {
                ready
            }
        }

        val includeTech = settings.useTechGlossary
        val movieGenre = settings.movieGenre
        val useStreaming = onPartialResult != null && (executeStreamOverride != null || executeHttpOverride == null)
        var primaryModelNotFound = false
        var sawRateLimit = false
        var sawAuthFailure = false

        modelLoop@ for (modelId in candidateModels) {
            if (isModelTemporarilyUnavailable(modelId)) continue@modelLoop

            keyLoop@ for (apiKey in eligibleKeys) {
                val fp = SettingsRepository.keyFingerprint(apiKey)
                val now = System.currentTimeMillis()
                if (cooldownUntilFor(fp, modelId) > now) continue@keyLoop
                val masked = SettingsRepository.maskApiKey(apiKey)

                var thinkingSetting = thinkingSettingFor(modelId)
                var includeTemp = supportsTemperatureParam(modelId)
                var inlineSystem = false
                var attempts = 0
                while (attempts < 2) {
                    attempts++
                    val hasOptionalParams = thinkingSetting != ThinkingSetting.NONE || includeTemp || !inlineSystem
                    val payloadJson = buildDialoguePayload(
                        context = context,
                        targets = targets,
                        sourceLanguage = sourceLanguage,
                        movieGenre = movieGenre,
                        customNote = settings.movieContextNote,
                        translationMode = settings.translationMode,
                        includeThinkingBudgetZero = thinkingSetting == ThinkingSetting.BUDGET_ZERO,
                        thinkingLevel = when (thinkingSetting) {
                            ThinkingSetting.LEVEL_MINIMAL -> "minimal"
                            ThinkingSetting.LEVEL_LOW -> "low"
                            else -> null
                        },
                        includeTemperature = includeTemp,
                        inlineSystemInstruction = inlineSystem
                    ).toString()

                    try {
                        val responseCode: Int
                        val bodyStr: String
                        val retryAfterHeader: String?
                        var streamedTranslations: Map<Int, String> = emptyMap()
                        var streamedFullText = ""

                        if (useStreaming) {
                            val streamRes = executeStreamGenerateContent(
                                apiKey = apiKey,
                                modelId = modelId,
                                payloadJson = payloadJson,
                                targets = targets,
                                sourceLanguage = sourceLanguage,
                                includeTech = includeTech,
                                movieGenre = movieGenre,
                                onPartialResult = onPartialResult
                            )
                            responseCode = streamRes.code
                            bodyStr = streamRes.errorBody
                            retryAfterHeader = streamRes.retryAfterHeader
                            streamedTranslations = streamRes.streamedTranslations
                            streamedFullText = streamRes.fullText
                        } else {
                            val response = executeGenerateContent(apiKey, modelId, payloadJson)
                            responseCode = response.code
                            bodyStr = response.body
                            retryAfterHeader = response.retryAfterHeader
                        }

                        when (responseCode) {
                            400 -> {
                                if (GeminiQuotaChecker.isInvalidApiKeyBody(bodyStr)) {
                                    keyAuthCooldownUntil[fp] = System.currentTimeMillis() + 300_000L
                                    sawAuthFailure = true
                                    Log.w(TAG, "Gemini API key không hợp lệ (400) trên key $masked -> thử key tiếp theo nếu có")
                                    continue@keyLoop
                                }
                                if (hasOptionalParams && attempts == 1) {
                                    thinkingSetting = ThinkingSetting.NONE
                                    includeTemp = false
                                    inlineSystem = true
                                } else {
                                    Log.w(TAG, "Gemini HTTP 400 ($modelId): ${bodyStr.take(150)}")
                                    return@withContext AiRefineResult.TransientFailure
                                }
                            }
                            404 -> {
                                Log.w(TAG, "Gemini model '$modelId' không tồn tại (404), tạm bỏ qua 10 phút và thử model fallback...")
                                unavailableModelUntil[modelId] = System.currentTimeMillis() + UNAVAILABLE_MODEL_TTL_MS
                                if (modelId == primaryModel) primaryModelNotFound = true
                                continue@modelLoop
                            }
                            429 -> {
                                val parsedRetryMs = GeminiQuotaChecker.parseRetryAfterSeconds(
                                    retryAfterHeader,
                                    bodyStr
                                )?.times(1_000L)
                                val isDailyLimit = GeminiQuotaChecker.isDailyRateLimitBody(bodyStr)
                                val retryMs = if (isDailyLimit) {
                                    maxOf(parsedRetryMs ?: 0L, DAILY_429_COOLDOWN_MS)
                                } else {
                                    parsedRetryMs?.coerceIn(15_000L, 600_000L) ?: 120_000L
                                }
                                keyModelCooldownUntil["$fp|$modelId"] = System.currentTimeMillis() + retryMs
                                sawRateLimit = true
                                val reason = if (isDailyLimit) "hết hạn mức ngày (RPD)" else "rate limit (RPM/TPM)"
                                Log.w(TAG, "Gemini 429 ($reason) trên key $masked ($modelId) -> nghỉ ${retryMs / 1000}s, thử key/model tiếp theo")
                                continue@keyLoop
                            }
                            401, 403 -> {
                                keyAuthCooldownUntil[fp] = System.currentTimeMillis() + 300_000L
                                sawAuthFailure = true
                                Log.w(TAG, "Gemini auth error ($responseCode) trên key $masked -> thử key tiếp theo nếu có")
                                continue@keyLoop
                            }
                            503 -> {
                                Log.w(TAG, "Gemini 503 quá tải trên $modelId -> xoay sang model dự phòng kế tiếp")
                                continue@modelLoop
                            }
                            in 500..599 -> {
                                Log.w(TAG, "Gemini server error ($responseCode): ${bodyStr.take(150)}")
                                return@withContext AiRefineResult.TransientFailure
                            }
                            else -> {
                                if (responseCode !in 200..299) {
                                    Log.w(TAG, "Gemini HTTP $responseCode: ${bodyStr.take(150)}")
                                    return@withContext AiRefineResult.TransientFailure
                                }
                                SettingsRepository.tryConsumeAiDailyQuotaForKey(apiKey)
                                if (primaryModelNotFound && modelId != settings.geminiModel) {
                                    SettingsRepository.update { it.copy(geminiModel = modelId) }
                                }
                                val parsed = if (useStreaming) {
                                    if (streamedTranslations.size >= targets.size) {
                                        streamedTranslations
                                    } else {
                                        val fallbackParsed = LocalLlmOutputParser.parse(
                                            rawOutput = streamedFullText,
                                            targets = targets,
                                            sourceLanguage = sourceLanguage,
                                            includeTechRules = includeTech,
                                            movieGenre = movieGenre
                                        )
                                        LinkedHashMap<Int, String>().apply {
                                            putAll(fallbackParsed)
                                            putAll(streamedTranslations)
                                        }
                                    }
                                } else {
                                    val strictParsed = parseBatchOutput(bodyStr, targets, sourceLanguage, includeTech, movieGenre)
                                    if (strictParsed.size >= targets.size) {
                                        strictParsed
                                    } else {
                                        val fallbackParsed = LocalLlmOutputParser.parse(
                                            rawOutput = extractCandidateText(bodyStr),
                                            targets = targets,
                                            sourceLanguage = sourceLanguage,
                                            includeTechRules = includeTech,
                                            movieGenre = movieGenre
                                        )
                                        LinkedHashMap<Int, String>().apply {
                                            putAll(fallbackParsed)
                                            putAll(strictParsed)
                                        }
                                    }
                                }
                                return@withContext if (parsed.isNotEmpty()) {
                                    AiRefineResult.Success(
                                        translations = parsed,
                                        modelDetail = "$modelId ($masked)"
                                    )
                                } else {
                                    AiRefineResult.TransientFailure
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Gemini dialogue refine failed ($modelId): ${e.message}")
                        return@withContext AiRefineResult.TransientFailure
                    }
                }
            }
        }

        when {
            sawRateLimit -> AiRefineResult.RateLimited
            sawAuthFailure -> AiRefineResult.Skipped
            else -> AiRefineResult.TransientFailure
        }
    }
}
