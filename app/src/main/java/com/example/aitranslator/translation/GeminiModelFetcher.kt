package com.example.aitranslator.translation

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

internal object SharedHttpClient {
    val base: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()
}

data class GeminiModelInfo(
    val id: String
)

enum class GeminiModelRecommendation(
    val badge: String,
    val description: String,
    val sortRank: Int,
    val isRecommended: Boolean = false
) {
    BEST_FOR_SUBTITLES(
        badge = "Khuyên dùng",
        description = "Nhanh (~0.7–1.9s), tiết kiệm quota — tối ưu cho phụ đề phim",
        sortRank = 0,
        isRecommended = true
    ),
    BALANCED(
        badge = "Cân bằng",
        description = "Hiểu ngữ cảnh thoại tốt hơn, nhưng độ trễ cao hơn Flash-Lite",
        sortRank = 1
    ),
    PREVIEW(
        badge = "Thử nghiệm",
        description = "Bản preview/exp — có thể thay đổi quota hoặc kém ổn định",
        sortRank = 2
    ),
    HIGH_ACCURACY(
        badge = "Dịch sâu",
        description = "Model suy luận nặng (Pro / Gemini 4), chậm hoặc dễ gặp 429 cho phụ đề live",
        sortRank = 3
    ),
    LEGACY(
        badge = "Đời cũ",
        description = "Model cũ — Google hạn chế truy cập 2.5 (dễ báo 404), nên dùng 3.1/3.5 Flash-Lite",
        sortRank = 4
    )
}

object GeminiModelFetcher {
    private const val TAG = "GeminiModelFetcher"
    private const val MODELS_URL = "https://generativelanguage.googleapis.com/v1beta/models?pageSize=100"
    private const val MAX_MODEL_PAGES = 5

    private val versionRegex = Regex("gemini-(\\d+)(?:\\.(\\d+))?")
    private val excludedKeywords = listOf(
        "embedding", "aqa", "imagen", "veo", "tts", "audio",
        "image", "robotics", "computer-use", "deep-research", "bisociate",
        "nano-banana", "omni", "transcribe", "customtools"
    )

    /**
     * Danh sách các model text Gemini / Gemma 4 đã được kiểm tra & đánh giá thực tế từ API.
     * Bất kỳ model mới nào Google phát hành thêm về sau sẽ tự động được gắn nhãn "NEW".
     */
    internal val KNOWN_EVALUATED_MODELS: Set<String> = setOf(
        "gemini-flash-latest",
        "gemini-flash-lite-latest",
        "gemini-pro-latest",
        "gemini-2.0-flash",
        "gemini-2.0-flash-lite",
        "gemini-2.5-pro",
        "gemini-2.5-flash",
        "gemini-2.5-flash-lite",
        "gemini-3-flash-preview",
        "gemini-3.1-pro-preview",
        "gemini-3.1-flash-lite-preview",
        "gemini-3.1-flash-lite",
        "gemini-3.5-flash",
        "gemini-3.5-flash-lite",
        "gemini-3.6-flash",
        "gemini-3.7-flash",
        "gemini-3.8-flash",
        "gemini-4-argon",
        "gemini-4-carbon",
        "gemini-4-hydrogen",
        "gemini-4-neon",
        "gemini-helium",
        "gemini-4-helium"
    )

    private val client: OkHttpClient = SharedHttpClient.base.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    suspend fun fetchAvailableModels(apiKeys: List<String>): Result<List<GeminiModelInfo>> {
        val cleanKeys = apiKeys.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleanKeys.isEmpty()) {
            return Result.failure(IllegalArgumentException("Chưa nhập Gemini API Key"))
        }
        var lastError: Throwable? = null
        for (key in cleanKeys) {
            val result = fetchAvailableModels(key)
            if (result.isSuccess) return result
            lastError = result.exceptionOrNull()
        }
        return Result.failure(lastError ?: IllegalStateException("Không thể tải danh sách model"))
    }

    suspend fun fetchAvailableModels(apiKey: String): Result<List<GeminiModelInfo>> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Chưa nhập Gemini API Key"))
        }

        try {
            val allModels = mutableListOf<GeminiModelInfo>()
            var pageToken: String? = null
            var pagesFetched = 0

            while (pagesFetched < MAX_MODEL_PAGES) {
                currentCoroutineContext().ensureActive()
                pagesFetched++
                val url = if (pageToken.isNullOrBlank()) {
                    MODELS_URL
                } else {
                    "$MODELS_URL&pageToken=${java.net.URLEncoder.encode(pageToken, "UTF-8")}"
                }
                val request = Request.Builder()
                    .url(url)
                    .addHeader("x-goog-api-key", cleanKey)
                    .get()
                    .build()

                val call = client.newCall(request)
                val job = currentCoroutineContext()[Job]
                val cancelHandle = job?.invokeOnCompletion { cause ->
                    if (cause is CancellationException) {
                        call.cancel()
                    }
                }
                try {
                    call.execute().use { response ->
                        val body = response.body.string()
                        if (!response.isSuccessful) {
                            val msg = "HTTP ${response.code}: ${extractErrorMessage(body)}"
                            Log.w(TAG, "Fetch models failed: $msg")
                            if (allModels.isNotEmpty()) {
                                return@withContext Result.success(sortAndDedupeModels(allModels))
                            }
                            return@withContext Result.failure(IllegalStateException(msg))
                        }
                        val (pageModels, nextToken) = parseModelsPage(body)
                        allModels.addAll(pageModels)
                        pageToken = nextToken
                    }
                } catch (e: IOException) {
                    if (job?.isCancelled == true) {
                        throw CancellationException("Fetch Gemini models cancelled", e)
                    }
                    throw e
                } finally {
                    cancelHandle?.dispose()
                }

                if (pageToken.isNullOrBlank()) break
            }

            val sorted = sortAndDedupeModels(allModels)
            if (sorted.isEmpty()) {
                return@withContext Result.failure(IllegalStateException("Không tìm thấy model Gemini/Gemma phù hợp"))
            }
            Result.success(sorted)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Fetch models error: ${e.message}")
            Result.failure(e)
        }
    }

    internal fun parseModelsPage(responseJson: String): Pair<List<GeminiModelInfo>, String?> {
        val out = mutableListOf<GeminiModelInfo>()
        try {
            val root = JSONObject(responseJson)
            val nextPageToken = root.optString("nextPageToken", "").trim().takeIf { it.isNotEmpty() }
            val models = root.optJSONArray("models") ?: return emptyList<GeminiModelInfo>() to nextPageToken
            for (i in 0 until models.length()) {
                val obj = models.optJSONObject(i) ?: continue
                val fullName = obj.optString("name", "").trim()
                if (fullName.isEmpty()) continue
                val id = fullName.removePrefix("models/")
                val lowerId = id.lowercase(Locale.ROOT)
                if (!lowerId.startsWith("gemini-")) continue
                if (excludedKeywords.any { lowerId.contains(it) }) continue

                val methods = obj.optJSONArray("supportedGenerationMethods") ?: continue
                var supportsGenerate = false
                for (m in 0 until methods.length()) {
                    if (methods.optString(m) == "generateContent") {
                        supportsGenerate = true
                        break
                    }
                }
                if (!supportsGenerate) continue

                out.add(GeminiModelInfo(id = id))
            }
            return out to nextPageToken
        } catch (e: Exception) {
            Log.w(TAG, "Parse models JSON failed: ${e.message}")
            return emptyList<GeminiModelInfo>() to null
        }
    }

    internal fun parseGeminiModelsJson(responseJson: String): List<GeminiModelInfo> {
        val (models, _) = parseModelsPage(responseJson)
        return sortAndDedupeModels(models)
    }

    private fun sortAndDedupeModels(models: List<GeminiModelInfo>): List<GeminiModelInfo> {
        return models
            .distinctBy { it.id }
            .sortedWith(
                compareBy<GeminiModelInfo>(
                    { recommendModel(it.id).sortRank },
                    { if (isNewModel(it.id)) 0 else 1 },
                    { -effectiveVersionSortKey(it.id).first },
                    { -effectiveVersionSortKey(it.id).second },
                    { modelFamilyRank(it.id) },
                    { stabilityRank(it.id) },
                    { it.id }
                )
            )
    }

    internal fun parseGeminiVersion(id: String): Pair<Int, Int> {
        val match = versionRegex.find(id.lowercase(Locale.ROOT)) ?: return 0 to 0
        val major = match.groupValues[1].toIntOrNull() ?: 0
        val minor = match.groupValues.getOrNull(2)?.toIntOrNull() ?: 0
        return major to minor
    }

    private fun effectiveVersionSortKey(id: String): Pair<Int, Int> {
        val lower = id.lowercase(Locale.ROOT)
        val parsed = parseGeminiVersion(lower)
        if (parsed.first > 0) return parsed
        return if (lower.endsWith("-latest")) 3 to 0 else 0 to 0
    }

    fun isNewModel(modelId: String): Boolean {
        val lower = modelId.lowercase(Locale.ROOT).trim()
        return lower.isNotEmpty() && lower !in KNOWN_EVALUATED_MODELS
    }

    fun recommendModel(modelId: String): GeminiModelRecommendation {
        val lower = modelId.lowercase(Locale.ROOT).trim()
        if (lower.contains("preview") || lower.contains("exp")) {
            return GeminiModelRecommendation.PREVIEW
        }
        if (lower == "gemini-flash-lite-latest") {
            return GeminiModelRecommendation.BEST_FOR_SUBTITLES
        }
        if (lower == "gemini-flash-latest") {
            return GeminiModelRecommendation.BALANCED
        }
        if (lower == "gemini-pro-latest") {
            return GeminiModelRecommendation.HIGH_ACCURACY
        }

        val (major, _) = parseGeminiVersion(lower)
        if (major in 1..2) {
            return GeminiModelRecommendation.LEGACY
        }

        return when {
            lower.contains("flash-lite") -> GeminiModelRecommendation.BEST_FOR_SUBTITLES
            lower.contains("flash") -> GeminiModelRecommendation.BALANCED
            lower.contains("pro") ||
                lower.contains("carbon") ||
                lower.contains("argon") ||
                lower.contains("neon") -> GeminiModelRecommendation.HIGH_ACCURACY
            lower.contains("hydrogen") || lower.contains("helium") -> GeminiModelRecommendation.BALANCED
            else -> GeminiModelRecommendation.BALANCED
        }
    }

    fun modelHintText(modelId: String): String {
        val lower = modelId.lowercase(Locale.ROOT).trim()
        return when (lower) {
            "gemini-3.1-flash-lite" ->
                "Nhanh nhất (~0.7s đo thực tế), ổn định — tối ưu số 1 cho phụ đề phim"
            "gemini-3.5-flash-lite" ->
                "Đời mới nhất dòng Flash-Lite (~1.8s), dịch khẩu ngữ rất tự nhiên"
            "gemini-flash-lite-latest" ->
                "Tự động trỏ sang Flash-Lite mới nhất (~1.9s), không cần đổi tay"
            "gemini-3.6-flash", "gemini-3.7-flash", "gemini-3.8-flash", "gemini-flash-latest" ->
                "Hiểu ngữ cảnh sâu nhưng phản hồi chậm hơn Flash-Lite, hợp câu dài"
            "gemini-4-hydrogen", "gemini-4-helium", "gemini-helium" ->
                "Dòng Gemini 4 đa dụng, suy luận tốt nhưng chậm (~10–15s) cho phụ đề live"
            "gemini-4-carbon", "gemini-4-argon", "gemini-4-neon" ->
                "Model suy luận chuyên sâu, độ trễ cao / hạn mức chặt — không tối ưu cho phụ đề"
            else -> {
                if (isNewModel(lower)) {
                    "Model mới phát hành trên Gemini API — chưa qua đo tốc độ phụ đề"
                } else {
                    recommendModel(lower).description
                }
            }
        }
    }

    fun pickBestSubtitleModel(modelIds: List<String>): String? {
        val normalized = modelIds.map { it.trim() }.filter { it.isNotEmpty() }
        // Ưu tiên bản đã đo nhanh & ổn định nhất cho phụ đề phim
        for (preferred in listOf("gemini-3.1-flash-lite", "gemini-3.5-flash-lite", "gemini-flash-lite-latest")) {
            val match = normalized.firstOrNull { it.equals(preferred, ignoreCase = true) }
            if (match != null) return match
        }
        return normalized.firstOrNull { recommendModel(it).isRecommended }
            ?: normalized.firstOrNull { recommendModel(it) == GeminiModelRecommendation.BALANCED }
            ?: normalized.firstOrNull()
    }

    private fun modelFamilyRank(id: String): Int {
        val lower = id.lowercase(Locale.ROOT)
        return when {
            lower.contains("flash-lite") -> 0
            lower.contains("flash") -> 1
            lower.contains("pro") || lower.contains("carbon") || lower.contains("argon") || lower.contains("neon") -> 3
            else -> 2
        }
    }

    private fun stabilityRank(id: String): Int {
        val lower = id.lowercase(Locale.ROOT)
        return when {
            lower.contains("exp") -> 2
            lower.contains("preview") -> 1
            else -> 0
        }
    }

    private fun extractErrorMessage(body: String): String {
        return try {
            val root = JSONObject(body)
            root.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() } ?: body.take(120)
        } catch (_: Exception) {
            body.take(120)
        }
    }
}
