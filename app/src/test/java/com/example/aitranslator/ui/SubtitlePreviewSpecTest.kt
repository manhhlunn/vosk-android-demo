package com.example.aitranslator.ui

import com.example.aitranslator.settings.SubtitleSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class SubtitlePreviewSpecTest {

    @Test
    fun `buildSubtitlePreviewLines reflects original, final, and draft colors`() {
        val custom = SubtitleSettings(
            showOriginalText = true,
            originalColor = 0xFF112233,
            finalColor = 0xFF445566,
            draftColor = 0xFF778899
        )

        val lines = buildSubtitlePreviewLines(custom)

        assertEquals(3, lines.size)
        assertEquals(0xFF112233L, lines[0].colorLong)
        assertEquals(0xFF445566L, lines[1].colorLong)
        assertEquals(0xFF778899L, lines[2].colorLong)
    }

    @Test
    fun `buildSubtitlePreviewLines omits original line when showOriginalText is false`() {
        val custom = SubtitleSettings(
            showOriginalText = false,
            finalColor = 0xFFAA1122,
            draftColor = 0xFFBB3344
        )

        val lines = buildSubtitlePreviewLines(custom)

        assertEquals(2, lines.size)
        assertEquals(0xFFAA1122L, lines[0].colorLong)
        assertEquals(0xFFBB3344L, lines[1].colorLong)
    }
}
