package com.example.aitranslator.translation

import android.util.Log
import com.example.aitranslator.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

enum class GeminiKeyProbeStatus {
    AVAILABLE,
    RATE_LIMITED,
    INVALID_KEY,
    MODEL_NOT_FOUND,
    ERROR
}

internal data class GeminiProbeClassification(
    val status: GeminiKeyProbeStatus,
    val retryAfterSeconds: Int?,
    val detailMessage: String
)

data class GeminiKeyQuotaReport(
    val keyFingerprint: String,
    val maskedKey: String,
    val modelId: String,
    val usedToday: Int,
    val dailyLimit: Int,
    val status: GeminiKeyProbeStatus,
    val latencyMs: Long,
    val retryAfterSeconds: Int?,
    val detailMessage: String
) {
    val remainingToday: Int
        get() = (dailyLimit - usedToday).coerceAtLeast(0)
}

object GeminiQuotaChecker {
    private const val TAG = "GeminiQuotaChecker"
    const val AI_STUDIO_RATE_LIMITS_URL = "https://aistudio.google.com/rate-limit"

    private val RETRY_DELAY_JSON_REGEX = Regex("\"retryDelay\"\\s*:\\s*\"(\\d+(?:\\.\\d+)?)s\"")
    private val RETRY_IN_TEXT_REGEX = Regex("(?i)retry\\s+in\\s+(\\d+(?:\\.\\d+)?)s")

    private val client = SharedHttpClient.base.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    /**
     * Phát hiện lỗi 429 do hết hạn mức ngày (RPD) thay vì giới hạn tốc độ theo phút (RPM/TPM).
     */
    internal fun isDailyRateLimitBody(responseBody: String): Boolean {
        val lower = responseBody.lowercase(Locale.ROOT)
        return lower.contains("perday") ||
            lower.contains("rpd") ||
            lower.contains("daily")
    }
    /**
     * Google thường trả HTTP 400 (không chỉ 401/403) với "API_KEY_INVALID" khi key sai/hết hạn.
     */
    internal fun isInvalidApiKeyBody(responseBody: String): Boolean {
        val lower = responseBody.lowercase(Locale.ROOT)
        return lower.contains("api_key_invalid") ||
            lower.contains("api key not valid") ||
            lower.contains("api key expired") ||
            lower.contains("api_key_expired")
    }

    internal fun parseRetryAfterSeconds(headerValue: String?, responseBody: String): Int? {
        headerValue?.trim()?.toDoubleOrNull()?.let { sec ->
            if (sec > 0.0) return ceil(sec).toInt()
        }
        RETRY_DELAY_JSON_REGEX.find(responseBody)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { sec ->
            if (sec > 0.0) return ceil(sec).toInt()
        }
        RETRY_IN_TEXT_REGEX.find(responseBody)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { sec ->
            if (sec > 0.0) return ceil(sec).toInt()
        }
        return null
    }

    internal fun classifyProbeResponse(
        httpCode: Int,
        responseBody: String,
        retryAfterHeader: String?,
        modelId: String
    ): GeminiProbeClassification {
        val errorMsg = extractErrorMessage(responseBody)
        val retrySec = parseRetryAfterSeconds(retryAfterHeader, responseBody)
        return when (httpCode) {
            in 200..299 -> GeminiProbeClassification(
                status = GeminiKeyProbeStatus.AVAILABLE,
                retryAfterSeconds = null,
                detailMessage = "Còn hạn mức trên Google ($modelId)"
            )
            429 -> {
                val isDaily = isDailyRateLimitBody(responseBody)
                val retrySuffix = if (retrySec != null) " (thử lại sau ~${retrySec}s)" else ""
                val msg = if (isDaily) {
                    "Đã hết hạn mức ngày (RPD) trên Google$retrySuffix"
                } else {
                    "Đang chạm giới hạn tốc độ (429 RPM/TPM)$retrySuffix"
                }
                GeminiProbeClassification(
                    status = GeminiKeyProbeStatus.RATE_LIMITED,
                    retryAfterSeconds = retrySec,
                    detailMessage = msg
                )
            }
            401, 403 -> GeminiProbeClassification(
                status = GeminiKeyProbeStatus.INVALID_KEY,
                retryAfterSeconds = null,
                detailMessage = "Key không hợp lệ hoặc bị từ chối (HTTP $httpCode)"
            )
            400 -> if (isInvalidApiKeyBody(responseBody)) {
                GeminiProbeClassification(
                    status = GeminiKeyProbeStatus.INVALID_KEY,
                    retryAfterSeconds = null,
                    detailMessage = "Key không hợp lệ hoặc đã hết hạn (HTTP 400)"
                )
            } else {
                GeminiProbeClassification(
                    status = GeminiKeyProbeStatus.ERROR,
                    retryAfterSeconds = null,
                    detailMessage = "HTTP 400: ${errorMsg.take(100)}"
                )
            }
            404 -> GeminiProbeClassification(
                status = GeminiKeyProbeStatus.MODEL_NOT_FOUND,
                retryAfterSeconds = null,
                detailMessage = "Model $modelId không khả dụng (404)"
            )
            else -> GeminiProbeClassification(
                status = GeminiKeyProbeStatus.ERROR,
                retryAfterSeconds = retrySec,
                detailMessage = "HTTP $httpCode: ${errorMsg.take(100)}"
            )
        }
    }

    private fun buildProbePayload(thinkingSetting: GeminiRefiner.ThinkingSetting): String {
        return JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", JSONArray().put(JSONObject().put("text", "OK")))
            }))
            put("generationConfig", JSONObject().apply {
                put("maxOutputTokens", 8)
                when (thinkingSetting) {
                    GeminiRefiner.ThinkingSetting.BUDGET_ZERO -> {
                        put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                    }
                    GeminiRefiner.ThinkingSetting.LEVEL_MINIMAL -> {
                        put("thinkingConfig", JSONObject().put("thinkingLevel", "minimal"))
                    }
                    GeminiRefiner.ThinkingSetting.LEVEL_LOW -> {
                        put("thinkingConfig", JSONObject().put("thinkingLevel", "low"))
                    }
                    GeminiRefiner.ThinkingSetting.NONE -> Unit
                }
            })
        }.toString()
    }

    suspend fun checkAllKeys(
        apiKeys: List<String>,
        modelId: String
    ): List<GeminiKeyQuotaReport> = withContext(Dispatchers.IO) {
        SettingsRepository.refreshQuotaDateIfNeeded()
        val cleanModel = modelId.trim().ifEmpty { SettingsRepository.DEFAULT_GEMINI_MODEL }
        val keys = apiKeys.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        keys.map { key ->
            currentCoroutineContext().ensureActive()
            probeSingleKey(key, cleanModel)
        }
    }

    private suspend fun probeSingleKey(apiKey: String, modelId: String): GeminiKeyQuotaReport {
        SettingsRepository.refreshQuotaDateIfNeeded()
        val fp = SettingsRepository.keyFingerprint(apiKey)
        val masked = SettingsRepository.maskApiKey(apiKey)
        val startedAt = System.currentTimeMillis()
        var thinkingSetting = GeminiRefiner.thinkingSettingFor(modelId)
        var attempts = 0

        while (attempts < 2) {
            currentCoroutineContext().ensureActive()
            attempts++
            val payload = buildProbePayload(thinkingSetting)
            val requestBody = payload.toRequestBody("application/json; charset=utf-8".toMediaType())
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent"
            val request = Request.Builder()
                .url(url)
                .addHeader("x-goog-api-key", apiKey)
                .addHeader("Content-Type", "application/json")
                .post(requestBody)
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
                    val bodyStr = response.body.string()
                    val retryHeader = response.header("Retry-After")
                    if (
                        response.code == 400 &&
                        !isInvalidApiKeyBody(bodyStr) &&
                        thinkingSetting != GeminiRefiner.ThinkingSetting.NONE &&
                        attempts == 1
                    ) {
                        thinkingSetting = GeminiRefiner.ThinkingSetting.NONE
                        return@use
                    }

                    val latency = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                    val classification = classifyProbeResponse(
                        httpCode = response.code,
                        responseBody = bodyStr,
                        retryAfterHeader = retryHeader,
                        modelId = modelId
                    )
                    if (classification.status == GeminiKeyProbeStatus.AVAILABLE) {
                        SettingsRepository.tryConsumeAiDailyQuotaForKey(apiKey)
                    }
                    val currentSettings = SettingsRepository.settings.value
                    return GeminiKeyQuotaReport(
                        keyFingerprint = fp,
                        maskedKey = masked,
                        modelId = modelId,
                        usedToday = currentSettings.callsTodayForKey(apiKey),
                        dailyLimit = currentSettings.aiDailyLimit,
                        status = classification.status,
                        latencyMs = latency,
                        retryAfterSeconds = classification.retryAfterSeconds,
                        detailMessage = classification.detailMessage
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (job?.isCancelled == true) {
                    throw CancellationException("Gemini quota probe cancelled", e)
                }
                Log.w(TAG, "Probe key failed: ${e.message}")
                val latency = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val currentSettings = SettingsRepository.settings.value
                return GeminiKeyQuotaReport(
                    keyFingerprint = fp,
                    maskedKey = masked,
                    modelId = modelId,
                    usedToday = currentSettings.callsTodayForKey(apiKey),
                    dailyLimit = currentSettings.aiDailyLimit,
                    status = GeminiKeyProbeStatus.ERROR,
                    latencyMs = latency,
                    retryAfterSeconds = null,
                    detailMessage = "Lỗi kết nối: ${e.message ?: "Không xác định"}"
                )
            } catch (e: Exception) {
                Log.w(TAG, "Probe key failed: ${e.message}")
                val latency = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L)
                val currentSettings = SettingsRepository.settings.value
                return GeminiKeyQuotaReport(
                    keyFingerprint = fp,
                    maskedKey = masked,
                    modelId = modelId,
                    usedToday = currentSettings.callsTodayForKey(apiKey),
                    dailyLimit = currentSettings.aiDailyLimit,
                    status = GeminiKeyProbeStatus.ERROR,
                    latencyMs = latency,
                    retryAfterSeconds = null,
                    detailMessage = "Lỗi kết nối: ${e.message ?: "Không xác định"}"
                )
            } finally {
                cancelHandle?.dispose()
            }
        }

        val currentSettings = SettingsRepository.settings.value
        return GeminiKeyQuotaReport(
            keyFingerprint = fp,
            maskedKey = masked,
            modelId = modelId,
            usedToday = currentSettings.callsTodayForKey(apiKey),
            dailyLimit = currentSettings.aiDailyLimit,
            status = GeminiKeyProbeStatus.ERROR,
            latencyMs = (System.currentTimeMillis() - startedAt).coerceAtLeast(1L),
            retryAfterSeconds = null,
            detailMessage = "Không thể kiểm tra model $modelId"
        )
    }

    private fun extractErrorMessage(body: String): String {
        if (body.isBlank()) return ""
        return try {
            val root = JSONObject(body)
            root.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() } ?: body.take(120)
        } catch (_: Exception) {
            body.take(120)
        }
    }
}
