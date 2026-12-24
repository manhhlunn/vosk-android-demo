package com.example.aitranslator.overlay

import android.content.Context
import android.os.Build
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.hypot

/**
 * Container Android View bọc [androidx.compose.ui.platform.ComposeView] để bắt cử chỉ kéo
 * trực tiếp ở tầng MotionEvent theo tọa độ màn hình tuyệt đối (rawX/rawY).
 *
 * - Chạm nhẹ (< touchSlop) được truyền xuống ComposeView để các chip/nút ăn click bình thường.
 * - Khi vượt touchSlop, container chặn cử chỉ (gửi ACTION_CANCEL xuống view con) và phát delta
 *   mượt mà, tránh lệch tọa độ khi WindowManager đang cập nhật vị trí cửa sổ.
 */
internal class OverlayDragContainer(
    context: Context,
    private val onDragStart: (downLocalX: Float, downLocalY: Float) -> Unit = { _, _ -> },
    private val onDragDelta: (dx: Int, dy: Int) -> Unit,
    private val onDragEnd: () -> Unit = {}
) : FrameLayout(context) {

    var dragEnabled: Boolean = true
        set(value) {
            field = value
            if (!value && isDragging) {
                finishDrag()
            }
        }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downRawX = 0f
    private var downRawY = 0f
    private var downLocalX = 0f
    private var downLocalY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var remainderX = 0f
    private var remainderY = 0f
    private var isDragging = false

    private fun rawXFor(event: MotionEvent, pointerIndex: Int): Float =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            event.getRawX(pointerIndex)
        } else if (pointerIndex == 0) {
            event.rawX
        } else {
            event.rawX + (event.getX(pointerIndex) - event.getX(0))
        }

    private fun rawYFor(event: MotionEvent, pointerIndex: Int): Float =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            event.getRawY(pointerIndex)
        } else if (pointerIndex == 0) {
            event.rawY
        } else {
            event.rawY + (event.getY(pointerIndex) - event.getY(0))
        }

    private fun beginTracking(event: MotionEvent) {
        activePointerId = event.getPointerId(0)
        downRawX = rawXFor(event, 0)
        downRawY = rawYFor(event, 0)
        downLocalX = event.x
        downLocalY = event.y
        lastRawX = downRawX
        lastRawY = downRawY
        remainderX = 0f
        remainderY = 0f
        isDragging = false
    }

    private fun resetTracking() {
        activePointerId = MotionEvent.INVALID_POINTER_ID
        isDragging = false
        remainderX = 0f
        remainderY = 0f
    }

    private fun finishDrag() {
        val wasDragging = isDragging
        resetTracking()
        if (wasDragging) {
            onDragEnd()
        }
    }

    private fun startDragAndEmit(rawX: Float, rawY: Float) {
        isDragging = true
        onDragStart(downLocalX, downLocalY)
        emitDelta(rawX, rawY)
    }

    private fun emitDelta(rawX: Float, rawY: Float) {
        val rawDx = rawX - lastRawX
        val rawDy = rawY - lastRawY
        lastRawX = rawX
        lastRawY = rawY

        remainderX += rawDx
        remainderY += rawDy
        val dx = remainderX.toInt()
        val dy = remainderY.toInt()
        if (dx != 0 || dy != 0) {
            remainderX -= dx
            remainderY -= dy
            onDragDelta(dx, dy)
        }
    }

    private fun handlePointerUp(event: MotionEvent) {
        val pointerIndex = event.actionIndex
        val pointerId = event.getPointerId(pointerIndex)
        if (pointerId != activePointerId) return

        val newIndex = if (pointerIndex == 0) 1 else 0
        if (newIndex < event.pointerCount) {
            activePointerId = event.getPointerId(newIndex)
            val newRawX = rawXFor(event, newIndex)
            val newRawY = rawYFor(event, newIndex)
            lastRawX = newRawX
            lastRawY = newRawY
            if (!isDragging) {
                downRawX = newRawX
                downRawY = newRawY
                downLocalX = event.getX(newIndex)
                downLocalY = event.getY(newIndex)
            }
            remainderX = 0f
            remainderY = 0f
        } else {
            finishDrag()
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!dragEnabled) return false

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                beginTracking(ev)
                return false
            }

            MotionEvent.ACTION_MOVE -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                val idx = ev.findPointerIndex(activePointerId)
                if (idx < 0) return false
                val rawX = rawXFor(ev, idx)
                val rawY = rawYFor(ev, idx)
                if (!isDragging && hypot(rawX - downRawX, rawY - downRawY) >= touchSlop) {
                    startDragAndEmit(rawX, rawY)
                    return true
                }
                return isDragging
            }

            MotionEvent.ACTION_POINTER_UP -> {
                handlePointerUp(ev)
                return false
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                finishDrag()
                return false
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!dragEnabled) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                beginTracking(event)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                val idx = event.findPointerIndex(activePointerId)
                if (idx < 0) return false
                val rawX = rawXFor(event, idx)
                val rawY = rawYFor(event, idx)
                if (!isDragging) {
                    if (hypot(rawX - downRawX, rawY - downRawY) >= touchSlop) {
                        startDragAndEmit(rawX, rawY)
                    }
                } else {
                    emitDelta(rawX, rawY)
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                handlePointerUp(event)
                return true
            }

            MotionEvent.ACTION_UP -> {
                val wasDragging = isDragging
                finishDrag()
                if (!wasDragging) {
                    performClick()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                finishDrag()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()
}
