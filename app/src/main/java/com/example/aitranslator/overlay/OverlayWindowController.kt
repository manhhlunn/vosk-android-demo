package com.example.aitranslator.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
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

    companion object {
        private const val TAG = "AITranslator"
        private const val ADJACENT_HYSTERESIS_DP = 32f
        private const val OCR_RESIZE_HANDLE_HIT_DP = 56f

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
            return AdjacentPlacement(
                targetY = if (placeAbove) aboveY else belowY,
                placedAbove = placeAbove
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
            screenHeight: Int
        ): Pair<Int, Int> {
            val effectiveMin = minSize.coerceAtMost(minOf(screenWidth, screenHeight)).coerceAtLeast(1)
            val maxW = (screenWidth - x).coerceAtLeast(effectiveMin)
            val maxH = (screenHeight - y).coerceAtLeast(effectiveMin)
            val nextW = (width + dx).coerceIn(effectiveMin, maxW)
            val nextH = (height + dy).coerceIn(effectiveMin, maxH)
            return nextW to nextH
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
        val measuredW = if (this::overlayContainer.isInitialized && overlayContainer.width > 0) {
            overlayContainer.width
        } else {
            overlayParams.width.takeIf { it > 0 } ?: (screenW * defaultWidthFactor()).toInt()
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
        val (clampedX, clampedY) = clampOverlayPosition(
            x = overlayParams.x,
            y = overlayParams.y,
            gravity = overlayParams.gravity,
            viewWidth = measuredW,
            viewHeight = measuredH,
            screenWidth = screenW,
            screenHeight = screenH
        )
        overlayParams.x = clampedX
        overlayParams.y = clampedY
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
                    initial = OverlayVisualSnapshot.from(SettingsRepository.settings.value)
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
                    val newWidth = (screenW * defaultWidthFactor()).toInt().coerceAtLeast(1)
                    overlayParams.width = newWidth
                    val horizontalGravity = overlayParams.gravity and Gravity.HORIZONTAL_GRAVITY_MASK
                    if (horizontalGravity != Gravity.CENTER_HORIZONTAL) {
                        overlayParams.x += (currentW - newWidth) / 2
                    }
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

    private fun applyLiveCaptionBounds(b: Rect, force: Boolean) {
        if (!this::overlayParams.isInitialized || !this::overlayContainer.isInitialized) return
        try {
            val style = SettingsRepository.settings.value.liveCaptionDisplayStyle
            val density = context.resources.displayMetrics.density
            val (screenWidth, screenHeight) = screenSize()

            val targetY: Int
            if (style == LiveCaptionDisplayStyle.FULL_COVER) {
                isAdjacentPlacedAbove = false
                _minCoverHeightPx.value = b.height()
                targetY = b.top.coerceIn(0, (screenHeight - b.height()).coerceAtLeast(0))
            } else {
                _minCoverHeightPx.value = 0
                val gapPx = (6 * density).toInt()
                val hysteresisPx = (ADJACENT_HYSTERESIS_DP * density).toInt()
                val measuredHeight = overlayContainer.height.takeIf { it > 0 } ?: (110 * density).toInt()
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

            val posChanged = force ||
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
        val minSize = (100 * density).toInt().coerceAtMost(minOf(screenW, screenH))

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
        val handleHitPx = OCR_RESIZE_HANDLE_HIT_DP * density

        val container = OverlayDragContainer(
            context = context,
            onDragStart = { downLocalX, downLocalY ->
                val activeView = selectorContainer
                val viewW = activeView?.width?.takeIf { it > 0 } ?: params.width
                val viewH = activeView?.height?.takeIf { it > 0 } ?: params.height
                val isRtl = activeView?.layoutDirection == View.LAYOUT_DIRECTION_RTL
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
                    val minPx = (100 * density).toInt()
                    val (nextW, nextH) = computeOcrResize(
                        x = params.x,
                        y = params.y,
                        width = params.width,
                        height = params.height,
                        dx = dx,
                        dy = dy,
                        minSize = minPx,
                        screenWidth = curW,
                        screenHeight = curH
                    )
                    params.width = nextW
                    params.height = nextH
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
                    val savedW = params.width
                    val savedH = params.height
                    SettingsRepository.update { it.copy(ocrWidth = savedW, ocrHeight = savedH) }
                } else {
                    val savedX = params.x
                    val savedY = params.y
                    SettingsRepository.update { it.copy(ocrX = savedX, ocrY = savedY) }
                }
                isResizing = false
            }
        )

        val selectorComposeView = ComposeView(context).apply {
            setContent {
                OcrSelectorOverlayContent(
                    onConfirmStart = {
                        val location = IntArray(2)
                        container.getLocationOnScreen(location)
                        val rect = Rect(
                            location[0],
                            location[1],
                            location[0] + container.width,
                            location[1] + container.height
                        )
                        removeSelectorViewSafely()
                        onRegionConfirmed(rect)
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
            } catch (e: Exception) {
                Log.w(TAG, "updateViewLayout failed: ${e.message}")
            }
            return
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
