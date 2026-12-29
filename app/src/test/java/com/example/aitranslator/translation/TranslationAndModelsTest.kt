package com.example.aitranslator.translation

import com.example.aitranslator.settings.MovieGenre
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.TranslationMode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationAndModelsTest {

    @Test
    fun `isValidVietnamese rejects unchanged English and untranslated CJK or Cyrillic`() {
        assertFalse(TranslationPipeline.isValidVietnamese("Hello world", ""))
        assertFalse(TranslationPipeline.isValidVietnamese("Hello world", "hello world"))
        assertFalse(TranslationPipeline.isValidVietnamese("This is a test sentence", "This is an English sentence"))
        assertTrue(TranslationPipeline.isValidVietnamese("This is a test", "Đây là một bài kiểm tra"))
        assertTrue(TranslationPipeline.isValidVietnamese("Hi", "Xin chao"))
        assertFalse(TranslationPipeline.isValidVietnamese("你好，你叫什么名字？", "你好，你叫什么名字"))
        assertFalse(TranslationPipeline.isValidVietnamese("今日はいい天気ですね。", "今日はいい天気ですね"))
        assertFalse(TranslationPipeline.isValidVietnamese("Привет мир!", "Привет мир"))
        assertTrue(TranslationPipeline.isValidVietnamese("你好世界！", "Xin chào thế giới"))
    }

    @Test
    fun `buildGeminiDialoguePayload includes dynamic source language, context, and targets`() {
        val payload = TranslationPipeline.buildGeminiDialoguePayload(
            context = listOf(AiContextPair("おはよう", "Chào buổi sáng")),
            targets = listOf(AiTargetItem(0, "元気ですか？", "Bạn khỏe không?")),
            sourceLanguage = SourceLanguage.JAPANESE
        )
        val systemText = payload.getJSONObject("systemInstruction")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
        val userText = payload.getJSONArray("contents")
            .getJSONObject(0)
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")

        assertTrue(systemText.contains("Japanese"))
        assertTrue(userText.contains("CONTEXT:"))
        assertTrue(userText.contains("TARGET:"))
        assertTrue(userText.contains("[0] \"元気ですか？\""))
    }

    @Test
    fun `parseGeminiBatchOutput extracts indexed lines, strips quotes, and applies TechGlossary only for English`() {
        val targets = listOf(
            AiTargetItem(0, "The coding agents use tokens.", "Các đại lý mã hóa dùng mã thông báo."),
            AiTargetItem(1, "Are you ready?", "Bạn sẵn sàng chưa?")
        )
        val responseJson = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      {
                        "text": "[0] \"Các đại lý mã hóa dùng mã thông báo.\"\n[1] Cậu sẵn sàng chưa?\ninvalid line"
                      }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val parsed = TranslationPipeline.parseGeminiBatchOutput(responseJson, targets, SourceLanguage.ENGLISH)
        assertEquals(2, parsed.size)
        assertEquals("Các tác tử lập trình dùng token.", parsed[0])
        assertEquals("Cậu sẵn sàng chưa?", parsed[1])
    }

    @Test
    fun `parseGeminiModelsJson filters non-text models and sorts newest flash-lite first`() {
        val apiResponse = """
            {
              "models": [
                {
                  "name": "models/gemini-embedding-001",
                  "displayName": "Gemini Embedding",
                  "supportedGenerationMethods": ["embedContent"]
                },
                {
                  "name": "models/gemini-2.0-flash",
                  "displayName": "Gemini 2.0 Flash",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/gemini-2.5-pro",
                  "displayName": "Gemini 2.5 Pro",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/gemini-2.5-flash-lite",
                  "displayName": "Gemini 2.5 Flash-Lite",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/gemini-2.5-flash",
                  "displayName": "Gemini 2.5 Flash",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/gemini-2.5-flash-image-preview",
                  "displayName": "Gemini 2.5 Flash Image",
                  "supportedGenerationMethods": ["generateContent"]
                }
              ]
            }
        """.trimIndent()

        val models = GeminiModelFetcher.parseGeminiModelsJson(apiResponse)
        assertEquals(
            listOf("gemini-2.5-flash-lite", "gemini-2.5-flash", "gemini-2.5-pro", "gemini-2.0-flash"),
            models.map { it.id }
        )
    }

    @Test
    fun `parseGeminiModelsJson returns empty list on malformed JSON`() {
        assertTrue(GeminiModelFetcher.parseGeminiModelsJson("not-json").isEmpty())
    }

    @Test
    fun `recommendModel classifies live and future Gemini models, flags NEW, and filters media models`() {
        assertEquals(
            GeminiModelRecommendation.BEST_FOR_SUBTITLES,
            GeminiModelFetcher.recommendModel("gemini-3.1-flash-lite")
        )
        assertEquals(
            GeminiModelRecommendation.BEST_FOR_SUBTITLES,
            GeminiModelFetcher.recommendModel("gemini-3.5-flash-lite")
        )
        assertEquals(
            GeminiModelRecommendation.BEST_FOR_SUBTITLES,
            GeminiModelFetcher.recommendModel("gemini-flash-lite-latest")
        )
        assertEquals(
            GeminiModelRecommendation.BALANCED,
            GeminiModelFetcher.recommendModel("gemini-3.8-flash")
        )
        assertEquals(
            GeminiModelRecommendation.BALANCED,
            GeminiModelFetcher.recommendModel("gemini-4-hydrogen")
        )
        assertEquals(
            GeminiModelRecommendation.HIGH_ACCURACY,
            GeminiModelFetcher.recommendModel("gemini-4-carbon")
        )
        assertEquals(
            GeminiModelRecommendation.PREVIEW,
            GeminiModelFetcher.recommendModel("gemini-3-flash-preview")
        )
        assertEquals(
            GeminiModelRecommendation.LEGACY,
            GeminiModelFetcher.recommendModel("gemini-2.5-flash-lite")
        )

        // Các model đã đánh giá không gắn NEW; model phát hành sau này tự gắn NEW
        assertFalse(GeminiModelFetcher.isNewModel("gemini-3.5-flash-lite"))
        assertFalse(GeminiModelFetcher.isNewModel("gemini-4-neon"))
        assertTrue(GeminiModelFetcher.isNewModel("gemini-4.5-flash-lite"))
        assertTrue(GeminiModelFetcher.isNewModel("gemini-5-flash"))

        assertEquals(
            "gemini-3.1-flash-lite",
            GeminiModelFetcher.pickBestSubtitleModel(
                listOf("gemini-4-carbon", "gemini-3.8-flash", "gemini-3.5-flash-lite", "gemini-3.1-flash-lite")
            )
        )

        // Lọc bỏ nano-banana, omni, transcribe, customtools và ưu tiên flash-lite lên đầu
        val liveLikeJson = """
            {
              "models": [
                { "name": "models/gemini-nano-banana-3", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-omni-1.2-flash", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-3.5-transcribe", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-3.1-pro-preview-customtools", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-4-carbon", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-2.5-flash-lite", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-3.5-flash-lite", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-4.5-flash-lite", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemini-3.1-flash-lite", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemma-4-26b-a4b-it", "supportedGenerationMethods": ["generateContent"] },
                { "name": "models/gemma-4-31b-it", "supportedGenerationMethods": ["generateContent"] }
              ],
              "nextPageToken": "page-2-token"
            }
        """.trimIndent()
        val (pageModels, nextToken) = GeminiModelFetcher.parseModelsPage(liveLikeJson)
        assertEquals("page-2-token", nextToken)
        assertFalse(pageModels.any { it.id.startsWith("gemma-") })
        val parsed = GeminiModelFetcher.parseGeminiModelsJson(liveLikeJson).map { it.id }
        assertEquals(
            listOf(
                "gemini-4.5-flash-lite",
                "gemini-3.5-flash-lite",
                "gemini-3.1-flash-lite",
                "gemini-4-carbon",
                "gemini-2.5-flash-lite"
            ),
            parsed
        )

        // Kiểm tra cấu hình thinkingLevel và bỏ temperature cho Gemini 3.5+ / 4
        assertEquals(GeminiRefiner.ThinkingSetting.LEVEL_MINIMAL, GeminiRefiner.thinkingSettingFor("gemini-3.5-flash-lite"))
        assertEquals(GeminiRefiner.ThinkingSetting.LEVEL_MINIMAL, GeminiRefiner.thinkingSettingFor("gemini-3.1-flash-lite"))
        assertEquals(GeminiRefiner.ThinkingSetting.LEVEL_LOW, GeminiRefiner.thinkingSettingFor("gemini-3.8-flash"))
        assertEquals(GeminiRefiner.ThinkingSetting.LEVEL_LOW, GeminiRefiner.thinkingSettingFor("gemini-4-hydrogen"))
        assertEquals(GeminiRefiner.ThinkingSetting.BUDGET_ZERO, GeminiRefiner.thinkingSettingFor("gemini-2.5-flash-lite"))
        assertFalse(GeminiRefiner.supportsTemperatureParam("gemini-3.5-flash-lite"))
        assertFalse(GeminiRefiner.supportsTemperatureParam("gemini-4-hydrogen"))
        assertTrue(GeminiRefiner.supportsTemperatureParam("gemini-3.1-flash-lite"))
    }

    @Test
    fun `isValidVietnamese accepts unaccented Vietnamese movie lines while rejecting English`() {
        assertTrue(TranslationPipeline.isValidVietnamese("I trust you.", "Em tin anh."))
        assertTrue(TranslationPipeline.isValidVietnamese("Let me see it.", "Cho em xem."))
        assertTrue(TranslationPipeline.isValidVietnamese("Why are you quiet?", "Sao em im?"))
        assertFalse(TranslationPipeline.isValidVietnamese("Run away from the fire now", "Go away from the fire now"))
    }

    @Test
    fun `supportsZeroThinkingBudget matches Gemini 2_5+ flash models only`() {
        assertTrue(TranslationPipeline.supportsZeroThinkingBudget("gemini-2.5-flash-lite"))
        assertTrue(TranslationPipeline.supportsZeroThinkingBudget("gemini-2.5-flash"))
        assertTrue(TranslationPipeline.supportsZeroThinkingBudget("gemini-3.0-flash-lite"))
        assertFalse(TranslationPipeline.supportsZeroThinkingBudget("gemini-2.0-flash"))
        assertFalse(TranslationPipeline.supportsZeroThinkingBudget("gemini-2.5-pro"))
    }

    @Test
    fun `buildGeminiDialoguePayload includes genre, movie note, and zero thinking budget`() {
        val payload = TranslationPipeline.buildGeminiDialoguePayload(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Hold on!", "Chờ chút!")),
            sourceLanguage = SourceLanguage.CHINESE,
            movieGenre = MovieGenre.HISTORICAL,
            customNote = "Sư huynh và sư muội xưng ta/ngươi",
            includeThinkingBudgetZero = true
        )
        val systemText = payload.getJSONObject("systemInstruction")
            .getJSONArray("parts").getJSONObject(0).getString("text")
        val userText = payload.getJSONArray("contents")
            .getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text")
        val genConfig = payload.getJSONObject("generationConfig")

        assertTrue(systemText.contains("ta/ngươi"))
        assertTrue(systemText.contains("NEVER invent"))
        assertTrue(userText.contains("MOVIE NOTE: Sư huynh và sư muội xưng ta/ngươi"))
        assertEquals(512, genConfig.getInt("maxOutputTokens"))
        assertEquals(0, genConfig.getJSONObject("thinkingConfig").getInt("thinkingBudget"))

        val ocrSystemText = TranslationPipeline.buildGeminiDialoguePayload(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Ho1d on!", "Giữ lấy!")),
            translationMode = TranslationMode.OCR
        ).getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
        assertTrue(ocrSystemText.contains("OCR"))
        assertTrue(ocrSystemText.contains("NEVER invent"))

        val liveCaptionSystemText = TranslationPipeline.buildGeminiDialoguePayload(
            context = emptyList(),
            targets = listOf(AiTargetItem(0, "Wait for", "Chờ cho")),
            translationMode = TranslationMode.LIVE_CAPTION
        ).getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
        assertTrue(liveCaptionSystemText.contains("Live Caption"))
        assertTrue(liveCaptionSystemText.contains("NEVER guess or invent"))
    }

    @Test
    fun `parseGeminiBatchOutput skips thought parts, strips stray dash, and respects includeTechRules`() {
        val targets = listOf(
            AiTargetItem(0, "We crossed the frontier.", "Chúng tôi qua biên giới."),
            AiTargetItem(1, "- Hold on!", "- Khoan đã!")
        )
        val json = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      { "thought": true, "text": "[0] Thinking draft" },
                      { "text": "[0] - Ta đã vượt qua biên giới rồi.\n[1] - Khoan đã nào!" }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()
        val parsed = TranslationPipeline.parseGeminiBatchOutput(
            responseJson = json,
            targets = targets,
            sourceLanguage = SourceLanguage.ENGLISH,
            includeTechRules = false
        )
        assertEquals("Ta đã vượt qua biên giới rồi.", parsed[0])
        assertEquals("- Khoan đã nào!", parsed[1])
    }

    @Test
    fun `isValidVietnamese allows universal loanwords while rejecting untranslated English and CJK-to-English`() {
        // Từ mượn / thán từ quốc tế trùng nguyên bản vẫn hợp lệ
        assertTrue(TranslationPipeline.isValidVietnamese("OK!", "OK!"))
        assertTrue(TranslationPipeline.isValidVietnamese("Taxi", "taxi"))
        assertTrue(TranslationPipeline.isValidVietnamese("WiFi", "wifi"))
        assertTrue(TranslationPipeline.isValidVietnamese("Hello.", "Hello"))

        // Không chấp nhận 2 từ tiếng Anh chưa dịch hay CJK dịch nhầm sang tiếng Anh
        assertFalse(TranslationPipeline.isValidVietnamese("I'm sorry", "My apologies"))
        assertFalse(TranslationPipeline.isValidVietnamese("Don't stop", "Don't go"))
        assertFalse(TranslationPipeline.isValidVietnamese("こんにちは", "The weather is nice"))
        assertFalse(TranslationPipeline.isValidVietnamese("你好世界", "Hello world today"))
        assertFalse(TranslationPipeline.isValidVietnamese("おはよう", "Good morning friend"))

        // Tiếng Việt không dấu vẫn hợp lệ (kể cả từ "the" đi cùng từ gợi ý tiếng Việt)
        assertTrue(TranslationPipeline.isValidVietnamese("Why?", "Sao the?"))
        assertTrue(TranslationPipeline.isValidVietnamese("待って", "Cho em xem"))
    }

    @Test
    fun `GoogleHttpTranslator translateBatch sanitizes embedded newlines for 1-to-1 line alignment`() = runTest {
        var sentPayload = ""
        val translator = GoogleHttpTranslator(
            executeHttpOverride = { payload, _ ->
                sentPayload = payload
                "Dòng một đã ghép gọn\nDòng hai bình thường"
            }
        )

        val result = translator.translateBatch(
            lines = listOf("First line\nwrapped onto second", "Second normal line"),
            sourceLanguage = SourceLanguage.ENGLISH,
            includeTechRules = false
        )

        assertEquals("First line wrapped onto second\nSecond normal line", sentPayload)
        assertEquals(2, result.size)
        assertEquals("Dòng một đã ghép gọn", result[0])
        assertEquals("Dòng hai bình thường", result[1])
    }

    @Test
    fun `LocalModelManager Content-Range helpers parse 416 total size and validate 206 resume offset`() {
        assertEquals(1_234_567_890L, LocalModelManager.parseContentRangeTotalBytes("bytes */1234567890"))
        assertEquals(1_234_567_890L, LocalModelManager.parseContentRangeTotalBytes("bytes 100-999/1234567890"))
        assertNull(LocalModelManager.parseContentRangeTotalBytes("bytes */*"))
        assertNull(LocalModelManager.parseContentRangeTotalBytes(null))

        assertTrue(LocalModelManager.parseDownloadRange("bytes 500-999/1000", 500L, 500L) != null)
        assertNull(LocalModelManager.parseDownloadRange("bytes 0-999/1000", 500L, -1L))
        assertNull(LocalModelManager.parseDownloadRange("bytes 5000-5999/6000", 500L, -1L))
        assertNull(LocalModelManager.parseDownloadRange(null, 500L, -1L))
    }

    @Test
    fun `bounded partial response only completes after final range and exact file length`() {
        val mb = 1024L * 1024L
        val middle = requireNotNull(LocalModelManager.parseDownloadRange(
            "bytes 10485760-20971519/104857600", 10 * mb, 10 * mb
        ))
        assertEquals(100 * mb, middle.totalBytes)
        assertEquals(20 * mb, middle.endExclusive)
        assertFalse(middle.isComplete(20 * mb))
        val end = requireNotNull(LocalModelManager.parseDownloadRange(
            "bytes 20971520-104857599/104857600", middle.endExclusive, -1L
        ))
        assertFalse(end.isComplete(99 * mb))
        assertFalse(end.isComplete(101 * mb))
        assertTrue(end.isComplete(100 * mb))
    }

    @Test
    fun `a small fragment previously renamed as a preset cannot block a fresh download`() {
        val mb = 1024L * 1024L
        assertFalse(LocalModelManager.plausiblePresetSize(20 * mb, 100 * mb))
        assertTrue(LocalModelManager.plausiblePresetSize(99 * mb, 100 * mb))
        assertTrue(LocalModelManager.plausiblePresetSize(100 * mb, 100 * mb))
    }

    @Test
    fun `invalid range endpoints or mismatched content length cannot be appended`() {
        for (value in listOf("500-499/1000", "500-1000/1000", "500-999/*", "500-xyz/1000", "*/1000")) {
            assertNull(LocalModelManager.parseDownloadRange("bytes $value", 500L, -1L))
        }
        assertNull(LocalModelManager.parseDownloadRange("bytes 500-999/1000", 500L, 400L))
        assertTrue(LocalModelManager.parseDownloadRange("bytes 0-499/1000", 0L, 500L) != null)
    }
}
