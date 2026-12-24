package com.example.aitranslator.overlay

import android.content.res.Configuration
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.aitranslator.BuildConfig
import com.example.aitranslator.livecaption.LiveCaptionLogger
import com.example.aitranslator.settings.LiveCaptionDisplayStyle
import com.example.aitranslator.settings.SubtitleSettings
import com.example.aitranslator.settings.TranslationMode
import com.example.aitranslator.translation.ActiveAiBackend
import com.example.aitranslator.translation.ModelDownloadStatus
import com.example.aitranslator.translation.SubtitleState

@Composable
internal fun SubtitleOverlayContent(
    subtitleState: SubtitleState,
    settings: SubtitleSettings,
    currentMode: TranslationMode,
    modelStatus: ModelDownloadStatus,
    activeAiBackend: ActiveAiBackend = ActiveAiBackend.NONE,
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
    val isFullCover = isLiveCaption &&
        !isLiveCaptionPinned &&
        settings.liveCaptionDisplayStyle == LiveCaptionDisplayStyle.FULL_COVER

    val effectiveMaxLines = if (isLandscape) {
        minOf(settings.maxSubtitleLines, 2)
    } else {
        settings.maxSubtitleLines.coerceIn(2, 4)
    }

    val hasVisibleText = subtitleState.translatedText.isNotBlank() ||
        (!isLiveCaption && settings.showOriginalText && subtitleState.originalText.isNotBlank())
    val showDownloadingHint = modelStatus is ModelDownloadStatus.Downloading
    val showLocalLoadingHint = activeAiBackend == ActiveAiBackend.LOCAL_LOADING
    val showLocalFallbackChip = !isTouchLocked &&
        activeAiBackend == ActiveAiBackend.LOCAL_FALLBACK &&
        hasVisibleText
    val showLiveCaptionResnap = !isTouchLocked && isLiveCaption && isLiveCaptionPinned && hasVisibleText
    val showOcrControls = !isTouchLocked && isOcr
    val showLockChip = !isTouchLocked && hasVisibleText
    val showHeaderRow = showDownloadingHint ||
        showLocalLoadingHint ||
        showLocalFallbackChip ||
        showOcrControls ||
        showLiveCaptionResnap ||
        showLockChip

    // Ẩn nền khi không có chữ (tránh dải đen che phim ở cảnh im lặng)
    val bgColor = when {
        !hasVisibleText -> Color.Transparent
        isFullCover -> Color(0xFF121212).copy(alpha = settings.bgOpacity.coerceAtLeast(0.92f))
        else -> Color.Black.copy(alpha = settings.bgOpacity)
    }

    val textAlign = if (settings.centerSubtitleText) TextAlign.Center else TextAlign.Start
    val colAlignment = if (settings.centerSubtitleText) Alignment.CenterHorizontally else Alignment.Start
    val boxShape = RoundedCornerShape(if (isFullCover) 10.dp else 12.dp)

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
                    Modifier
                        .width(screenWidth * widthFactor)
                        .wrapContentHeight()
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
        contentAlignment = if (settings.centerSubtitleText) Alignment.Center else Alignment.BottomStart
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = colAlignment,
            verticalArrangement = Arrangement.Bottom
        ) {
            if (showHeaderRow) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = if (hasVisibleText) 4.dp else 0.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (modelStatus is ModelDownloadStatus.Downloading) {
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
                    } else {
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

            if (!isLiveCaption && settings.showOriginalText && subtitleState.originalText.isNotBlank()) {
                val originalLines = subtitleState.originalText
                    .split("\n")
                    .filter { it.isNotBlank() }
                    .takeLast(minOf(2, effectiveMaxLines))
                OutlinedSubtitleText(
                    text = originalLines.joinToString("\n"),
                    color = Color(settings.originalColor),
                    fontSizeSp = settings.textSize * 0.7f,
                    fontWeight = FontWeight.Normal,
                    textAlign = textAlign,
                    outlineEnabled = settings.textOutlineEnabled,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 4.dp)
                )
            }

            if (isLiveCaption && BuildConfig.DEBUG) {
                LaunchedEffect(subtitleState.translatedText, effectiveMaxLines) {
                    val lines = subtitleState.translatedText.split("\n").filter { it.isNotBlank() }
                    val recentText = lines.takeLast(effectiveMaxLines).joinToString("\n")
                    LiveCaptionLogger.logDisplayUpdate(recentText)
                }
            }

            if (subtitleState.translatedText.isNotBlank()) {
                val recentLines = subtitleState.translatedText
                    .split("\n")
                    .filter { it.isNotBlank() }
                    .takeLast(effectiveMaxLines)
                val linePad = if (settings.movieMode) 2.5.dp else 1.5.dp
                val baseFinalColor = Color(settings.finalColor)
                val latestColor = when {
                    !isLiveCaption && subtitleState.isDraft -> Color(settings.draftColor)
                    isLiveCaption && subtitleState.hasDraftLastLine -> baseFinalColor.copy(alpha = 0.80f)
                    else -> baseFinalColor
                }
                val previousColor = if (settings.movieMode) {
                    baseFinalColor.copy(alpha = 0.72f)
                } else {
                    baseFinalColor.copy(alpha = 0.86f)
                }
                SubtitleLinesList(
                    lines = recentLines,
                    latestColor = latestColor,
                    previousColor = previousColor,
                    textSizeSp = settings.textSize,
                    verticalPadding = linePad,
                    textAlign = textAlign,
                    outlineEnabled = settings.textOutlineEnabled
                )
            }
        }
    }
}

@Composable
fun OutlinedSubtitleText(
    text: String,
    color: Color,
    fontSizeSp: Float,
    fontWeight: FontWeight,
    textAlign: TextAlign,
    outlineEnabled: Boolean,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val lineHeight = (fontSizeSp * 1.32f).sp
    if (outlineEnabled) {
        val strokeWidthPx = 2.1f * density.density
        Box(modifier = modifier) {
            Text(
                text = text,
                color = Color.Black.copy(alpha = (color.alpha * 0.92f).coerceIn(0f, 1f)),
                fontSize = fontSizeSp.sp,
                fontWeight = fontWeight,
                lineHeight = lineHeight,
                textAlign = textAlign,
                style = TextStyle(
                    drawStyle = Stroke(
                        width = strokeWidthPx,
                        join = StrokeJoin.Round
                    )
                ),
                modifier = Modifier.fillMaxWidth()
            )
            Text(
                text = text,
                color = color,
                fontSize = fontSizeSp.sp,
                fontWeight = fontWeight,
                lineHeight = lineHeight,
                textAlign = textAlign,
                style = TextStyle(
                    shadow = Shadow(
                        color = Color.Black.copy(alpha = (color.alpha * 0.85f).coerceIn(0f, 1f)),
                        offset = Offset(0f, 1.5f * density.density),
                        blurRadius = 3f * density.density
                    )
                ),
                modifier = Modifier.fillMaxWidth()
            )
        }
    } else {
        Text(
            text = text,
            color = color,
            fontSize = fontSizeSp.sp,
            fontWeight = fontWeight,
            lineHeight = lineHeight,
            textAlign = textAlign,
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
                .size(48.dp)
                .padding(8.dp)
                .background(Color.Yellow, shape = RoundedCornerShape(4.dp))
        )
    }
}

@Composable
private fun SubtitleLinesList(
    lines: List<String>,
    latestColor: Color,
    previousColor: Color,
    textSizeSp: Float,
    verticalPadding: Dp,
    textAlign: TextAlign,
    outlineEnabled: Boolean
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.Bottom,
        horizontalAlignment = if (textAlign == TextAlign.Center) Alignment.CenterHorizontally else Alignment.Start
    ) {
        lines.forEachIndexed { index, lineText ->
            val isLatest = index == lines.size - 1
            OutlinedSubtitleText(
                text = lineText,
                color = if (isLatest) latestColor else previousColor,
                fontSizeSp = textSizeSp,
                fontWeight = if (isLatest) FontWeight.SemiBold else FontWeight.Normal,
                textAlign = textAlign,
                outlineEnabled = outlineEnabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = verticalPadding)
            )
        }
    }
}
