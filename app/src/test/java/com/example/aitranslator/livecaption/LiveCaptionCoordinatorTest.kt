package com.example.aitranslator.livecaption

import android.graphics.Rect
import com.example.aitranslator.settings.AiSpeedProfile
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.SubtitleSettings
import com.example.aitranslator.translation.AiRefineResult
import com.example.aitranslator.translation.TranslationPipeline
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
            it.copy(aiRefineEnabled = true, aiSpeedCode = AiSpeedProfile.FAST.code)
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

        // 1. Dịch và tinh chỉnh AI dòng đầu (GEMINI_ONLY đẩy thẳng ML Kit -> AI, gắn ký hiệu ✦, không gọi thừa Google HTTP)
        coordinator.handleCaptionData(CaptionData("What are you doing?", Rect()), skipDebounce = true)
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals("✦ AI: Bạn đang làm gì?", pipeline.subtitle.value.translatedText)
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
        assertEquals("Cậu đang làm gì vậy?", pipeline.subtitle.value.translatedText)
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
        assertEquals("Xin chào.\nTôi đã đi", pipeline.subtitle.value.translatedText)

        // Thêm từ nối "to" ở cuối dòng nháp -> không được làm biến mất "Tôi đã đi"
        coordinator.handleCaptionData(CaptionData("Hello.\nI went to", Rect()), skipDebounce = false)
        runCurrent()
        assertEquals("Xin chào.\nTôi đã đi", pipeline.subtitle.value.translatedText)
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
        assertEquals("Xin chào Sally.\nCái gì thế này?", pipeline.subtitle.value.translatedText)

        // Khi Live Caption bắt đầu câu mới bằng 1 từ ("It's"), phải giữ nguyên 2 dòng đã dịch, không tụt xuống 1 dòng
        coordinator.handleCaptionData(CaptionData("Hello.\nHello Sally.\nWhat's this?\nIt's", Rect()), skipDebounce = false)
        advanceTimeBy(600L)
        runCurrent()
        assertEquals("Xin chào Sally.\nCái gì thế này?", pipeline.subtitle.value.translatedText)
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
        assertEquals("Dòng một.\nDòng hai?", pipeline.subtitle.value.translatedText)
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
        assertEquals("Xin chào.\nBạn đã rửa tay", pipeline.subtitle.value.translatedText)

        coordinator.handleCaptionData(CaptionData("Hello.\nDid you wash your hands for", Rect()), skipDebounce = false)
        runCurrent()
        assertEquals("Xin chào.\nBạn đã rửa tay", pipeline.subtitle.value.translatedText)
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
        assertEquals("Bạn thế nào?", pipeline.subtitle.value.translatedText)

        advanceTimeBy(400L)
        runCurrent()
        assertEquals("Bạn khỏe không?", pipeline.subtitle.value.translatedText)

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
        assertEquals("Một hai ba bốn năm", pipeline.subtitle.value.translatedText)

        collectJob.cancel()
        pipeline.close()
    }
}
