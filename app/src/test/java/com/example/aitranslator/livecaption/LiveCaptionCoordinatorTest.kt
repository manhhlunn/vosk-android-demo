package com.example.aitranslator.livecaption

import android.graphics.Rect
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.SubtitleDisplayMode
import com.example.aitranslator.settings.SubtitleSettings
import com.example.aitranslator.translation.AiRefineResult
import com.example.aitranslator.translation.FormattedSubtitleSpan
import com.example.aitranslator.translation.TranslationPipeline
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class LiveCaptionCoordinatorTest {

    @Before
    fun setUp() {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                movieMode = true,
                aiRefineEnabled = false,
                geminiApiKey = "test-key",
                aiDailyLimit = 10,
                maxSubtitleLines = 2
            ),
            quotaDate = "2026-12-22"
        )
    }

    @After
    fun tearDown() {
        SettingsRepository.resetForTest()
    }

    @Test
    fun `upgrades evicted AI-refined line once without repeated Google calls`() = runTest {
        SettingsRepository.update(persist = false) {
            it.copy(aiRefineEnabled = true, geminiTriggerWords = 6)
        }
        val googleCalls = AtomicInteger(0)
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                when (text) {
                    "What are you doing?" -> "Bạn đang làm gì?"
                    "I am leaving now." -> "Tôi đang đi ngay."
                    "Wait for me here." -> "Đợi tôi ở đây."
                    else -> "Dịch nhanh"
                }
            },
            accurateTranslateOverride = { text, _ ->
                googleCalls.incrementAndGet()
                when (text) {
                    "What are you doing?" -> "Cậu đang làm gì vậy?"
                    "I am leaving now." -> "Tôi đi ngay đây."
                    "Wait for me here." -> "Đợi tôi ở đây nhé."
                    else -> "Dịch chuẩn"
                }
            },
            refineBatchOverride = { _, targets, _ ->
                AiRefineResult.Success(
                    targets.associate { it.id to "AI: ${it.currentVietnamese}" }
                )
            },
            cooldownRemainingOverride = { 0L }
        )

        val coordinator = LiveCaptionCoordinator(
            scope = backgroundScope,
            translationPipeline = pipeline,
            isLiveCaptionActive = { true },
            onUpdateOverlayBounds = {},
            cacheCapacity = 2
        )

        // 1. Dịch và tinh chỉnh AI dòng đầu (GEMINI_ONLY đẩy thẳng ML Kit -> AI, không gắn ký hiệu ✦, không gọi thừa Google HTTP)
        coordinator.handleCaptionData(CaptionData("What are you doing?", Rect()), skipDebounce = true)
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals("AI: Bạn đang làm gì?", pipeline.subtitle.value.translatedText)
        assertEquals(0, googleCalls.get())

        // 2. Thêm 2 câu khác để đẩy "What are you doing?" khỏi LRU cache (capacity = 2)
        coordinator.handleCaptionData(CaptionData("I am leaving now.", Rect()), skipDebounce = true)
        runCurrent()
        coordinator.handleCaptionData(CaptionData("Wait for me here.", Rect()), skipDebounce = true)
        runCurrent()

        // 3. Tắt AI để kiểm tra riêng nâng cấp Google HTTP khi câu cũ lặp lại nhiều lần
        SettingsRepository.update(persist = false) { it.copy(aiRefineEnabled = false) }
        val callsBeforeRepeat = googleCalls.get()

        coordinator.handleCaptionData(CaptionData("What are you doing?", Rect()), skipDebounce = true)
        runCurrent()
        coordinator.handleCaptionData(CaptionData("What are you doing?", Rect()), skipDebounce = true)
        runCurrent()
        coordinator.handleCaptionData(CaptionData("What are you doing?", Rect()), skipDebounce = true)
        runCurrent()

        assertEquals(callsBeforeRepeat + 1, googleCalls.get())
        assertEquals(
            "AI: Bạn đang làm gì? AI: Tôi đang đi ngay. AI: Đợi tôi ở đây. Cậu đang làm gì vậy?",
            pipeline.subtitle.value.translatedText
        )
        pipeline.close()
    }

    @Test
    fun `keeps previous draft visible when stopword is appended`() = runTest {
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                when (text) {
                    "Hello." -> "Xin chào."
                    "I went" -> "Tôi đã đi"
                    else -> null
                }
            },
            accurateTranslateOverride = { _, _ -> null }
        )
        val coordinator = LiveCaptionCoordinator(
            scope = backgroundScope,
            translationPipeline = pipeline,
            isLiveCaptionActive = { true },
            onUpdateOverlayBounds = {}
        )

        coordinator.handleCaptionData(CaptionData("Hello.\nI went", Rect()), skipDebounce = false)
        advanceTimeBy(500L)
        runCurrent()
        assertEquals("Xin chào. Tôi đã đi", pipeline.subtitle.value.translatedText)

        // Thêm từ nối "to" ở cuối dòng nháp -> không được làm biến mất "Tôi đã đi"
        coordinator.handleCaptionData(CaptionData("Hello.\nI went to", Rect()), skipDebounce = false)
        runCurrent()
        assertEquals("Xin chào. Tôi đã đi", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `does not collapse two lines to one when a new one-word draft begins`() = runTest {
        val fastCalls = CopyOnWriteArrayList<String>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                fastCalls.add(text)
                when (text) {
                    "Hello Sally." -> "Xin chào Sally."
                    "What's this?" -> "Cái gì thế này?"
                    "It's" -> "Đó là"
                    else -> null
                }
            },
            accurateTranslateOverride = { _, _ -> null }
        )
        val coordinator = LiveCaptionCoordinator(
            scope = backgroundScope,
            translationPipeline = pipeline,
            isLiveCaptionActive = { true },
            onUpdateOverlayBounds = {}
        )

        coordinator.handleCaptionData(CaptionData("Hello Sally.\nWhat's this?", Rect()), skipDebounce = true)
        runCurrent()
        assertEquals("Xin chào Sally. Cái gì thế này?", pipeline.subtitle.value.translatedText)

        // Khi Live Caption bắt đầu câu mới bằng 1 từ ("It's"), phải giữ nguyên các câu đã dịch, không dịch nháp 1 từ
        coordinator.handleCaptionData(CaptionData("Hello.\nHello Sally.\nWhat's this?\nIt's", Rect()), skipDebounce = false)
        advanceTimeBy(600L)
        runCurrent()
        assertEquals("Xin chào Sally. Cái gì thế này?", pipeline.subtitle.value.translatedText)
        assertFalse("Không được dịch nháp 1 từ 'It's'", fastCalls.contains("It's"))
        pipeline.close()
    }

    @Test
    fun `does not translate or cache one-word trailing draft when previous sentence just finished`() = runTest {
        val fastCalls = CopyOnWriteArrayList<String>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                fastCalls.add(text)
                when (text) {
                    "Line one." -> "Dòng một."
                    "Line two?" -> "Dòng hai?"
                    "And" -> "Và"
                    else -> null
                }
            },
            accurateTranslateOverride = { _, _ -> null }
        )
        val coordinator = LiveCaptionCoordinator(
            scope = backgroundScope,
            translationPipeline = pipeline,
            isLiveCaptionActive = { true },
            onUpdateOverlayBounds = {}
        )

        coordinator.handleCaptionData(CaptionData("Line one.\nLine two?\nAnd", Rect()), skipDebounce = false)
        advanceTimeBy(120L)
        runCurrent()
        assertEquals("Dòng một. Dòng hai?", pipeline.subtitle.value.translatedText)
        assertFalse("Không được dịch hay cache từ đơn 'And'", fastCalls.contains("And"))
        pipeline.close()
    }

    @Test
    fun `keeps previous draft when trailing stopword was previously cached in draftLineCache`() = runTest {
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                when (text) {
                    "Hello." -> "Xin chào."
                    "Did you wash your hands" -> "Bạn đã rửa tay"
                    "Did you wash your hands for" -> "Bạn đã rửa tay cho"
                    else -> null
                }
            },
            accurateTranslateOverride = { _, _ -> null }
        )
        val coordinator = LiveCaptionCoordinator(
            scope = backgroundScope,
            translationPipeline = pipeline,
            isLiveCaptionActive = { true },
            onUpdateOverlayBounds = {}
        )

        // Giả lập bản nháp cũ có "for" từng lọt vào draftLineCache trước đó
        coordinator.handleCaptionData(CaptionData("Hello.\nDid you wash your hands for", Rect()), skipDebounce = true)
        runCurrent()

        // Sau đó câu mới đi tới "Did you wash your hands" rồi thêm stopword "for"
        coordinator.handleCaptionData(CaptionData("Hello.\nDid you wash your hands", Rect()), skipDebounce = false)
        advanceTimeBy(600L)
        runCurrent()
        assertEquals("Xin chào. Bạn đã rửa tay", pipeline.subtitle.value.translatedText)

        coordinator.handleCaptionData(CaptionData("Hello.\nDid you wash your hands for", Rect()), skipDebounce = false)
        runCurrent()
        assertEquals("Xin chào. Bạn đã rửa tay", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `waits briefly for fast Google upgrade to avoid ML Kit double-flash`() = runTest {
        val displayed = CopyOnWriteArrayList<String>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                delay(10L)
                when (text) {
                    "What's this?" -> "Cái gì đây?"
                    "How are you?" -> "Bạn thế nào?"
                    else -> null
                }
            },
            accurateTranslateOverride = { text, _ ->
                when (text) {
                    "What's this?" -> {
                        delay(120L)
                        "Cái gì thế này?"
                    }
                    "How are you?" -> {
                        delay(600L)
                        "Bạn khỏe không?"
                    }
                    else -> null
                }
            }
        )
        val collectJob = backgroundScope.launch {
            pipeline.subtitle.collect { state ->
                if (state.translatedText.isNotBlank()) {
                    displayed.add(state.translatedText)
                }
            }
        }
        val coordinator = LiveCaptionCoordinator(
            scope = backgroundScope,
            translationPipeline = pipeline,
            isLiveCaptionActive = { true },
            onUpdateOverlayBounds = {}
        )

        // Google nhanh (120ms < 260ms): chỉ hiện 1 lần bản Google chuẩn, không nháy ML Kit trước
        coordinator.handleCaptionData(CaptionData("What's this?", Rect()), skipDebounce = false)
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(listOf("Cái gì thế này?"), displayed.distinct())

        // Google chậm (600ms > 260ms): hiện ML Kit sau ~350ms, rồi nâng cấp lên Google ở ~700ms
        displayed.clear()
        coordinator.handleCaptionData(CaptionData("How are you?", Rect()), skipDebounce = false)
        advanceTimeBy(400L)
        runCurrent()
        assertEquals("Cái gì thế này? Bạn thế nào?", pipeline.subtitle.value.translatedText)

        advanceTimeBy(400L)
        runCurrent()
        assertEquals("Cái gì thế này? Bạn khỏe không?", pipeline.subtitle.value.translatedText)

        collectJob.cancel()
        pipeline.close()
    }

    @Test
    fun `coalesces rapid mid-sentence drafts without starving continuous speech`() = runTest {
        val displayed = CopyOnWriteArrayList<String>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                when (text) {
                    "I want" -> "Tôi muốn"
                    "I want to go" -> "Tôi muốn đi"
                    "I want to go home." -> "Tôi muốn về nhà."
                    "One two" -> "Một hai"
                    "One two three" -> "Một hai ba"
                    "One two three four" -> "Một hai ba bốn"
                    "One two three four five" -> "Một hai ba bốn năm"
                    else -> null
                }
            },
            accurateTranslateOverride = { _, _ -> null }
        )
        val collectJob = backgroundScope.launch {
            pipeline.subtitle.collect { state ->
                if (state.translatedText.isNotBlank()) {
                    displayed.add(state.translatedText)
                }
            }
        }
        val coordinator = LiveCaptionCoordinator(
            scope = backgroundScope,
            translationPipeline = pipeline,
            isLiveCaptionActive = { true },
            onUpdateOverlayBounds = {},
            clockMs = { testScheduler.currentTime }
        )

        // 1. Câu kết thúc nhanh trong < 450ms -> gom gọn, không nháy bản nháp giữa câu
        coordinator.handleCaptionData(CaptionData("I want", Rect()), skipDebounce = false)
        advanceTimeBy(200L)
        runCurrent()
        coordinator.handleCaptionData(CaptionData("I want to go", Rect()), skipDebounce = false)
        advanceTimeBy(200L)
        runCurrent()
        coordinator.handleCaptionData(CaptionData("I want to go home.", Rect()), skipDebounce = false)
        advanceTimeBy(150L)
        runCurrent()
        assertEquals(listOf("Tôi muốn về nhà."), displayed.distinct())

        // 2. Nói liên tục không ngắt dấu câu (mỗi 300ms 1 từ) -> vẫn phải render bản nháp ở ~1000ms (không bị treo)
        displayed.clear()
        coordinator.handleCaptionData(CaptionData("One two", Rect()), skipDebounce = false)
        advanceTimeBy(300L)
        runCurrent()
        coordinator.handleCaptionData(CaptionData("One two three", Rect()), skipDebounce = false)
        advanceTimeBy(300L)
        runCurrent()
        coordinator.handleCaptionData(CaptionData("One two three four", Rect()), skipDebounce = false)
        advanceTimeBy(300L)
        runCurrent()
        coordinator.handleCaptionData(CaptionData("One two three four five", Rect()), skipDebounce = false)
        advanceTimeBy(150L)
        runCurrent()
        assertEquals("Tôi muốn về nhà. Một hai ba bốn năm", pipeline.subtitle.value.translatedText)

        collectJob.cancel()
        pipeline.close()
    }

    @Test
    fun `rolling buffer retains context across many short utterances, breaks on speaker dash, and clears on hide`() = runTest {
        SettingsRepository.update(persist = false) {
            it.copy(aiRefineEnabled = true, geminiTriggerWords = 10, maxSubtitleLines = 2)
        }
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                when (text) {
                    "We have to get out of here immediately." -> "Chúng ta phải ra khỏi đây ngay lập tức."
                    "Ok." -> "Được."
                    "Hey." -> "Này."
                    "- Are you sure?" -> "- Cậu chắc chứ?"
                    "- Yes, let's go." -> "- Ừ, đi thôi."
                    else -> null
                }
            },
            accurateTranslateOverride = { _, _ -> null },
            refineBatchOverride = { _, targets, _ ->
                AiRefineResult.Success(
                    targets.associate { target ->
                        val refined = when (target.sourceText) {
                            "We have to get out of here immediately." -> "Ta phải chuồn khỏi đây ngay!"
                            else -> target.currentVietnamese
                        }
                        target.id to refined
                    }
                )
            },
            cooldownRemainingOverride = { 0L },
            isAiRefineAvailableOverride = { true }
        )
        val coordinator = LiveCaptionCoordinator(
            scope = backgroundScope,
            translationPipeline = pipeline,
            isLiveCaptionActive = { true },
            onUpdateOverlayBounds = {}
        )

        // 1. Câu dài đầu tiên xuất hiện
        coordinator.handleCaptionData(
            CaptionData("We have to get out of here immediately.", Rect()),
            skipDebounce = true
        )
        runCurrent()
        assertEquals("Chúng ta phải ra khỏi đây ngay lập tức.", pipeline.subtitle.value.translatedText)

        // 2. Nhiều câu cực ngắn tới liên tiếp dù Google Live Caption đã cuộn mất câu dài -> không bị mất câu dài
        coordinator.handleCaptionData(CaptionData("Ok.\nHey.", Rect()), skipDebounce = true)
        runCurrent()
        assertEquals(
            "Chúng ta phải ra khỏi đây ngay lập tức. Được. Này.",
            pipeline.subtitle.value.translatedText
        )

        // 3. Đổi người nói ("- ") -> tự xuống dòng mới; đồng thời đủ ngưỡng 2 câu nên AI tinh chỉnh câu 1 ngay tại chỗ
        coordinator.handleCaptionData(CaptionData("Hey.\n- Are you sure?\n- Yes, let's go.", Rect()), skipDebounce = true)
        runCurrent()
        assertEquals(
            "Ta phải chuồn khỏi đây ngay! Được. Này.\n- Cậu chắc chứ?\n- Ừ, đi thôi.",
            pipeline.subtitle.value.translatedText
        )

        // 4. Live Caption đóng -> xóa sạch bộ đệm lịch sử
        coordinator.handleCaptionData(CaptionData("", Rect(), isVisible = false), skipDebounce = true)
        runCurrent()
        assertEquals("", pipeline.subtitle.value.translatedText)

        pipeline.close()
    }

    @Test
    fun `AI_ONLY mode skips ML Kit for drafts and AI sentences, enqueues immediately, and falls back lazily if AI fails`() = runTest {
        SettingsRepository.update(persist = false) {
            it.copy(
                aiRefineEnabled = true,
                subtitleDisplayModeCode = SubtitleDisplayMode.AI_ONLY.code,
                geminiTriggerWords = 6
            )
        }
        val fastCalls = CopyOnWriteArrayList<String>()
        val aiReceivedDrafts = CopyOnWriteArrayList<String>()
        var aiShouldSkip = false

        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                fastCalls.add(text)
                when (text) {
                    "Ok." -> "Được."
                    "Offline fallback sentence." -> "Câu cứu hộ offline."
                    else -> "ML:$text"
                }
            },
            accurateTranslateOverride = { _, _ -> null },
            accurateBatchOverride = { _, _ -> emptyMap() },
            refineBatchOverride = { _, targets, _ ->
                targets.forEach { aiReceivedDrafts.add(it.currentVietnamese) }
                if (aiShouldSkip) {
                    AiRefineResult.Skipped
                } else {
                    AiRefineResult.Success(targets.associate { it.id to "AI: ${it.sourceText}" })
                }
            },
            cooldownRemainingOverride = { 0L },
            isAiRefineAvailableOverride = { true }
        )
        val coordinator = LiveCaptionCoordinator(
            scope = backgroundScope,
            translationPipeline = pipeline,
            isLiveCaptionActive = { true },
            onUpdateOverlayBounds = {}
        )

        // 1. Nháp đang nói dở -> bỏ qua hoàn toàn (0 gọi ML Kit)
        coordinator.handleCaptionData(CaptionData("Where are we going", Rect()), skipDebounce = false)
        advanceTimeBy(600L)
        runCurrent()
        assertEquals(emptyList<String>(), fastCalls)

        // 2. Câu đã hoàn tất cần AI -> đẩy thẳng vào AI (0 gọi ML Kit, không đợi 80ms debounce, draft rỗng)
        coordinator.handleCaptionData(CaptionData("Where are we going right now?", Rect()), skipDebounce = false)
        runCurrent()
        assertEquals(emptyList<String>(), fastCalls)
        assertEquals(listOf(""), aiReceivedDrafts)
        assertEquals("AI: Where are we going right now?", pipeline.subtitle.value.translatedText)

        // 3. Câu ngắn miễn AI ("Ok.") -> dùng ML Kit nhanh và hiện ngay
        coordinator.handleCaptionData(CaptionData("Where are we going right now?\nOk.", Rect()), skipDebounce = false)
        runCurrent()
        assertEquals(listOf("Ok."), fastCalls)
        assertEquals(
            listOf(FormattedSubtitleSpan("AI: Where are we going right now? Được.", isSettled = true)),
            TranslationPipeline.buildRollingDisplaySpans(pipeline.subtitle.value.segments, aiOnlyMode = true)
        )

        // 4. Khi AI + Google HTTP đều thất bại -> cứu hộ lười bằng ML Kit để không mất câu
        aiShouldSkip = true
        coordinator.handleCaptionData(
            CaptionData("Ok.\nOffline fallback sentence.", Rect()),
            skipDebounce = false
        )
        advanceTimeBy(com.example.aitranslator.translation.AiDialogueBatcher.DEFAULT_IDLE_FLUSH_MS + 100L)
        runCurrent()
        assertEquals(listOf("Ok.", "Offline fallback sentence."), fastCalls)
        assertEquals(
            listOf(FormattedSubtitleSpan("AI: Where are we going right now? Được. Câu cứu hộ offline.", isSettled = true)),
            TranslationPipeline.buildRollingDisplaySpans(pipeline.subtitle.value.segments, aiOnlyMode = true)
        )

        pipeline.close()
    }

    @Test
    fun `AI_ONLY Live Caption deduplicates in-flight AI calls, preserves trivial replies across cancels, and ignores late results after hide`() = runTest {
        SettingsRepository.update(persist = false) {
            it.copy(
                aiRefineEnabled = true,
                subtitleDisplayModeCode = SubtitleDisplayMode.AI_ONLY.code,
                geminiTriggerWords = 6
            )
        }
        val firstBatchGate = CompletableDeferred<AiRefineResult>()
        val aiCallCount = AtomicInteger(0)
        val fastOkGate = CompletableDeferred<String>()

        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                when (text) {
                    "Ok." -> fastOkGate.await()
                    "Hey." -> "Này."
                    else -> "ML:$text"
                }
            },
            accurateTranslateOverride = { _, _ -> null },
            accurateBatchOverride = { _, _ -> emptyMap() },
            refineBatchOverride = { _, targets, _ ->
                val callNum = aiCallCount.incrementAndGet()
                if (callNum == 1) {
                    firstBatchGate.await()
                } else {
                    AiRefineResult.Success(targets.associate { it.id to "AI: ${it.sourceText}" })
                }
            },
            cooldownRemainingOverride = { 0L },
            isAiRefineAvailableOverride = { true }
        )
        val coordinator = LiveCaptionCoordinator(
            scope = backgroundScope,
            translationPipeline = pipeline,
            isLiveCaptionActive = { true },
            onUpdateOverlayBounds = {}
        )

        // 1. Câu hoàn tất đầu tiên bắt đầu gọi AI (đang in-flight, 6 từ >= ngưỡng 6 từ)
        coordinator.handleCaptionData(CaptionData("Where are we going right now?", Rect()), skipDebounce = false)
        runCurrent()
        assertEquals(1, aiCallCount.get())

        // 2. Các khung kế tiếp khi người nói bắt đầu câu mới vẫn chứa câu cũ -> KHÔNG được đẩy lặp vào AI
        coordinator.handleCaptionData(CaptionData("Where are we going right now?\nWe", Rect()), skipDebounce = false)
        coordinator.handleCaptionData(CaptionData("Where are we going right now?\nWe should", Rect()), skipDebounce = false)
        runCurrent()

        firstBatchGate.complete(AiRefineResult.Success(mapOf(0 to "AI: Ta đang đi đâu?")))
        runCurrent()
        assertEquals(1, aiCallCount.get())
        assertEquals("AI: Ta đang đi đâu?", pipeline.subtitle.value.translatedText)

        // 3. Câu ngắn "Ok." đang dịch chậm -> khung mới đẩy mất "Ok." và thêm "Hey." -> hủy job cũ nhưng "Ok." vẫn phải được dịch lại từ lịch sử
        coordinator.handleCaptionData(CaptionData("Ok.", Rect()), skipDebounce = false)
        runCurrent()
        coordinator.handleCaptionData(CaptionData("Hey.", Rect()), skipDebounce = false)
        fastOkGate.complete("Được.")
        runCurrent()
        assertEquals("AI: Ta đang đi đâu? Được. Này.", pipeline.subtitle.value.translatedText)

        // 4. Đóng Live Caption khi có câu AI đang chạy -> kết quả AI về trễ KHÔNG được làm sống lại phụ đề đã xóa
        val lateGate = CompletableDeferred<AiRefineResult>()
        val latePipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { _, _ -> null },
            refineBatchOverride = { _, _, _ -> lateGate.await() },
            cooldownRemainingOverride = { 0L },
            isAiRefineAvailableOverride = { true }
        )
        val lateCoordinator = LiveCaptionCoordinator(
            scope = backgroundScope,
            translationPipeline = latePipeline,
            isLiveCaptionActive = { true },
            onUpdateOverlayBounds = {}
        )
        lateCoordinator.handleCaptionData(CaptionData("Don't forget to bring the keys.", Rect()), skipDebounce = false)
        runCurrent()
        lateCoordinator.handleCaptionData(CaptionData("", Rect(), isVisible = false), skipDebounce = true)
        runCurrent()
        assertEquals("", latePipeline.subtitle.value.translatedText)

        lateGate.complete(AiRefineResult.Success(mapOf(0 to "AI: Đừng quên chìa khóa.")))
        runCurrent()
        assertEquals("", latePipeline.subtitle.value.translatedText)

        latePipeline.close()
        pipeline.close()
    }

    @Test
    fun `switching from non-AI or unsettled Hybrid cache to AI_ONLY never deadlocks subsequent subtitles`() = runTest {
        // 1. Bắt đầu ở chế độ tắt AI -> câu 1 được cache từ ML Kit và chốt ngay (isSettled = true)
        SettingsRepository.resetForTest(
            SubtitleSettings(
                movieMode = true,
                aiRefineEnabled = false,
                subtitleDisplayModeCode = SubtitleDisplayMode.HYBRID.code,
                geminiTriggerWords = 10
            ),
            quotaDate = "2026-12-26"
        )
        var aiAvailable = false
        val aiBatchGate = CompletableDeferred<AiRefineResult>()
        val aiTargetsSeen = CopyOnWriteArrayList<String>()

        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                when (text) {
                    "First cached offline sentence." -> "Câu một dịch offline."
                    "Second sentence pending AI." -> "Câu hai dịch nháp ML."
                    else -> "ML:$text"
                }
            },
            accurateTranslateOverride = { _, _ -> null },
            refineBatchOverride = { _, targets, _ ->
                targets.forEach { aiTargetsSeen.add(it.sourceText) }
                if (targets.any { it.sourceText == "Second sentence pending AI." } && !aiBatchGate.isCompleted) {
                    aiBatchGate.await()
                } else {
                    AiRefineResult.Success(targets.associate { it.id to "AI: ${it.sourceText}" })
                }
            },
            cooldownRemainingOverride = { 0L },
            isAiRefineAvailableOverride = { aiAvailable }
        )
        val coordinator = LiveCaptionCoordinator(
            scope = backgroundScope,
            translationPipeline = pipeline,
            isLiveCaptionActive = { true },
            onUpdateOverlayBounds = {}
        )

        coordinator.handleCaptionData(
            CaptionData("First cached offline sentence.", Rect()),
            skipDebounce = true
        )
        runCurrent()
        assertEquals("Câu một dịch offline.", pipeline.subtitle.value.translatedText)

        // 2. Bật AI (Hybrid) -> câu 2 được ML Kit cache (isSettled = false) nhưng AI chưa kịp trả về
        aiAvailable = true
        SettingsRepository.update(persist = false) {
            it.copy(
                aiRefineEnabled = true,
                subtitleDisplayModeCode = SubtitleDisplayMode.HYBRID.code,
                geminiTriggerWords = 15
            )
        }
        coordinator.handleCaptionData(
            CaptionData("First cached offline sentence.\nSecond sentence pending AI.", Rect()),
            skipDebounce = true
        )
        runCurrent()

        // Hủy timer lô cũ để mô phỏng câu 2 đã nằm trong cache chưa settle trước khi chuyển sang 100% AI
        pipeline.cancelAiBatchTimer()
        SettingsRepository.update(persist = false) {
            it.copy(
                subtitleDisplayModeCode = SubtitleDisplayMode.AI_ONLY.code,
                geminiTriggerWords = 8
            )
        }
        aiBatchGate.complete(AiRefineResult.Success(mapOf(0 to "AI: Câu hai đã chốt.")))

        // 3. Khung mới tới ở chế độ 100% AI kèm câu 3 -> câu 1 không chặn, câu 2 chưa settle phải được đẩy AI, câu 3 hiện tiếp bình thường
        coordinator.handleCaptionData(
            CaptionData("First cached offline sentence.\nSecond sentence pending AI.\nThird brand new sentence.", Rect()),
            skipDebounce = false
        )
        advanceTimeBy(1_500L)
        runCurrent()

        val aiOnlySpans = TranslationPipeline.buildRollingDisplaySpans(
            pipeline.subtitle.value.segments,
            aiOnlyMode = true
        )
        assertEquals(
            listOf(
                FormattedSubtitleSpan(
                    "Câu một dịch offline. AI: Second sentence pending AI. AI: Third brand new sentence.",
                    isSettled = true
                )
            ),
            aiOnlySpans
        )
        assertTrue(aiTargetsSeen.contains("Second sentence pending AI."))
        assertTrue(aiTargetsSeen.contains("Third brand new sentence."))

        pipeline.close()
    }

    @Test
    fun `AI_ONLY Live Caption cuts and flushes completed sentence 1 immediately when sentence 1 plus draft 2 hits word threshold while waiting for full long sentence`() = runTest {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                movieMode = true,
                aiRefineEnabled = true,
                subtitleDisplayModeCode = SubtitleDisplayMode.AI_ONLY.code,
                geminiTriggerWords = 10
            ),
            quotaDate = "2026-12-26"
        )
        val flushedBatches = CopyOnWriteArrayList<List<String>>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { _, _ -> null },
            refineBatchOverride = { _, targets, _ ->
                flushedBatches.add(targets.map { it.sourceText })
                AiRefineResult.Success(targets.associate { it.id to "AI: ${it.sourceText}" })
            },
            cooldownRemainingOverride = { 0L },
            isAiRefineAvailableOverride = { true }
        )
        val coordinator = LiveCaptionCoordinator(
            scope = backgroundScope,
            translationPipeline = pipeline,
            isLiveCaptionActive = { true },
            onUpdateOverlayBounds = {}
        )

        // 1. Câu 1 có 8 từ (< ngưỡng 10 từ) -> chưa gọi Gemini ngay ở 0ms
        coordinator.handleCaptionData(
            CaptionData("One two three four five six seven eight.", Rect()),
            skipDebounce = false
        )
        runCurrent()
        assertEquals(0, flushedBatches.size)

        // 2. Câu 2 mới đang nói dở 2 từ ("Nine ten") -> 8 + 2 = 10 >= 10 -> cắt ngay câu 1 đẩy lên Gemini (0ms), không cắt câu 2
        coordinator.handleCaptionData(
            CaptionData("One two three four five six seven eight.\nNine ten", Rect()),
            skipDebounce = false
        )
        runCurrent()
        assertEquals(listOf(listOf("One two three four five six seven eight.")), flushedBatches)

        // 3. Một câu duy nhất dài > 10 từ nhưng chưa kết thúc -> vẫn đợi trọn câu, không cắt ngang giữa chừng
        coordinator.handleCaptionData(
            CaptionData("Nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen", Rect()),
            skipDebounce = false
        )
        advanceTimeBy(800L)
        runCurrent()
        assertEquals(1, flushedBatches.size)

        // 4. Khi câu dài 11 từ kết thúc -> đẩy ngay trọn câu lên Gemini (0ms)
        coordinator.handleCaptionData(
            CaptionData("Nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen.", Rect()),
            skipDebounce = false
        )
        runCurrent()
        assertEquals(2, flushedBatches.size)
        assertEquals(
            listOf("Nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen."),
            flushedBatches[1]
        )

        pipeline.close()
    }

    @Test
    fun `comma-ending cached draft enqueues AI refinement when finalized alongside a new uncached line`() = runTest {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                movieMode = true,
                aiRefineEnabled = true,
                subtitleDisplayModeCode = SubtitleDisplayMode.HYBRID.code,
                geminiTriggerWords = 6,
                geminiApiKey = "test-key"
            ),
            quotaDate = "2026-12-28"
        )
        val refinedSources = CopyOnWriteArrayList<String>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                when (text) {
                    "Wait a second," -> "Chờ một chút,"
                    "Wait a second." -> "Chờ một chút."
                    "Where did everyone go right now?" -> "Mọi người đi đâu hết rồi?"
                    else -> "ML:$text"
                }
            },
            accurateTranslateOverride = { _, _ -> null },
            refineBatchOverride = { _, targets, _ ->
                targets.forEach { refinedSources.add(it.sourceText) }
                AiRefineResult.Success(targets.associate { it.id to "AI: ${it.sourceText}" })
            },
            cooldownRemainingOverride = { 0L },
            isAiRefineAvailableOverride = { true }
        )
        val coordinator = LiveCaptionCoordinator(
            scope = backgroundScope,
            translationPipeline = pipeline,
            isLiveCaptionActive = { true },
            onUpdateOverlayBounds = {}
        )

        // 1. Dòng kết thúc bằng dấu phẩy được cache (isCacheWorthy = true, isSettled = false) nhưng chưa hoàn chỉnh nên chưa gọi AI
        coordinator.handleCaptionData(CaptionData("Wait a second,", Rect()), skipDebounce = true)
        runCurrent()
        assertTrue(refinedSources.isEmpty())

        // 2. Dòng đó kết thúc bằng dấu chấm đi kèm một câu mới chưa có trong cache (allCached = false -> vào translateLineFastOrCached)
        coordinator.handleCaptionData(
            CaptionData("Wait a second.\nWhere did everyone go right now?", Rect()),
            skipDebounce = true
        )
        advanceTimeBy(1_500L)
        runCurrent()

        assertTrue("Câu kết thúc dấu phẩy sau khi hoàn chỉnh phải được đẩy AI", refinedSources.contains("Wait a second."))
        assertTrue(pipeline.subtitle.value.segments.all { it.isSettled })
        assertEquals(
            "AI: Wait a second. AI: Where did everyone go right now?",
            pipeline.subtitle.value.translatedText
        )
        pipeline.close()
    }

    @Test
    fun `AI_ONLY does not starve in-flight trivial translation on 60ms events and applies retry backoff on offline failure`() = runTest {
        SettingsRepository.resetForTest(
            SubtitleSettings(
                movieMode = true,
                aiRefineEnabled = true,
                subtitleDisplayModeCode = SubtitleDisplayMode.AI_ONLY.code,
                geminiTriggerWords = 10,
                geminiApiKey = "test-key"
            ),
            quotaDate = "2026-12-28"
        )
        val fastCalls = AtomicInteger(0)
        var failOffline = false
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ ->
                fastCalls.incrementAndGet()
                delay(180L)
                if (failOffline) null else if (text == "Ok.") "Được." else "ML:$text"
            },
            accurateTranslateOverride = { _, _ -> null },
            accurateBatchOverride = { _, _ -> emptyMap() },
            refineBatchOverride = { _, targets, _ ->
                AiRefineResult.Success(targets.associate { it.id to "AI: ${it.sourceText}" })
            },
            cooldownRemainingOverride = { 0L },
            isAiRefineAvailableOverride = { true }
        )
        val coordinator = LiveCaptionCoordinator(
            scope = backgroundScope,
            translationPipeline = pipeline,
            isLiveCaptionActive = { true },
            onUpdateOverlayBounds = {},
            clockMs = { testScheduler.currentTime }
        )

        // 1. Các khung mới cách nhau 60ms khi "Ok." đang dịch chậm 180ms -> KHÔNG được hủy lặp lại job đang dịch "Ok."
        coordinator.handleCaptionData(CaptionData("Ok.", Rect()), skipDebounce = false)
        advanceTimeBy(60L)
        runCurrent()
        coordinator.handleCaptionData(CaptionData("Ok.\nWe", Rect()), skipDebounce = false)
        advanceTimeBy(60L)
        runCurrent()
        coordinator.handleCaptionData(CaptionData("Ok.\nWe are", Rect()), skipDebounce = false)
        advanceTimeBy(100L)
        runCurrent()

        assertEquals(1, fastCalls.get())
        assertEquals("Được.", pipeline.subtitle.value.translatedText)

        // 2. Khi câu ngắn lỗi offline (ML Kit + HTTP đều null) -> áp dụng backoff 2s tránh bão request 16 req/s
        failOffline = true
        fastCalls.set(0)
        coordinator.handleCaptionData(CaptionData("Ok.\nHey.", Rect()), skipDebounce = false)
        advanceTimeBy(200L)
        runCurrent()
        assertEquals(1, fastCalls.get())

        // Các sự kiện liên tiếp trong cửa sổ 2s không gọi lại
        repeat(5) {
            advanceTimeBy(100L)
            coordinator.handleCaptionData(CaptionData("Ok.\nHey.\nWait", Rect()), skipDebounce = false)
            runCurrent()
        }
        assertEquals(1, fastCalls.get())

        // Sau >= 2s backoff và có mạng lại -> thử lại thành công
        failOffline = false
        advanceTimeBy(1_600L)
        coordinator.handleCaptionData(CaptionData("Ok.\nHey.\nWait now", Rect()), skipDebounce = false)
        advanceTimeBy(200L)
        runCurrent()
        assertEquals(2, fastCalls.get())
        assertEquals("Được. ML:Hey.", pipeline.subtitle.value.translatedText)

        pipeline.close()
    }
}
