package com.example.aitranslator.translation

import android.graphics.Rect
import com.example.aitranslator.livecaption.CaptionData
import com.example.aitranslator.livecaption.LiveCaptionCoordinator
import com.example.aitranslator.settings.AiProviderMode
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.SubtitleDisplayMode
import com.example.aitranslator.settings.SubtitleSettings
import com.example.aitranslator.settings.TranslationMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TranslationPipelineRegressionTest {
    @Before
    fun setup() {
        SettingsRepository.resetForTest(
            SubtitleSettings(aiRefineEnabled = false, movieMode = true, geminiApiKey = "", geminiApiKeys = emptyList())
        )
    }

    @After
    fun reset() = SettingsRepository.resetForTest()

    @Test
    fun `lines arriving during a long 429 cooldown use HTTP and resume AI after cooldown`() = runTest {
        SettingsRepository.update(persist = false) {
            it.copy(aiRefineEnabled = true, aiProviderModeCode = AiProviderMode.GEMINI_ONLY.code,
                subtitleDisplayModeCode = SubtitleDisplayMode.AI_ONLY.code)
        }
        val http = mutableListOf<String>()
        var aiCalls = 0
        var cooldown = 0L
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, _ -> error("Unexpected draft") },
            isAiRefineAvailableOverride = { true },
            accurateBatchOverride = { lines, _ ->
                http.addAll(lines)
                mapOf(0 to "Bản dịch dự phòng.")
            },
            cooldownRemainingOverride = { cooldown },
            refineBatchOverride = { _, _, _ ->
                if (++aiCalls == 1) {
                    cooldown = 120_000L
                    AiRefineResult.RateLimited
                } else AiRefineResult.Success(mapOf(0 to "Đã trở lại."))
            }
        )
        pipeline.submitInput(TranslationInput.AudioFinal("Where are you going?"))
        advanceTimeBy(2_000)
        pipeline.submitInput(TranslationInput.AudioFinal("Come back here!"))
        advanceTimeBy(2_000)
        assertEquals(1, aiCalls)
        assertEquals(listOf("Where are you going?", "Come back here!"), http)
        cooldown = 0L
        pipeline.submitInput(TranslationInput.AudioFinal("I am back."))
        advanceTimeBy(2_000)
        assertEquals(2, aiCalls)
        assertTrue(pipeline.subtitle.value.translatedText.endsWith("Đã trở lại."))
        pipeline.close()
    }

    @Test
    fun `batch HTTP fallback for a repeated line never overwrites its earlier AI translation`() = runTest {
        SettingsRepository.update(persist = false) {
            it.copy(aiRefineEnabled = true, aiProviderModeCode = AiProviderMode.GEMINI_ONLY.code,
                subtitleDisplayModeCode = SubtitleDisplayMode.AI_ONLY.code)
        }
        var calls = 0
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, _ -> null },
            isAiRefineAvailableOverride = { true },
            accurateBatchOverride = { _, _ -> mapOf(0 to "Cậu đi đâu!") },
            cooldownRemainingOverride = { 0L },
            refineBatchOverride = { _, _, _ ->
                if (++calls == 1) AiRefineResult.Success(mapOf(0 to "Bạn đi đâu?"))
                else AiRefineResult.Skipped
            }
        )
        pipeline.submitInput(TranslationInput.AudioFinal("Where are you going?"))
        advanceTimeBy(2_000)
        pipeline.submitInput(TranslationInput.AudioFinal("Where are you going!"))
        advanceTimeBy(2_000)
        assertEquals("Bạn đi đâu? Cậu đi đâu!", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `late HTTP results upgrade only their own occurrence even with equal cache keys`() = runTest {
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, _ -> "Bản nháp" },
            accurateTranslateOverride = { text, _ ->
                if (text.endsWith("?")) {
                    delay(1_000)
                    "Thật sao?"
                } else {
                    delay(100)
                    "Thật đấy!"
                }
            }
        )
        pipeline.submitInput(TranslationInput.AudioFinal("Really?"))
        advanceTimeBy(50)
        pipeline.submitInput(TranslationInput.AudioFinal("Really!"))
        advanceTimeBy(200)
        assertEquals("Bản nháp Thật đấy!", pipeline.subtitle.value.translatedText)
        advanceTimeBy(1_000)
        assertEquals("Thật sao? Thật đấy!", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `filtered final drops draft fallback and restores silence expiry for previous sentence`() = runTest {
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { text, _ ->
                when (text) {
                    "Come here." -> "Lại đây."
                    "I was at work" -> "Tôi ở chỗ làm"
                    else -> null
                }
            },
            accurateTranslateOverride = { _, _ -> null }
        )
        pipeline.submitInput(TranslationInput.AudioFinal("Come here."))
        runCurrent()
        pipeline.submitInput(TranslationInput.AudioDraft("I was at work"))
        advanceTimeBy(200)
        assertTrue(pipeline.subtitle.value.isDraft)
        pipeline.submitInput(TranslationInput.AudioFinal("then"))
        assertEquals("Lại đây. Tôi ở chỗ làm", pipeline.subtitle.value.translatedText)
        advanceTimeBy(9_000)
        assertEquals("", pipeline.subtitle.value.translatedText)
        assertFalse(pipeline.subtitle.value.isDraft)
        pipeline.submitInput(TranslationInput.AudioFinal("Please leave now."))
        runCurrent()
        assertEquals("", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `empty final cancels unfinished draft even outside movie mode`() = runTest {
        SettingsRepository.update(persist = false) { it.copy(movieMode = false) }
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, _ ->
                delay(500)
                "Câu cũ"
            }
        )
        pipeline.submitInput(TranslationInput.AudioDraft("I was at work"))
        advanceTimeBy(200)
        pipeline.submitInput(TranslationInput.AudioFinal(""))
        advanceTimeBy(1_000)
        assertEquals("", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `late Live Caption AI gets a full reading interval after initial silence`() = runTest {
        useLocal(TranslationMode.LIVE_CAPTION, aiOnly = true)
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, _ -> error("Unexpected draft") },
            isAiRefineAvailableOverride = { true },
            refineBatchOverride = { _, _, _ ->
                delay(13_000)
                AiRefineResult.Success(mapOf(0 to "Bạn đi đâu?"))
            }
        )
        val coordinator = LiveCaptionCoordinator(backgroundScope, pipeline, { true }, {})
        coordinator.handleCaptionData(CaptionData("Where did you go?", Rect()), skipDebounce = true)
        advanceTimeBy(12_500)
        assertEquals("", pipeline.subtitle.value.translatedText)
        advanceTimeBy(3_500)
        assertEquals("Bạn đi đâu?", pipeline.subtitle.value.translatedText)
        advanceTimeBy(8_000)
        assertEquals("Bạn đi đâu?", pipeline.subtitle.value.translatedText)
        advanceTimeBy(4_000)
        assertEquals("", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `explicitly hiding Live Caption discards pending AI after silence`() = runTest {
        useLocal(TranslationMode.LIVE_CAPTION, aiOnly = true)
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, _ -> null },
            isAiRefineAvailableOverride = { true },
            refineBatchOverride = { _, _, _ ->
                delay(13_000)
                AiRefineResult.Success(mapOf(0 to "Bạn đi đâu?"))
            }
        )
        val coordinator = LiveCaptionCoordinator(backgroundScope, pipeline, { true }, {})
        coordinator.handleCaptionData(CaptionData("Where did you go?", Rect()), skipDebounce = true)
        advanceTimeBy(12_500)
        coordinator.handleCaptionData(CaptionData("", Rect(), isVisible = false))
        advanceTimeBy(4_000)
        assertEquals("", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    private fun useLocal(mode: TranslationMode, aiOnly: Boolean = false) {
        SettingsRepository.update(persist = false) {
            it.copy(
                lastMode = mode.code,
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.LOCAL_ONLY.code,
                subtitleDisplayModeCode = if (aiOnly) SubtitleDisplayMode.AI_ONLY.code else SubtitleDisplayMode.HYBRID.code
            )
        }
    }

    private fun checkLocalFallback(mode: TranslationMode) = runTest {
        useLocal(mode)
        val outbound = mutableListOf<String>()
        val targets = mutableListOf<AiTargetItem>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, _ -> null },
            accurateTranslateOverride = { text, _ ->
                outbound.add(text)
                null
            },
            accurateBatchOverride = { lines, _ ->
                outbound.addAll(lines)
                emptyMap()
            },
            isAiRefineAvailableOverride = { true },
            refineBatchOverride = { _, batch, _ ->
                targets.addAll(batch)
                AiRefineResult.Success(mapOf(0 to "Bạn đi đâu?"), engineTag = LocalLlmRefiner.ENGINE_TAG)
            }
        )
        val sentence = "Where did you go?"
        when (mode) {
            TranslationMode.LIVE_CAPTION -> {
                val coordinator = LiveCaptionCoordinator(backgroundScope, pipeline, { true }, {})
                coordinator.handleCaptionData(CaptionData(sentence, Rect()), skipDebounce = true)
            }
            TranslationMode.AUDIO -> pipeline.submitInput(TranslationInput.AudioFinal(sentence))
            TranslationMode.OCR -> pipeline.submitInput(TranslationInput.OcrText(sentence))
            TranslationMode.LIVE_TRANSLATE -> error("Unexpected mode")
        }
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(emptyList<String>(), outbound)
        assertEquals(sentence, targets.single().sourceText)
        assertEquals("", targets.single().currentVietnamese)
        assertEquals("Bạn đi đâu?", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `offline audio sends the original to local AI when ML Kit fails`() = checkLocalFallback(TranslationMode.AUDIO)

    @Test
    fun `offline OCR sends the original to local AI when ML Kit fails`() = checkLocalFallback(TranslationMode.OCR)

    @Test
    fun `offline Live Caption translates missing lines locally`() = checkLocalFallback(TranslationMode.LIVE_CAPTION)

    @Test
    fun `offline mode blocks single and batched HTTP even with refinement disabled`() = runTest {
        useLocal(TranslationMode.AUDIO)
        SettingsRepository.update(persist = false) { it.copy(aiRefineEnabled = false) }
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, _ -> null },
            accurateTranslateOverride = { _, _ -> error("Unexpected HTTP") },
            accurateBatchOverride = { _, _ -> error("Unexpected batch HTTP") }
        )
        assertFalse(pipeline.shouldUseGoogleHttpDirectly())
        assertNull(pipeline.translateAccurate("Hello"))
        assertEquals(emptyMap<Int, String>(), pipeline.translateAccurateBatch(listOf("Hello", "Hi")))
        pipeline.close()
    }

    @Test
    fun `cancelled ML task falls back without losing the next final`() = runTest {
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { text, _ ->
                if (text == "First line.") throw CancellationException("ML task cancelled")
                "Câu tiếp theo."
            },
            accurateTranslateOverride = { text, _ -> if (text == "First line.") "Câu đầu." else null }
        )
        pipeline.translateFinal("First line.")
        pipeline.translateFinal("Next line.")
        runCurrent()
        assertEquals("Câu đầu. Câu tiếp theo.", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `a failed final request does not terminate the consumer`() = runTest {
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, _ -> null },
            accurateTranslateOverride = { text, _ ->
                when (text) {
                    "Cancelled." -> throw CancellationException("Cancelled request")
                    "Failed." -> error("Translation error")
                    else -> "Thành công."
                }
            }
        )
        listOf("Cancelled.", "Failed.", "Success.").forEach { pipeline.translateFinal(it) }
        runCurrent()
        assertEquals("Thành công.", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `queue drops the oldest waiting requests under sustained overload`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val processed = mutableListOf<String>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, _ -> null },
            accurateTranslateOverride = { text, _ ->
                gate.await()
                processed.add(text)
                null
            }
        )
        pipeline.translateFinal("In progress")
        runCurrent()
        repeat(100) { pipeline.translateFinal("Line $it") }
        gate.complete(Unit)
        runCurrent()
        assertEquals(1 + TranslationPipeline.ROLLING_HISTORY_MAX_SENTENCES, processed.size)
        assertEquals("In progress", processed.first())
        assertEquals("Line 99", processed.last())
        pipeline.close()
    }

    @Test
    fun `language switch clears old draft including its fallback`() = runTest {
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, lang -> if (lang == SourceLanguage.ENGLISH) "Bản nháp cũ" else null },
            accurateTranslateOverride = { _, _ -> null }
        )
        pipeline.translateDraft("Where did you go?")
        advanceTimeBy(200)
        assertEquals("Bản nháp cũ", pipeline.subtitle.value.translatedText)
        pipeline.setSourceLanguage(SourceLanguage.JAPANESE)
        assertEquals("", pipeline.subtitle.value.translatedText)
        pipeline.translateFinal("来てください")
        runCurrent()
        assertEquals("", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `changing language cancels a stuck request and immediately accepts the next one`() = runTest {
        val started = CompletableDeferred<Unit>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, lang ->
                if (lang == SourceLanguage.ENGLISH) {
                    started.complete(Unit)
                    awaitCancellation()
                }
                "Câu mới."
            },
            accurateTranslateOverride = { _, _ -> null }
        )
        pipeline.translateFinal("Previous line.")
        runCurrent()
        assertTrue(started.isCompleted)
        pipeline.setSourceLanguage(SourceLanguage.JAPANESE)
        pipeline.translateFinal("次の行。")
        runCurrent()
        assertEquals("Câu mới.", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `old language HTTP result cannot overwrite the next translation`() = runTest {
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, lang -> if (lang == SourceLanguage.ENGLISH) "Bản cũ" else "Bản mới" },
            accurateTranslateOverride = { _, lang ->
                delay(1_000)
                if (lang == SourceLanguage.ENGLISH) "Kết quả muộn" else null
            }
        )
        pipeline.translateFinal("Same text")
        runCurrent()
        pipeline.setSourceLanguage(SourceLanguage.JAPANESE)
        pipeline.translateFinal("Same text")
        advanceTimeBy(2_000)
        assertEquals("Bản mới", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `audio HTTP arriving after silence still expires eight seconds after display`() = runTest {
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, _ -> null },
            accurateTranslateOverride = { _, _ ->
                delay(9_000)
                "Bản dịch muộn"
            }
        )
        pipeline.translateFinal("Where did you go?")
        advanceTimeBy(16_999)
        assertEquals("Bản dịch muộn", pipeline.subtitle.value.translatedText)
        advanceTimeBy(1)
        runCurrent()
        assertEquals("", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `AI only preserves pending audio through silence and expires the eventual translation`() = runTest {
        useLocal(TranslationMode.AUDIO, aiOnly = true)
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, _ -> error("Unexpected ML Kit") },
            isAiRefineAvailableOverride = { true },
            batchConfigOverride = { AiRefinerRouter.LOCAL_BATCH_CONFIG },
            refineBatchOverride = { _, _, _ ->
                delay(9_000)
                AiRefineResult.Success(mapOf(0 to "Câu đã dịch"))
            }
        )
        pipeline.submitInput(TranslationInput.AudioFinal("Where did you go?"))
        advanceTimeBy(10_000)
        assertEquals("Câu đã dịch", pipeline.subtitle.value.translatedText)
        advanceTimeBy(8_000)
        assertEquals("", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `new OCR region clears old text immediately even without a blank event`() = runTest {
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, _ -> "Vùng cũ" },
            accurateTranslateOverride = { _, _ ->
                delay(1_000)
                "Bản dịch cũ"
            }
        )
        pipeline.submitInput(TranslationInput.OcrText("Previous region"))
        runCurrent()
        assertEquals("Vùng cũ", pipeline.subtitle.value.translatedText)
        pipeline.resetInputSession()
        assertEquals("", pipeline.subtitle.value.translatedText)
        advanceTimeBy(10_000)
        assertEquals("", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `blank OCR invalidates a slow ML fallback after AI skipped the line`() = runTest {
        useLocal(TranslationMode.OCR, aiOnly = true)
        var started = false
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, _ ->
                started = true
                delay(3_000)
                "Câu cũ"
            },
            isAiRefineAvailableOverride = { true },
            refineBatchOverride = { _, _, _ -> AiRefineResult.Skipped }
        )
        pipeline.submitInput(TranslationInput.OcrText("Where did you go?"))
        advanceTimeBy(2_000)
        assertTrue(started)
        pipeline.submitInput(TranslationInput.OcrBlank)
        advanceTimeBy(3_000)
        assertEquals("", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    private fun checkAutoHybridFallbackWhenMlAndHttpFail(mode: TranslationMode) = runTest {
        SettingsRepository.update(persist = false) {
            it.copy(
                lastMode = mode.code,
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.AUTO.code,
                subtitleDisplayModeCode = SubtitleDisplayMode.HYBRID.code
            )
        }
        val targets = mutableListOf<AiTargetItem>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, _ -> null },
            accurateTranslateOverride = { _, _ -> null },
            accurateBatchOverride = { _, _ -> emptyMap() },
            isAiRefineAvailableOverride = { true },
            batchConfigOverride = { AiRefinerRouter.LOCAL_BATCH_CONFIG },
            refineBatchOverride = { _, batch, _ ->
                targets.addAll(batch)
                AiRefineResult.Success(mapOf(0 to "Bạn đi đâu vậy?"), engineTag = LocalLlmRefiner.ENGINE_TAG)
            }
        )
        val sentence = "Where are you going?"
        when (mode) {
            TranslationMode.LIVE_CAPTION -> {
                val coordinator = LiveCaptionCoordinator(backgroundScope, pipeline, { true }, {})
                coordinator.handleCaptionData(CaptionData(sentence, Rect()), skipDebounce = true)
            }
            TranslationMode.AUDIO -> pipeline.submitInput(TranslationInput.AudioFinal(sentence))
            TranslationMode.OCR -> pipeline.submitInput(TranslationInput.OcrText(sentence))
            TranslationMode.LIVE_TRANSLATE -> error("Unexpected mode")
        }
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(sentence, targets.single().sourceText)
        assertEquals("", targets.single().currentVietnamese)
        assertEquals("Bạn đi đâu vậy?", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `AUTO hybrid audio falls back to AI when ML Kit and Google HTTP both fail`() =
        checkAutoHybridFallbackWhenMlAndHttpFail(TranslationMode.AUDIO)

    @Test
    fun `AUTO hybrid OCR falls back to AI when ML Kit and Google HTTP both fail`() =
        checkAutoHybridFallbackWhenMlAndHttpFail(TranslationMode.OCR)

    @Test
    fun `AUTO hybrid Live Caption falls back to AI when ML Kit and Google HTTP both fail`() =
        checkAutoHybridFallbackWhenMlAndHttpFail(TranslationMode.LIVE_CAPTION)

    @Test
    fun `Live Caption clearLanguageState prevents racing old-language lines from entering the new AI batcher`() = runTest {
        SettingsRepository.update(persist = false) {
            it.copy(
                aiRefineEnabled = true,
                aiProviderModeCode = AiProviderMode.GEMINI_ONLY.code,
                geminiApiKey = "test-key",
                geminiApiKeys = listOf("test-key")
            )
        }
        val httpGate = CompletableDeferred<String?>()
        val refinedByLang = mutableListOf<Pair<SourceLanguage, String>>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { _, _ -> null },
            accurateTranslateOverride = { _, lang ->
                if (lang == SourceLanguage.ENGLISH) httpGate.await() else "Câu tiếng Nhật."
            },
            accurateBatchOverride = { _, _ -> emptyMap() },
            isAiRefineAvailableOverride = { true },
            refineBatchOverride = { _, batch, lang ->
                batch.forEach { refinedByLang.add(lang to it.sourceText) }
                AiRefineResult.Success(batch.associate { it.id to "AI(${lang.code}): ${it.sourceText}" })
            }
        )
        val coordinator = LiveCaptionCoordinator(backgroundScope, pipeline, { true }, {})
        coordinator.handleCaptionData(CaptionData("Old English line.", Rect()), skipDebounce = true)
        runCurrent()

        pipeline.setSourceLanguage(SourceLanguage.JAPANESE)
        // Giả lập request tiếng Anh cũ hoàn tất ngay trước khi clearLanguageState chạy
        httpGate.complete("Câu tiếng Anh cũ.")
        runCurrent()
        coordinator.clearLanguageState()

        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(emptyList<Pair<SourceLanguage, String>>(), refinedByLang)
        pipeline.close()
    }

    @Test
    fun `batched AI refinement coalesces history emissions into one update`() = runTest {
        useLocal(TranslationMode.AUDIO, aiOnly = false)
        val emitted = mutableListOf<String>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { text, _ ->
                if (text == "First sentence.") "Nháp một." else "Nháp hai."
            },
            isAiRefineAvailableOverride = { true },
            batchConfigOverride = {
                AiBatchConfig(
                    minBatchWaitMs = 500L,
                    fastBatchWaitMs = 50L,
                    batchSize = 2,
                    contextWindow = 4,
                    triggerSentences = 2,
                    triggerWords = 20
                )
            },
            refineBatchOverride = { _, targets, _ ->
                AiRefineResult.Success(
                    targets.associate { it.id to "AI ${it.id + 1}." },
                    engineTag = LocalLlmRefiner.ENGINE_TAG
                )
            }
        )
        pipeline.submitInput(TranslationInput.AudioFinal("First sentence."))
        pipeline.submitInput(TranslationInput.AudioFinal("Second sentence."))
        runCurrent()
        val collectJob = backgroundScope.launch {
            pipeline.subtitle.collect { emitted.add(it.translatedText) }
        }
        runCurrent()
        emitted.clear()

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("AI 1. AI 2."), emitted)
        collectJob.cancel()
        pipeline.close()
    }

    @Test
    fun `synchronous clearLanguageState before setSourceLanguage preserves immediate new session subtitle`() = runTest {
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { _, lang -> if (lang == SourceLanguage.JAPANESE) "Xin chào." else "Old" },
            accurateTranslateOverride = { _, _ -> null }
        )
        val coordinator = LiveCaptionCoordinator(backgroundScope, pipeline, { true }, {})
        coordinator.handleCaptionData(CaptionData("Old line.", Rect()), skipDebounce = true)
        runCurrent()

        coordinator.clearLanguageState()
        pipeline.setSourceLanguage(SourceLanguage.JAPANESE)
        pipeline.updateDirectSubtitle("🟢 Live Caption: Đang chờ âm thanh / phụ đề...")
        runCurrent()
        assertEquals("🟢 Live Caption: Đang chờ âm thanh / phụ đề...", pipeline.subtitle.value.translatedText)

        coordinator.handleCaptionData(CaptionData("こんにちは。", Rect()), skipDebounce = true)
        runCurrent()
        assertEquals("Xin chào.", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `offline hybrid audio keeps draft fallback visible and sends it to local AI when ML Kit fails on final`() = runTest {
        useLocal(TranslationMode.AUDIO, aiOnly = false)
        val targets = mutableListOf<AiTargetItem>()
        val aiGate = CompletableDeferred<Unit>()
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { text, _ ->
                if (text == "Where did you go") "Bạn đi đâu" else null
            },
            accurateTranslateOverride = { _, _ -> error("Unexpected HTTP") },
            isAiRefineAvailableOverride = { true },
            batchConfigOverride = { AiRefinerRouter.LOCAL_BATCH_CONFIG },
            refineBatchOverride = { _, batch, _ ->
                targets.addAll(batch)
                aiGate.await()
                AiRefineResult.Success(mapOf(0 to "Cậu đã đi đâu vậy?"), engineTag = LocalLlmRefiner.ENGINE_TAG)
            }
        )
        pipeline.submitInput(TranslationInput.AudioDraft("Where did you go"))
        advanceTimeBy(200)
        runCurrent()
        assertEquals("Bạn đi đâu", pipeline.subtitle.value.translatedText)

        pipeline.submitInput(TranslationInput.AudioFinal("Where did you go?"))
        advanceTimeBy(500)
        runCurrent()
        // Bản nháp vẫn hiển thị ngay trong lúc AI Local đang xử lý (không bị trắng màn hình)
        assertEquals("Bạn đi đâu", pipeline.subtitle.value.translatedText)
        assertEquals("Where did you go?", targets.single().sourceText)
        assertEquals("Bạn đi đâu", targets.single().currentVietnamese)

        aiGate.complete(Unit)
        runCurrent()
        assertEquals("Cậu đã đi đâu vậy?", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `clearSubtitleAndHistory drains queued audio requests and cancels in-flight audio HTTP upgrades`() = runTest {
        val firstHttpGate = CompletableDeferred<Unit>()
        var firstHttpCancelled = false
        val httpRequested = mutableListOf<String>()

        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            initialLanguage = SourceLanguage.ENGLISH,
            fastTranslateOverride = { text, _ -> "Dịch nhanh: $text" },
            accurateTranslateOverride = { text, _ ->
                httpRequested.add(text)
                if (text == "First audio line.") {
                    try {
                        firstHttpGate.await()
                    } catch (e: CancellationException) {
                        firstHttpCancelled = true
                        throw e
                    }
                }
                "Chính xác: $text"
            }
        )

        // Câu 1 đẩy vào chạy HTTP upgrade nền, câu 2 & 3 chờ trong finalChannel
        pipeline.submitInput(TranslationInput.AudioFinal("First audio line."))
        runCurrent()
        assertEquals("Dịch nhanh: First audio line.", pipeline.subtitle.value.translatedText)

        pipeline.submitInput(TranslationInput.AudioFinal("Second queued line."))
        pipeline.submitInput(TranslationInput.AudioFinal("Third queued line."))
        pipeline.clearSubtitleAndHistory()
        runCurrent()

        assertTrue("In-flight Audio HTTP upgrade phải bị hủy khi clearSubtitleAndHistory", firstHttpCancelled)
        assertEquals("", pipeline.subtitle.value.translatedText)
        assertEquals(listOf("First audio line."), httpRequested)

        // Sau clearSubtitleAndHistory, câu mới vẫn hoạt động bình thường
        pipeline.submitInput(TranslationInput.AudioFinal("Fresh line."))
        runCurrent()
        assertEquals("Chính xác: Fresh line.", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }

    @Test
    fun `OcrBlank clears display without disabling shared AiDialogueBatcher for subsequent OCR lines`() = runTest {
        useLocal(TranslationMode.OCR, aiOnly = true)
        val pipeline = TranslationPipeline(
            scope = backgroundScope,
            fastTranslateOverride = { _, _ -> null },
            isAiRefineAvailableOverride = { true },
            batchConfigOverride = { AiRefinerRouter.LOCAL_BATCH_CONFIG },
            refineBatchOverride = { _, targets, _ ->
                AiRefineResult.Success(
                    targets.associate { it.id to "AI:${it.sourceText}" },
                    engineTag = LocalLlmRefiner.ENGINE_TAG
                )
            }
        )

        pipeline.submitInput(TranslationInput.OcrText("First subtitle line."))
        advanceTimeBy(300L)
        runCurrent()
        assertEquals("AI:First subtitle line.", pipeline.subtitle.value.translatedText)

        pipeline.submitInput(TranslationInput.OcrBlank)
        runCurrent()
        assertEquals("", pipeline.subtitle.value.translatedText)

        pipeline.submitInput(TranslationInput.OcrText("Second subtitle line."))
        advanceTimeBy(300L)
        runCurrent()
        assertEquals("AI:Second subtitle line.", pipeline.subtitle.value.translatedText)
        pipeline.close()
    }
}
