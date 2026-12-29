package com.example.aitranslator.ocr

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class OcrTextFilterTest {

    @Test
    fun `small stable OCR correction emits exactly once`() {
        val filter = OcrTextFilter()
        val previous = "Meet me in room 101."
        val next = "Meet me in room 102."
        assertEquals(OcrFilterAction.Emit(previous), filter.onRecognized(previous, true))
        assertEquals(OcrFilterAction.Ignore, filter.onRecognized(next, true))
        assertEquals(OcrFilterAction.Emit(next), filter.onRecognized(next, true))
        repeat(8) { assertEquals(OcrFilterAction.Ignore, filter.onRecognized(next, true)) }
    }

    @Test
    fun `intervening original or blank frame cancels tentative OCR correction`() {
        val filter = OcrTextFilter()
        val original = "Wait for me here."
        val changed = "Wait for me there."
        filter.onRecognized(original, true)
        for (frame in listOf(changed, original, changed, "", changed)) {
            assertEquals(OcrFilterAction.Ignore, filter.onRecognized(frame, true))
        }
        assertEquals(OcrFilterAction.Emit(changed), filter.onRecognized(changed, true))
    }

    @Test
    fun `pending static crop survives repeated busy retries and yields the newest frame`() {
        val crop = ScreenCaptureManager.PendingCrop()
        crop.replace(320, 100)
        assertEquals(900L, crop.delayUntilReady(false, 100L))
        crop.replace(640, 150)
        for (elapsed in listOf(1_000L, 1_200L, 1_400L)) {
            assertEquals(200L, crop.delayUntilReady(false, elapsed))
        }
        assertEquals(0L, crop.delayUntilReady(true, 1_600L))
        assertEquals(640, crop.width)
        assertEquals(150, crop.height)
        crop.clear()
        assertNull(crop.delayUntilReady(false, 1_800L))
        assertNull(crop.delayUntilReady(true, 2_000L))
    }

    @Test
    fun `switching regions cannot finish between checking and publishing an OCR result`() {
        val region = OcrRegion()
        val old = region.begin()
        val callbackStarted = CountDownLatch(1)
        val switchStarted = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val delivery = workers.submit {
                region.deliver(old, "Previous region", true) {
                    callbackStarted.countDown()
                    assertTrue(releaseCallback.await(5, TimeUnit.SECONDS))
                    assertTrue(region.isCurrent(old))
                }
            }
            assertTrue(callbackStarted.await(5, TimeUnit.SECONDS))
            val switch = workers.submit<Long> {
                switchStarted.countDown()
                region.begin()
            }
            assertTrue(switchStarted.await(5, TimeUnit.SECONDS))
            assertTrue(!switch.isDone)
            releaseCallback.countDown()
            delivery.get(5, TimeUnit.SECONDS)
            assertTrue(region.isCurrent(switch.get(5, TimeUnit.SECONDS)))
        } finally {
            releaseCallback.countDown()
            workers.shutdownNow()
        }
    }

    @Test
    fun `old region cannot publish text or blank frames or prime the new filter`() {
        val region = OcrRegion()
        val old = region.begin()
        val current = region.begin()
        val actions = mutableListOf<OcrFilterAction>()
        region.deliver(old, "Same text", true) { actions.add(it) }
        region.deliver(current, "Same text", true) { actions.add(it) }
        repeat(2) { region.deliver(old, "", true) { actions.add(it) } }
        assertEquals(listOf(OcrFilterAction.Emit("Same text")), actions)
    }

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
