package com.example.aitranslator.ui

import com.example.aitranslator.settings.AiProviderMode
import com.example.aitranslator.settings.SubtitleDisplayMode
import com.example.aitranslator.settings.SubtitleSettings
import com.example.aitranslator.settings.TranslationMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitlePreviewSpecTest {

    @Test
    fun `buildSubtitlePreviewSpec in HYBRID shows bright settled text and dim pending line below`() {
        val custom = SubtitleSettings(
            finalColor = 0xFF445566,
            maxSubtitleLines = 4,
            textSize = 24f,
            textOutlineEnabled = false,
            subtitleDisplayModeCode = SubtitleDisplayMode.HYBRID.code
        )

        val spec = buildSubtitlePreviewSpec(custom)

        assertEquals(0xFF445566L, spec.colorLong)
        assertEquals(4, spec.visibleLines)
        assertEquals(24f, spec.fontSizeSp, 0.001f)
        assertFalse(spec.outlineEnabled)
        assertEquals(2, spec.spans.size)
        assertTrue(spec.spans[0].isSettled)
        assertFalse(spec.spans[1].isSettled)
        assertTrue(spec.spans[1].text.startsWith("\n"))
        assertTrue(spec.text.contains("\n- "))
    }

    @Test
    fun `buildSubtitlePreviewSpec in AI_ONLY shows only bright settled text`() {
        val custom = SubtitleSettings(subtitleDisplayModeCode = SubtitleDisplayMode.AI_ONLY.code)
        val spec = buildSubtitlePreviewSpec(custom)

        assertEquals(1, spec.spans.size)
        assertTrue(spec.spans[0].isSettled)
    }

    @Test
    fun `default SubtitleSettings uses 3 visible lines and HYBRID display mode`() {
        val defaults = SubtitleSettings()
        assertEquals(3, defaults.maxSubtitleLines)
        assertEquals(SubtitleDisplayMode.HYBRID, defaults.subtitleDisplayMode)
        assertEquals(3, buildSubtitlePreviewSpec(defaults).visibleLines)
    }

    @Test
    fun `isAiAvailableForDisplayMode matches provider readiness`() {
        assertFalse(
            isAiAvailableForDisplayMode(
                SubtitleSettings(aiRefineEnabled = false, geminiApiKeys = listOf("k1")),
                hasReadyLocalModel = true
            )
        )
        assertFalse(
            isAiAvailableForDisplayMode(
                SubtitleSettings(aiRefineEnabled = true, aiProviderModeCode = AiProviderMode.GOOGLE_HTTP.code, geminiApiKeys = listOf("k1")),
                hasReadyLocalModel = true
            )
        )
        assertFalse(
            isAiAvailableForDisplayMode(
                SubtitleSettings(
                    aiRefineEnabled = true,
                    aiProviderModeCode = AiProviderMode.GEMINI_ONLY.code,
                    geminiApiKey = "",
                    geminiApiKeys = emptyList()
                ),
                hasReadyLocalModel = true
            )
        )
        assertTrue(
            isAiAvailableForDisplayMode(
                SubtitleSettings(
                    aiRefineEnabled = true,
                    aiProviderModeCode = AiProviderMode.GEMINI_ONLY.code,
                    geminiApiKey = "k1",
                    geminiApiKeys = listOf("k1")
                ),
                hasReadyLocalModel = false
            )
        )
        assertTrue(
            isAiAvailableForDisplayMode(
                SubtitleSettings(
                    aiRefineEnabled = true,
                    aiProviderModeCode = AiProviderMode.LOCAL_ONLY.code,
                    geminiApiKey = "",
                    geminiApiKeys = emptyList()
                ),
                hasReadyLocalModel = true
            )
        )
        assertFalse(
            isAiAvailableForDisplayMode(
                SubtitleSettings(
                    aiRefineEnabled = true,
                    aiProviderModeCode = AiProviderMode.AUTO.code,
                    geminiApiKey = "",
                    geminiApiKeys = emptyList()
                ),
                hasReadyLocalModel = false
            )
        )
        assertTrue(
            isAiAvailableForDisplayMode(
                SubtitleSettings(
                    aiRefineEnabled = true,
                    aiProviderModeCode = AiProviderMode.AUTO.code,
                    geminiApiKey = "",
                    geminiApiKeys = emptyList()
                ),
                hasReadyLocalModel = true
            )
        )
    }

    @Test
    fun `isAiAvailableForDisplayMode handles LIVE_TRANSLATE and 32-bit local fallback`() {
        // LIVE_TRANSLATE uses Gemini Live directly even when aiRefineEnabled=false or GOOGLE_HTTP
        assertTrue(
            isAiAvailableForDisplayMode(
                SubtitleSettings(
                    lastMode = TranslationMode.LIVE_TRANSLATE.code,
                    aiRefineEnabled = false,
                    aiProviderModeCode = AiProviderMode.GOOGLE_HTTP.code,
                    geminiApiKey = "k1",
                    geminiApiKeys = listOf("k1")
                ),
                hasReadyLocalModel = false,
                is64Bit = false
            )
        )
        assertFalse(
            isAiAvailableForDisplayMode(
                SubtitleSettings(
                    lastMode = TranslationMode.LIVE_TRANSLATE.code,
                    aiRefineEnabled = true,
                    aiProviderModeCode = AiProviderMode.LOCAL_ONLY.code,
                    geminiApiKey = "",
                    geminiApiKeys = emptyList()
                ),
                hasReadyLocalModel = true,
                is64Bit = true
            )
        )

        // LOCAL_ONLY and AUTO local fallback require 64-bit
        assertFalse(
            isAiAvailableForDisplayMode(
                SubtitleSettings(
                    aiRefineEnabled = true,
                    aiProviderModeCode = AiProviderMode.LOCAL_ONLY.code,
                    geminiApiKey = "",
                    geminiApiKeys = emptyList()
                ),
                hasReadyLocalModel = true,
                is64Bit = false
            )
        )
        assertFalse(
            isAiAvailableForDisplayMode(
                SubtitleSettings(
                    aiRefineEnabled = true,
                    aiProviderModeCode = AiProviderMode.AUTO.code,
                    geminiApiKey = "",
                    geminiApiKeys = emptyList()
                ),
                hasReadyLocalModel = true,
                is64Bit = false
            )
        )
        assertTrue(
            isAiAvailableForDisplayMode(
                SubtitleSettings(
                    aiRefineEnabled = true,
                    aiProviderModeCode = AiProviderMode.AUTO.code,
                    geminiApiKey = "k1",
                    geminiApiKeys = listOf("k1")
                ),
                hasReadyLocalModel = true,
                is64Bit = false
            )
        )
    }

    @Test
    fun `formatBytesSize formats zero, sub-1MB, MB, and GB cleanly`() {
        assertEquals("0 MB", formatBytesSize(0L))
        assertEquals("0 MB", formatBytesSize(-128L))
        assertEquals("1 MB", formatBytesSize(512L))
        assertEquals("250 MB", formatBytesSize(250L * 1024L * 1024L))
        assertEquals("1.50 GB", formatBytesSize(1536L * 1024L * 1024L))
    }
}
