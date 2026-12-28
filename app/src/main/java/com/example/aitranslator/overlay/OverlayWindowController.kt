package com.example.aitranslator.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.example.aitranslator.settings.LiveCaptionDisplayStyle
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SubtitleSettings
import com.example.aitranslator.settings.TranslationMode
import com.example.aitranslator.translation.LiveTranslateConnectionState
import com.example.aitranslator.translation.TranslationPipeline
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.abs

class OverlayWindowController(
    private val context: Context,
    private val windowManager: WindowManager,
    private val translationPipeline: TranslationPipeline,
    private val activeModeFlow: StateFlow<TranslationMode>,
    private val liveTranslateStateFlow: StateFlow<LiveTranslateConnectionState> = MutableStateFlow(LiveTranslateConnectionState.Idle),
    private val onOverlayControlStateChanged: () -> Unit,
    private val onReopenOcrSelector: () -> Unit,
    private val onToggleOcrPause: () -> Unit
) {
    internal data class AdjacentPlacement(
        val targetY: Int,
        val placedAbove: Boolean
    )

    internal data class ClampedLayout(
        val x: Int,
        val y: Int,
        val width: Int
    )

    internal data class OcrResizeResult(
        val x: Int,
        val width: Int,
        val height: Int
    )

    companion object {
        private const val TAG = "AITranslator"
        private const val ADJACENT_HYSTERESIS_DP = 32f
        private const val OCR_RESIZE_HANDLE_HIT_DP = 40f
        private const val OCR_MIN_BOX_SIZE_DP = 136f

        /**
         * Quyết định đặt overlay ở dưới hay trên khung Live Caption có trễ (hysteresis)
         * để không bị nhảy lật qua lại trên/dưới khi chiều cao phụ đề thay đổi 1 dòng.
         */
        internal fun chooseAdjacentPlacement(
            captionTop: Int,
            captionBottom: Int,
            overlayHeight: Int,
            screenHeight: Int,
            gapPx: Int,
            hysteresisPx: Int,
            currentlyAbove: Boolean
        ): AdjacentPlacement {
            val belowY = captionBottom + gapPx
            val aboveY = maxOf(0, captionTop - overlayHeight - gapPx)
            val fitsBelow = belowY + overlayHeight <= screenHeight
            val fitsBelowComfortably = belowY + overlayHeight + hysteresisPx <= screenHeight

            val placeAbove = when {
                currentlyAbove -> !fitsBelowComfortably && (captionTop >= overlayHeight / 2 || !fitsBelow)
                else -> !fitsBelow
            }
            val rawY = if (placeAbove) aboveY else belowY
            val maxY = (screenHeight - overlayHeight).coerceAtLeast(0)
            return AdjacentPlacement(
                targetY = rawY.coerceIn(0, maxY),
                placedAbove = placeAbove
            )
        }

        internal fun computeFullCoverTargetY(
            captionTop: Int,
            captionHeight: Int,
            measuredOverlayHeight: Int,
            screenHeight: Int
        ): Int {
            val effectiveH = maxOf(captionHeight, measuredOverlayHeight.coerceAtLeast(0))
            return captionTop.coerceIn(0, (screenHeight - effectiveH).coerceAtLeast(0))
        }

        internal fun estimateSubtitleOverlayHeightPx(
            maxSubtitleLines: Int,
            textSizeSp: Float,
            scaledDensity: Float,
            density: Float,
            isLandscape: Boolean
        ): Int {
            val effectiveLines = if (isLandscape) {
                minOf(maxSubtitleLines, 2).coerceAtLeast(1)
            } else {
                maxSubtitleLines.coerceIn(2, 4)
            }
            val lineHeightPx = textSizeSp * SUBTITLE_LINE_HEIGHT_MULTIPLIER * scaledDensity
            val chromePx = 40f * density
            return (lineHeightPx * effectiveLines + chromePx)
                .toInt()
                .coerceAtLeast((64f * density).toInt())
        }

        internal fun clampOverlayLayout(
            x: Int,
            y: Int,
            paramsWidth: Int,
            gravity: Int,
            measuredWidth: Int,
            measuredHeight: Int,
            screenWidth: Int,
            screenHeight: Int
        ): ClampedLayout {
            val safeScreenW = screenWidth.coerceAtLeast(1)
            val safeScreenH = screenHeight.coerceAtLeast(1)
            val clampedParamsWidth = if (paramsWidth > 0) {
                paramsWidth.coerceAtMost(safeScreenW)
            } else {
                paramsWidth
            }
            val effectiveWidth = if (clampedParamsWidth > 0) {
                clampedParamsWidth
            } else {
                measuredWidth.coerceAtMost(safeScreenW)
            }
            val (clampedX, clampedY) = clampOverlayPosition(
                x = x,
                y = y,
                gravity = gravity,
                viewWidth = effectiveWidth,
                viewHeight = measuredHeight,
                screenWidth = safeScreenW,
                screenHeight = safeScreenH
            )
            return ClampedLayout(
                x = clampedX,
                y = clampedY,
                width = clampedParamsWidth
            )
        }

        internal fun clampOverlayPosition(
            x: Int,
            y: Int,
            gravity: Int,
            viewWidth: Int,
            viewHeight: Int,
            screenWidth: Int,
            screenHeight: Int
        ): Pair<Int, Int> {
            val horizontalGravity = gravity and Gravity.HORIZONTAL_GRAVITY_MASK
            val clampedX = if (horizontalGravity == Gravity.CENTER_HORIZONTAL) {
                val maxOffsetX = ((screenWidth - viewWidth) / 2).coerceAtLeast(0)
                x.coerceIn(-maxOffsetX, maxOffsetX)
            } else {
                val maxX = (screenWidth - viewWidth).coerceAtLeast(0)
                x.coerceIn(0, maxX)
            }
            val maxY = (screenHeight - viewHeight).coerceAtLeast(0)
            val clampedY = y.coerceIn(0, maxY)
            return clampedX to clampedY
        }

        internal fun computeDraggedPosition(
            x: Int,
            y: Int,
            dx: Int,
            dy: Int,
            gravity: Int,
            viewWidth: Int,
            viewHeight: Int,
            screenWidth: Int,
            screenHeight: Int
        ): Pair<Int, Int> {
            val isBottomGravity = (gravity and Gravity.VERTICAL_GRAVITY_MASK) == Gravity.BOTTOM
            val nextX = x + dx
            val nextY = if (isBottomGravity) y - dy else y + dy
            return clampOverlayPosition(
                x = nextX,
                y = nextY,
                gravity = gravity,
                viewWidth = viewWidth,
                viewHeight = viewHeight,
                screenWidth = screenWidth,
                screenHeight = screenHeight
            )
        }

        internal fun isInResizeHandle(
            localX: Float,
            localY: Float,
            viewWidth: Int,
            viewHeight: Int,
            handleSizePx: Float,
            isRtl: Boolean = false
        ): Boolean {
            if (viewWidth <= 0 || viewHeight <= 0) return false
            val inBottom = localY >= (viewHeight - handleSizePx)
            val inEnd = if (isRtl) {
                localX <= handleSizePx
            } else {
                localX >= (viewWidth - handleSizePx)
            }
            return inBottom && inEnd
        }

        internal fun computeOcrMove(
            x: Int,
            y: Int,
            dx: Int,
            dy: Int,
            width: Int,
            height: Int,
            screenWidth: Int,
            screenHeight: Int
        ): Pair<Int, Int> {
            val nextX = (x + dx).coerceIn(0, (screenWidth - width).coerceAtLeast(0))
            val nextY = (y + dy).coerceIn(0, (screenHeight - height).coerceAtLeast(0))
            return nextX to nextY
        }

        internal fun computeOcrResize(
            x: Int,
            y: Int,
            width: Int,
            height: Int,
            dx: Int,
            dy: Int,
            minSize: Int,
            screenWidth: Int,
            screenHeight: Int,
            isRtl: Boolean = false
        ): OcrResizeResult {
            val effectiveMin = minSize.coerceAtMost(minOf(screenWidth, screenHeight)).coerceAtLeast(1)
            val maxH = (screenHeight - y).coerceAtLeast(effectiveMin)
            val nextH = (height + dy).coerceIn(effectiveMin, maxH)
            return if (isRtl) {
                val rightEdge = (x + width).coerceAtMost(screenWidth)
                val maxW = rightEdge.coerceAtLeast(effectiveMin)
                val nextW = (width - dx).coerceIn(effectiveMin, maxW)
                val nextX = (rightEdge - nextW).coerceIn(0, (screenWidth - nextW).coerceAtLeast(0))
                OcrResizeResult(x = nextX, width = nextW, height = nextH)
            } else {
                val maxW = (screenWidth - x).coerceAtLeast(effectiveMin)
                val nextW = (width + dx).coerceIn(effectiveMin, maxW)
                OcrResizeResult(x = x, width = nextW, height = nextH)
            }
        }
    }

    private data class OverlayVisualSnapshot(
        val textSize: Float,
        val bgOpacity: Float,
        val finalColor: Long,
        val maxSubtitleLines: Int,
        val textOutlineEnabled: Boolean,
        val liveCaptionDisplayStyleCode: String,
        val subtitleDisplayModeCode: String,
        val aiRefineEnabled: Boolean,
        val aiProviderModeCode: String,
        val hasGeminiKeys: Boolean,
        val localLlmModelId: String,
        val localLlmCustomModelPath: String
    ) {
        fun toDisplaySettings(): SubtitleSettings = SubtitleSettings(
            textSize = textSize,
            bgOpacity = bgOpacity,
            finalColor = finalColor,
            maxSubtitleLines = maxSubtitleLines,
            textOutlineEnabled = textOutlineEnabled,
            liveCaptionDisplayStyleCode = liveCaptionDisplayStyleCode,
            subtitleDisplayModeCode = subtitleDisplayModeCode,
            aiRefineEnabled = aiRefineEnabled,
            aiProviderModeCode = aiProviderModeCode,
            localLlmModelId = localLlmModelId,
            localLlmCustomModelPath = localLlmCustomModelPath
        )

        companion object {
            fun from(s: SubtitleSettings) = OverlayVisualSnapshot(
                textSize = s.textSize,
                bgOpacity = s.bgOpacity,
                finalColor = s.finalColor,
                maxSubtitleLines = s.maxSubtitleLines,
                textOutlineEnabled = s.textOutlineEnabled,
                liveCaptionDisplayStyleCode = s.liveCaptionDisplayStyleCode,
                subtitleDisplayModeCode = s.subtitleDisplayModeCode,
                aiRefineEnabled = s.aiRefineEnabled,
                aiProviderModeCode = s.aiProviderModeCode,
                hasGeminiKeys = s.effectiveGeminiApiKeys.isNotEmpty(),
                localLlmModelId = s.localLlmModelId,
                localLlmCustomModelPath = s.localLlmCustomModelPath
            )
        }
    }

    private val overlayVisualSettingsFlow = SettingsRepository.settings
        .map { OverlayVisualSnapshot.from(it) }
        .distinctUntilChanged()

    private lateinit var overlayContainer: OverlayDragContainer
    private lateinit var composeView: ComposeView
    private lateinit var overlayParams: WindowManager.LayoutParams
    private var lifecycleOwner: CustomLifecycleOwner? = null
    private var isOverlayAttached = false

    private var selectorContainer: OverlayDragContainer? = null
    private var selectorLifecycleOwner: CustomLifecycleOwner? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingSelectorConfirm: Runnable? = null
    private var pendingHeightAdjustRunnable: Runnable? = null

    val isOcrSelectorOpen: Boolean
        get() = selectorContainer != null

    private val _isLiveCaptionPinned = MutableStateFlow(false)
    val isLiveCaptionPinned: StateFlow<Boolean> = _isLiveCaptionPinned.asStateFlow()

    private val _isTouchLocked = MutableStateFlow(false)
    val isTouchLocked: StateFlow<Boolean> = _isTouchLocked.asStateFlow()

    private val _isOcrPaused = MutableStateFlow(false)
    val isOcrPaused: StateFlow<Boolean> = _isOcrPaused.asStateFlow()

    private val _isDragging = MutableStateFlow(false)

    private val _minCoverHeightPx = MutableStateFlow(0)

    private val _screenWidthPx = MutableStateFlow(1)

    private var lastLiveCaptionBounds: Rect? = null
    private var isAdjacentPlacedAbove = false

    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        } else {
            val metrics = context.resources.displayMetrics
            metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
        }
    }

    private fun defaultWidthFactor(): Float =
        if (context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
            0.78f
        } else {
            0.92f
        }

    private fun overlayWindowType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun baseOverlayFlags(touchLocked: Boolean): Int {
        val base = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        return if (touchLocked) base or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else base
    }

    private fun currentMeasuredSize(screenW: Int): Pair<Int, Int> {
        val density = context.resources.displayMetrics.density
        val measuredW = if (this::overlayParams.isInitialized && overlayParams.width > 0) {
            overlayParams.width.coerceAtMost(screenW)
        } else if (this::overlayContainer.isInitialized && overlayContainer.width > 0) {
            overlayContainer.width.coerceAtMost(screenW)
        } else {
            (screenW * defaultWidthFactor()).toInt()
        }
        val measuredH = if (this::overlayContainer.isInitialized && overlayContainer.height > 0) {
            overlayContainer.height
        } else {
            (80 * density).toInt()
        }
        return measuredW to measuredH
    }

    private fun clampOverlayParams() {
        if (!this::overlayParams.isInitialized) return
        val (screenW, screenH) = screenSize()
        val (measuredW, measuredH) = currentMeasuredSize(screenW)
        val clamped = clampOverlayLayout(
            x = overlayParams.x,
            y = overlayParams.y,
            paramsWidth = overlayParams.width,
            gravity = overlayParams.gravity,
            measuredWidth = measuredW,
            measuredHeight = measuredH,
            screenWidth = screenW,
            screenHeight = screenH
        )
        overlayParams.width = clamped.width
        overlayParams.x = clamped.x
        overlayParams.y = clamped.y
    }

    fun initMainOverlay() {
        val currentSettings = SettingsRepository.settings.value
        _screenWidthPx.value = screenSize().first
        overlayParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            baseOverlayFlags(touchLocked = false),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            x = currentSettings.captionX
            y = currentSettings.captionY
        }

        composeView = ComposeView(context).apply {
            setContent {
                val subtitleState by translationPipeline.subtitle.collectAsState()
                val visualSnapshot by overlayVisualSettingsFlow.collectAsState(
                    initial = OverlayVisualSnapshot.from(currentSettings)
                )
                val settings = remember(visualSnapshot) { visualSnapshot.toDisplaySettings() }
                val mode by activeModeFlow.collectAsState()
                val liveTranslateState by liveTranslateStateFlow.collectAsState()
                val modelStatus by translationPipeline.modelStatus.collectAsState()
                val activeAiBackend by translationPipeline.activeAiBackend.collectAsState()
                val isAiRefineAvailable = remember(visualSnapshot, activeAiBackend) {
                    translationPipeline.isAiRefineAvailable()
                }
                val pinned by isLiveCaptionPinned.collectAsState()
                val touchLocked by isTouchLocked.collectAsState()
                val ocrPaused by isOcrPaused.collectAsState()
                val dragging by _isDragging.collectAsState()
                val minCoverPx by _minCoverHeightPx.collectAsState()
                val screenWidthPx by _screenWidthPx.collectAsState()

                SubtitleOverlayContent(
                    subtitleState = subtitleState,
                    settings = settings,
                    currentMode = mode,
                    modelStatus = modelStatus,
                    activeAiBackend = activeAiBackend,
                    liveTranslateState = liveTranslateState,
                    isAiRefineAvailable = isAiRefineAvailable,
                    isLiveCaptionPinned = pinned,
                    isTouchLocked = touchLocked,
                    isOcrPaused = ocrPaused,
                    isDragging = dragging,
                    minCoverHeightPx = minCoverPx,
                    screenWidthPx = screenWidthPx,
                    onUnpinLiveCaption = { unpinLiveCaption() },
                    onToggleTouchLock = { toggleTouchLocked() },
                    onReopenOcrSelector = onReopenOcrSelector,
                    onToggleOcrPause = onToggleOcrPause
                )
            }
        }

        overlayContainer = OverlayDragContainer(
            context = context,
            onDragStart = { _, _ -> onOverlayDragStarted() },
            onDragDelta = { dx, dy -> dragOverlayBy(dx, dy) },
            onDragEnd = { onOverlayDragFinished() }
        ).apply {
            dragEnabled = !_isTouchLocked.value
            addView(
                composeView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                val newH = bottom - top
                val oldH = oldBottom - oldTop
                val widthChanged = (right - left) != (oldRight - oldLeft)
                if (newH > 0 && (newH != oldH || widthChanged)) {
                    onOverlayHeightChanged(newH, widthChanged)
                }
            }
        }

        clampOverlayParams()
        val owner = CustomLifecycleOwner()
        lifecycleOwner = owner
        overlayContainer.setViewTreeLifecycleOwner(owner)
        overlayContainer.setViewTreeSavedStateRegistryOwner(owner)
        composeView.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnLifecycleDestroyed(owner))
        composeView.setViewTreeLifecycleOwner(owner)
        composeView.setViewTreeSavedStateRegistryOwner(owner)
        safeAddOverlayView(overlayContainer, overlayParams)
    }

    fun onConfigurationChanged() {
        _screenWidthPx.value = screenSize().first
        if (!this::overlayParams.isInitialized || !this::overlayContainer.isInitialized) return
        if (activeModeFlow.value == TranslationMode.LIVE_CAPTION && !_isLiveCaptionPinned.value) {
            reapplyLiveCaptionLayout()
        } else {
            clampOverlayParams()
            safeUpdateOverlayView(overlayContainer, overlayParams)
        }
    }

    fun setTouchLocked(locked: Boolean) {
        if (_isTouchLocked.value == locked) return
        _isTouchLocked.value = locked
        if (locked) {
            _isDragging.value = false
        }
        if (this::overlayContainer.isInitialized) {
            overlayContainer.dragEnabled = !locked
        }
        if (this::overlayParams.isInitialized && this::overlayContainer.isInitialized) {
            overlayParams.flags = baseOverlayFlags(touchLocked = locked)
            safeUpdateOverlayView(overlayContainer, overlayParams)
        }
        onOverlayControlStateChanged()
    }

    fun toggleTouchLocked() {
        setTouchLocked(!_isTouchLocked.value)
    }

    private fun onOverlayDragStarted() {
        if (_isTouchLocked.value) return
        _isDragging.value = true
        if (activeModeFlow.value == TranslationMode.LIVE_CAPTION && !_isLiveCaptionPinned.value) {
            _isLiveCaptionPinned.value = true
            _minCoverHeightPx.value = 0
            if (this::overlayParams.isInitialized && this::overlayContainer.isInitialized) {
                val (screenW, _) = screenSize()
                val fullWidthThreshold = (screenW * 0.96f).toInt()
                val currentW = if (overlayParams.width > 0) overlayParams.width else overlayContainer.width
                if (currentW >= fullWidthThreshold) {
                    val newWidth = (screenW * defaultWidthFactor()).toInt().coerceIn(1, screenW)
                    overlayParams.width = newWidth
                    val horizontalGravity = overlayParams.gravity and Gravity.HORIZONTAL_GRAVITY_MASK
                    if (horizontalGravity != Gravity.CENTER_HORIZONTAL) {
                        overlayParams.x += (currentW.coerceAtMost(screenW) - newWidth) / 2
                    }
                    clampOverlayParams()
                    safeUpdateOverlayView(overlayContainer, overlayParams)
                } else if (overlayParams.width > screenW) {
                    clampOverlayParams()
                    safeUpdateOverlayView(overlayContainer, overlayParams)
                }
            }
            onOverlayControlStateChanged()
        }
    }

    private fun dragOverlayBy(dx: Int, dy: Int) {
        if (!this::overlayParams.isInitialized || !this::overlayContainer.isInitialized || _isTouchLocked.value) return
        val (screenW, screenH) = screenSize()
        val (measuredW, measuredH) = currentMeasuredSize(screenW)
        val (nextX, nextY) = computeDraggedPosition(
            x = overlayParams.x,
            y = overlayParams.y,
            dx = dx,
            dy = dy,
            gravity = overlayParams.gravity,
            viewWidth = measuredW,
            viewHeight = measuredH,
            screenWidth = screenW,
            screenHeight = screenH
        )
        overlayParams.x = nextX
        overlayParams.y = nextY
        safeUpdateOverlayView(overlayContainer, overlayParams)
    }

    private fun onOverlayDragFinished() {
        _isDragging.value = false
        if (activeModeFlow.value == TranslationMode.LIVE_CAPTION) {
            if (!_isLiveCaptionPinned.value) {
                _isLiveCaptionPinned.value = true
                _minCoverHeightPx.value = 0
                onOverlayControlStateChanged()
            }
        } else if (this::overlayParams.isInitialized) {
            val savedX = overlayParams.x
            val savedY = overlayParams.y
            SettingsRepository.update { it.copy(captionX = savedX, captionY = savedY) }
        }
    }

    fun setOcrPaused(paused: Boolean) {
        _isOcrPaused.value = paused
    }

    fun resetLiveCaptionPin() {
        val wasPinned = _isLiveCaptionPinned.value
        _isLiveCaptionPinned.value = false
        _isDragging.value = false
        isAdjacentPlacedAbove = false
        if (wasPinned) onOverlayControlStateChanged()
    }

    fun unpinLiveCaption() {
        resetLiveCaptionPin()
        lastLiveCaptionBounds?.let { bounds ->
            applyLiveCaptionBounds(bounds, force = true)
        }
    }

    fun reapplyLiveCaptionLayout() {
        if (activeModeFlow.value != TranslationMode.LIVE_CAPTION || _isLiveCaptionPinned.value) return
        lastLiveCaptionBounds?.let { bounds ->
            applyLiveCaptionBounds(bounds, force = true)
        }
    }

    fun updateLiveCaptionPosition(bounds: Rect) {
        if (bounds.width() <= 0 || bounds.height() <= 0) return
        lastLiveCaptionBounds = Rect(bounds)
        if (_isLiveCaptionPinned.value) return
        applyLiveCaptionBounds(bounds, force = false)
    }

    private fun onOverlayHeightChanged(newHeight: Int, widthChanged: Boolean = false) {
        if (!isOverlayAttached || !this::overlayParams.isInitialized || _isDragging.value) return
        val (_, screenH) = screenSize()
        val isUnpinnedLiveCaption = activeModeFlow.value == TranslationMode.LIVE_CAPTION && !_isLiveCaptionPinned.value
        val overflowsScreen = overlayParams.y + newHeight > screenH
        if (!isUnpinnedLiveCaption && !overflowsScreen && !widthChanged) return

        pendingHeightAdjustRunnable?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable {
            pendingHeightAdjustRunnable = null
            if (!isOverlayAttached || !this::overlayParams.isInitialized || _isDragging.value) return@Runnable
            if (activeModeFlow.value == TranslationMode.LIVE_CAPTION && !_isLiveCaptionPinned.value) {
                lastLiveCaptionBounds?.let { applyLiveCaptionBounds(it, force = false) }
            } else {
                val oldX = overlayParams.x
                val oldY = overlayParams.y
                val oldW = overlayParams.width
                clampOverlayParams()
                if (overlayParams.x != oldX || overlayParams.y != oldY || overlayParams.width != oldW) {
                    safeUpdateOverlayView(overlayContainer, overlayParams)
                }
            }
        }
        pendingHeightAdjustRunnable = task
        mainHandler.post(task)
    }

    private fun applyLiveCaptionBounds(b: Rect, force: Boolean) {
        if (!this::overlayParams.isInitialized || !this::overlayContainer.isInitialized) return
        try {
            val settings = SettingsRepository.settings.value
            val style = settings.liveCaptionDisplayStyle
            val density = context.resources.displayMetrics.density
            val (screenWidth, screenHeight) = screenSize()

            val targetY: Int
            if (style == LiveCaptionDisplayStyle.FULL_COVER) {
                isAdjacentPlacedAbove = false
                _minCoverHeightPx.value = b.height()
                val measuredOverlayH = overlayContainer.height.takeIf { it > 0 } ?: 0
                targetY = computeFullCoverTargetY(
                    captionTop = b.top,
                    captionHeight = b.height(),
                    measuredOverlayHeight = measuredOverlayH,
                    screenHeight = screenHeight
                )
            } else {
                _minCoverHeightPx.value = 0
                val gapPx = (6 * density).toInt()
                val hysteresisPx = (ADJACENT_HYSTERESIS_DP * density).toInt()
                val isLandscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                val scaledDensity = density * context.resources.configuration.fontScale
                val measuredHeight = overlayContainer.height.takeIf { it > 0 }
                    ?: estimateSubtitleOverlayHeightPx(
                        maxSubtitleLines = settings.maxSubtitleLines,
                        textSizeSp = settings.textSize,
                        scaledDensity = scaledDensity,
                        density = density,
                        isLandscape = isLandscape
                    )
                val placement = chooseAdjacentPlacement(
                    captionTop = b.top,
                    captionBottom = b.bottom,
                    overlayHeight = measuredHeight,
                    screenHeight = screenHeight,
                    gapPx = gapPx,
                    hysteresisPx = hysteresisPx,
                    currentlyAbove = isAdjacentPlacedAbove
                )
                isAdjacentPlacedAbove = placement.placedAbove
                targetY = placement.targetY
            }

            val clampedWidth = b.width().coerceIn(1, screenWidth)
            val clampedX = b.left.coerceIn(0, (screenWidth - clampedWidth).coerceAtLeast(0))
            val clippingBottom = overlayContainer.height > 0 &&
                overlayParams.y + overlayContainer.height > screenHeight &&
                targetY < overlayParams.y

            val posChanged = force ||
                clippingBottom ||
                (overlayParams.gravity and Gravity.VERTICAL_GRAVITY_MASK) != Gravity.TOP ||
                abs(overlayParams.x - clampedX) > 8 ||
                abs(overlayParams.y - targetY) > 8 ||
                abs(overlayParams.width - clampedWidth) > 12

            if (posChanged) {
                @SuppressLint("RtlHardcoded")
                overlayParams.gravity = Gravity.TOP or Gravity.LEFT
                overlayParams.x = clampedX
                overlayParams.y = targetY
                overlayParams.width = clampedWidth
                overlayParams.height = WindowManager.LayoutParams.WRAP_CONTENT
                safeUpdateOverlayView(overlayContainer, overlayParams)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Lỗi update overlay: ${e.message}")
        }
    }

    fun resetOverlayToBottomDefault() {
        if (!this::overlayParams.isInitialized || !this::overlayContainer.isInitialized) return
        _minCoverHeightPx.value = 0
        _isDragging.value = false
        isAdjacentPlacedAbove = false
        val currentSettings = SettingsRepository.settings.value
        overlayParams.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        overlayParams.x = currentSettings.captionX
        overlayParams.y = currentSettings.captionY
        overlayParams.width = WindowManager.LayoutParams.WRAP_CONTENT
        overlayParams.height = WindowManager.LayoutParams.WRAP_CONTENT
        clampOverlayParams()
        safeUpdateOverlayView(overlayContainer, overlayParams)
    }

    fun ensureAttached() {
        if (this::overlayContainer.isInitialized && this::overlayParams.isInitialized) {
            safeAddOverlayView(overlayContainer, overlayParams)
        }
    }

    fun showOcrSelector(onRegionConfirmed: (Rect) -> Unit) {
        removeSelectorViewSafely()
        val currentSettings = SettingsRepository.settings.value
        val (screenW, screenH) = screenSize()
        val density = context.resources.displayMetrics.density
        val minSize = (OCR_MIN_BOX_SIZE_DP * density).toInt().coerceAtMost(minOf(screenW, screenH))

        val initialWidth = currentSettings.ocrWidth.coerceIn(minSize, screenW)
        val initialHeight = currentSettings.ocrHeight.coerceIn(minSize, screenH)
        val initialX = currentSettings.ocrX.coerceIn(0, (screenW - initialWidth).coerceAtLeast(0))
        val initialY = currentSettings.ocrY.coerceIn(0, (screenH - initialHeight).coerceAtLeast(0))

        val params = WindowManager.LayoutParams(
            initialWidth,
            initialHeight,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            @SuppressLint("RtlHardcoded")
            gravity = Gravity.TOP or Gravity.LEFT
            x = initialX
            y = initialY
        }

        var isResizing = false
        var isResizingRtl = false
        val handleHitPx = OCR_RESIZE_HANDLE_HIT_DP * density

        val container = OverlayDragContainer(
            context = context,
            onDragStart = { downLocalX, downLocalY ->
                val activeView = selectorContainer
                val viewW = activeView?.width?.takeIf { it > 0 } ?: params.width
                val viewH = activeView?.height?.takeIf { it > 0 } ?: params.height
                val isRtl = activeView?.layoutDirection == View.LAYOUT_DIRECTION_RTL
                isResizingRtl = isRtl
                isResizing = isInResizeHandle(
                    localX = downLocalX,
                    localY = downLocalY,
                    viewWidth = viewW,
                    viewHeight = viewH,
                    handleSizePx = handleHitPx,
                    isRtl = isRtl
                )
            },
            onDragDelta = { dx, dy ->
                val (curW, curH) = screenSize()
                if (isResizing) {
                    val minPx = (OCR_MIN_BOX_SIZE_DP * density).toInt()
                    val resized = computeOcrResize(
                        x = params.x,
                        y = params.y,
                        width = params.width,
                        height = params.height,
                        dx = dx,
                        dy = dy,
                        minSize = minPx,
                        screenWidth = curW,
                        screenHeight = curH,
                        isRtl = isResizingRtl
                    )
                    params.x = resized.x
                    params.width = resized.width
                    params.height = resized.height
                } else {
                    val (nextX, nextY) = computeOcrMove(
                        x = params.x,
                        y = params.y,
                        dx = dx,
                        dy = dy,
                        width = params.width,
                        height = params.height,
                        screenWidth = curW,
                        screenHeight = curH
                    )
                    params.x = nextX
                    params.y = nextY
                }
                selectorContainer?.let { safeUpdateSelector(it, params) }
            },
            onDragEnd = {
                if (isResizing) {
                    val savedX = params.x
                    val savedW = params.width
                    val savedH = params.height
                    SettingsRepository.update {
                        it.copy(ocrX = savedX, ocrWidth = savedW, ocrHeight = savedH)
                    }
                } else {
                    val savedX = params.x
                    val savedY = params.y
                    SettingsRepository.update { it.copy(ocrX = savedX, ocrY = savedY) }
                }
                isResizing = false
                isResizingRtl = false
            }
        )

        var confirmed = false
        val selectorComposeView = ComposeView(context).apply {
            setContent {
                OcrSelectorOverlayContent(
                    onConfirmStart = {
                        if (confirmed) return@OcrSelectorOverlayContent
                        confirmed = true
                        val location = IntArray(2)
                        container.getLocationOnScreen(location)
                        val rect = Rect(
                            location[0],
                            location[1],
                            location[0] + container.width,
                            location[1] + container.height
                        )
                        val confirmTask = Runnable {
                            pendingSelectorConfirm = null
                            if (selectorContainer !== container) return@Runnable
                            removeSelectorViewSafely()
                            onRegionConfirmed(rect)
                        }
                        pendingSelectorConfirm = confirmTask
                        mainHandler.post(confirmTask)
                    }
                )
            }
        }

        container.addView(
            selectorComposeView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val owner = CustomLifecycleOwner()
        selectorLifecycleOwner = owner
        selectorContainer = container
        container.setViewTreeLifecycleOwner(owner)
        container.setViewTreeSavedStateRegistryOwner(owner)
        selectorComposeView.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnLifecycleDestroyed(owner))
        selectorComposeView.setViewTreeLifecycleOwner(owner)
        selectorComposeView.setViewTreeSavedStateRegistryOwner(owner)
        try {
            windowManager.addView(container, params)
        } catch (e: Exception) {
            Log.e(TAG, "Không thêm được OCR selector: ${e.message}")
            removeSelectorViewSafely()
        }
    }

    private fun safeUpdateSelector(view: View, params: WindowManager.LayoutParams) {
        try {
            windowManager.updateViewLayout(view, params)
        } catch (e: Exception) {
            Log.w(TAG, "updateSelector failed: ${e.message}")
        }
    }

    fun removeSelectorViewSafely() {
        pendingSelectorConfirm?.let { mainHandler.removeCallbacks(it) }
        pendingSelectorConfirm = null
        val view = selectorContainer
        selectorContainer = null
        if (view != null) {
            try {
                windowManager.removeViewImmediate(view)
            } catch (_: Exception) {
                try {
                    windowManager.removeView(view)
                } catch (_: Exception) {}
            }
        }
        selectorLifecycleOwner?.destroy()
        selectorLifecycleOwner = null
    }

    private fun safeAddOverlayView(view: View, params: WindowManager.LayoutParams) {
        if (isOverlayAttached) {
            try {
                windowManager.updateViewLayout(view, params)
                return
            } catch (_: IllegalArgumentException) {
                isOverlayAttached = false
            } catch (e: Exception) {
                Log.w(TAG, "updateViewLayout failed: ${e.message}")
                return
            }
        }
        try {
            windowManager.addView(view, params)
            isOverlayAttached = true
        } catch (_: IllegalStateException) {
            isOverlayAttached = true
            try {
                windowManager.updateViewLayout(view, params)
            } catch (_: Exception) {}
        } catch (e: Exception) {
            Log.e(TAG, "Lỗi addView: ${e.message}")
        }
    }

    private fun safeUpdateOverlayView(view: View, params: WindowManager.LayoutParams) {
        if (!isOverlayAttached) {
            safeAddOverlayView(view, params)
            return
        }
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: IllegalArgumentException) {
            isOverlayAttached = false
            safeAddOverlayView(view, params)
        } catch (e: Exception) {
            Log.w(TAG, "Lỗi updateViewLayout: ${e.message}")
        }
    }

    fun destroy() {
        _isDragging.value = false
        pendingHeightAdjustRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingHeightAdjustRunnable = null
        removeSelectorViewSafely()
        if (this::overlayContainer.isInitialized && isOverlayAttached) {
            try {
                windowManager.removeViewImmediate(overlayContainer)
            } catch (_: Exception) {
                try {
                    windowManager.removeView(overlayContainer)
                } catch (_: Exception) {}
            } finally {
                isOverlayAttached = false
            }
        }
        lifecycleOwner?.destroy()
        lifecycleOwner = null
    }
}
