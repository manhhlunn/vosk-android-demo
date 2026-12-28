package com.example.aitranslator.translation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TechGlossaryTest {

    @Test
    fun `preprocessForMlKit converts idioms while keeping sentence natural`() {
        val input = "Stick to the frontier models and use proper dividers with brain power."
        val out = TechGlossary.preprocessForMlKit(input)
        assertFalse(out.contains("frontier models", ignoreCase = true))
        assertFalse(out.contains("stick to", ignoreCase = true))
        assertEquals(
            "use the leading AI models and use clear section separators with mental effort.",
            out
        )
    }

    @Test
    fun `postprocessTranslation fixes ML Kit tech mistranslations when source matches`() {
        val src = "Prompt engineering for frontier models uses proper dividers and an llm api."
        val bad = "Kỹ thuật kịp thời cho mô hình biên cương dùng những người chia tay thích hợp và một Llm api."
        val fixed = TechGlossary.postprocessTranslation(src, bad)
        assertEquals(
            "Kỹ thuật viết prompt cho mô hình hàng đầu dùng dấu phân cách thích hợp và một LLM API.",
            fixed
        )
    }

    @Test
    fun `postprocessTranslation does not corrupt normal Vietnamese words or unrelated reminders`() {
        val src = "Set a quick reminder at the current API endpoint."
        val normal = "Đặt một lời nhắc nhanh tại điểm cuối api hiện đại."
        val fixed = TechGlossary.postprocessTranslation(src, normal)
        assertEquals("Đặt một lời nhắc nhanh tại điểm cuối API hiện đại.", fixed)
    }

    @Test
    fun `preprocessForMlKit converts movie dialogue idioms`() {
        val input = "My bad, hang on and cut it out."
        val out = TechGlossary.preprocessForMlKit(input)
        assertEquals("my mistake, wait a second and stop doing that.", out)
    }

    @Test
    fun `postprocessTranslation fixes tokens coding agents prompt verb and removes zwsp`() {
        val src = "AI coding agents process tokens and prompt the model for code."
        val bad = "Các đại lý mã hóa AI xử lý mã thông báo và nhắc mã\u200B cho mô hình."
        val fixed = TechGlossary.postprocessTranslation(src, bad)
        assertEquals(
            "Các tác tử lập trình AI xử lý token và viết prompt cho mã cho mô hình.",
            fixed
        )
    }

    @Test
    fun `movie mode without tech rules converts idioms but preserves normal movie words`() {
        val idiomOut = TechGlossary.preprocessForMlKit(
            "Are you kidding me? Take it easy, never mind.",
            includeTechRules = false
        )
        assertEquals("are you joking? relax, forget about it.", idiomOut)

        val moviePost = TechGlossary.postprocessTranslation(
            source = "We crossed the western frontier !",
            translated = "Chúng tôi đã băng qua biên giới phía tây !",
            includeTechRules = false
        )
        assertEquals("Chúng tôi đã băng qua biên giới phía tây!", moviePost)
    }

    @Test
    fun `postprocessTranslation preserves Vietnamese pronoun ai even when English mentions AI`() {
        assertEquals(
            "Ai đang dùng AI?",
            TechGlossary.postprocessTranslation("Who is using AI?", "Ai đang dùng AI?", includeTechRules = true)
        )
        assertEquals(
            "AI giúp bất cứ ai viết mã.",
            TechGlossary.postprocessTranslation("AI helps anyone write code.", "AI giúp bất cứ ai viết mã.", includeTechRules = true)
        )
    }

    @Test
    fun `genre-aware glossary fixes action crime and mystery mistranslations without affecting other genres`() {
        assertEquals(
            "understood, call for reinforcements!",
            TechGlossary.preprocessForMlKit(
                "Copy that, call for backup!",
                includeTechRules = false,
                genre = com.example.aitranslator.settings.MovieGenre.ACTION_CRIME
            )
        )
        assertEquals(
            "Chúng ta cần chi viện ngay!",
            TechGlossary.postprocessTranslation(
                source = "We need backup right now!",
                translated = "Chúng ta cần bản sao lưu ngay!",
                includeTechRules = false,
                genre = com.example.aitranslator.settings.MovieGenre.ACTION_CRIME
            )
        )
        // Không sửa nhầm từ "sao lưu" khi nói về sao lưu dữ liệu hoặc ở thể loại khác
        assertEquals(
            "Sao lưu dữ liệu máy chủ ngay.",
            TechGlossary.postprocessTranslation(
                source = "Backup the server data now.",
                translated = "Sao lưu dữ liệu máy chủ ngay.",
                includeTechRules = false,
                genre = com.example.aitranslator.settings.MovieGenre.ACTION_CRIME
            )
        )
        assertEquals(
            "Chúng ta có một manh mối mới.",
            TechGlossary.postprocessTranslation(
                source = "We have a new lead.",
                translated = "Chúng ta có một khách hàng tiềm năng mới.",
                includeTechRules = false,
                genre = com.example.aitranslator.settings.MovieGenre.HORROR_MYSTERY
            )
        )
    }

    @Test
    fun `postprocessTranslation canonicalizes tech RAM without altering lowercase ram verb`() {
        assertEquals(
            "Máy này có 16GB RAM rất nhanh.",
            TechGlossary.postprocessTranslation(
                source = "This laptop has 16GB ram and runs fast.",
                translated = "Máy này có 16GB ram rất nhanh.",
                includeTechRules = true
            )
        )
        assertEquals(
            "Họ định tông xe vào cổng và ăn chả ram.",
            TechGlossary.postprocessTranslation(
                source = "They will ram the gate.",
                translated = "Họ định tông xe vào cổng và ăn chả ram.",
                includeTechRules = true
            )
        )
    }
}
