package com.example.aitranslator.translation

import com.example.aitranslator.settings.MovieGenre
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.TranslationMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalLlmPromptingAndCatalogTest {

    @Test
    fun `single target fallback cannot relabel explicitly indexed responses`() {
        val targets = listOf(AiTargetItem(0, "どこに行く？", ""))
        fun parse(text: String) = LocalLlmOutputParser.parse(text, targets, SourceLanguage.JAPANESE)
        assertTrue(parse("[8] Bạn đi đâu?").isEmpty())
        assertTrue(parse("[8]\nBạn đi đâu?").isEmpty())
        assertTrue(parse("Bản dịch: [8] Bạn đi đâu?").isEmpty())
        assertTrue(parse("Bản dịch:\n- [8] Bạn đi đâu?").isEmpty())
        assertEquals(mapOf(0 to "Bạn đi đâu?"), parse("Bạn đi đâu?"))
        assertEquals(mapOf(0 to "Bạn đi đâu?"), parse("[8] Sai rồi.\n[0] Bạn đi đâu?"))
    }

    @Test
    fun `LocalLlmModelCatalog exposes curated ungated litertlm presets and picks by RAM`() {
        val presets = LocalLlmModelCatalog.presets
        assertEquals(
            listOf("gemma-4-e2b-it", "gemma-4-e4b-it", "qwen3-4b-int4", "qwen3-1.7b-int4", "qwen2.5-1.5b-q8"),
            presets.map { it.id }
        )
        assertEquals(presets.size, presets.map { it.fileName }.distinct().size)
        presets.forEach { preset ->
            assertTrue(preset.downloadUrl.startsWith("https://huggingface.co/litert-community/"))
            assertTrue(preset.downloadUrl.endsWith(".litertlm"))
            assertTrue(preset.fileName.endsWith(".litertlm"))
            assertTrue(preset.expectedSizeBytes > 500_000_000L)
        }

        assertNotNull(LocalLlmModelCatalog.findById("gemma-4-e2b-it"))
        assertNull(LocalLlmModelCatalog.findById("non-existent"))
        assertEquals("gemma-4-e2b-it", LocalLlmModelCatalog.recommendedForDeviceRamGb(12).id)
        assertEquals("qwen3-1.7b-int4", LocalLlmModelCatalog.recommendedForDeviceRamGb(8).id)
    }

    @Test
    fun `LocalLlmPromptBuilder keeps at most 6 recent context items and adapts maxOutputTokens`() {
        val context = listOf(
            AiContextPair("Line 1", "Dòng 1"),
            AiContextPair("Line 2", "Dòng 2"),
            AiContextPair("Line 3", "Dòng 3"),
            AiContextPair("Line 4", "Dòng 4"),
            AiContextPair("Line 5", "Dòng 5"),
            AiContextPair("Line 6", "Dòng 6"),
            AiContextPair("Line 7", "Dòng 7"),
            AiContextPair("Line 8", "Dòng 8")
        )
        val singlePrompt = LocalLlmPromptBuilder.build(
            context = context,
            targets = listOf(AiTargetItem(0, "Wait for me!", "Chờ tôi!")),
            sourceLanguage = SourceLanguage.ENGLISH,
            movieGenre = MovieGenre.HISTORICAL,
            customNote = "Sư huynh và sư muội xưng ta/ngươi"
        )
        assertEquals(72, singlePrompt.maxOutputTokens)
        assertTrue(singlePrompt.systemInstruction.contains("English"))
        assertTrue(singlePrompt.systemInstruction.contains("ta/ngươi"))
        assertTrue(singlePrompt.userPrompt.contains("MOVIE NOTE: Sư huynh và sư muội xưng ta/ngươi"))
        assertFalse(singlePrompt.userPrompt.contains("Line 1"))
        assertFalse(singlePrompt.userPrompt.contains("Line 2"))
        assertTrue(singlePrompt.userPrompt.contains("Line 3"))
        assertTrue(singlePrompt.userPrompt.contains("Line 8"))
        assertTrue(singlePrompt.userPrompt.contains("[0] \"Wait for me!\""))

        val batchPrompt = LocalLlmPromptBuilder.build(
            context = emptyList(),
            targets = listOf(
                AiTargetItem(0, "Are you okay?", "Bạn ổn không?"),
                AiTargetItem(1, "I'm fine.", "Tôi ổn.")
            ),
            sourceLanguage = SourceLanguage.ENGLISH,
            movieGenre = MovieGenre.CASUAL,
            customNote = "",
            translationMode = TranslationMode.OCR
        )
        assertEquals(144, batchPrompt.maxOutputTokens)
        assertTrue(batchPrompt.systemInstruction.contains("OCR"))
        assertTrue(batchPrompt.systemInstruction.contains("NEVER invent"))
    }

    @Test
    fun `LocalLlmOutputParser parses indexed lines, strips quotes, and applies TechGlossary`() {
        val targets = listOf(
            AiTargetItem(0, "The coding agents use tokens.", "Các đại lý mã hóa dùng mã thông báo."),
            AiTargetItem(1, "Are you ready?", "Bạn sẵn sàng chưa?")
        )
        val raw = """
            ```
            [0] "Các đại lý mã hóa dùng mã thông báo."
            [1] Cậu sẵn sàng chưa?
            ```
        """.trimIndent()

        val parsed = LocalLlmOutputParser.parse(
            rawOutput = raw,
            targets = targets,
            sourceLanguage = SourceLanguage.ENGLISH,
            includeTechRules = true
        )
        assertEquals(2, parsed.size)
        assertEquals("Các tác tử lập trình dùng token.", parsed[0])
        assertEquals("Cậu sẵn sàng chưa?", parsed[1])
    }

    @Test
    fun `LocalLlmOutputParser strips think blocks and recovers plain single-line Vietnamese while rejecting English`() {
        val singleTarget = listOf(AiTargetItem(0, "Don't leave me here!", "Đừng bỏ tôi ở đây!"))

        val withThinkBlock = """
            <think>
            Speaker is begging partner; use anh/em.
            </think>
            Bản dịch: "Đừng bỏ em lại đây!"
        """.trimIndent()
        val parsed1 = LocalLlmOutputParser.parse(
            rawOutput = withThinkBlock,
            targets = singleTarget,
            sourceLanguage = SourceLanguage.ENGLISH,
            includeTechRules = false
        )
        assertEquals("Đừng bỏ em lại đây!", parsed1[0])

        val plainNoIndex = "Đừng bỏ em ở đây!"
        val parsed2 = LocalLlmOutputParser.parse(
            rawOutput = plainNoIndex,
            targets = singleTarget,
            sourceLanguage = SourceLanguage.ENGLISH,
            includeTechRules = false
        )
        assertEquals("Đừng bỏ em ở đây!", parsed2[0])

        val echoedEnglish = "[0] Don't leave me here!"
        val parsed3 = LocalLlmOutputParser.parse(
            rawOutput = echoedEnglish,
            targets = singleTarget,
            sourceLanguage = SourceLanguage.ENGLISH,
            includeTechRules = false
        )
        assertTrue(parsed3.isEmpty())

        val unclosedThinkOnly = "<think>Still thinking about translation..."
        val parsed4 = LocalLlmOutputParser.parse(
            rawOutput = unclosedThinkOnly,
            targets = singleTarget,
            sourceLanguage = SourceLanguage.ENGLISH,
            includeTechRules = false
        )
        assertTrue(parsed4.isEmpty())
    }

    @Test
    fun `LocalLlmOutputParser skips preamble lines ending with colon and handles bullets or bold markdown`() {
        val singleTarget = listOf(AiTargetItem(0, "Don't leave me here!", "Đừng bỏ tôi ở đây!"))

        val withVietnamesePreamble = """
            Đây là bản dịch tiếng Việt:
            Đừng bỏ em lại đây!
        """.trimIndent()
        assertEquals(
            "Đừng bỏ em lại đây!",
            LocalLlmOutputParser.parse(withVietnamesePreamble, singleTarget, SourceLanguage.ENGLISH, false)[0]
        )

        val withEnglishPreamble = """
            Sure:
            Đừng bỏ em ở đây!
        """.trimIndent()
        assertEquals(
            "Đừng bỏ em ở đây!",
            LocalLlmOutputParser.parse(withEnglishPreamble, singleTarget, SourceLanguage.ENGLISH, false)[0]
        )

        val bulletedAndBold = "- [0] **Đừng bỏ em ở đây!**"
        assertEquals(
            "Đừng bỏ em ở đây!",
            LocalLlmOutputParser.parse(bulletedAndBold, singleTarget, SourceLanguage.ENGLISH, false)[0]
        )
    }

    @Test
    fun `prompt builders omit ML Kit draft hints by default to reduce tokens and anchoring bias`() {
        val target = AiTargetItem(0, "Are you kidding me?", "Bạn đang đùa tôi à?")
        val localPrompt = LocalLlmPromptBuilder.build(
            context = emptyList(),
            targets = listOf(target),
            sourceLanguage = SourceLanguage.ENGLISH,
            movieGenre = MovieGenre.COMEDY_SITCOM
        )
        assertFalse(localPrompt.userPrompt.contains("(draft:"))
        assertFalse(localPrompt.userPrompt.contains("Bạn đang đùa tôi à"))
        assertTrue(localPrompt.userPrompt.contains("[0] \"Are you kidding me?\""))

        val geminiPayload = GeminiRefiner.buildDialoguePayload(
            context = emptyList(),
            targets = listOf(target),
            sourceLanguage = SourceLanguage.ENGLISH,
            movieGenre = MovieGenre.COMEDY_SITCOM
        ).toString()
        assertFalse(geminiPayload.contains("(draft:"))
        assertFalse(geminiPayload.contains("Bạn đang đùa tôi à"))
    }

    @Test
    fun `IncrementalIndexedLineParser emits completed lines immediately and strips split think tags`() {
        val targets = listOf(
            AiTargetItem(0, "Where are you going?", ""),
            AiTargetItem(1, "Wait for me!", "")
        )
        val parser = IncrementalIndexedLineParser(
            targets = targets,
            sourceLanguage = SourceLanguage.ENGLISH,
            includeTechRules = false,
            movieGenre = MovieGenre.CASUAL
        )

        assertTrue(parser.appendDelta("<thi").isEmpty())
        assertTrue(parser.appendDelta("nk>thinking about pronouns</thi").isEmpty())
        assertTrue(parser.appendDelta("nk>[0] Cậu đi đâu").isEmpty())

        val firstEmit = parser.appendDelta(" thế?\n[1] Đợi tớ")
        assertEquals(listOf(0 to "Cậu đi đâu thế?"), firstEmit)

        val secondEmit = parser.appendDelta(" với!")
        assertTrue(secondEmit.isEmpty())

        val finalEmit = parser.finish()
        assertEquals(listOf(1 to "Đợi tớ với!"), finalEmit)
    }

    @Test
    fun `estimateTokenCount accounts accurately for Vietnamese diacritics and CJK characters`() {
        val enTokens = LiteRtLmEngineAdapter.estimateTokenCount("We need to go right now.")
        val viTokens = LiteRtLmEngineAdapter.estimateTokenCount("Chúng ta phải đi ngay lập tức!")
        val jaTokens = LiteRtLmEngineAdapter.estimateTokenCount("見つかる前にここから逃げないと！")

        assertEquals(8, enTokens)
        assertTrue("Vietnamese token estimate should exceed naive length/3, got $viTokens", viTokens > 12)
        assertEquals(16, jaTokens)
    }

    @Test
    fun `IncrementalIndexedLineParser finish parses multi-line tail buffered after less-than char`() {
        val targets = listOf(
            AiTargetItem(0, "Less than five", ""),
            AiTargetItem(1, "Oh really", "")
        )
        val parser = IncrementalIndexedLineParser(
            targets = targets,
            sourceLanguage = SourceLanguage.ENGLISH,
            includeTechRules = false,
            movieGenre = MovieGenre.CASUAL
        )

        // "<\n[1]À" dài 6 ký tự (< "<think>".length = 7) nên bị giữ trong thinkScanBuffer tới tận finish()
        val early = parser.appendDelta("[0] Nhỏ hơn <\n[1]À")
        assertTrue(early.isEmpty())

        val tail = parser.finish()
        assertEquals(listOf(0 to "Nhỏ hơn <", 1 to "À"), tail)
    }
}
