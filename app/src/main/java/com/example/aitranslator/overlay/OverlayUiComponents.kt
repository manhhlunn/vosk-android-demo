package com.example.aitranslator.overlay

import android.content.res.Configuration
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.aitranslator.BuildConfig
import com.example.aitranslator.livecaption.LiveCaptionLogger
import com.example.aitranslator.settings.LiveCaptionDisplayStyle
import com.example.aitranslator.settings.SubtitleDisplayMode
import com.example.aitranslator.settings.SubtitleSettings
import com.example.aitranslator.settings.TranslationMode
import com.example.aitranslator.translation.ActiveAiBackend
import com.example.aitranslator.translation.FormattedSubtitleSpan
import com.example.aitranslator.translation.LiveTranslateConnectionState
import com.example.aitranslator.translation.ModelDownloadStatus
import com.example.aitranslator.translation.SubtitleDisplaySegment
import com.example.aitranslator.translation.SubtitleState
import com.example.aitranslator.translation.TranslationPipeline

internal const val SUBTITLE_LINE_HEIGHT_MULTIPLIER = 1.38f
internal const val PENDING_SUBTITLE_ALPHA = 0.68f
private const val ROLLING_SCROLL_ANIMATION_MS = 150

internal fun computeRollingScrollTargetPx(
    lineCount: Int,
    visibleLines: Int,
    lineTopProvider: (Int) -> Float
): Float {
    val safeVisible = visibleLines.coerceAtLeast(1)
    if (lineCount <= safeVisible) return 0f
    return lineTopProvider(lineCount - safeVisible).coerceAtLeast(0f)
}

internal fun shouldAnimateRollingScroll(
    currentOffsetPx: Float,
    targetOffsetPx: Float,
    animateScroll: Boolean,
    snapNextChange: Boolean
): Boolean {
    if (!animateScroll || snapNextChange) return false
    // Chỉ cuộn mượt khi text mới đẩy dòng cũ lên; nếu câu cũ phía trên (đã khuất) co ngắn làm giảm offset
    // thì snap tức thì để các dòng người dùng đang đọc đứng yên, không bị nảy lên rồi trượt xuống.
    return targetOffsetPx > currentOffsetPx
}

private fun buildStyledSubtitleString(
    spans: List<FormattedSubtitleSpan>,
    baseColor: Color,
    alphaScale: Float = 1f
): AnnotatedString = buildAnnotatedString {
    for (span in spans) {
        val factor = if (span.isSettled) 1f else PENDING_SUBTITLE_ALPHA
        val effectiveAlpha = (baseColor.alpha * factor * alphaScale).coerceIn(0f, 1f)
        withStyle(SpanStyle(color = baseColor.copy(alpha = effectiveAlpha))) {
            append(span.text)
        }
    }
}

@Composable
internal fun SubtitleOverlayContent(
    subtitleState: SubtitleState,
    settings: SubtitleSettings,
    currentMode: TranslationMode,
    modelStatus: ModelDownloadStatus,
    activeAiBackend: ActiveAiBackend = ActiveAiBackend.NONE,
    liveTranslateState: LiveTranslateConnectionState = LiveTranslateConnectionState.Idle,
    isAiRefineAvailable: Boolean = true,
    isLiveCaptionPinned: Boolean,
    isTouchLocked: Boolean,
    isOcrPaused: Boolean,
    isDragging: Boolean,
    minCoverHeightPx: Int,
    screenWidthPx: Int,
    onUnpinLiveCaption: () -> Unit,
    onToggleTouchLock: () -> Unit,
    onReopenOcrSelector: () -> Unit,
    onToggleOcrPause: () -> Unit
) {
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val screenWidth = with(density) { screenWidthPx.coerceAtLeast(1).toDp() }
    val minCoverHeightDp = with(density) { minCoverHeightPx.toDp() }

    val isLiveCaption = currentMode == TranslationMode.LIVE_CAPTION
    val isOcr = currentMode == TranslationMode.OCR
    val isLiveTranslate = currentMode == TranslationMode.LIVE_TRANSLATE
    val isRollingMode = isLiveCaption || currentMode == TranslationMode.AUDIO || isLiveTranslate
    val isFullCover = isLiveCaption &&
        !isLiveCaptionPinned &&
        settings.liveCaptionDisplayStyle == LiveCaptionDisplayStyle.FULL_COVER
    val aiOnlyMode = !isLiveTranslate &&
        settings.subtitleDisplayMode == SubtitleDisplayMode.AI_ONLY &&
        isAiRefineAvailable

    val effectiveMaxLines = if (isLandscape) {
        minOf(settings.maxSubtitleLines, 2)
    } else {
        settings.maxSubtitleLines.coerceIn(2, 4)
    }

    val effectiveSegments = remember(subtitleState.segments, subtitleState.translatedText, subtitleState.isDraft) {
        if (subtitleState.segments.isNotEmpty()) {
            subtitleState.segments
        } else if (subtitleState.translatedText.isNotBlank()) {
            listOf(SubtitleDisplaySegment(subtitleState.translatedText, isSettled = !subtitleState.isDraft))
        } else {
            emptyList()
        }
    }
    val displaySpans = remember(effectiveSegments, aiOnlyMode) {
        TranslationPipeline.buildRollingDisplaySpans(effectiveSegments, aiOnlyMode = aiOnlyMode)
    }
    val renderedPlainText = remember(displaySpans) {
        displaySpans.joinToString("") { it.text }
    }

    val hasVisibleText = displaySpans.isNotEmpty()
    val showDownloadingHint = !isLiveTranslate && modelStatus is ModelDownloadStatus.Downloading
    val showLocalLoadingHint = !isLiveTranslate && activeAiBackend == ActiveAiBackend.LOCAL_LOADING
    val showLocalFallbackChip = !isLiveTranslate &&
        !isTouchLocked &&
        activeAiBackend == ActiveAiBackend.LOCAL_FALLBACK &&
        hasVisibleText
    val liveTranslateStatusBadge: Pair<String, Color>? = if (isLiveTranslate) {
        when (liveTranslateState) {
            is LiveTranslateConnectionState.Connecting ->
                "⏳ Đang kết nối Live..." to Color(0xFFFFD54F)
            is LiveTranslateConnectionState.Reconnecting ->
                "🔄 ${liveTranslateState.reason}" to Color(0xFFFFB74D)
            is LiveTranslateConnectionState.Error ->
                "⚠️ ${liveTranslateState.message}" to Color(0xFFEF9A9A)
            LiveTranslateConnectionState.Sleeping ->
                if (!isTouchLocked) "💤 Live · Chờ âm thanh" to Color(0xFFB0BEC5) else null
            is LiveTranslateConnectionState.Active ->
                if (!isTouchLocked && hasVisibleText) "🟢 Live" to Color(0xFFA5D6A7) else null
            LiveTranslateConnectionState.Idle -> null
        }
    } else {
        null
    }
    val showLiveTranslateBadge = liveTranslateStatusBadge != null
    val showLiveCaptionResnap = !isTouchLocked && isLiveCaption && isLiveCaptionPinned && hasVisibleText
    val showOcrControls = !isTouchLocked && isOcr
    val showLockChip = !isTouchLocked && (hasVisibleText || showOcrControls || showLiveTranslateBadge)
    val showHeaderRow = showDownloadingHint ||
        showLocalLoadingHint ||
        showLocalFallbackChip ||
        showLiveTranslateBadge ||
        showOcrControls ||
        showLiveCaptionResnap ||
        showLockChip
    val useCompactHeaderOnly = !isLiveCaption && !hasVisibleText

    // Ẩn nền khi không có chữ (chỉ hiện nền mờ nhỏ nếu đang có badge trạng thái Live Translate)
    val bgColor = when {
        hasVisibleText && isFullCover -> Color(0xFF121212).copy(alpha = settings.bgOpacity.coerceAtLeast(0.92f))
        hasVisibleText -> Color.Black.copy(alpha = settings.bgOpacity)
        liveTranslateStatusBadge != null -> Color.Black.copy(alpha = settings.bgOpacity.coerceAtLeast(0.55f))
        else -> Color.Transparent
    }

    val boxShape = RoundedCornerShape(if (isFullCover) 10.dp else 12.dp)
    val textColor = Color(settings.finalColor)

    Box(
        modifier = Modifier
            .then(
                if (isLiveCaption) {
                    Modifier
                        .fillMaxWidth()
                        .wrapContentHeight()
                        .then(
                            if (isFullCover && hasVisibleText && minCoverHeightPx > 0) {
                                Modifier.defaultMinSize(minHeight = minCoverHeightDp)
                            } else {
                                Modifier
                            }
                        )
                } else {
                    val widthFactor = if (isLandscape) 0.78f else 0.92f
                    if (hasVisibleText) {
                        Modifier
                            .width(screenWidth * widthFactor)
                            .wrapContentHeight()
                    } else {
                        Modifier
                            .wrapContentWidth()
                            .widthIn(max = screenWidth * widthFactor)
                            .wrapContentHeight()
                    }
                }
            )
            .background(
                color = bgColor,
                shape = boxShape
            )
            .then(
                if (isDragging) {
                    Modifier.border(
                        width = 1.5.dp,
                        color = Color(0xCC80D8FF),
                        shape = boxShape
                    )
                } else {
                    Modifier
                }
            )
            .padding(
                when {
                    hasVisibleText -> PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                    showHeaderRow -> PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    else -> PaddingValues(0.dp)
                }
            ),
        contentAlignment = Alignment.TopStart
    ) {
        Column(
            modifier = if (useCompactHeaderOnly) Modifier.wrapContentWidth() else Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.Start,
            verticalArrangement = Arrangement.Top
        ) {
            if (showHeaderRow) {
                Row(
                    modifier = (if (useCompactHeaderOnly) Modifier.wrapContentWidth() else Modifier.fillMaxWidth())
                        .padding(bottom = if (hasVisibleText) 4.dp else 0.dp),
                    horizontalArrangement = if (useCompactHeaderOnly) Arrangement.spacedBy(6.dp) else Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (liveTranslateStatusBadge != null) {
                        Text(
                            text = liveTranslateStatusBadge.first,
                            color = liveTranslateStatusBadge.second,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .padding(end = if (useCompactHeaderOnly) 0.dp else 6.dp)
                        )
                    } else if (modelStatus is ModelDownloadStatus.Downloading && showDownloadingHint) {
                        Text(
                            text = "⏳ Đang tải model dịch ${modelStatus.language.code.uppercase()}...",
                            color = Color(0xFFFFD54F),
                            fontSize = 11.sp
                        )
                    } else if (showLocalLoadingHint) {
                        Text(
                            text = "⏳ Đang nạp AI Local...",
                            color = Color(0xFF81D4FA),
                            fontSize = 11.sp
                        )
                    } else if (showLocalFallbackChip) {
                        Text(
                            text = "⚡ AI Local",
                            color = Color(0xFFA5D6A7),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                    } else if (!useCompactHeaderOnly) {
                        Box(modifier = Modifier.size(1.dp))
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (showOcrControls) {
                            MiniOverlayChip(
                                label = "Chọn vùng",
                                bgColor = Color(0x99262626),
                                onClick = onReopenOcrSelector
                            )
                            MiniOverlayChip(
                                label = if (isOcrPaused) "▶ Tiếp tục" else "⏸ Tạm dừng",
                                bgColor = if (isOcrPaused) Color(0xAA2E7D32) else Color(0x99424242),
                                onClick = onToggleOcrPause
                            )
                        }
                        if (showLiveCaptionResnap) {
                            MiniOverlayChip(
                                label = "📌 Tự bám",
                                bgColor = Color(0xBB1565C0),
                                onClick = onUnpinLiveCaption
                            )
                        }
                        if (showLockChip) {
                            MiniOverlayChip(
                                label = "🔓",
                                bgColor = Color(0x77212121),
                                onClick = onToggleTouchLock
                            )
                        }
                    }
                }
            }

            if (isLiveCaption && BuildConfig.DEBUG) {
                LaunchedEffect(renderedPlainText) {
                    LiveCaptionLogger.logDisplayUpdate(renderedPlainText)
                }
            }

            if (hasVisibleText) {
                if (isRollingMode) {
                    RollingSubtitleTextBox(
                        spans = displaySpans,
                        visibleLines = effectiveMaxLines,
                        color = textColor,
                        fontSizeSp = settings.textSize,
                        outlineEnabled = settings.textOutlineEnabled
                    )
                } else {
                    OutlinedSubtitleText(
                        spans = displaySpans,
                        color = textColor,
                        fontSizeSp = settings.textSize,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Start,
                        outlineEnabled = settings.textOutlineEnabled,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

@Composable
fun RollingSubtitleTextBox(
    spans: List<FormattedSubtitleSpan>,
    visibleLines: Int,
    color: Color,
    fontSizeSp: Float,
    outlineEnabled: Boolean,
    modifier: Modifier = Modifier,
    animateScroll: Boolean = true
) {
    val density = LocalDensity.current
    val safeVisibleLines = visibleLines.coerceAtLeast(1)
    val lineHeightSp = fontSizeSp * SUBTITLE_LINE_HEIGHT_MULTIPLIER
    val lineHeightPx = with(density) { lineHeightSp.sp.toPx() }
    val fixedHeightDp = with(density) { (lineHeightPx * safeVisibleLines).toDp() } + 2.dp

    var measuredLayout by remember { mutableStateOf<Pair<TextLayoutResult, Float>?>(null) }
    var lastAppliedConfig by remember { mutableStateOf<Pair<Int, Float>?>(null) }
    val scrollOffset = remember { Animatable(0f) }

    val layoutForCurrentFont = measuredLayout?.takeIf { it.second == fontSizeSp }?.first
    val targetScrollPx = layoutForCurrentFont?.let { layout ->
        computeRollingScrollTargetPx(
            lineCount = layout.lineCount,
            visibleLines = safeVisibleLines,
            lineTopProvider = { idx -> layout.getLineTop(idx) }
        )
    } ?: 0f

    val isEmpty = spans.isEmpty()
    LaunchedEffect(isEmpty) {
        if (isEmpty) {
            measuredLayout = null
            lastAppliedConfig = null
            scrollOffset.snapTo(0f)
        }
    }

    LaunchedEffect(targetScrollPx, animateScroll, safeVisibleLines, fontSizeSp, layoutForCurrentFont != null) {
        if (layoutForCurrentFont == null) return@LaunchedEffect
        val currentConfig = safeVisibleLines to fontSizeSp
        val configChangedOrFirst = lastAppliedConfig != currentConfig
        lastAppliedConfig = currentConfig
        val shouldAnimate = shouldAnimateRollingScroll(
            currentOffsetPx = scrollOffset.value,
            targetOffsetPx = targetScrollPx,
            animateScroll = animateScroll,
            snapNextChange = configChangedOrFirst
        )
        if (!shouldAnimate) {
            scrollOffset.snapTo(targetScrollPx)
        } else {
            scrollOffset.animateTo(
                targetValue = targetScrollPx,
                animationSpec = tween(
                    durationMillis = ROLLING_SCROLL_ANIMATION_MS,
                    easing = FastOutSlowInEasing
                )
            )
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(fixedHeightDp)
            .clipToBounds(),
        contentAlignment = Alignment.TopStart
    ) {
        OutlinedSubtitleText(
            spans = spans,
            color = color,
            fontSizeSp = fontSizeSp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Start,
            outlineEnabled = outlineEnabled,
            onTextLayout = { layoutResult ->
                measuredLayout = layoutResult to fontSizeSp
            },
            modifier = Modifier
                .fillMaxWidth()
                .wrapContentHeight(align = Alignment.Top, unbounded = true)
                .graphicsLayer {
                    translationY = -scrollOffset.value
                }
        )
    }
}

@Composable
fun OutlinedSubtitleText(
    spans: List<FormattedSubtitleSpan>,
    color: Color,
    fontSizeSp: Float,
    fontWeight: FontWeight,
    textAlign: TextAlign,
    outlineEnabled: Boolean,
    modifier: Modifier = Modifier,
    onTextLayout: (TextLayoutResult) -> Unit = {}
) {
    val density = LocalDensity.current
    val lineHeight = (fontSizeSp * SUBTITLE_LINE_HEIGHT_MULTIPLIER).sp
    val lineHeightStyle = remember {
        LineHeightStyle(
            alignment = LineHeightStyle.Alignment.Center,
            trim = LineHeightStyle.Trim.None
        )
    }
    val fillAnnotated = remember(spans, color) {
        buildStyledSubtitleString(spans = spans, baseColor = color, alphaScale = 1f)
    }
    if (outlineEnabled) {
        val strokeStyle = remember(density.density) {
            TextStyle(
                lineHeightStyle = lineHeightStyle,
                drawStyle = Stroke(
                    width = 2.1f * density.density,
                    join = StrokeJoin.Round
                )
            )
        }
        val fillStyle = remember(density.density, color.alpha) {
            TextStyle(
                lineHeightStyle = lineHeightStyle,
                shadow = Shadow(
                    color = Color.Black.copy(alpha = (color.alpha * 0.85f).coerceIn(0f, 1f)),
                    offset = Offset(0f, 1.5f * density.density),
                    blurRadius = 3f * density.density
                )
            )
        }
        val strokeAnnotated = remember(spans, color) {
            buildStyledSubtitleString(
                spans = spans,
                baseColor = Color.Black.copy(alpha = color.alpha),
                alphaScale = 0.92f
            )
        }
        Box(modifier = modifier) {
            Text(
                text = strokeAnnotated,
                fontSize = fontSizeSp.sp,
                fontWeight = fontWeight,
                lineHeight = lineHeight,
                textAlign = textAlign,
                style = strokeStyle,
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = fillAnnotated,
                fontSize = fontSizeSp.sp,
                fontWeight = fontWeight,
                lineHeight = lineHeight,
                textAlign = textAlign,
                onTextLayout = onTextLayout,
                style = fillStyle,
                modifier = Modifier.fillMaxWidth()
            )
        }
    } else {
        val plainStyle = remember { TextStyle(lineHeightStyle = lineHeightStyle) }
        Text(
            text = fillAnnotated,
            fontSize = fontSizeSp.sp,
            fontWeight = fontWeight,
            lineHeight = lineHeight,
            textAlign = textAlign,
            onTextLayout = onTextLayout,
            style = plainStyle,
            modifier = modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun MiniOverlayChip(
    label: String,
    bgColor: Color,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .background(bgColor, shape = RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 2.dp)
    ) {
        Text(
            text = label,
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
internal fun OcrSelectorOverlayContent(
    onConfirmStart: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .border(4.dp, Color.Yellow)
            .background(Color.Black.copy(alpha = 0.2f))
    ) {
        Button(
            onClick = onConfirmStart,
            modifier = Modifier.align(Alignment.Center)
        ) {
            Text("Bắt đầu OCR")
        }

        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .size(40.dp)
                .padding(6.dp)
                .background(Color.Yellow, shape = RoundedCornerShape(4.dp))
        )
    }
}
