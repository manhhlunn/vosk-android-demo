package com.example.aitranslator.translation

import android.graphics.Rect
import com.example.aitranslator.audio.VoskSttManager
import com.example.aitranslator.livecaption.CaptionData
import com.example.aitranslator.livecaption.LiveCaptionCoordinator
import com.example.aitranslator.settings.AiProviderMode
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.SubtitleDisplayMode
import com.example.aitranslator.settings.SubtitleSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TranslationPipelineAndBatcherTest {

    @Before
    fun setUp() {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                movieMode = true,
                aiRefineEnabled = false,
                geminiApiKey = "test-key",
                geminiApiKeys = listOf("test-key"),
                aiDailyLimit = 10
            ),
            quotaDate = "2026-12-22"
        )
    }

    @After
    fun tearDown() {
        SettingsRepository.resetForTest()
    }

    @Test
    fun `TranslationPipeline does not drop Final sentence when Partial arrives immediately`() = runTest {
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                when (text) {
                    "I" -> "Tôi"
                    else -> null
                }
            },
            accurateTranslateOverride = { text, _ ->
                delay(300L)
                when (text) {
                    "Don't shoot!" -> "Đừng bắn!"
                    "Drop the weapon!" -> "Bỏ vũ khí xuống!"
                    else -> null
                }
            }
        )

        pipeline.translateFinal("Don't shoot!", appendContext = true)
        advanceTimeBy(50L)
        runCurrent()
        pipeline.translateDraft("I", appendContext = true)
        pipeline.translateFinal("Drop the weapon!", appendContext = true)

        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals(
            "Đừng bắn! Bỏ vũ khí xuống!",
            pipeline.subtitle.value.translatedText
        )
        assertFalse(pipeline.subtitle.value.isDraft)

        // Sau 8 giây im lặng trong Movie Mode -> tự ẩn phụ đề
        advanceTimeBy(8_000L)
        runCurrent()
        assertEquals("", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `AiDialogueBatcher does not cancel in-flight call and retries transient failure once`() = runTest {
        val firstCallGate = CompletableDeferred<AiRefineResult>()
        val startedBatches = mutableListOf<List<String>>()
        val refinedOutputs = mutableListOf<String>()
        var callNumber = 0

        val batcher = AiDialogueBatcher(
            scope = backgroundScope,
            cooldownRemainingMs = { 0L },
            isActive = { true },
            resolveCurrentTranslation = { _, src -> "draft:$src" },
            refineBatch = { _, targets ->
                callNumber++
                startedBatches.add(targets.map { it.sourceText })
                when (callNumber) {
                    1 -> firstCallGate.await()
                    2 -> AiRefineResult.TransientFailure
                    else -> AiRefineResult.Success(targets.associate { it.id to "ai:${it.sourceText}" })
                }
            },
            onBatchRefined = { items, _ ->
                items.forEach { refinedOutputs.add(it.translated) }
            },
            batchConfigProvider = {
                AiBatchConfig(
                    minBatchWaitMs = 1_000L,
                    fastBatchWaitMs = 350L,
                    batchSize = 4,
                    contextWindow = 8,
                    triggerSentences = 2,
                    triggerWords = 12
                )
            },
            isRefineEnabledProvider = { true }
        )

        // Đẩy 2 câu để bắt đầu xả lô 1 sau fastBatchWaitMs (350ms)
        batcher.recordAndMaybeEnqueue("i know you", "I know you.", "Tôi biết bạn.", false, SourceLanguage.ENGLISH)
        batcher.recordAndMaybeEnqueue("who are you", "Who are you?", "Bạn là ai?", false, SourceLanguage.ENGLISH)
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(1, startedBatches.size)

        // Trong lúc lô 1 đang chạy, thêm 1 câu lẻ mới -> KHÔNG được hủy lô 1 và phải tự xả tiếp sau khi lô 1 xong
        batcher.recordAndMaybeEnqueue("we need help", "We need help.", "Chúng tôi cần giúp.", false, SourceLanguage.ENGLISH)
        runCurrent()
        assertFalse(firstCallGate.isCancelled)

        // Cho lô 1 hoàn tất -> lô 2 tự động chạy sau minBatchWaitMs (1000ms), gặp lỗi tạm thời rồi thử lại 1 lần thành công
        firstCallGate.complete(
            AiRefineResult.Success(mapOf(0 to "ai:I know you.", 1 to "ai:Who are you."))
        )
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()

        assertEquals(3, startedBatches.size)
        assertEquals(
            listOf("ai:I know you.", "ai:Who are you.", "ai:We need help."),
            refinedOutputs
        )
    }

    @Test
    fun `AiDialogueBatcher adapts dynamically to local fast batchConfigProvider`() = runTest {
        val capturedContexts = mutableListOf<Int>()
        val capturedBatches = mutableListOf<List<String>>()
        val capturedTags = mutableListOf<String>()

        val batcher = AiDialogueBatcher(
            scope = backgroundScope,
            cooldownRemainingMs = { 0L },
            isActive = { true },
            resolveCurrentTranslation = { _, src -> "draft:$src" },
            refineBatch = { ctx, targets ->
                capturedContexts.add(ctx.size)
                capturedBatches.add(targets.map { it.sourceText })
                AiRefineResult.Success(
                    translations = targets.associate { it.id to "local:${it.sourceText}" },
                    engineTag = LocalLlmRefiner.ENGINE_TAG
                )
            },
            onBatchRefined = { items, _ ->
                items.forEach { capturedTags.add(it.engineTag) }
            },
            batchConfigProvider = { AiRefinerRouter.LOCAL_BATCH_CONFIG },
            isRefineEnabledProvider = { true }
        )

        // Seed 8 câu lịch sử đã refine để kiểm tra contextWindow động = 6
        for (i in 1..8) {
            batcher.recordAndMaybeEnqueue("prev $i", "Previous sentence $i.", "Câu trước $i.", true, SourceLanguage.ENGLISH)
        }
        // Đẩy 1 câu lẻ mới -> với local config (minBatchWaitMs = 150ms) phải xả sau 150ms thay vì 1600ms
        batcher.recordAndMaybeEnqueue("watch out", "Watch out behind you!", "Coi chừng phía sau!", false, SourceLanguage.ENGLISH)
        advanceTimeBy(200L)
        runCurrent()

        assertEquals(1, capturedBatches.size)
        assertEquals(listOf("Watch out behind you!"), capturedBatches[0])
        assertEquals(listOf(6), capturedContexts)
        assertEquals(listOf(LocalLlmRefiner.ENGINE_TAG), capturedTags)
    }

    @Test
    fun `OCR mode in LOCAL_ONLY enqueues Local AI immediately without blocking on slow Google HTTP`() = runTest {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                movieMode = true,
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.LOCAL_ONLY.code,
                geminiApiKey = "",
                geminiApiKeys = emptyList()
            ),
            quotaDate = "2026-12-23"
        )
        var googleCalled = false
        val refinedTargets = mutableListOf<String>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { _, _ -> "Đừng bắn tôi!" },
            accurateTranslateOverride = { _, _ ->
                googleCalled = true
                delay(3_000L)
                "Đừng bắn tôi (HTTP)!"
            },
            refineBatchOverride = { _, targets, _ ->
                refinedTargets.addAll(targets.map { it.sourceText })
                AiRefineResult.Success(
                    translations = targets.associate { it.id to "Đừng bắn em!" },
                    engineTag = LocalLlmRefiner.ENGINE_TAG
                )
            },
            cooldownRemainingOverride = { 0L },
            isAiRefineAvailableOverride = { true },
            batchConfigOverride = { AiRefinerRouter.LOCAL_BATCH_CONFIG }
        )

        pipeline.translateFinal("Don't shoot me!", appendContext = false)
        advanceTimeBy(250L)
        runCurrent()

        assertEquals(listOf("Don't shoot me!"), refinedTargets)
        assertEquals("Đừng bắn em!", pipeline.subtitle.value.translatedText)
        assertFalse("LOCAL_ONLY OCR không nên chờ Google HTTP", googleCalled)
        pipeline.close()
    }

    @Test
    fun `unified submitInput routes Audio, OCR, and LiveCaption through one shared AiDialogueBatcher`() = runTest {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                movieMode = true,
                aiRefineEnabled = true,
                geminiTriggerWords = 6,
                geminiApiKey = "test-key"
            ),
            quotaDate = "2026-12-23"
        )
        val seenContexts = mutableListOf<List<String>>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                when (text) {
                    "Where were you last night?" -> "Tối qua bạn ở đâu?"
                    "I told you I was working." -> "Tôi bảo bạn tôi đang làm."
                    "Don't lie to me now!" -> "Đừng nói dối tôi lúc này!"
                    else -> "Bản dịch nhanh"
                }
            },
            accurateTranslateOverride = { text, _ ->
                when (text) {
                    "Where were you last night?" -> "Tối qua anh ở đâu?"
                    "I told you I was working." -> "Anh nói rồi anh đang làm việc."
                    "Don't lie to me now!" -> "Đừng nói dối em lúc này!"
                    else -> "Bản dịch chuẩn"
                }
            },
            refineBatchOverride = { ctx, targets, _ ->
                seenContexts.add(ctx.map { it.sourceText })
                AiRefineResult.Success(targets.associate { it.id to "AI: ${it.currentVietnamese}" })
            },
            cooldownRemainingOverride = { 0L },
            isAiRefineAvailableOverride = { true }
        )
        var liveCaptionActive = false
        LiveCaptionCoordinator(
            scope = backgroundScope,
            translationPipeline = pipeline,
            isLiveCaptionActive = { liveCaptionActive },
            onUpdateOverlayBounds = {}
        )

        // 1. AUDIO đi qua cổng submitInput -> đẩy thẳng ML Kit -> AI (không chờ HTTP), tạo ngữ cảnh trong batcher duy nhất
        pipeline.submitInput(TranslationInput.AudioFinal("Where were you last night?"))
        advanceTimeBy(1_200L)
        runCurrent()
        assertEquals("AI: Tối qua bạn ở đâu?", pipeline.subtitle.value.translatedText)

        // 2. OCR đi qua cổng submitInput -> nhận ngay ngữ cảnh câu Audio trước đó từ cùng batcher
        pipeline.submitInput(TranslationInput.OcrText("I told you I was working."))
        advanceTimeBy(1_200L)
        runCurrent()
        assertEquals("AI: Tôi bảo bạn tôi đang làm.", pipeline.subtitle.value.translatedText)
        assertEquals(listOf("Where were you last night?"), seenContexts.last())

        // 3. LIVE_CAPTION đi qua cùng cổng submitInputSuspend -> nhận cả 2 câu ngữ cảnh trước đó
        liveCaptionActive = true
        pipeline.submitInputSuspend(
            TranslationInput.LiveCaption(CaptionData("Don't lie to me now!", Rect()), skipDebounce = true)
        )
        advanceTimeBy(1_200L)
        runCurrent()
        assertEquals("AI: Đừng nói dối tôi lúc này!", pipeline.subtitle.value.translatedText)
        assertEquals(
            listOf("Where were you last night?", "I told you I was working."),
            seenContexts.last()
        )

        pipeline.close()
    }

    @Test
    fun `rapid Audio partials do not starve live draft display and VoskSttManager chunks long utterances`() = runTest {
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                delay(15L)
                "nháp: $text (tiếng Việt)"
            },
            accurateTranslateOverride = { _, _ -> null }
        )

        val partials = listOf(
            "it threads",
            "it threads and then",
            "it threads and then we",
            "it threads and then we analyze",
            "it threads and then we analyze it",
            "it threads and then we analyze it now"
        )
        // Bắn Partial liên tục mỗi 50ms (nhanh hơn mọi debounce cũ 220ms) -> vẫn phải hiển thị bản nháp kịp thời
        for (p in partials) {
            pipeline.submitInput(TranslationInput.AudioDraft(p))
            advanceTimeBy(50L)
            runCurrent()
        }
        advanceTimeBy(250L)
        runCurrent()

        assertEquals("it threads and then we analyze it now", pipeline.subtitle.value.originalText)
        assertEquals("nháp: it threads and then we analyze it now (tiếng Việt)", pipeline.subtitle.value.translatedText)
        assertEquals(true, pipeline.subtitle.value.isDraft)

        // Kiểm tra ngưỡng tự ngắt câu dài của Vosk
        assertFalse(VoskSttManager.shouldForceFinalizePartial("short sentence with six words only"))
        assertEquals(
            true,
            VoskSttManager.shouldForceFinalizePartial(
                "one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen"
            )
        )
        pipeline.close()
    }

    @Test
    fun `OCR skips stale queued frames and cancels outdated slow Google HTTP upgrades`() = runTest {
        val httpRequested = mutableListOf<String>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                when (text) {
                    "Old subtitle one" -> "Phụ đề cũ một"
                    "Latest subtitle two" -> "Phụ đề mới hai"
                    else -> null
                }
            },
            accurateTranslateOverride = { text, _ ->
                httpRequested.add(text)
                delay(2_000L)
                when (text) {
                    "Old subtitle one" -> "Phụ đề cũ một (HTTP)"
                    "Latest subtitle two" -> "Phụ đề mới hai (HTTP)"
                    else -> null
                }
            }
        )

        // Khung OCR 1 tới -> hiện ngay bản ML Kit, HTTP bắt đầu chạy chậm 2s ở nền
        pipeline.submitInput(TranslationInput.OcrText("Old subtitle one"))
        advanceTimeBy(50L)
        runCurrent()
        assertEquals("Phụ đề cũ một", pipeline.subtitle.value.translatedText)

        // Chỉ 200ms sau khung OCR 2 tới -> phải hiện ngay khung 2 (không chờ 2s của khung 1) và hủy HTTP cũ
        pipeline.submitInput(TranslationInput.OcrText("Latest subtitle two"))
        advanceTimeBy(50L)
        runCurrent()
        assertEquals("Phụ đề mới hai", pipeline.subtitle.value.translatedText)

        // Sau 2.1s -> chỉ nâng cấp khung 2, khung 1 không được ghi đè ngược lên
        advanceTimeBy(2_100L)
        runCurrent()
        assertEquals("Phụ đề mới hai (HTTP)", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `GOOGLE_HTTP provider bypasses AI while GEMINI_ONLY skips redundant HTTP and falls back on 429`() = runTest {
        // 1. Chế độ GOOGLE_HTTP: gọi thẳng Google HTTP, không gọi AI
        SettingsRepository.resetForTest(
            SubtitleSettings(
                movieMode = true,
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.GOOGLE_HTTP.code,
                geminiApiKey = "test-key"
            ),
            quotaDate = "2026-12-24"
        )
        var aiCalls = 0
        val httpPipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { _, _ -> "Chờ đã bạn ơi" },
            accurateTranslateOverride = { _, _ -> "Khoan đã cậu ơi" },
            refineBatchOverride = { _, _, _ ->
                aiCalls++
                AiRefineResult.Success(mapOf(0 to "AI không nên được gọi"))
            },
            cooldownRemainingOverride = { 0L }
        )

        httpPipeline.submitInput(TranslationInput.AudioFinal("Hold on my friend"))
        advanceTimeBy(1_500L)
        runCurrent()
        assertEquals("Khoan đã cậu ơi", httpPipeline.subtitle.value.translatedText)
        assertEquals(0, aiCalls)
        httpPipeline.close()

        // 2. Chế độ GEMINI_ONLY khi Gemini hết quota/Skipped -> tự fallback sang Google HTTP
        SettingsRepository.resetForTest(
            SubtitleSettings(
                movieMode = true,
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.GEMINI_ONLY.code,
                geminiTriggerWords = 12,
                geminiApiKey = "test-key"
            ),
            quotaDate = "2026-12-24"
        )
        var directHttpCalls = 0
        var batchFallbackHttpCalls = 0
        val fallbackPipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { _, _ -> "Đừng di chuyển!" },
            accurateTranslateOverride = { _, _ ->
                directHttpCalls++
                "Đứng yên đó!"
            },
            accurateBatchOverride = { _, _ ->
                batchFallbackHttpCalls++
                mapOf(0 to "Đứng yên đó (HTTP fallback)!")
            },
            refineBatchOverride = { _, _, _ -> AiRefineResult.Skipped },
            cooldownRemainingOverride = { 0L },
            isAiRefineAvailableOverride = { true }
        )

        fallbackPipeline.submitInput(TranslationInput.AudioFinal("Don't move!"))
        advanceTimeBy(100L)
        runCurrent()
        // Không gọi Google HTTP ngay ở giữa
        assertEquals(0, directHttpCalls)
        assertEquals("Đừng di chuyển!", fallbackPipeline.subtitle.value.translatedText)

        // Khi AI trả Skipped sau mốc xả dự phòng (DEFAULT_IDLE_FLUSH_MS) -> tự fallback sang Google HTTP batch
        advanceTimeBy(AiDialogueBatcher.DEFAULT_IDLE_FLUSH_MS + 100L)
        runCurrent()
        assertEquals(1, batchFallbackHttpCalls)
        assertEquals("Đứng yên đó (HTTP fallback)!", fallbackPipeline.subtitle.value.translatedText)
        fallbackPipeline.close()
    }

    @Test
    fun `long 429 cooldown falls back to Google HTTP immediately and AI upgrade stays visible during active draft`() = runTest {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                movieMode = true,
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.GEMINI_ONLY.code,
                geminiTriggerWords = 6,
                geminiApiKey = "test-key",
                maxSubtitleLines = 2
            ),
            quotaDate = "2026-12-24"
        )

        // 1. Khi 429 có cooldown dài (120s) -> fallback ngay sang Google HTTP, không chờ 120s
        var currentCooldown = 0L
        val pipeline429 = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { _, _ -> "Bản ML Kit" },
            accurateBatchOverride = { _, _ -> mapOf(0 to "Bản HTTP cứu hộ ngay!") },
            refineBatchOverride = { _, _, _ ->
                currentCooldown = 120_000L
                AiRefineResult.RateLimited
            },
            cooldownRemainingOverride = { currentCooldown },
            isAiRefineAvailableOverride = { true }
        )
        pipeline429.submitInput(TranslationInput.AudioFinal("Watch out behind you!"))
        advanceTimeBy(1_200L)
        runCurrent()
        assertEquals("Bản HTTP cứu hộ ngay!", pipeline429.subtitle.value.translatedText)
        pipeline429.close()

        // 2. Khi câu 1 vừa được AI tinh chỉnh trong lúc câu 2 đang nói dở (isDraft=true) -> câu 1 vẫn cập nhật ngay
        val pipelineDraft = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                when (text) {
                    "Where were you?" -> "Bạn ở đâu?"
                    "I was at work" -> "Tôi ở chỗ làm"
                    else -> null
                }
            },
            refineBatchOverride = { _, targets, _ ->
                delay(500L)
                AiRefineResult.Success(targets.associate { it.id to "Tối qua anh ở đâu?" })
            },
            cooldownRemainingOverride = { 0L },
            isAiRefineAvailableOverride = { true }
        )
        pipelineDraft.submitInput(TranslationInput.AudioFinal("Where were you?"))
        advanceTimeBy(100L)
        runCurrent()
        // Người nói bắt đầu câu 2 -> overlay chuyển sang isDraft = true
        pipelineDraft.submitInput(TranslationInput.AudioDraft("I was at work"))
        advanceTimeBy(200L)
        runCurrent()
        assertEquals("Bạn ở đâu? Tôi ở chỗ làm", pipelineDraft.subtitle.value.translatedText)
        assertEquals(true, pipelineDraft.subtitle.value.isDraft)

        // Khi AI tinh chỉnh xong câu 1 -> cập nhật mượt tại chỗ, giữ nguyên phần nháp câu 2 ở đuôi
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals("Tối qua anh ở đâu? Tôi ở chỗ làm", pipelineDraft.subtitle.value.translatedText)
        assertEquals(true, pipelineDraft.subtitle.value.isDraft)

        // Từ nối đơn cụt ("then", "and", "uh") ở AUDIO bị lọc sạch, không đẩy dòng cũ lên
        pipelineDraft.submitInput(TranslationInput.AudioFinal("then"))
        pipelineDraft.submitInput(TranslationInput.AudioDraft("and"))
        advanceTimeBy(200L)
        runCurrent()
        assertEquals("Tối qua anh ở đâu? Tôi ở chỗ làm", pipelineDraft.subtitle.value.translatedText)
        assertEquals(true, TranslationPipeline.isStandaloneFillerOrConnector("then", SourceLanguage.ENGLISH))
        assertEquals(true, TranslationPipeline.isStandaloneFillerOrConnector("uh", SourceLanguage.ENGLISH))
        assertFalse(TranslationPipeline.isStandaloneFillerOrConnector("Stop!", SourceLanguage.ENGLISH))
        assertFalse(TranslationPipeline.isStandaloneFillerOrConnector("Wait", SourceLanguage.ENGLISH))
        pipelineDraft.close()
    }

    @Test
    fun `joinRollingTranscript flows regular sentences with spaces and starts new line on speaker dash`() {
        val joined = TranslationPipeline.joinRollingTranscript(
            listOf(
                "✦ Được.",
                "Này.",
                "Cậu đi đâu đấy?",
                "- Tôi đi mua cà phê.",
                "- Mua giúp tôi một ly nhé."
            )
        )
        assertEquals(
            "Được. Này. Cậu đi đâu đấy?\n- Tôi đi mua cà phê.\n- Mua giúp tôi một ly nhé.",
            joined
        )
    }

    @Test
    fun `Audio rolling buffer keeps more than maxSubtitleLines sentences so short replies do not erase context`() = runTest {
        SettingsRepository.resetForTest(
            SubtitleSettings(movieMode = true, aiRefineEnabled = false, maxSubtitleLines = 2),
            quotaDate = "2026-12-26"
        )
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                when (text) {
                    "We need to talk about the plan." -> "Chúng ta cần bàn về kế hoạch."
                    "Ok." -> "Được."
                    "Hey." -> "Này."
                    "Sure." -> "Chắc chắn rồi."
                    else -> null
                }
            },
            accurateTranslateOverride = { _, _ -> null }
        )

        pipeline.submitInput(TranslationInput.AudioFinal("We need to talk about the plan."))
        pipeline.submitInput(TranslationInput.AudioFinal("Ok."))
        pipeline.submitInput(TranslationInput.AudioFinal("Hey."))
        pipeline.submitInput(TranslationInput.AudioFinal("Sure."))
        advanceTimeBy(200L)
        runCurrent()

        assertEquals(
            "Chúng ta cần bàn về kế hoạch. Được. Này. Chắc chắn rồi.",
            pipeline.subtitle.value.translatedText
        )
        pipeline.close()
    }

    @Test
    fun `buildRollingDisplaySpans isolates pending text on new line in HYBRID and hides it in AI_ONLY`() {
        val segments = listOf(
            SubtitleDisplaySegment("Ta phải đi ngay.", isSettled = true),
            SubtitleDisplaySegment("Được.", isSettled = true),
            SubtitleDisplaySegment("Chìa khóa ở đâu?", isSettled = false),
            SubtitleDisplaySegment("Này.", isSettled = true),
            SubtitleDisplaySegment("Tôi nghĩ trên bàn", isSettled = false)
        )

        // HYBRID: cụm đã chốt sáng chảy liền ở trên, cụm chờ AI / nháp tách dòng mới bên dưới (không xô ngang)
        val hybridSpans = TranslationPipeline.buildRollingDisplaySpans(segments, aiOnlyMode = false)
        assertEquals(2, hybridSpans.size)
        assertEquals(FormattedSubtitleSpan("Ta phải đi ngay. Được.", isSettled = true), hybridSpans[0])
        assertEquals(
            FormattedSubtitleSpan("\nChìa khóa ở đâu? Này. Tôi nghĩ trên bàn", isSettled = false),
            hybridSpans[1]
        )

        // AI_ONLY: chỉ hiện tiền tố đã chốt liên tiếp (giữ đúng thứ tự thoại, không để "Này." nhảy lên trước câu chờ AI)
        val aiOnlySpans = TranslationPipeline.buildRollingDisplaySpans(segments, aiOnlyMode = true)
        assertEquals(
            listOf(FormattedSubtitleSpan("Ta phải đi ngay. Được.", isSettled = true)),
            aiOnlySpans
        )

        // Khi chưa có câu nào chốt ở AI_ONLY -> rỗng (ẩn khung)
        val allPending = listOf(SubtitleDisplaySegment("Đang chờ AI...", isSettled = false))
        assertEquals(emptyList<FormattedSubtitleSpan>(), TranslationPipeline.buildRollingDisplaySpans(allPending, aiOnlyMode = true))
    }

    @Test
    fun `Audio segments mark pending sentences settled after AI refine or fallback while trivial short replies settle immediately`() = runTest {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                movieMode = true,
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.GEMINI_ONLY.code,
                geminiTriggerWords = 12,
                geminiApiKey = "test-key"
            ),
            quotaDate = "2026-12-26"
        )
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                when (text) {
                    "Ok." -> "Được."
                    "Where did you hide the key?" -> "Bạn giấu chìa khóa ở đâu?"
                    else -> null
                }
            },
            refineBatchOverride = { _, targets, _ ->
                AiRefineResult.Success(targets.associate { it.id to "Cậu giấu chìa khóa đâu rồi?" })
            },
            cooldownRemainingOverride = { 0L },
            isAiRefineAvailableOverride = { true }
        )

        // 1. Câu ngắn miễn AI ("Ok.") chốt sáng ngay lập tức
        pipeline.submitInput(TranslationInput.AudioFinal("Ok."))
        advanceTimeBy(50L)
        runCurrent()
        assertEquals(listOf(SubtitleDisplaySegment("Được.", isSettled = true)), pipeline.subtitle.value.segments)

        // 2. Câu dài cần AI -> ban đầu isSettled = false (mờ ở Hybrid, ẩn ở 100% AI)
        pipeline.submitInput(TranslationInput.AudioFinal("Where did you hide the key?"))
        advanceTimeBy(50L)
        runCurrent()
        assertEquals(
            listOf(
                SubtitleDisplaySegment("Được.", isSettled = true),
                SubtitleDisplaySegment("Bạn giấu chìa khóa ở đâu?", isSettled = false)
            ),
            pipeline.subtitle.value.segments
        )

        // 3. Sau mốc xả dự phòng (DEFAULT_IDLE_FLUSH_MS) -> câu dài trả về từ AI và chuyển sang isSettled = true
        advanceTimeBy(AiDialogueBatcher.DEFAULT_IDLE_FLUSH_MS + 100L)
        runCurrent()
        assertEquals(
            listOf(
                SubtitleDisplaySegment("Được.", isSettled = true),
                SubtitleDisplaySegment("Cậu giấu chìa khóa đâu rồi?", isSettled = true)
            ),
            pipeline.subtitle.value.segments
        )
        pipeline.close()
    }

    @Test
    fun `AiDialogueBatcher triggers immediately on word count or sentence count OR logic and idle-flushes lone short sentence`() = runTest {
        val flushedBatches = mutableListOf<List<String>>()
        val batcher = AiDialogueBatcher(
            scope = backgroundScope,
            cooldownRemainingMs = { 0L },
            isActive = { true },
            resolveCurrentTranslation = { _, src -> "draft:$src" },
            refineBatch = { _, targets ->
                flushedBatches.add(targets.map { it.sourceText })
                AiRefineResult.Success(targets.associate { it.id to "ai:${it.sourceText}" })
            },
            onBatchRefined = { _, _ -> },
            batchConfigProvider = {
                AiBatchConfig(
                    minBatchWaitMs = AiDialogueBatcher.DEFAULT_IDLE_FLUSH_MS,
                    fastBatchWaitMs = 0L,
                    batchSize = 4,
                    contextWindow = 8,
                    triggerSentences = 3,
                    triggerWords = 10
                )
            },
            isRefineEnabledProvider = { true }
        )

        // 1. Một câu dài 11 từ (>= 10 từ) -> gọi ngay lập tức mà không cần đợi đủ 3 câu
        batcher.recordAndMaybeEnqueue(
            key = "long sentence",
            sourceText = "I think we really need to leave this building right now.",
            currentVi = "nháp",
            alreadyRefined = false,
            sourceLanguage = SourceLanguage.ENGLISH
        )
        runCurrent()
        assertEquals(1, flushedBatches.size)

        // 2. Ba câu ngắn (tổng 6 từ < 10 từ) -> câu 1 & 2 chưa gọi ngay, tới câu 3 đủ 3 câu thì gọi ngay lập tức
        batcher.recordAndMaybeEnqueue("s1", "Come here.", "Đến đây.", false, SourceLanguage.ENGLISH)
        batcher.recordAndMaybeEnqueue("s2", "Look up.", "Nhìn lên.", false, SourceLanguage.ENGLISH)
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(1, flushedBatches.size)

        batcher.recordAndMaybeEnqueue("s3", "Run now!", "Chạy ngay!", false, SourceLanguage.ENGLISH)
        runCurrent()
        assertEquals(2, flushedBatches.size)
        assertEquals(listOf("Come here.", "Look up.", "Run now!"), flushedBatches[1])

        // 3. Một câu lẻ ngắn (2 từ) rồi im lặng -> tự xả dự phòng sau DEFAULT_IDLE_FLUSH_MS (~1.1s)
        batcher.recordAndMaybeEnqueue("s4", "Stay calm.", "Bình tĩnh.", false, SourceLanguage.ENGLISH)
        advanceTimeBy(AiDialogueBatcher.DEFAULT_IDLE_FLUSH_MS - 300L)
        runCurrent()
        assertEquals(2, flushedBatches.size)

        advanceTimeBy(400L)
        runCurrent()
        assertEquals(3, flushedBatches.size)
        assertEquals(listOf("Stay calm."), flushedBatches[2])

        // 4. OCR immediateFlush = true -> gọi ngay kể cả câu ngắn 2 từ
        batcher.recordAndMaybeEnqueue("s5", "Watch out!", "Coi chừng!", false, SourceLanguage.ENGLISH, immediateFlush = true)
        runCurrent()
        assertEquals(4, flushedBatches.size)
    }

    @Test
    fun `AI_ONLY Audio skips ML Kit on drafts and AI sentences and omits blank drafts from prompts`() = runTest {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                movieMode = true,
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.GEMINI_ONLY.code,
                subtitleDisplayModeCode = SubtitleDisplayMode.AI_ONLY.code,
                geminiTriggerWords = 6,
                geminiApiKey = "test-key"
            ),
            quotaDate = "2026-12-26"
        )
        val fastCalls = mutableListOf<String>()
        val receivedTargets = mutableListOf<AiTargetItem>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                fastCalls.add(text)
                "ML:$text"
            },
            refineBatchOverride = { _, targets, _ ->
                receivedTargets.addAll(targets)
                AiRefineResult.Success(targets.associate { it.id to "AI: ${it.sourceText}" })
            },
            cooldownRemainingOverride = { 0L },
            isAiRefineAvailableOverride = { true }
        )

        // Draft bị bỏ qua hoàn toàn -> 0 gọi ML Kit
        pipeline.submitInput(TranslationInput.AudioDraft("I think we should"))
        advanceTimeBy(300L)
        runCurrent()
        assertEquals(emptyList<String>(), fastCalls)

        // Final đi thẳng lên AI không qua ML Kit
        pipeline.submitInput(TranslationInput.AudioFinal("I think we should go now."))
        runCurrent()
        assertEquals(emptyList<String>(), fastCalls)
        assertEquals(1, receivedTargets.size)
        assertEquals("", receivedTargets[0].currentVietnamese)
        assertEquals("AI: I think we should go now.", pipeline.subtitle.value.translatedText)

        // Kiểm tra prompt Gemini & Local bỏ "(draft: ...)" và bỏ context rỗng khi không có draft
        val geminiPayload = GeminiRefiner.buildDialoguePayload(
            context = listOf(AiContextPair("Pending", ""), AiContextPair("Prev.", "Trước.")),
            targets = listOf(AiTargetItem(0, "Let's go now.", ""))
        ).toString()
        assertFalse(geminiPayload.contains("(draft:"))
        assertFalse(geminiPayload.contains("Pending"))
        assertEquals(true, geminiPayload.contains("Trước."))

        val localPrompt = LocalLlmPromptBuilder.build(
            context = listOf(AiContextPair("Pending", ""), AiContextPair("Prev.", "Trước.")),
            targets = listOf(AiTargetItem(0, "Let's go now.", ""))
        )
        assertFalse(localPrompt.userPrompt.contains("(draft:"))
        assertFalse(localPrompt.userPrompt.contains("Pending"))
        assertEquals(true, localPrompt.userPrompt.contains("Trước."))

        pipeline.close()
    }

    @Test
    fun `AiDialogueBatcher preserves OCR immediateFlush while flushing and routes omitted AI items to HTTP fallback`() = runTest {
        val firstFlushGate = CompletableDeferred<AiRefineResult>()
        val flushedBatches = mutableListOf<List<String>>()
        val fallbackBatches = mutableListOf<List<Pair<String, String>>>()

        val batcher = AiDialogueBatcher(
            scope = backgroundScope,
            cooldownRemainingMs = { 0L },
            isActive = { true },
            resolveCurrentTranslation = { _, _ -> "" },
            refineBatch = { _, targets ->
                flushedBatches.add(targets.map { it.sourceText })
                when (flushedBatches.size) {
                    1 -> firstFlushGate.await()
                    // Lô 2 chỉ trả về ID 0, bỏ sót ID 1 -> ID 1 phải đi qua onBatchFallback
                    2 -> AiRefineResult.Success(mapOf(0 to "AI:${targets[0].sourceText}"))
                    else -> AiRefineResult.Success(targets.associate { it.id to "AI:${it.sourceText}" })
                }
            },
            onBatchRefined = { _, _ -> },
            onBatchFallback = { items -> fallbackBatches.add(items) },
            batchConfigProvider = {
                AiBatchConfig(
                    minBatchWaitMs = AiDialogueBatcher.DEFAULT_IDLE_FLUSH_MS,
                    fastBatchWaitMs = 0L,
                    batchSize = 4,
                    contextWindow = 8,
                    triggerSentences = 3,
                    triggerWords = 12
                )
            },
            isRefineEnabledProvider = { true }
        )

        // 1. Khung OCR 1 kích hoạt flush ngay và đang in-flight
        batcher.recordAndMaybeEnqueue("watch out", "Watch out!", "", false, SourceLanguage.ENGLISH, immediateFlush = true)
        runCurrent()
        assertEquals(1, flushedBatches.size)

        // 2. Khung OCR 2 (ngắn 2 từ) tới trong lúc lô 1 đang chạy -> vẫn giữ cờ immediateFlush để xả ngay sau lô 1 (không chờ 2.5s)
        batcher.recordAndMaybeEnqueue("run away", "Run away!", "", false, SourceLanguage.ENGLISH, immediateFlush = true)
        batcher.recordAndMaybeEnqueue("stay down", "Stay down!", "", false, SourceLanguage.ENGLISH, immediateFlush = false)
        runCurrent()
        assertEquals(1, flushedBatches.size)

        firstFlushGate.complete(AiRefineResult.Success(mapOf(0 to "AI:Watch out!")))
        runCurrent()
        // Xả ngay tại t=0ms sau khi lô 1 xong, không phải đợi 2.5s
        assertEquals(2, flushedBatches.size)
        assertEquals(listOf("Run away!", "Stay down!"), flushedBatches[1])
        // ID 1 bị AI bỏ sót -> đi qua onBatchFallback
        assertEquals(1, fallbackBatches.size)
        assertEquals(listOf("stay down" to "Stay down!"), fallbackBatches[0])
    }

    @Test
    fun `AI_ONLY Audio trims input, settles duplicate normalized keys, and falls back to HTTP on omitted AI IDs`() = runTest {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                movieMode = true,
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.GEMINI_ONLY.code,
                subtitleDisplayModeCode = SubtitleDisplayMode.AI_ONLY.code,
                geminiTriggerWords = 8,
                geminiApiKey = "test-key"
            ),
            quotaDate = "2026-12-26"
        )
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { _, _ -> null },
            accurateTranslateOverride = { _, _ -> null },
            accurateBatchOverride = { lines, _ ->
                lines.indices.associateWith { idx -> "HTTP: ${lines[idx]}" }
            },
            refineBatchOverride = { _, targets, _ ->
                // Chỉ trả về câu đầu (bỏ sót câu 2 để kiểm tra HTTP fallback)
                AiRefineResult.Success(mapOf(0 to "AI: Cậu đang đi đâu?"))
            },
            cooldownRemainingOverride = { 0L },
            isAiRefineAvailableOverride = { true }
        )

        // Gửi 2 câu trùng normalized key (có khoảng trắng thừa & khác dấu câu) + 1 câu thứ 2 để chạm ngưỡng 2 câu
        pipeline.submitInput(TranslationInput.AudioFinal("  Where are you going  "))
        pipeline.submitInput(TranslationInput.AudioFinal("Where are you going?"))
        pipeline.submitInput(TranslationInput.AudioFinal("Wait for me outside."))
        runCurrent()

        val spans = TranslationPipeline.buildRollingDisplaySpans(pipeline.subtitle.value.segments, aiOnlyMode = true)
        assertEquals(
            listOf(
                FormattedSubtitleSpan(
                    "AI: Cậu đang đi đâu? AI: Cậu đang đi đâu? HTTP: Wait for me outside.",
                    isSettled = true
                )
            ),
            spans
        )
        pipeline.close()
    }

    @Test
    fun `AiDialogueBatcher filters trivial fillers from context and streams partial lines before batch finishes`() = runTest {
        val receivedContexts = mutableListOf<List<String>>()
        val emittedBatches = mutableListOf<List<String>>()
        val secondLineGate = CompletableDeferred<Unit>()

        val batcher = AiDialogueBatcher(
            scope = backgroundScope,
            cooldownRemainingMs = { 0L },
            isActive = { true },
            resolveCurrentTranslation = { _, _ -> "" },
            refineBatch = { _, _ -> AiRefineResult.Skipped },
            refineBatchStreaming = { ctx, targets, onPartial ->
                receivedContexts.add(ctx.map { it.sourceText })
                onPartial(0, "Dòng 0 xong sớm!", "GEMINI_AI")
                secondLineGate.await()
                onPartial(1, "Dòng 1 xong sau!", "GEMINI_AI")
                AiRefineResult.Success(
                    mapOf(0 to "Dòng 0 xong sớm!", 1 to "Dòng 1 xong sau!"),
                    engineTag = "GEMINI_AI"
                )
            },
            onBatchRefined = { items, _ ->
                emittedBatches.add(items.map { it.translated })
            },
            batchConfigProvider = {
                AiBatchConfig(
                    minBatchWaitMs = 1_100L,
                    fastBatchWaitMs = 0L,
                    batchSize = 4,
                    contextWindow = 2,
                    triggerSentences = 2,
                    triggerWords = 12
                )
            },
            isRefineEnabledProvider = { true }
        )

        // Seed 2 câu có nghĩa + 3 câu đệm vô nghĩa -> chỉ 2 câu có nghĩa được chọn vào cửa sổ 2 câu ngữ cảnh
        batcher.recordAndMaybeEnqueue("c1", "Agent Miller is outside.", "Đặc vụ Miller đang ở ngoài.", true, SourceLanguage.ENGLISH)
        batcher.recordAndMaybeEnqueue("c2", "Sarah hid the files.", "Sarah đã giấu hồ sơ rồi.", true, SourceLanguage.ENGLISH)
        batcher.recordAndMaybeEnqueue("ok", "Okay.", "Được.", true, SourceLanguage.ENGLISH)
        batcher.recordAndMaybeEnqueue("yeah", "Yeah.", "Ừ.", true, SourceLanguage.ENGLISH)
        batcher.recordAndMaybeEnqueue("oh", "Oh.", "Ồ.", true, SourceLanguage.ENGLISH)

        batcher.recordAndMaybeEnqueue("t0", "Where is Miller now?", "", false, SourceLanguage.ENGLISH)
        batcher.recordAndMaybeEnqueue("t1", "Tell Sarah to run!", "", false, SourceLanguage.ENGLISH)
        runCurrent()

        // Câu [0] phải được phát lên UI ngay lập tức trước khi câu [1] hoàn tất!
        assertEquals(listOf(listOf("Agent Miller is outside.", "Sarah hid the files.")), receivedContexts)
        assertEquals(listOf(listOf("Dòng 0 xong sớm!")), emittedBatches)

        secondLineGate.complete(Unit)
        runCurrent()
        // Câu [1] phát tiếp và không bị phát trùng câu [0]
        assertEquals(listOf(listOf("Dòng 0 xong sớm!"), listOf("Dòng 1 xong sau!")), emittedBatches)
    }

    @Test
    fun `AiDialogueBatcher flushes completed sentences early when pending plus active draft hits word threshold and waits for complete long sentence`() = runTest {
        val flushedBatches = mutableListOf<List<String>>()
        val batcher = AiDialogueBatcher(
            scope = backgroundScope,
            cooldownRemainingMs = { 0L },
            isActive = { true },
            resolveCurrentTranslation = { _, _ -> "" },
            refineBatch = { _, targets ->
                flushedBatches.add(targets.map { it.sourceText })
                AiRefineResult.Success(targets.associate { it.id to "ai:${it.sourceText}" })
            },
            onBatchRefined = { _, _ -> },
            batchConfigProvider = {
                AiBatchConfig(
                    minBatchWaitMs = AiDialogueBatcher.DEFAULT_IDLE_FLUSH_MS,
                    fastBatchWaitMs = 0L,
                    batchSize = 4,
                    contextWindow = 8,
                    triggerSentences = null,
                    triggerWords = 10,
                    countActiveDraftTowardsWords = true
                )
            },
            isRefineEnabledProvider = { true }
        )

        // 1. Khi chưa có câu hoàn chỉnh nào, câu nháp dài 12 từ (> 10 từ) tuyệt đối KHÔNG xả sớm
        batcher.updateActiveDraft("One two three four five six seven eight nine ten eleven twelve", SourceLanguage.ENGLISH)
        runCurrent()
        assertEquals(0, flushedBatches.size)

        // 2. Câu 1 hoàn chỉnh 8 từ (draft đã xóa về 0) -> chưa chạm ngưỡng 10 từ nên chưa xả ngay
        batcher.updateActiveDraft(null, SourceLanguage.ENGLISH)
        batcher.recordAndMaybeEnqueue(
            key = "one two three four five six seven eight",
            sourceText = "One two three four five six seven eight.",
            currentVi = "",
            alreadyRefined = false,
            sourceLanguage = SourceLanguage.ENGLISH
        )
        runCurrent()
        assertEquals(0, flushedBatches.size)

        // 3. Nháp câu 2 có 1 từ (8 + 1 = 9 < 10) -> vẫn chưa xả
        batcher.updateActiveDraft("Nine", SourceLanguage.ENGLISH)
        runCurrent()
        assertEquals(0, flushedBatches.size)

        // 4. Nháp câu 2 lên 2 từ (8 + 2 = 10 >= 10) -> cắt ngay câu 1 đã hoàn chỉnh đẩy lên AI (0ms), không gửi nháp câu 2
        batcher.updateActiveDraft("Nine ten", SourceLanguage.ENGLISH)
        runCurrent()
        assertEquals(listOf(listOf("One two three four five six seven eight.")), flushedBatches)
    }

    @Test
    fun `AI_ONLY Audio uses active AudioDraft words to cut and flush completed sentence early without double-counting final sentence`() = runTest {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                movieMode = true,
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.GEMINI_ONLY.code,
                subtitleDisplayModeCode = SubtitleDisplayMode.AI_ONLY.code,
                geminiTriggerWords = 10,
                geminiApiKey = "test-key"
            ),
            quotaDate = "2026-12-26"
        )
        val fastCalls = mutableListOf<String>()
        val flushedBatches = mutableListOf<List<String>>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                fastCalls.add(text)
                "ML:$text"
            },
            refineBatchOverride = { _, targets, _ ->
                flushedBatches.add(targets.map { it.sourceText })
                AiRefineResult.Success(targets.associate { it.id to "AI:${it.sourceText}" })
            },
            cooldownRemainingOverride = { 0L },
            isAiRefineAvailableOverride = { true }
        )

        // 1. Nháp câu 1 dài 7 từ rồi chốt thành câu 1 dài 8 từ -> draft câu 1 phải được xóa nên 8 + 0 < 10 (không tính trùng thành 15)
        pipeline.submitInput(TranslationInput.AudioDraft("One two three four five six seven"))
        pipeline.submitInput(TranslationInput.AudioFinal("One two three four five six seven eight."))
        runCurrent()
        assertEquals(emptyList<String>(), fastCalls)
        assertEquals(0, flushedBatches.size)

        // 2. Nháp câu 2 xuất hiện 2 từ -> 8 + 2 = 10 >= 10 -> xả ngay câu 1 ở 0ms (vẫn 0 lần gọi ML Kit)
        pipeline.submitInput(TranslationInput.AudioDraft("Nine ten"))
        runCurrent()
        assertEquals(emptyList<String>(), fastCalls)
        assertEquals(listOf(listOf("One two three four five six seven eight.")), flushedBatches)

        pipeline.close()
    }

    @Test
    fun `AiDialogueBatcher respects disabled draft counting, custom idle timeout, and expands maxPending for batchSize 6`() = runTest {
        val flushedBatches = mutableListOf<List<String>>()
        val batcher = AiDialogueBatcher(
            scope = backgroundScope,
            cooldownRemainingMs = { 0L },
            isActive = { true },
            resolveCurrentTranslation = { _, _ -> "" },
            refineBatch = { _, targets ->
                flushedBatches.add(targets.map { it.sourceText })
                AiRefineResult.Success(targets.associate { it.id to "ai:${it.sourceText}" })
            },
            onBatchRefined = { _, _ -> },
            batchConfigProvider = {
                AiBatchConfig(
                    minBatchWaitMs = 2_000L,
                    fastBatchWaitMs = 0L,
                    batchSize = 6,
                    contextWindow = 8,
                    triggerSentences = null,
                    triggerWords = 30,
                    countActiveDraftTowardsWords = false
                )
            },
            isRefineEnabledProvider = { true }
        )

        // Khi tắt countActiveDraftTowardsWords, draft 25 từ không kích xả sớm câu 1 (8 từ)
        batcher.recordAndMaybeEnqueue("s1", "One two three four five six seven eight.", "", false, SourceLanguage.ENGLISH)
        batcher.updateActiveDraft("a b c d e f g h i j k l m n o p q r s t u v w x y", SourceLanguage.ENGLISH)
        advanceTimeBy(1_500L)
        runCurrent()
        assertEquals(0, flushedBatches.size)

        // Sau đúng mốc 2.0s tùy chỉnh -> xả câu 1
        advanceTimeBy(600L)
        runCurrent()
        assertEquals(1, flushedBatches.size)

        // Với batchSize = 6 và triggerWords = 30 -> gom đủ 6 câu ngắn (12 từ) mà không bị evict ở câu thứ 6
        for (i in 1..5) {
            batcher.recordAndMaybeEnqueue("short$i", "Come now $i.", "", false, SourceLanguage.ENGLISH)
        }
        runCurrent()
        assertEquals(1, flushedBatches.size)
        batcher.recordAndMaybeEnqueue("short6", "Come now 6.", "", false, SourceLanguage.ENGLISH)
        runCurrent()
        assertEquals(2, flushedBatches.size)
        assertEquals(6, flushedBatches[1].size)
    }

    @Test
    fun `OCR subtitle stays visible past 8s pause in Movie Mode and clears only on OcrBlank`() = runTest {
        SettingsRepository.resetForTest(
            SubtitleSettings(movieMode = true, aiRefineEnabled = false),
            quotaDate = "2026-12-27"
        )
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { _, _ -> "Đừng bỏ cuộc!" },
            accurateTranslateOverride = { _, _ -> null }
        )

        pipeline.submitInput(TranslationInput.OcrText("Don't give up!"))
        advanceTimeBy(100L)
        runCurrent()
        assertEquals("Đừng bỏ cuộc!", pipeline.subtitle.value.translatedText)

        // Tạm dừng phim 15 giây trong OCR mode -> phụ đề tĩnh vẫn phải giữ nguyên trên màn hình
        advanceTimeBy(15_000L)
        runCurrent()
        assertEquals("Đừng bỏ cuộc!", pipeline.subtitle.value.translatedText)

        // Khi khung OCR trống thực sự -> xóa ngay
        pipeline.submitInput(TranslationInput.OcrBlank)
        runCurrent()
        assertEquals("", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `AiDialogueBatcher cancelTimer cancels pending timer without cancelling in-flight flush while invalidateGeneration cancels both`() = runTest {
        val flushGate = CompletableDeferred<AiRefineResult>()
        val refined = mutableListOf<String>()
        var flushCalls = 0

        val batcher = AiDialogueBatcher(
            scope = backgroundScope,
            cooldownRemainingMs = { 0L },
            isActive = { true },
            resolveCurrentTranslation = { _, _ -> "" },
            refineBatch = { _, _ ->
                flushCalls++
                flushGate.await()
            },
            onBatchRefined = { items, _ -> items.forEach { refined.add(it.translated) } },
            batchConfigProvider = {
                AiBatchConfig(
                    minBatchWaitMs = 1_000L,
                    fastBatchWaitMs = 0L,
                    batchSize = 4,
                    contextWindow = 8,
                    triggerSentences = 2,
                    triggerWords = 12
                )
            },
            isRefineEnabledProvider = { true }
        )

        // 1. Timer đang chờ (chưa flush) -> cancelTimer() phải hủy được timer
        batcher.recordAndMaybeEnqueue("wait1", "Stay here.", "", false, SourceLanguage.ENGLISH)
        advanceTimeBy(300L)
        runCurrent()
        batcher.cancelTimer()
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(0, flushCalls)

        // 2. Khi flush đã bắt đầu chạy -> cancelTimer() KHÔNG được hủy request đang in-flight
        batcher.recordAndMaybeEnqueue("wait2", "Watch out now!", "", false, SourceLanguage.ENGLISH)
        runCurrent()
        assertEquals(1, flushCalls)

        batcher.cancelTimer()
        runCurrent()
        assertFalse("cancelTimer không được hủy flush đang chạy", flushGate.isCancelled)

        flushGate.complete(
            AiRefineResult.Success(mapOf(0 to "Ở yên đây.", 1 to "Coi chừng kìa!"))
        )
        runCurrent()
        assertEquals(listOf("Ở yên đây.", "Coi chừng kìa!"), refined)

        // 3. Ngược lại invalidateGeneration() phải hủy cả flush đang chạy
        val secondGate = CompletableDeferred<AiRefineResult>()
        var secondCancelled = false
        val batcher2 = AiDialogueBatcher(
            scope = backgroundScope,
            cooldownRemainingMs = { 0L },
            isActive = { true },
            resolveCurrentTranslation = { _, _ -> "" },
            refineBatch = { _, _ ->
                try {
                    secondGate.await()
                } finally {
                    secondCancelled = true
                }
            },
            onBatchRefined = { _, _ -> },
            batchConfigProvider = {
                AiBatchConfig(
                    minBatchWaitMs = 1_000L,
                    fastBatchWaitMs = 0L,
                    batchSize = 4,
                    contextWindow = 8,
                    triggerSentences = 1,
                    triggerWords = 12
                )
            },
            isRefineEnabledProvider = { true }
        )
        batcher2.recordAndMaybeEnqueue("g1", "Don't move!", "", false, SourceLanguage.ENGLISH)
        runCurrent()
        batcher2.invalidateGeneration()
        runCurrent()
        assertTrue(secondCancelled)
    }

    @Test
    fun `AiDialogueBatcher replays streamed translation when duplicate sentence arrives while key is still in-flight`() = runTest {
        val secondLineGate = CompletableDeferred<Unit>()
        val emitted = mutableListOf<Pair<String, String>>()

        val batcher = AiDialogueBatcher(
            scope = backgroundScope,
            cooldownRemainingMs = { 0L },
            isActive = { true },
            resolveCurrentTranslation = { _, _ -> "" },
            refineBatch = { _, _ -> AiRefineResult.Skipped },
            refineBatchStreaming = { _, _, onPartial ->
                onPartial(0, "Coi chừng!", "GEMINI_AI")
                secondLineGate.await()
                onPartial(1, "Cây cầu sắp sập!", "GEMINI_AI")
                AiRefineResult.Success(
                    mapOf(0 to "Coi chừng!", 1 to "Cây cầu sắp sập!"),
                    engineTag = "GEMINI_AI"
                )
            },
            onBatchRefined = { items, _ ->
                items.forEach { emitted.add(it.key to it.translated) }
            },
            batchConfigProvider = {
                AiBatchConfig(
                    minBatchWaitMs = 1_000L,
                    fastBatchWaitMs = 0L,
                    batchSize = 4,
                    contextWindow = 8,
                    triggerSentences = 2,
                    triggerWords = 12
                )
            },
            isRefineEnabledProvider = { true }
        )

        batcher.recordAndMaybeEnqueue("watch out", "Watch out!", "", false, SourceLanguage.ENGLISH)
        batcher.recordAndMaybeEnqueue("the bridge is falling", "The bridge is falling!", "", false, SourceLanguage.ENGLISH)
        runCurrent()
        assertEquals(listOf("watch out" to "Coi chừng!"), emitted)

        // Câu "Watch out!" lặp lại lần 2 trong lúc ID 1 của lô vẫn đang chạy -> phải nhận ngay bản dịch đã stream để không kẹt isSettled=false
        batcher.recordAndMaybeEnqueue("watch out", "Watch out!", "", false, SourceLanguage.ENGLISH)
        runCurrent()
        assertEquals(
            listOf("watch out" to "Coi chừng!", "watch out" to "Coi chừng!"),
            emitted
        )

        secondLineGate.complete(Unit)
        runCurrent()
        assertEquals(
            listOf(
                "watch out" to "Coi chừng!",
                "watch out" to "Coi chừng!",
                "the bridge is falling" to "Cây cầu sắp sập!"
            ),
            emitted
        )
    }

    @Test
    fun `toggling AI off mid-pipeline settles pending items instead of leaving them unsettled`() = runTest {
        var aiEnabled = true
        SettingsRepository.resetForTest(
            SubtitleSettings(
                movieMode = true,
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.GEMINI_ONLY.code,
                subtitleDisplayModeCode = SubtitleDisplayMode.HYBRID.code,
                geminiApiKey = "test-key"
            ),
            quotaDate = "2026-12-28"
        )
        val fastGate = CompletableDeferred<String>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                if (text == "Where did you go?") fastGate.await() else "Nháp ML"
            },
            refineBatchOverride = { _, _, _ -> AiRefineResult.Skipped },
            cooldownRemainingOverride = { 0L },
            isAiRefineAvailableOverride = { aiEnabled }
        )

        pipeline.submitInput(TranslationInput.AudioFinal("Where did you go?"))
        runCurrent()
        // ML Kit trả về khi AI đang bật -> publishFinal tạo HistoryItem(isSettled = false)
        // Sau đó AI bị tắt ngay trước khi batcher nhận (mô phỏng bằng việc tắt AI trong callback)
        fastGate.complete("Bạn đã đi đâu?")
        runCurrent()
        assertEquals(listOf(SubtitleDisplaySegment("Bạn đã đi đâu?", isSettled = false)), pipeline.subtitle.value.segments)

        // Người dùng tắt AI -> câu mới đi vào batcher bị từ chối nhưng vẫn tự settle sạch
        aiEnabled = false
        SettingsRepository.update(persist = false) { it.copy(aiRefineEnabled = false) }
        pipeline.recordAndMaybeEnqueueAi(
            key = AiDialogueBatcher.normalizeCacheKey("Where did you go?"),
            sourceText = "Where did you go?",
            currentVi = "Bạn đã đi đâu?",
            alreadyRefined = false
        )
        runCurrent()
        assertEquals(listOf(SubtitleDisplaySegment("Bạn đã đi đâu?", isSettled = true)), pipeline.subtitle.value.segments)
        pipeline.close()
    }
}
