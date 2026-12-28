package com.example.aitranslator.overlay

import android.view.Gravity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayWindowControllerTest {

    @Test
    fun `chooseAdjacentPlacement uses hysteresis so overlay does not ping-pong above and below`() {
        val screenHeight = 2340
        val gapPx = 16
        val hysteresisPx = 84

        // Đủ chỗ bên dưới -> đặt dưới Live Caption
        val below = OverlayWindowController.chooseAdjacentPlacement(
            captionTop = 918,
            captionBottom = 1078,
            overlayHeight = 240,
            screenHeight = screenHeight,
            gapPx = gapPx,
            hysteresisPx = hysteresisPx,
            currentlyAbove = false
        )
        assertFalse(below.placedAbove)
        assertEquals(1094, below.targetY)

        // Gần đáy màn hình không đủ chỗ bên dưới -> chuyển lên trên
        val flippedAbove = OverlayWindowController.chooseAdjacentPlacement(
            captionTop = 2000,
            captionBottom = 2120,
            overlayHeight = 240,
            screenHeight = screenHeight,
            gapPx = gapPx,
            hysteresisPx = hysteresisPx,
            currentlyAbove = false
        )
        assertTrue(flippedAbove.placedAbove)
        assertEquals(1744, flippedAbove.targetY)

        // Khi chiều cao phụ đề co nhẹ vừa khít mép đáy (chưa vượt vùng trễ hysteresis) -> vẫn giữ ở trên
        val staysAbove = OverlayWindowController.chooseAdjacentPlacement(
            captionTop = 2000,
            captionBottom = 2100,
            overlayHeight = 210,
            screenHeight = screenHeight,
            gapPx = gapPx,
            hysteresisPx = hysteresisPx,
            currentlyAbove = true
        )
        assertTrue(staysAbove.placedAbove)

        // Khi người dùng kéo Live Caption lên cao có dư khoảng trống thoải mái -> trở lại bên dưới
        val backBelow = OverlayWindowController.chooseAdjacentPlacement(
            captionTop = 1200,
            captionBottom = 1360,
            overlayHeight = 240,
            screenHeight = screenHeight,
            gapPx = gapPx,
            hysteresisPx = hysteresisPx,
            currentlyAbove = true
        )
        assertFalse(backBelow.placedAbove)
        assertEquals(1376, backBelow.targetY)
    }

    @Test
    fun `computeDraggedPosition moves bottom-centered overlay up on negative dy and clamps to screen edges`() {
        val gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        val screenW = 1080
        val screenH = 2400
        val viewW = 900
        val viewH = 200

        // Kéo sang phải 40px, kéo lên 150px (dy = -150) -> y tăng từ 100 lên 250
        val moved = OverlayWindowController.computeDraggedPosition(
            x = 0,
            y = 100,
            dx = 40,
            dy = -150,
            gravity = gravity,
            viewWidth = viewW,
            viewHeight = viewH,
            screenWidth = screenW,
            screenHeight = screenH
        )
        assertEquals(40 to 250, moved)

        // Kéo vượt sát mép phải & đỉnh màn hình -> clamp sát mép [maxOffsetX = 90, maxY = 2200]
        val clampedTopRight = OverlayWindowController.computeDraggedPosition(
            x = 40,
            y = 250,
            dx = 500,
            dy = -3000,
            gravity = gravity,
            viewWidth = viewW,
            viewHeight = viewH,
            screenWidth = screenW,
            screenHeight = screenH
        )
        assertEquals(90 to 2200, clampedTopRight)

        // Kéo vượt sát mép trái & đáy màn hình -> clamp [-90, 0]
        val clampedBottomLeft = OverlayWindowController.computeDraggedPosition(
            x = 0,
            y = 100,
            dx = -500,
            dy = 500,
            gravity = gravity,
            viewWidth = viewW,
            viewHeight = viewH,
            screenWidth = screenW,
            screenHeight = screenH
        )
        assertEquals(-90 to 0, clampedBottomLeft)
    }

    @Test
    fun `computeDraggedPosition moves top-start Live Caption overlay in screen direction and clamps to edges`() {
        val gravity = Gravity.TOP or Gravity.START
        val screenW = 1080
        val screenH = 2400
        val viewW = 900
        val viewH = 200

        // Kéo sang phải 60px, kéo xuống 120px (dy = +120)
        val moved = OverlayWindowController.computeDraggedPosition(
            x = 50,
            y = 500,
            dx = 60,
            dy = 120,
            gravity = gravity,
            viewWidth = viewW,
            viewHeight = viewH,
            screenWidth = screenW,
            screenHeight = screenH
        )
        assertEquals(110 to 620, moved)

        // Kéo quá mép trên trái -> clamp về (0, 0)
        val clampedTopLeft = OverlayWindowController.computeDraggedPosition(
            x = 50,
            y = 100,
            dx = -200,
            dy = -300,
            gravity = gravity,
            viewWidth = viewW,
            viewHeight = viewH,
            screenWidth = screenW,
            screenHeight = screenH
        )
        assertEquals(0 to 0, clampedTopLeft)

        // Kéo quá mép dưới phải -> clamp về (180, 2200)
        val clampedBottomRight = OverlayWindowController.computeDraggedPosition(
            x = 50,
            y = 2000,
            dx = 500,
            dy = 500,
            gravity = gravity,
            viewWidth = viewW,
            viewHeight = viewH,
            screenWidth = screenW,
            screenHeight = screenH
        )
        assertEquals(180 to 2200, clampedBottomRight)
    }

    @Test
    fun `isInResizeHandle detects bottom-end corner accurately in LTR and RTL`() {
        assertTrue(
            OverlayWindowController.isInResizeHandle(
                localX = 760f,
                localY = 360f,
                viewWidth = 800,
                viewHeight = 400,
                handleSizePx = 100f,
                isRtl = false
            )
        )
        assertFalse(
            OverlayWindowController.isInResizeHandle(
                localX = 400f,
                localY = 200f,
                viewWidth = 800,
                viewHeight = 400,
                handleSizePx = 100f,
                isRtl = false
            )
        )
        assertTrue(
            OverlayWindowController.isInResizeHandle(
                localX = 40f,
                localY = 360f,
                viewWidth = 800,
                viewHeight = 400,
                handleSizePx = 100f,
                isRtl = true
            )
        )
    }

    @Test
    fun `computeOcrMove and computeOcrResize clamp within screen bounds and minSize`() {
        val moved = OverlayWindowController.computeOcrMove(
            x = 200,
            y = 300,
            dx = 2000,
            dy = -500,
            width = 400,
            height = 250,
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(680 to 0, moved)

        val shrunk = OverlayWindowController.computeOcrResize(
            x = 200,
            y = 300,
            width = 400,
            height = 300,
            dx = -350,
            dy = -250,
            minSize = 200,
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(OverlayWindowController.OcrResizeResult(x = 200, width = 200, height = 200), shrunk)

        val expanded = OverlayWindowController.computeOcrResize(
            x = 700,
            y = 2000,
            width = 300,
            height = 250,
            dx = 500,
            dy = 500,
            minSize = 200,
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(OverlayWindowController.OcrResizeResult(x = 700, width = 380, height = 400), expanded)
    }

    @Test
    fun `computeOcrResize in RTL adjusts x and width from bottom-left handle while anchoring right edge`() {
        // Right edge is at x + width = 400 + 300 = 700
        val expandedLeft = OverlayWindowController.computeOcrResize(
            x = 400,
            y = 300,
            width = 300,
            height = 250,
            dx = -150,
            dy = 50,
            minSize = 200,
            screenWidth = 1080,
            screenHeight = 2400,
            isRtl = true
        )
        assertEquals(OverlayWindowController.OcrResizeResult(x = 250, width = 450, height = 300), expandedLeft)

        // Dragging far left clamps at x = 0 and width = rightEdge (700)
        val clampedLeftEdge = OverlayWindowController.computeOcrResize(
            x = 400,
            y = 300,
            width = 300,
            height = 250,
            dx = -600,
            dy = 0,
            minSize = 200,
            screenWidth = 1080,
            screenHeight = 2400,
            isRtl = true
        )
        assertEquals(OverlayWindowController.OcrResizeResult(x = 0, width = 700, height = 250), clampedLeftEdge)

        // Dragging right shrinks down to minSize (200) keeping rightEdge = 700 -> x = 500
        val shrunkRight = OverlayWindowController.computeOcrResize(
            x = 400,
            y = 300,
            width = 300,
            height = 250,
            dx = 250,
            dy = -200,
            minSize = 200,
            screenWidth = 1080,
            screenHeight = 2400,
            isRtl = true
        )
        assertEquals(OverlayWindowController.OcrResizeResult(x = 500, width = 200, height = 200), shrunkRight)
    }

    @Test
    fun `clampOverlayLayout clamps pinned explicit width and position on Landscape to Portrait rotation`() {
        // Pinned Live Caption box was 1800px wide at x=300 in Landscape (2400x1080),
        // then rotated to Portrait (1080x2400) while container still reports stale 1800px width.
        val rotated = OverlayWindowController.clampOverlayLayout(
            x = 300,
            y = 800,
            paramsWidth = 1800,
            gravity = Gravity.TOP or Gravity.START,
            measuredWidth = 1800,
            measuredHeight = 220,
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(OverlayWindowController.ClampedLayout(x = 0, y = 800, width = 1080), rotated)

        // Smaller explicit width stays intact while x is clamped inside screenWidth - width
        val shifted = OverlayWindowController.clampOverlayLayout(
            x = 500,
            y = 2300,
            paramsWidth = 800,
            gravity = Gravity.TOP or Gravity.START,
            measuredWidth = 800,
            measuredHeight = 200,
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(OverlayWindowController.ClampedLayout(x = 280, y = 2200, width = 800), shifted)

        // WRAP_CONTENT (-2) preserves sentinel paramsWidth and clamps centered x
        val wrapContent = OverlayWindowController.clampOverlayLayout(
            x = 400,
            y = 100,
            paramsWidth = -2,
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            measuredWidth = 900,
            measuredHeight = 200,
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertEquals(OverlayWindowController.ClampedLayout(x = 90, y = 100, width = -2), wrapContent)
    }

    @Test
    fun `computeFullCoverTargetY and estimateSubtitleOverlayHeightPx prevent bottom screen clipping`() {
        // Caption box near bottom is 160px tall, but translated overlay grew to 420px -> nudge up to 1920
        val nudgedY = OverlayWindowController.computeFullCoverTargetY(
            captionTop = 2050,
            captionHeight = 160,
            measuredOverlayHeight = 420,
            screenHeight = 2340
        )
        assertEquals(1920, nudgedY)

        // When overlay is not yet measured (0), falls back to captionHeight
        val unmeasuredY = OverlayWindowController.computeFullCoverTargetY(
            captionTop = 2050,
            captionHeight = 160,
            measuredOverlayHeight = 0,
            screenHeight = 2340
        )
        assertEquals(2050, unmeasuredY)

        // Estimated height scales with line count, text size, and orientation
        val smallLandscape = OverlayWindowController.estimateSubtitleOverlayHeightPx(
            maxSubtitleLines = 4,
            textSizeSp = 18f,
            scaledDensity = 3f,
            density = 3f,
            isLandscape = true
        )
        val largePortrait = OverlayWindowController.estimateSubtitleOverlayHeightPx(
            maxSubtitleLines = 4,
            textSizeSp = 28f,
            scaledDensity = 3f,
            density = 3f,
            isLandscape = false
        )
        assertTrue(largePortrait > smallLandscape)

        // Adjacent placement never returns targetY + overlayHeight > screenHeight
        val clampedAdjacent = OverlayWindowController.chooseAdjacentPlacement(
            captionTop = 2500,
            captionBottom = 2600,
            overlayHeight = 360,
            screenHeight = 2340,
            gapPx = 18,
            hysteresisPx = 96,
            currentlyAbove = false
        )
        assertTrue(clampedAdjacent.targetY + 360 <= 2340)
    }

    @Test
    fun `computeRollingScrollTargetPx stays at top until text exceeds visibleLines then pushes old lines up`() {
        val lineHeight = 56f
        val lineTops = { index: Int -> index * lineHeight }

        assertEquals(0f, computeRollingScrollTargetPx(lineCount = 1, visibleLines = 3, lineTopProvider = lineTops), 0.01f)
        assertEquals(0f, computeRollingScrollTargetPx(lineCount = 2, visibleLines = 3, lineTopProvider = lineTops), 0.01f)
        assertEquals(0f, computeRollingScrollTargetPx(lineCount = 3, visibleLines = 3, lineTopProvider = lineTops), 0.01f)

        // Khi tràn sang dòng 4 trong hộp 3 dòng -> đẩy đúng 1 dòng lên (lineTop[1])
        assertEquals(56f, computeRollingScrollTargetPx(lineCount = 4, visibleLines = 3, lineTopProvider = lineTops), 0.01f)
        // Khi có 6 dòng trong hộp 3 dòng -> hiển thị 3 dòng cuối (lineTop[3])
        assertEquals(168f, computeRollingScrollTargetPx(lineCount = 6, visibleLines = 3, lineTopProvider = lineTops), 0.01f)
    }

    @Test
    fun `shouldAnimateRollingScroll only animates upward pushes and snaps on shrink to prevent bounce`() {
        assertTrue(
            shouldAnimateRollingScroll(
                currentOffsetPx = 56f,
                targetOffsetPx = 112f,
                animateScroll = true,
                snapNextChange = false
            )
        )
        // Câu cũ phía trên co ngắn làm targetOffset giảm -> snap tức thì, không trượt ngược
        assertFalse(
            shouldAnimateRollingScroll(
                currentOffsetPx = 168f,
                targetOffsetPx = 112f,
                animateScroll = true,
                snapNextChange = false
            )
        )
        assertFalse(
            shouldAnimateRollingScroll(
                currentOffsetPx = 56f,
                targetOffsetPx = 112f,
                animateScroll = true,
                snapNextChange = true
            )
        )
    }
}
