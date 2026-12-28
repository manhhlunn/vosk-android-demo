package com.example.aitranslator.translation

import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.SubtitleSettings
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GeminiMultiKeyAndQuotaTest {

    @Before
    fun setUp() {
        SettingsRepository.resetForTest()
    }

    @After
    fun tearDown() {
        SettingsRepository.resetForTest()
    }

    @Test
    fun `parseRetryAfterSeconds extracts header, retryDelay JSON, and message text`() {
        assertEquals(30, GeminiQuotaChecker.parseRetryAfterSeconds("30", ""))
        assertEquals(
            42,
            GeminiQuotaChecker.parseRetryAfterSeconds(
                null,
                """{"error":{"details":[{"retryDelay":"42s"}]}}"""
            )
        )
        assertEquals(
            16,
            GeminiQuotaChecker.parseRetryAfterSeconds(
                null,
                """{"error":{"details":[{"retryDelay":"15.4s"}]}}"""
            )
        )
        assertEquals(
            29,
            GeminiQuotaChecker.parseRetryAfterSeconds(
                null,
                """{"error":{"message":"Quota exceeded. Please retry in 28.2s."}}"""
            )
        )
        assertEquals(null, GeminiQuotaChecker.parseRetryAfterSeconds(null, "{}"))
    }

    @Test
    fun `classifyProbeResponse distinguishes available, rate limited, invalid key, and 404`() {
        val ok = GeminiQuotaChecker.classifyProbeResponse(200, "{}", null, "gemini-3.1-flash-lite")
        assertEquals(GeminiKeyProbeStatus.AVAILABLE, ok.status)

        val rpd429 = GeminiQuotaChecker.classifyProbeResponse(
            429,
            """{"error":{"message":"GenerateRequestsPerDayPerProjectPerModel exceeded","details":[{"retryDelay":"60s"}]}}""",
            null,
            "gemini-3.1-flash-lite"
        )
        assertEquals(GeminiKeyProbeStatus.RATE_LIMITED, rpd429.status)
        assertEquals(60, rpd429.retryAfterSeconds)
        assertTrue(rpd429.detailMessage.contains("ngày", ignoreCase = true))

        val invalid = GeminiQuotaChecker.classifyProbeResponse(
            403,
            """{"error":{"message":"API key not valid"}}""",
            null,
            "gemini-3.1-flash-lite"
        )
        assertEquals(GeminiKeyProbeStatus.INVALID_KEY, invalid.status)

        val notFound = GeminiQuotaChecker.classifyProbeResponse(
            404,
            """{"error":{"message":"Model not found"}}""",
            null,
            "gemini-old"
        )
        assertEquals(GeminiKeyProbeStatus.MODEL_NOT_FOUND, notFound.status)
    }

    @Test
    fun `GeminiRefiner fails over to second key immediately on 429 without blocking healthy key`() = runTest {
        val key1 = "AIzaKeyOne111111"
        val key2 = "AIzaKeyTwo222222"
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                geminiApiKey = key1,
                geminiApiKeys = listOf(key1, key2),
                geminiModel = "gemini-3.1-flash-lite",
                aiDailyLimit = 5
            ),
            quotaDate = "2026-12-22"
        )

        val calledKeys = mutableListOf<String>()
        val refiner = GeminiRefiner(
            executeHttpOverride = { apiKey, _, _ ->
                calledKeys.add(apiKey)
                if (apiKey == key1) {
                    GeminiHttpResponse(429, """{"error":{"message":"Resource exhausted"}}""", "90")
                } else {
                    GeminiHttpResponse(
                        200,
                        """{"candidates":[{"content":{"parts":[{"text":"[0] Đi thôi nào!"}]}}]}""",
                        null
                    )
                }
            }
        )

        val result = refiner.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Let's go!", "Hãy đi nào!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )

        assertTrue(result is AiRefineResult.Success)
        assertEquals("Đi thôi nào!", (result as AiRefineResult.Success).translations[0])
        assertEquals(listOf(key1, key2), calledKeys)
        assertEquals(0, SettingsRepository.settings.value.callsTodayForKey(key1))
        assertEquals(1, SettingsRepository.settings.value.callsTodayForKey(key2))
    }

    @Test
    fun `GeminiRefiner treats HTTP 400 API_KEY_INVALID like auth failure and fails over to next key`() = runTest {
        val key1 = "AIzaBadKey0000001"
        val key2 = "AIzaGoodKey000002"
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                geminiApiKey = key1,
                geminiApiKeys = listOf(key1, key2),
                geminiModel = "gemini-3.1-flash-lite",
                aiDailyLimit = 5
            ),
            quotaDate = "2026-12-22"
        )
        val calledKeys = mutableListOf<String>()
        val refiner = GeminiRefiner(
            executeHttpOverride = { apiKey, _, _ ->
                calledKeys.add(apiKey)
                if (apiKey == key1) {
                    GeminiHttpResponse(
                        400,
                        """{"error":{"code":400,"message":"API key not valid. Please pass a valid API key.","details":[{"reason":"API_KEY_INVALID"}]}}""",
                        null
                    )
                } else {
                    GeminiHttpResponse(
                        200,
                        """{"candidates":[{"content":{"parts":[{"text":"[0] Cẩn thận!"}]}}]}""",
                        null
                    )
                }
            }
        )

        val result = refiner.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Careful!", "Cẩn thận!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )

        assertTrue(result is AiRefineResult.Success)
        // key1 chỉ bị gọi đúng 1 lần (không retry bỏ thinkingConfig vô ích)
        assertEquals(listOf(key1, key2), calledKeys)
    }

    @Test
    fun `GeminiRefiner fails over on 401 and returns Skipped when every key is unauthorized`() = runTest {
        val key1 = "AIzaUnauth0000001"
        val key2 = "AIzaUnauth0000002"
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                geminiApiKey = key1,
                geminiApiKeys = listOf(key1, key2),
                aiDailyLimit = 5
            ),
            quotaDate = "2026-12-22"
        )
        val calledKeys = mutableListOf<String>()
        val refiner = GeminiRefiner(
            executeHttpOverride = { apiKey, _, _ ->
                calledKeys.add(apiKey)
                GeminiHttpResponse(401, """{"error":{"message":"Unauthorized"}}""", null)
            }
        )

        val result = refiner.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Hello there", "Xin chào")),
            sourceLanguage = SourceLanguage.ENGLISH
        )

        assertEquals(listOf(key1, key2), calledKeys)
        assertEquals(AiRefineResult.Skipped, result)
    }

    @Test
    fun `classifyProbeResponse maps HTTP 400 API_KEY_INVALID to INVALID_KEY`() {
        val invalid = GeminiQuotaChecker.classifyProbeResponse(
            400,
            """{"error":{"message":"API key not valid. Please pass a valid API key.","details":[{"reason":"API_KEY_INVALID"}]}}""",
            null,
            "gemini-3.1-flash-lite"
        )
        assertEquals(GeminiKeyProbeStatus.INVALID_KEY, invalid.status)

        val otherBadRequest = GeminiQuotaChecker.classifyProbeResponse(
            400,
            """{"error":{"message":"Unknown field thinkingConfig"}}""",
            null,
            "gemini-3.1-flash-lite"
        )
        assertEquals(GeminiKeyProbeStatus.ERROR, otherBadRequest.status)
    }

    @Test
    fun `GeminiRefiner resets yesterday exhausted counters after midnight instead of staying skipped`() = runTest {
        val key1 = "AIzaMidnightKey01"
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                geminiApiKey = key1,
                geminiApiKeys = listOf(key1),
                aiDailyLimit = 1,
                aiCallsToday = 1,
                aiCallsByKeyToday = mapOf(SettingsRepository.keyFingerprint(key1) to 1)
            ),
            quotaDate = "2000-01-01"
        )
        assertEquals(0, SettingsRepository.settings.value.remainingTodayForKey(key1))

        val refiner = GeminiRefiner(
            executeHttpOverride = { _, _, _ ->
                GeminiHttpResponse(
                    200,
                    """{"candidates":[{"content":{"parts":[{"text":"[0] Chạy đi!"}]}}]}""",
                    null
                )
            }
        )

        val result = refiner.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Run!", "Chạy!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )

        assertTrue(result is AiRefineResult.Success)
        assertEquals(1, SettingsRepository.settings.value.callsTodayForKey(key1))
    }

    @Test
    fun `GeminiRefiner does not cap by app daily limit and only stops when all keys hit 429`() = runTest {
        val key1 = "AIzaKeyExhausted1"
        val key2 = "AIzaKeyActive0002"
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                geminiApiKey = key1,
                geminiApiKeys = listOf(key1, key2),
                geminiModel = "gemini-3.1-flash-lite",
                aiDailyLimit = 0,
                aiCallsToday = 200,
                aiCallsByKeyToday = mapOf(SettingsRepository.keyFingerprint(key1) to 200)
            ),
            quotaDate = "2026-12-22"
        )

        val calledKeys = mutableListOf<String>()
        val refiner = GeminiRefiner(
            executeHttpOverride = { apiKey, _, _ ->
                calledKeys.add(apiKey)
                if (apiKey == key1) {
                    GeminiHttpResponse(
                        429,
                        """{"error":{"message":"GenerateRequestsPerDayPerProjectPerModel exceeded"}}""",
                        null
                    )
                } else {
                    GeminiHttpResponse(429, """{"error":{"message":"Too many requests"}}""", "45")
                }
            }
        )

        val result = refiner.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Watch out!", "Coi chừng!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )

        // Không bị chặn ở 150 lượt: thử cả key1 và key2 qua các model fallback -> tất cả 429 -> RateLimited
        assertEquals(listOf(key1, key2), calledKeys.distinct())
        assertEquals(AiRefineResult.RateLimited, result)
        assertTrue(refiner.cooldownRemainingMs() > 0L)
    }

    @Test
    fun `GeminiRefiner rotates to fallback Flash-Lite models when primary model hits 429 RPD`() = runTest {
        val key1 = "AIzaSingleKey0001"
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                geminiApiKey = key1,
                geminiApiKeys = listOf(key1),
                geminiModel = "gemini-3.5-flash-lite"
            ),
            quotaDate = "2026-12-22"
        )

        val triedModels = mutableListOf<String>()
        val refiner = GeminiRefiner(
            executeHttpOverride = { _, modelId, _ ->
                triedModels.add(modelId)
                if (modelId == "gemini-3.1-flash-lite") {
                    GeminiHttpResponse(
                        200,
                        """{"candidates":[{"content":{"parts":[{"text":"[0] Cẩn thận phía sau!"}]}}]}""",
                        null
                    )
                } else {
                    GeminiHttpResponse(
                        429,
                        """{"error":{"message":"GenerateRequestsPerDayPerProjectPerModel exceeded"}}""",
                        null
                    )
                }
            }
        )

        val result = refiner.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Watch behind you!", "Nhìn phía sau!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )

        assertTrue(result is AiRefineResult.Success)
        assertEquals("Cẩn thận phía sau!", (result as AiRefineResult.Success).translations[0])
        assertEquals(
            listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite"),
            triedModels
        )
        // Không ghi đè model người dùng chọn khi fallback tạm thời do 429
        assertEquals("gemini-3.5-flash-lite", SettingsRepository.settings.value.geminiModel)
    }

    @Test
    fun `GeminiRefiner rotates to next model on HTTP 503 high demand`() = runTest {
        val key1 = "AIzaSingleKey503"
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                geminiApiKey = key1,
                geminiApiKeys = listOf(key1),
                geminiModel = "gemini-3.1-flash-lite"
            ),
            quotaDate = "2026-12-24"
        )
        val triedModels = mutableListOf<String>()
        val refiner = GeminiRefiner(
            executeHttpOverride = { _, modelId, _ ->
                triedModels.add(modelId)
                if (modelId == "gemini-3.1-flash-lite") {
                    GeminiHttpResponse(503, """{"error":{"message":"high demand"}}""", null)
                } else {
                    GeminiHttpResponse(
                        200,
                        """{"candidates":[{"content":{"parts":[{"text":"[0] Đi thôi!"}]}}]}""",
                        null
                    )
                }
            }
        )

        val result = refiner.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Let's go!", "Hãy đi!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertTrue(result is AiRefineResult.Success)
        assertEquals("Đi thôi!", (result as AiRefineResult.Success).translations[0])
        assertEquals(listOf("gemini-3.1-flash-lite", "gemini-flash-lite-latest"), triedModels)
    }

    @Test
    fun `GeminiRefiner streams partial lines early and still fails over on 429 in streaming mode`() = runTest {
        val key1 = "AIzaStreamKeyOne"
        val key2 = "AIzaStreamKeyTwo"
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                geminiApiKey = key1,
                geminiApiKeys = listOf(key1, key2),
                geminiModel = "gemini-3.1-flash-lite",
                movieGenreCode = com.example.aitranslator.settings.MovieGenre.ACTION_CRIME.code
            ),
            quotaDate = "2026-12-26"
        )
        val receivedPartials = mutableListOf<Pair<Int, String>>()
        val refiner = GeminiRefiner(
            executeStreamOverride = { apiKey, _, _, onDelta ->
                if (apiKey == key1) {
                    GeminiHttpResponse(429, """{"error":{"message":"Quota exceeded"}}""", "60")
                } else {
                    onDelta("[0] Rõ rồi, ")
                    onDelta("gọi bản sao lưu ngay!\n")
                    onDelta("[1] Hạ vũ khí xuống!")
                    GeminiHttpResponse(200, "", null)
                }
            }
        )

        val result = refiner.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(
                AiTargetItem(0, "Copy that, call for backup now!", ""),
                AiTargetItem(1, "Stand down!", "")
            ),
            sourceLanguage = SourceLanguage.ENGLISH,
            onPartialResult = { id, text, _ -> receivedPartials.add(id to text) }
        )

        assertTrue(result is AiRefineResult.Success)
        val success = result as AiRefineResult.Success
        assertEquals(
            listOf(
                0 to "Rõ rồi, gọi chi viện ngay!",
                1 to "Hạ vũ khí xuống!"
            ),
            receivedPartials
        )
        assertEquals("Rõ rồi, gọi chi viện ngay!", success.translations[0])
        assertEquals("Hạ vũ khí xuống!", success.translations[1])
    }

    @Test
    fun `GeminiRefiner uses 6s read timeout for Flash-Lite models and 15s for slower or deeper models`() {
        assertEquals(
            GeminiRefiner.FAST_MODEL_READ_TIMEOUT_SECONDS,
            GeminiRefiner.readTimeoutSecondsFor("gemini-3.1-flash-lite")
        )
        assertEquals(
            GeminiRefiner.FAST_MODEL_READ_TIMEOUT_SECONDS,
            GeminiRefiner.readTimeoutSecondsFor("gemini-3.5-flash-lite")
        )
        assertEquals(
            GeminiRefiner.FAST_MODEL_READ_TIMEOUT_SECONDS,
            GeminiRefiner.readTimeoutSecondsFor("gemini-flash-lite-latest")
        )
        assertEquals(
            GeminiRefiner.EXTENDED_MODEL_READ_TIMEOUT_SECONDS,
            GeminiRefiner.readTimeoutSecondsFor("gemini-3.6-flash")
        )
        assertEquals(
            GeminiRefiner.EXTENDED_MODEL_READ_TIMEOUT_SECONDS,
            GeminiRefiner.readTimeoutSecondsFor("gemini-4-hydrogen")
        )
        assertEquals(
            GeminiRefiner.EXTENDED_MODEL_READ_TIMEOUT_SECONDS,
            GeminiRefiner.readTimeoutSecondsFor("gemini-4-neon")
        )
        assertEquals(
            GeminiRefiner.EXTENDED_MODEL_READ_TIMEOUT_SECONDS,
            GeminiRefiner.readTimeoutSecondsFor("gemini-3-flash-preview")
        )
    }

    @Test
    fun `GeminiRefiner resetSession clears cached 404 model unavailability`() = runTest {
        val key1 = "AIzaReset404Key01"
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                geminiApiKey = key1,
                geminiApiKeys = listOf(key1),
                geminiModel = "gemini-3.5-flash-lite"
            ),
            quotaDate = "2026-12-27"
        )
        var return404 = true
        val triedModels = mutableListOf<String>()
        val refiner = GeminiRefiner(
            executeHttpOverride = { _, modelId, _ ->
                triedModels.add(modelId)
                if (modelId == "gemini-3.5-flash-lite" && return404) {
                    GeminiHttpResponse(404, """{"error":{"message":"Not found"}}""", null)
                } else {
                    GeminiHttpResponse(
                        200,
                        """{"candidates":[{"content":{"parts":[{"text":"[0] Đi thôi!"}]}}]}""",
                        null
                    )
                }
            }
        )

        val first = refiner.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Let's go!", "")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertTrue(first is AiRefineResult.Success)
        assertEquals(listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite"), triedModels)

        // Sau resetSession (vd người dùng đổi/thêm key mới) -> gemini-3.5-flash-lite được thử lại
        return404 = false
        SettingsRepository.update(persist = false) { it.copy(geminiModel = "gemini-3.5-flash-lite") }
        refiner.resetSession()
        triedModels.clear()

        val second = refiner.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Let's go!", "")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertTrue(second is AiRefineResult.Success)
        assertEquals(listOf("gemini-3.5-flash-lite"), triedModels)
    }

    @Test
    fun `GeminiRefiner auth cooldown does not report 5-minute rate-limit cooldown and returns Skipped on next batch`() = runTest {
        val badKey = "AIzaAuthFailedKey01"
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                geminiApiKey = badKey,
                geminiApiKeys = listOf(badKey),
                geminiModel = "gemini-3.1-flash-lite"
            ),
            quotaDate = "2026-12-28"
        )
        var calls = 0
        val refiner = GeminiRefiner(
            executeHttpOverride = { _, _, _ ->
                calls++
                GeminiHttpResponse(
                    400,
                    """{"error":{"code":400,"message":"API key not valid.","details":[{"reason":"API_KEY_INVALID"}]}}""",
                    null
                )
            }
        )

        val first = refiner.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Watch out!", "")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertEquals(AiRefineResult.Skipped, first)
        assertEquals(0L, refiner.cooldownRemainingMs())

        // Lô kế tiếp khi key vẫn đang trong auth cooldown -> phải trả Skipped ngay để fallback HTTP, không trả RateLimited
        val second = refiner.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Stay back!", "")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertEquals(AiRefineResult.Skipped, second)
        assertEquals(0L, refiner.cooldownRemainingMs())
        assertEquals(1, calls)
    }

    @Test
    fun `parseBatchRawText strips bold markdown and Vietnamese label prefixes in non-streaming mode`() {
        val targets = listOf(
            AiTargetItem(0, "Don't leave me!", ""),
            AiTargetItem(1, "Wait right here.", "")
        )
        val raw = """
            [0] **Đừng bỏ em lại!**
            [1] Bản dịch: "Đợi ở đây nhé."
        """.trimIndent()

        val parsed = GeminiRefiner.parseBatchRawText(
            rawText = raw,
            targets = targets,
            sourceLanguage = SourceLanguage.ENGLISH,
            includeTechRules = false
        )
        assertEquals("Đừng bỏ em lại!", parsed[0])
        assertEquals("Đợi ở đây nhé.", parsed[1])
    }
}
