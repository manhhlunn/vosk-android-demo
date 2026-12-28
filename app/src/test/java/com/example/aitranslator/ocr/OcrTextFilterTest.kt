package com.example.aitranslator.ocr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class OcrTextFilterTest {

    @Test
    fun `reset accepts identical text again and clears a previous line on a blank region`() {
        val filter = OcrTextFilter()
        val line = "What happened?"
        assertEquals(OcrFilterAction.Emit(line), filter.onRecognized(line, true))
        filter.reset()
        assertEquals(OcrFilterAction.Emit(line), filter.onRecognized(line, true))
        filter.reset()
        assertEquals(OcrFilterAction.Ignore, filter.onRecognized("", true))
        assertEquals(OcrFilterAction.ClearOverlay, filter.onRecognized("", true))
        assertEquals(OcrFilterAction.Ignore, filter.onRecognized("", true))
    }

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

    @Test
    fun `OcrTextFilter fast-path emits large length changes and ignores minor OCR jitter`() {
        val filter = OcrTextFilter(blankFramesToClear = 2)

        assertEquals(
            OcrFilterAction.Emit("We need to get out of here!"),
            filter.onRecognized("We need to get out of here!", usesSpaceSeparatedWords = true)
        )
        // Sai 1 ký tự (~96% similarity) -> bỏ qua
        assertEquals(
            OcrFilterAction.Ignore,
            filter.onRecognized("We need to get out of herel", usesSpaceSeparatedWords = true)
        )
        // Chênh lệch độ dài > 15% -> emit ngay qua fast-path
        assertEquals(
            OcrFilterAction.Emit("Run now!"),
            filter.onRecognized("Run now!", usesSpaceSeparatedWords = true)
        )
    }

    @Test
    fun `OcrTextFilter ignores trailing 1-char punctuation flicker while emitting meaningful progressive growth`() {
        val filter = OcrTextFilter(blankFramesToClear = 2)

        assertEquals(
            OcrFilterAction.Emit("We need to get out of here!"),
            filter.onRecognized("We need to get out of here!", usesSpaceSeparatedWords = true)
        )
        // Mất 1 ký tự dấu câu ở cuối (prev.startsWith(text)) -> phải đi qua Levenshtein (>= 0.85) và bị bỏ qua
        assertEquals(
            OcrFilterAction.Ignore,
            filter.onRecognized("We need to get out of here", usesSpaceSeparatedWords = true)
        )

        filter.reset()
        assertEquals(
            OcrFilterAction.Emit("We need to get out of here"),
            filter.onRecognized("We need to get out of here", usesSpaceSeparatedWords = true)
        )
        // Thêm 1 ký tự dấu câu ở cuối (1-char jitter) -> bỏ qua
        assertEquals(
            OcrFilterAction.Ignore,
            filter.onRecognized("We need to get out of here!", usesSpaceSeparatedWords = true)
        )
        // Tăng trưởng có ý nghĩa (thêm từ mới >= 3 ký tự) -> emit ngay
        assertEquals(
            OcrFilterAction.Emit("We need to get out of here now"),
            filter.onRecognized("We need to get out of here now", usesSpaceSeparatedWords = true)
        )
    }

    @Test
    fun `copyCroppedRgbaRegion copies exact crop with rowStride padding and tight last-row buffer`() {
        // Ảnh 4x3 RGBA (4 byte/pixel), rowStride = 20 (padding 4 byte mỗi dòng),
        // nhưng buffer dòng cuối không có trailing padding (tổng 2*20 + 4*4 = 56 bytes)
        val width = 4
        val height = 3
        val pixelStride = 4
        val rowStride = 20
        val buf = ByteBuffer.allocate(2 * rowStride + width * pixelStride)

        for (y in 0 until height) {
            for (x in 0 until width) {
                val base = y * rowStride + x * pixelStride
                buf.put(base, (y * 10 + x).toByte())
                buf.put(base + 1, 1)
                buf.put(base + 2, 2)
                buf.put(base + 3, 255.toByte())
            }
        }
        buf.rewind()

        // Cắt vùng x in [1..3), y in [1..3) -> 2x2 pixels, chạm sát dòng cuối (y = 2)
        val out = ByteArray(2 * 2 * pixelStride)
        assertTrue(
            ScreenCaptureManager.copyCroppedRgbaRegion(
                srcBuffer = buf,
                frameWidth = width,
                frameHeight = height,
                pixelStride = pixelStride,
                rowStride = rowStride,
                cropLeft = 1,
                cropTop = 1,
                cropRight = 3,
                cropBottom = 3,
                outBytes = out
            )
        )

        val expected = byteArrayOf(
            11, 1, 2, 255.toByte(), 12, 1, 2, 255.toByte(),
            21, 1, 2, 255.toByte(), 22, 1, 2, 255.toByte()
        )
        assertArrayEquals(expected, out)
    }
}
