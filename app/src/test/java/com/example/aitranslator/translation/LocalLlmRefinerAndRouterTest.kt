package com.example.aitranslator.translation

import com.example.aitranslator.settings.AiProviderMode
import com.example.aitranslator.settings.LocalLlmBackendPreference
import com.example.aitranslator.settings.MovieGenre
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.SubtitleSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class FakeLocalLlmEngineAdapter(
    private val supported: Boolean = true,
    private val loadAction: suspend (String, LocalLlmBackendPreference) -> LoadedBackendInfo = { _, pref ->
        LoadedBackendInfo(backendName = if (pref == LocalLlmBackendPreference.GPU) "GPU" else "CPU")
    },
    private val generateAction: suspend (String, String, Int, Long) -> String = { _, _, _, _ ->
        "[0] Cậu ổn chứ?"
    }
) : LocalLlmEngineAdapter {
    var loadCalls = 0
    var generateCalls = 0
    var cancelCalls = 0
    var unloadCalls = 0
    var closeCalls = 0
    var lastSystemInstruction = ""
    var lastUserPrompt = ""
    var lastMaxOutputTokens = 0

    override fun isDeviceSupported(): Boolean = supported

    override fun cancelActiveGeneration() {
        cancelCalls++
    }

    override suspend fun ensureLoaded(
        modelPath: String,
        preferredBackend: LocalLlmBackendPreference
    ): LoadedBackendInfo {
        loadCalls++
        return loadAction(modelPath, preferredBackend)
    }

    override suspend fun generate(
        systemInstruction: String,
        userPrompt: String,
        maxOutputTokens: Int,
        timeoutMs: Long
    ): String {
        generateCalls++
        lastSystemInstruction = systemInstruction
        lastUserPrompt = userPrompt
        lastMaxOutputTokens = maxOutputTokens
        return generateAction(systemInstruction, userPrompt, maxOutputTokens, timeoutMs)
    }

    override suspend fun unload() {
        unloadCalls++
    }

    override fun close() {
        closeCalls++
    }
}

class LocalLlmRefinerAndRouterTest {

    @Before
    fun setUp() {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.LOCAL_ONLY.code,
                movieGenreCode = MovieGenre.CASUAL.code,
                movieContextNote = "Walter và Jesse xưng ông/cậu",
                localLlmBackendCode = LocalLlmBackendPreference.GPU.code
            ),
            quotaDate = "2026-12-23"
        )
    }

    @After
    fun tearDown() {
        SettingsRepository.resetForTest()
    }

    @Test
    fun `LocalLlmRefiner loads lazily on first refine and tags output as LOCAL_AI`() = runTest {
        val fakeAdapter = FakeLocalLlmEngineAdapter(
            generateAction = { _, _, _, _ -> "[0] Cậu đang làm gì thế?" }
        )
        val refiner = LocalLlmRefiner(
            engineAdapter = fakeAdapter,
            activeModelPathProvider = { "/mock/gemma-4-E2B-it.litertlm" },
            activeModelLabelProvider = { "Gemma 4 E2B" }
        )

        assertEquals(0, fakeAdapter.loadCalls)
        assertTrue(refiner.runtimeStatus.value is LocalLlmRuntimeStatus.Unloaded)

        val result = refiner.refineDialogueBatch(
            context = listOf(AiContextPair("Hey Jesse.", "Này Jesse.")),
            targets = listOf(AiTargetItem(0, "What are you doing?", "Bạn đang làm gì?")),
            sourceLanguage = SourceLanguage.ENGLISH
        )

        assertTrue(result is AiRefineResult.Success)
        val success = result as AiRefineResult.Success
        assertEquals("Cậu đang làm gì thế?", success.translations[0])
        assertEquals("LOCAL_AI", success.engineTag)
        assertEquals(1, fakeAdapter.loadCalls)
        assertEquals(1, fakeAdapter.generateCalls)
        assertTrue(fakeAdapter.lastUserPrompt.contains("Walter và Jesse"))
        assertEquals(72, fakeAdapter.lastMaxOutputTokens)
        assertEquals(
            LocalLlmRuntimeStatus.Ready(modelName = "Gemma 4 E2B", backendName = "GPU"),
            refiner.runtimeStatus.value
        )
        refiner.close()
    }

    @Test
    fun `LocalLlmRefiner guards unsupported 32-bit device and UnsatisfiedLinkError cleanly`() = runTest {
        val unsupportedAdapter = FakeLocalLlmEngineAdapter(supported = false)
        val refiner1 = LocalLlmRefiner(
            engineAdapter = unsupportedAdapter,
            activeModelPathProvider = { "/mock/model.litertlm" },
            activeModelLabelProvider = { "Model" }
        )
        assertFalse(refiner1.hasReadyModelFile())
        val r1 = refiner1.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Wait for me!", "Chờ tôi!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertEquals(AiRefineResult.Skipped, r1)
        assertEquals(0, unsupportedAdapter.loadCalls)
        assertEquals(LocalLlmRuntimeStatus.UnsupportedDevice, refiner1.runtimeStatus.value)

        val missingSoAdapter = FakeLocalLlmEngineAdapter(
            supported = true,
            loadAction = { _, _ -> throw UnsatisfiedLinkError("liblitertlm_jni.so not found") }
        )
        val refiner2 = LocalLlmRefiner(
            engineAdapter = missingSoAdapter,
            activeModelPathProvider = { "/mock/model.litertlm" },
            activeModelLabelProvider = { "Model" }
        )
        val r2 = refiner2.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Wait for me!", "Chờ tôi!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertEquals(AiRefineResult.Skipped, r2)
        assertEquals(LocalLlmRuntimeStatus.UnsupportedDevice, refiner2.runtimeStatus.value)
    }

    @Test
    fun `LocalLlmRefiner returns Skipped when model file is missing and handles timeout or double close safely`() = runTest {
        val missingFileRefiner = LocalLlmRefiner(
            engineAdapter = FakeLocalLlmEngineAdapter(),
            activeModelPathProvider = { null },
            activeModelLabelProvider = { "Gemma 4 E2B" }
        )
        assertEquals(
            AiRefineResult.Skipped,
            missingFileRefiner.refineDialogueBatch(
                context = emptyList(),
                targets = listOf(AiTargetItem(0, "Run!", "Chạy đi!")),
                sourceLanguage = SourceLanguage.ENGLISH
            )
        )
        assertEquals(LocalLlmRuntimeStatus.NotDownloaded, missingFileRefiner.runtimeStatus.value)

        val slowAdapter = FakeLocalLlmEngineAdapter(
            generateAction = { _, _, _, timeoutMs ->
                withTimeout(timeoutMs) {
                    delay(1_000L)
                    "[0] Quá trễ"
                }
            }
        )
        val timeoutRefiner = LocalLlmRefiner(
            engineAdapter = slowAdapter,
            activeModelPathProvider = { "/mock/model.litertlm" },
            activeModelLabelProvider = { "Model" },
            inferenceTimeoutMs = 50L
        )
        val result = timeoutRefiner.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Watch out!", "Coi chừng!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertEquals(AiRefineResult.TransientFailure, result)

        timeoutRefiner.unload()
        timeoutRefiner.unload()
        timeoutRefiner.close()
        timeoutRefiner.close()
        assertEquals(1, slowAdapter.closeCalls)
    }

    @Test
    fun `AiRefinerRouter in GEMINI_ONLY uses Gemini exclusively and never invokes Local AI`() = runTest {
        val key = "AIzaGeminiOnly001"
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.GEMINI_ONLY.code,
                geminiTriggerWords = 15,
                geminiApiKey = key,
                geminiApiKeys = listOf(key),
                aiDailyLimit = 5
            ),
            quotaDate = "2026-12-23"
        )
        val gemini = GeminiRefiner(
            executeHttpOverride = { _, _, _ ->
                GeminiHttpResponse(429, """{"error":{"message":"Quota exceeded"}}""", "60")
            }
        )
        val fakeAdapter = FakeLocalLlmEngineAdapter()
        val local = LocalLlmRefiner(
            engineAdapter = fakeAdapter,
            activeModelPathProvider = { "/mock/model.litertlm" }
        )
        val router = AiRefinerRouter(geminiRefiner = gemini, localRefiner = local)

        val cfg = router.effectiveBatchConfig()
        assertEquals(4, cfg.batchSize)
        assertEquals(8, cfg.contextWindow)
        assertEquals(AiDialogueBatcher.DEFAULT_IDLE_FLUSH_MS, cfg.minBatchWaitMs)
        assertEquals(0L, cfg.fastBatchWaitMs)
        assertEquals(null, cfg.triggerSentences)
        assertEquals(15, cfg.triggerWords)
        assertTrue(cfg.countActiveDraftTowardsWords)

        val result = router.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Hold on!", "Chờ chút!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertEquals(AiRefineResult.RateLimited, result)
        assertEquals(0, fakeAdapter.loadCalls)
        assertEquals(0, fakeAdapter.generateCalls)
        router.close()
    }

    @Test
    fun `AiRefinerRouter in LOCAL_ONLY works without Gemini keys and uses fast local batch config`() = runTest {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.LOCAL_ONLY.code,
                geminiApiKey = "",
                geminiApiKeys = emptyList()
            ),
            quotaDate = "2026-12-23"
        )
        var geminiCalled = false
        val gemini = GeminiRefiner(
            executeHttpOverride = { _, _, _ ->
                geminiCalled = true
                GeminiHttpResponse(200, "{}", null)
            }
        )
        val fakeAdapter = FakeLocalLlmEngineAdapter(
            generateAction = { _, _, _, _ -> "[0] Đứng yên đó!" }
        )
        val local = LocalLlmRefiner(
            engineAdapter = fakeAdapter,
            activeModelPathProvider = { "/mock/gemma-4-E2B-it.litertlm" },
            activeModelLabelProvider = { "Gemma 4 E2B" }
        )
        val router = AiRefinerRouter(geminiRefiner = gemini, localRefiner = local)

        assertTrue(router.isRefineAvailable())
        assertEquals(0L, router.cooldownRemainingMs())
        val cfg = router.effectiveBatchConfig()
        assertEquals(150L, cfg.minBatchWaitMs)
        assertEquals(50L, cfg.fastBatchWaitMs)
        assertEquals(2, cfg.batchSize)
        assertEquals(6, cfg.contextWindow)

        val result = router.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Don't move!", "Đừng cử động!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertTrue(result is AiRefineResult.Success)
        assertEquals("Đứng yên đó!", (result as AiRefineResult.Success).translations[0])
        assertEquals("LOCAL_AI", result.engineTag)
        assertFalse(geminiCalled)
        assertEquals(ActiveAiBackend.LOCAL_READY, router.activeBackend.value)
        router.close()
    }

    @Test
    fun `AiRefinerRouter in AUTO stays on Gemini when healthy and fails over to Local on 429 on the same batch`() = runTest {
        val key = "AIzaAutoKey000001"
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.AUTO.code,
                geminiApiKey = key,
                geminiApiKeys = listOf(key),
                aiDailyLimit = 5
            ),
            quotaDate = "2026-12-23"
        )
        var httpCall = 0
        val gemini = GeminiRefiner(
            executeHttpOverride = { _, _, _ ->
                httpCall++
                if (httpCall == 1) {
                    GeminiHttpResponse(
                        200,
                        """{"candidates":[{"content":{"parts":[{"text":"[0] Này anh bạn!"}]}}]}""",
                        null
                    )
                } else {
                    GeminiHttpResponse(429, """{"error":{"message":"Quota exceeded"}}""", "90")
                }
            }
        )
        val fakeAdapter = FakeLocalLlmEngineAdapter(
            generateAction = { _, _, _, _ -> "[0] Chạy mau lên!" }
        )
        val local = LocalLlmRefiner(
            engineAdapter = fakeAdapter,
            activeModelPathProvider = { "/mock/gemma-4-E2B-it.litertlm" }
        )
        val router = AiRefinerRouter(geminiRefiner = gemini, localRefiner = local)

        // Lượt 1: Gemini khỏe -> KHÔNG nạp AI Local
        val r1 = router.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Hey buddy!", "Này bạn!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertTrue(r1 is AiRefineResult.Success)
        assertEquals("GEMINI_AI", (r1 as AiRefineResult.Success).engineTag)
        assertEquals(0, fakeAdapter.loadCalls)
        assertEquals(ActiveAiBackend.GEMINI, router.activeBackend.value)

        // Chờ qua pacing cooldown của Gemini (simulate bằng cách dùng router mới với Gemini trả 429 ngay)
        val gemini429 = GeminiRefiner(
            executeHttpOverride = { _, _, _ ->
                GeminiHttpResponse(429, """{"error":{"message":"Quota exceeded"}}""", "90")
            }
        )
        val router2 = AiRefinerRouter(geminiRefiner = gemini429, localRefiner = local)
        val r2 = router2.refineDialogueBatch(
            context = listOf(AiContextPair("Hey buddy!", "Này anh bạn!")),
            targets = listOf(AiTargetItem(0, "Run fast!", "Chạy nhanh!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertTrue(r2 is AiRefineResult.Success)
        assertEquals("Chạy mau lên!", (r2 as AiRefineResult.Success).translations[0])
        assertEquals("LOCAL_AI", r2.engineTag)
        assertEquals(1, fakeAdapter.loadCalls)
        assertEquals(ActiveAiBackend.LOCAL_FALLBACK, router2.activeBackend.value)
        assertEquals(0L, router2.cooldownRemainingMs())
        assertEquals(2, router2.effectiveBatchConfig().batchSize)
        router.close()
        router2.close()
    }

    @Test
    fun `AiRefinerRouter in AUTO without downloaded local model returns Gemini RateLimited cleanly`() = runTest {
        val key = "AIzaAutoNoLocal01"
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.AUTO.code,
                geminiApiKey = key,
                geminiApiKeys = listOf(key),
                aiDailyLimit = 5
            ),
            quotaDate = "2026-12-23"
        )
        val gemini = GeminiRefiner(
            executeHttpOverride = { _, _, _ ->
                GeminiHttpResponse(429, """{"error":{"message":"Rate limit"}}""", "60")
            }
        )
        val localWithoutModel = LocalLlmRefiner(
            engineAdapter = FakeLocalLlmEngineAdapter(),
            activeModelPathProvider = { null }
        )
        val router = AiRefinerRouter(geminiRefiner = gemini, localRefiner = localWithoutModel)

        val result = router.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Wait for me!", "Chờ tôi!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertEquals(AiRefineResult.RateLimited, result)
        assertTrue(router.cooldownRemainingMs() > 0L)
        router.close()
    }

    @Test
    fun `LocalLlmRefiner latches unsupported device after LinkageError so second call never retries JNI`() = runTest {
        var attempts = 0
        val brokenJniAdapter = FakeLocalLlmEngineAdapter(
            supported = true,
            loadAction = { _, _ ->
                attempts++
                if (attempts == 1) {
                    throw UnsatisfiedLinkError("liblitertlm_jni.so missing")
                } else {
                    throw NoClassDefFoundError("Could not initialize class LiteRtLmJni")
                }
            }
        )
        val refiner = LocalLlmRefiner(
            engineAdapter = brokenJniAdapter,
            activeModelPathProvider = { "/mock/model.litertlm" }
        )
        assertTrue(refiner.hasReadyModelFile())

        val first = refiner.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Wait!", "Chờ!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertEquals(AiRefineResult.Skipped, first)
        assertEquals(LocalLlmRuntimeStatus.UnsupportedDevice, refiner.runtimeStatus.value)
        assertFalse(refiner.hasReadyModelFile())

        val second = refiner.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Wait again!", "Chờ nữa!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertEquals(AiRefineResult.Skipped, second)
        assertEquals(1, attempts)
    }

    @Test
    fun `LocalLlmRefiner testTranslateSample catches timeout as Result failure instead of rethrowing`() = runTest {
        val slowAdapter = FakeLocalLlmEngineAdapter(
            generateAction = { _, _, _, timeoutMs ->
                withTimeout(timeoutMs) {
                    delay(60_000L)
                    "[0] Quá chậm"
                }
            }
        )
        val refiner = LocalLlmRefiner(
            engineAdapter = slowAdapter,
            activeModelPathProvider = { "/mock/model.litertlm" },
            inferenceTimeoutMs = 50L
        )
        val sampleResult = refiner.testTranslateSample(
            sourceText = "Run now!",
            draftVietnamese = "Chạy ngay!",
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertTrue(sampleResult.isFailure)
        refiner.close()
    }

    @Test
    fun `AiRefinerRouter in AUTO enters fast local backoff across consecutive batches when Gemini is offline`() = runTest {
        val key = "AIzaOfflineKey001"
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.AUTO.code,
                geminiApiKey = key,
                geminiApiKeys = listOf(key),
                aiDailyLimit = 5
            ),
            quotaDate = "2026-12-23"
        )
        var geminiHttpCalls = 0
        val offlineGemini = GeminiRefiner(
            executeHttpOverride = { _, _, _ ->
                geminiHttpCalls++
                throw java.io.IOException("Unable to resolve host")
            }
        )
        val fakeAdapter = FakeLocalLlmEngineAdapter(
            generateAction = { _, _, _, _ -> "[0] Chạy đi em!" }
        )
        val local = LocalLlmRefiner(
            engineAdapter = fakeAdapter,
            activeModelPathProvider = { "/mock/gemma-4-E2B-it.litertlm" }
        )
        val router = AiRefinerRouter(geminiRefiner = offlineGemini, localRefiner = local)

        // Batch 1: Gemini offline -> fallback ngay sang AI Local
        val r1 = router.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Run!", "Chạy!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertTrue(r1 is AiRefineResult.Success)
        assertEquals(1, geminiHttpCalls)
        assertEquals(ActiveAiBackend.LOCAL_FALLBACK, router.activeBackend.value)

        // Batch 2 ngay sau đó: phải giữ local fast pacing (cooldown=0, batchSize=2) và KHÔNG gọi lại mạng chết
        assertEquals(0L, router.cooldownRemainingMs())
        assertEquals(2, router.effectiveBatchConfig().batchSize)
        assertEquals(150L, router.effectiveBatchConfig().minBatchWaitMs)

        val r2 = router.refineDialogueBatch(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Hurry up!", "Nhanh lên!")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertTrue(r2 is AiRefineResult.Success)
        assertEquals(1, geminiHttpCalls)
        router.close()
    }

    @Test
    fun `LocalLlmRefiner unload invokes cancelActiveGeneration immediately before unloading`() = runTest {
        val adapter = FakeLocalLlmEngineAdapter()
        val refiner = LocalLlmRefiner(
            engineAdapter = adapter,
            activeModelPathProvider = { "/mock/model.litertlm" }
        )
        refiner.unload()
        assertEquals(1, adapter.cancelCalls)
        assertEquals(1, adapter.unloadCalls)
        refiner.close()
    }

    @Test
    fun `LocalLlmRefiner reuses warm KV-cache with compact prompt on continuous turns and streams lines early`() = runTest {
        val recordedCalls = mutableListOf<Triple<String, Boolean, Boolean>>()
        val streamedPartials = mutableListOf<Pair<Int, String>>()
        val warmAdapter = object : LocalLlmEngineAdapter {
            private var warmSystem: String? = null
            override fun isDeviceSupported(): Boolean = true
            override fun canReuseConversation(
                systemInstruction: String,
                estimatedNextTurnTokens: Int
            ): Boolean = warmSystem == systemInstruction
            override fun resetConversationCache() {
                warmSystem = null
            }

            override suspend fun ensureLoaded(
                modelPath: String,
                preferredBackend: LocalLlmBackendPreference
            ): LoadedBackendInfo = LoadedBackendInfo("GPU")

            override suspend fun generate(
                systemInstruction: String,
                userPrompt: String,
                maxOutputTokens: Int,
                timeoutMs: Long
            ): String = "[0] Không dùng"

            override suspend fun generateStreaming(
                systemInstruction: String,
                userPrompt: String,
                maxOutputTokens: Int,
                timeoutMs: Long,
                reuseExistingConversation: Boolean,
                keepConversationAlive: Boolean,
                fallbackFullUserPrompt: String?,
                onTextDelta: (suspend (String) -> Unit)?
            ): String {
                recordedCalls.add(Triple(userPrompt, reuseExistingConversation, keepConversationAlive))
                if (keepConversationAlive) warmSystem = systemInstruction else warmSystem = null
                val out = if (recordedCalls.size == 1) {
                    onTextDelta?.invoke("[0] Chìa khóa ở đâu?\n")
                    onTextDelta?.invoke("[1] Em để trên bàn.")
                    "[0] Chìa khóa ở đâu?\n[1] Em để trên bàn."
                } else {
                    onTextDelta?.invoke("[0] Không có ở đó đâu.\n")
                    "[0] Không có ở đó đâu.\n"
                }
                return out
            }

            override suspend fun unload() {
                warmSystem = null
            }

            override fun close() {
                warmSystem = null
            }
        }

        val refiner = LocalLlmRefiner(
            engineAdapter = warmAdapter,
            activeModelPathProvider = { "/mock/gemma-4-E2B-it.litertlm" }
        )

        // Lượt 1: hội thoại mới -> gửi đủ MOVIE NOTE + CONTEXT + TARGET, stream từng dòng sớm
        val r1 = refiner.refineDialogueBatch(
            context = listOf(AiContextPair("Hey Jesse.", "Này Jesse.")),
            targets = listOf(
                AiTargetItem(0, "Where is the key?", ""),
                AiTargetItem(1, "I left it on the table.", "")
            ),
            sourceLanguage = SourceLanguage.ENGLISH,
            onPartialResult = { id, text, _ -> streamedPartials.add(id to text) }
        )
        assertTrue(r1 is AiRefineResult.Success)
        assertEquals(listOf(0 to "Chìa khóa ở đâu?", 1 to "Em để trên bàn."), streamedPartials)
        assertEquals(false, recordedCalls[0].second) // reuseExistingConversation = false
        assertEquals(true, recordedCalls[0].third)   // keepConversationAlive = true
        assertTrue(recordedCalls[0].first.contains("CONTEXT:"))
        assertTrue(recordedCalls[0].first.contains("MOVIE NOTE:"))

        // Lượt 2: ngữ cảnh liên tiếp từ lượt 1 -> tái sử dụng KV-cache và chỉ gửi khối TARGET gọn!
        val r2 = refiner.refineDialogueBatch(
            context = listOf(
                AiContextPair("Where is the key?", "Chìa khóa ở đâu?"),
                AiContextPair("I left it on the table.", "Em để trên bàn.")
            ),
            targets = listOf(AiTargetItem(0, "It is not there.", "")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertTrue(r2 is AiRefineResult.Success)
        assertEquals(true, recordedCalls[1].second) // reuseExistingConversation = true
        assertFalse(recordedCalls[1].first.contains("CONTEXT:"))
        assertFalse(recordedCalls[1].first.contains("MOVIE NOTE:"))
        assertTrue(recordedCalls[1].first.contains("TARGET:"))

        // Lượt 3: sau khi đổi thể loại -> tự làm mới hội thoại, gửi lại đầy đủ CONTEXT
        SettingsRepository.update { it.copy(movieGenreCode = MovieGenre.ACTION_CRIME.code) }
        val r3 = refiner.refineDialogueBatch(
            context = listOf(AiContextPair("It is not there.", "Không có ở đó đâu.")),
            targets = listOf(AiTargetItem(0, "Check the car!", "")),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertTrue(r3 is AiRefineResult.Success)
        assertEquals(false, recordedCalls[2].second)
        assertTrue(recordedCalls[2].first.contains("CONTEXT:"))
        refiner.close()
    }

    @Test
    fun `LocalLlmRefiner passes real next-turn token estimate and fallback full prompt to prevent context-blind cold start`() = runTest {
        val observedEstimates = mutableListOf<Int>()
        val observedFallbacks = mutableListOf<String?>()
        val observedEffectivePrompts = mutableListOf<String>()
        var simulatedCachedTokens = 0
        val simulatedMaxTokens = 1024 // budgetLimit = 798

        val boundaryAdapter = object : LocalLlmEngineAdapter {
            private var warmSystem: String? = null
            override fun isDeviceSupported(): Boolean = true
            override fun canReuseConversation(
                systemInstruction: String,
                estimatedNextTurnTokens: Int
            ): Boolean {
                observedEstimates.add(estimatedNextTurnTokens)
                if (warmSystem != systemInstruction) return false
                return LiteRtLmEngineAdapter.hasKvCacheBudget(
                    cachedEstimatedTokens = simulatedCachedTokens,
                    nextTurnTokens = estimatedNextTurnTokens,
                    maxNumTokens = simulatedMaxTokens
                )
            }

            override fun resetConversationCache() {
                warmSystem = null
                simulatedCachedTokens = 0
            }

            override suspend fun ensureLoaded(
                modelPath: String,
                preferredBackend: LocalLlmBackendPreference
            ): LoadedBackendInfo = LoadedBackendInfo("GPU")

            override suspend fun generate(
                systemInstruction: String,
                userPrompt: String,
                maxOutputTokens: Int,
                timeoutMs: Long
            ): String = "[0] Không dùng"

            override suspend fun generateStreaming(
                systemInstruction: String,
                userPrompt: String,
                maxOutputTokens: Int,
                timeoutMs: Long,
                reuseExistingConversation: Boolean,
                keepConversationAlive: Boolean,
                fallbackFullUserPrompt: String?,
                onTextDelta: (suspend (String) -> Unit)?
            ): String {
                observedFallbacks.add(fallbackFullUserPrompt)
                val turnTokens = LiteRtLmEngineAdapter.estimateTurnTokens(userPrompt, maxOutputTokens)
                val canActuallyReuse = reuseExistingConversation &&
                    warmSystem == systemInstruction &&
                    LiteRtLmEngineAdapter.hasKvCacheBudget(simulatedCachedTokens, turnTokens, simulatedMaxTokens)
                val effectivePrompt = if (canActuallyReuse) userPrompt else (fallbackFullUserPrompt ?: userPrompt)
                observedEffectivePrompts.add(effectivePrompt)
                warmSystem = if (keepConversationAlive) systemInstruction else null
                return "[0] Rõ rồi!\n[1] Đi ngay thôi!"
            }

            override suspend fun unload() = resetConversationCache()
            override fun close() = resetConversationCache()
        }

        val refiner = LocalLlmRefiner(
            engineAdapter = boundaryAdapter,
            activeModelPathProvider = { "/mock/gemma-4-E2B-it.litertlm" }
        )

        // Lượt 1: làm ấm hội thoại
        val r1 = refiner.refineDialogueBatch(
            context = listOf(AiContextPair("Hey Jesse.", "Này Jesse.")),
            targets = listOf(
                AiTargetItem(0, "Where is the bag?", ""),
                AiTargetItem(1, "Bring it here now.", "")
            ),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertTrue(r1 is AiRefineResult.Success)

        // Đặt cache ở vùng biên cũ (620 + 160 = 780 < 798, nhưng 620 + ~205 > 798 cho lô 2 câu)
        simulatedCachedTokens = 620
        val r2 = refiner.refineDialogueBatch(
            context = listOf(
                AiContextPair("Where is the bag?", "Rõ rồi!"),
                AiContextPair("Bring it here now.", "Đi ngay thôi!")
            ),
            targets = listOf(
                AiTargetItem(0, "Watch the front door carefully.", ""),
                AiTargetItem(1, "We leave in two minutes.", "")
            ),
            sourceLanguage = SourceLanguage.ENGLISH
        )
        assertTrue(r2 is AiRefineResult.Success)
        // Phải truyền ước lượng thật > 160 (gồm maxOutputTokens=144 + prompt + 32) nên không tái sử dụng mù quáng
        assertTrue(observedEstimates.last() > LiteRtLmEngineAdapter.DEFAULT_NEXT_TURN_TOKEN_ESTIMATE)
        assertTrue(observedFallbacks.last()?.contains("MOVIE NOTE:") == true)
        assertTrue(observedFallbacks.last()?.contains("CONTEXT:") == true)
        assertTrue(observedEffectivePrompts.last().contains("MOVIE NOTE:"))
        assertTrue(observedEffectivePrompts.last().contains("CONTEXT:"))
        refiner.close()
    }

    @Test
    fun `AiRefinerRouter maps custom Gemini and Local batch settings to effectiveBatchConfig with clamping`() = runTest {
        val key = "AIzaCustomCfg0001"
        val gemini = GeminiRefiner(executeHttpOverride = { _, _, _ -> GeminiHttpResponse(200, "{}", null) })
        val local = LocalLlmRefiner(
            engineAdapter = FakeLocalLlmEngineAdapter(),
            activeModelPathProvider = { "/mock/gemma-4-E2B-it.litertlm" }
        )
        val router = AiRefinerRouter(geminiRefiner = gemini, localRefiner = local)

        // 1. Custom Gemini settings
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.GEMINI_ONLY.code,
                geminiApiKey = key,
                geminiApiKeys = listOf(key),
                geminiTriggerWords = 22,
                geminiBatchSize = 6,
                geminiIdleFlushMs = 2_300L,
                geminiCountDraftTowardsWords = false
            ),
            quotaDate = "2026-12-26"
        )
        val geminiCfg = router.effectiveBatchConfig()
        assertEquals(22, geminiCfg.triggerWords)
        assertEquals(6, geminiCfg.batchSize)
        assertEquals(2_300L, geminiCfg.minBatchWaitMs)
        assertEquals(0L, geminiCfg.fastBatchWaitMs)
        assertEquals(null, geminiCfg.triggerSentences)
        assertFalse(geminiCfg.countActiveDraftTowardsWords)

        // 2. Custom AI Local settings
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.LOCAL_ONLY.code,
                localTriggerWords = 18,
                localBatchSize = 3,
                localIdleFlushMs = 450L,
                localCountDraftTowardsWords = true
            ),
            quotaDate = "2026-12-26"
        )
        val localCfg = router.effectiveBatchConfig()
        assertEquals(18, localCfg.triggerWords)
        assertEquals(3, localCfg.batchSize)
        assertEquals(3, localCfg.triggerSentences)
        assertEquals(450L, localCfg.minBatchWaitMs)
        assertEquals(50L, localCfg.fastBatchWaitMs)
        assertTrue(localCfg.countActiveDraftTowardsWords)

        router.close()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `AiRefinerRouter restores activeBackend from LOCAL_LOADING when warmUp or refineDialogueBatch is cancelled`() = runTest {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.LOCAL_ONLY.code
            ),
            quotaDate = "2026-12-28"
        )
        val loadStarted = CompletableDeferred<Unit>()
        val hangingAdapter = FakeLocalLlmEngineAdapter(
            loadAction = { _, _ ->
                loadStarted.complete(Unit)
                awaitCancellation()
            }
        )
        val local = LocalLlmRefiner(
            engineAdapter = hangingAdapter,
            activeModelPathProvider = { "/mock/gemma-4-E2B-it.litertlm" }
        )
        val gemini = GeminiRefiner(executeHttpOverride = { _, _, _ -> GeminiHttpResponse(200, "{}", null) })
        val router = AiRefinerRouter(geminiRefiner = gemini, localRefiner = local)

        val warmUpJob = launch { router.warmUpLocalIfNeeded() }
        runCurrent()
        assertTrue(loadStarted.isCompleted)
        assertEquals(ActiveAiBackend.LOCAL_LOADING, router.activeBackend.value)

        warmUpJob.cancel()
        runCurrent()
        assertEquals(ActiveAiBackend.NONE, router.activeBackend.value)

        // Kiểm tra tương tự với refineDialogueBatch bị hủy giữa chừng trong runLocal()
        val refineLoadStarted = CompletableDeferred<Unit>()
        val hangingAdapter2 = FakeLocalLlmEngineAdapter(
            loadAction = { _, _ ->
                refineLoadStarted.complete(Unit)
                awaitCancellation()
            }
        )
        val local2 = LocalLlmRefiner(
            engineAdapter = hangingAdapter2,
            activeModelPathProvider = { "/mock/gemma-4-E2B-it.litertlm" }
        )
        val router2 = AiRefinerRouter(geminiRefiner = gemini, localRefiner = local2)
        val refineJob = launch {
            router2.refineDialogueBatch(
                context = emptyList(),
                targets = listOf(AiTargetItem(0, "Watch out!", "")),
                sourceLanguage = SourceLanguage.ENGLISH
            )
        }
        runCurrent()
        assertTrue(refineLoadStarted.isCompleted)
        assertEquals(ActiveAiBackend.LOCAL_LOADING, router2.activeBackend.value)

        refineJob.cancel()
        runCurrent()
        assertEquals(ActiveAiBackend.NONE, router2.activeBackend.value)

        router.close()
        router2.close()
    }
}
