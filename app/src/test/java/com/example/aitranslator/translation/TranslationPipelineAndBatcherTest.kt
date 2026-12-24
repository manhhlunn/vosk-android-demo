package com.example.aitranslator.translation

import android.graphics.Rect
import com.example.aitranslator.audio.VoskSttManager
import com.example.aitranslator.livecaption.CaptionData
import com.example.aitranslator.livecaption.LiveCaptionCoordinator
import com.example.aitranslator.settings.AiProviderMode
import com.example.aitranslator.settings.AiSpeedProfile
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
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
            "Đừng bắn!\nBỏ vũ khí xuống!",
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
            speedProfileProvider = { AiSpeedProfile.FAST },
            isRefineEnabledProvider = { true }
        )

        // Đẩy 2 câu để bắt đầu xả lô 1 sau fastBatchWaitMs (500ms)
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
        advanceTimeBy(AiSpeedProfile.FAST.minBatchWaitMs)
        runCurrent()
        advanceTimeBy(AiSpeedProfile.FAST.minBatchWaitMs)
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
        assertEquals("✦ Đừng bắn em!", pipeline.subtitle.value.translatedText)
        assertFalse("LOCAL_ONLY OCR không nên chờ Google HTTP", googleCalled)
        pipeline.close()
    }

    @Test
    fun `unified submitInput routes Audio, OCR, and LiveCaption through one shared AiDialogueBatcher`() = runTest {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                movieMode = true,
                aiRefineEnabled = true,
                aiSpeedCode = AiSpeedProfile.FAST.code,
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
        assertEquals("✦ AI: Tối qua bạn ở đâu?", pipeline.subtitle.value.translatedText)

        // 2. OCR đi qua cổng submitInput -> nhận ngay ngữ cảnh câu Audio trước đó từ cùng batcher
        pipeline.submitInput(TranslationInput.OcrText("I told you I was working."))
        advanceTimeBy(1_200L)
        runCurrent()
        assertEquals("✦ AI: Tôi bảo bạn tôi đang làm.", pipeline.subtitle.value.translatedText)
        assertEquals(listOf("Where were you last night?"), seenContexts.last())

        // 3. LIVE_CAPTION đi qua cùng cổng submitInputSuspend -> nhận cả 2 câu ngữ cảnh trước đó
        liveCaptionActive = true
        pipeline.submitInputSuspend(
            TranslationInput.LiveCaption(CaptionData("Don't lie to me now!", Rect()), skipDebounce = true)
        )
        advanceTimeBy(1_200L)
        runCurrent()
        assertEquals("✦ AI: Đừng nói dối tôi lúc này!", pipeline.subtitle.value.translatedText)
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
                aiSpeedCode = AiSpeedProfile.FAST.code,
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

        // Khi AI trả Skipped -> tự fallback sang Google HTTP batch
        advanceTimeBy(1_200L)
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
                aiSpeedCode = AiSpeedProfile.FAST.code,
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
        assertEquals("Bạn ở đâu?\nTôi ở chỗ làm", pipelineDraft.subtitle.value.translatedText)
        assertEquals(true, pipelineDraft.subtitle.value.isDraft)

        // Khi AI tinh chỉnh xong câu 1 -> dòng 1 đổi sang bản AI có ký hiệu ✦ ngay, giữ nguyên dòng nháp câu 2
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals("✦ Tối qua anh ở đâu?\nTôi ở chỗ làm", pipelineDraft.subtitle.value.translatedText)
        assertEquals(true, pipelineDraft.subtitle.value.isDraft)

        // Từ nối đơn cụt ("then", "and", "uh") ở AUDIO bị lọc sạch, không đẩy dòng cũ lên
        pipelineDraft.submitInput(TranslationInput.AudioFinal("then"))
        pipelineDraft.submitInput(TranslationInput.AudioDraft("and"))
        advanceTimeBy(200L)
        runCurrent()
        assertEquals("✦ Tối qua anh ở đâu?\nTôi ở chỗ làm", pipelineDraft.subtitle.value.translatedText)
        assertEquals(true, TranslationPipeline.isStandaloneFillerOrConnector("then", SourceLanguage.ENGLISH))
        assertEquals(true, TranslationPipeline.isStandaloneFillerOrConnector("uh", SourceLanguage.ENGLISH))
        assertFalse(TranslationPipeline.isStandaloneFillerOrConnector("Stop!", SourceLanguage.ENGLISH))
        assertFalse(TranslationPipeline.isStandaloneFillerOrConnector("Wait", SourceLanguage.ENGLISH))
        pipelineDraft.close()
    }
}
