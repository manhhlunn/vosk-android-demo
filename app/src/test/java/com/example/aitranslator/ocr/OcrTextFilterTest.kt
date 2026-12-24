package com.example.aitranslator.ocr

import org.junit.Assert.assertEquals
import org.junit.Test

class OcrTextFilterTest {

    @Test
    fun `clears overlay after consecutive blank frames and accepts repeated subtitle`() {
        val filter = OcrTextFilter(blankFramesToClear = 2)

        assertEquals(OcrFilterAction.Emit("What?"), filter.onRecognized("What?", usesSpaceSeparatedWords = true))
        assertEquals(OcrFilterAction.Ignore, filter.onRecognized("What?", usesSpaceSeparatedWords = true))

        // 1 khung trống chưa xóa (tránh chớp màn hình)
        assertEquals(OcrFilterAction.Ignore, filter.onRecognized("   ", usesSpaceSeparatedWords = true))
        // 2 khung trống liên tiếp -> xóa overlay và reset lastText
        assertEquals(OcrFilterAction.ClearOverlay, filter.onRecognized("", usesSpaceSeparatedWords = true))
        // Khung trống thứ 3 không bắn clear lần nữa
        assertEquals(OcrFilterAction.Ignore, filter.onRecognized("", usesSpaceSeparatedWords = true))

        // Câu lặp lại sau cảnh im lặng phải hiện lại được
        assertEquals(OcrFilterAction.Emit("What?"), filter.onRecognized("What?", usesSpaceSeparatedWords = true))
    }
}
