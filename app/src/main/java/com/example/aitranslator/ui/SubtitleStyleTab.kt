package com.example.aitranslator.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.example.aitranslator.overlay.RollingSubtitleTextBox
import com.example.aitranslator.settings.AiProviderMode
import com.example.aitranslator.settings.LiveCaptionDisplayStyle
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SubtitleDisplayMode
import com.example.aitranslator.settings.SubtitleSettings
import com.example.aitranslator.settings.TranslationMode
import com.example.aitranslator.translation.FormattedSubtitleSpan
import com.example.aitranslator.translation.SubtitleDisplaySegment
import com.example.aitranslator.translation.TranslationPipeline

internal fun isAiAvailableForDisplayMode(
    settings: SubtitleSettings,
    hasReadyLocalModel: Boolean,
    is64Bit: Boolean = true
): Boolean {
    val hasGemini = settings.effectiveGeminiApiKeys.isNotEmpty()
    if (settings.translationMode == TranslationMode.LIVE_TRANSLATE) {
        return hasGemini
    }
    if (!settings.aiRefineEnabled) return false
    val localReady = hasReadyLocalModel && is64Bit
    return when (settings.aiProviderMode) {
        AiProviderMode.GEMINI_ONLY -> hasGemini
        AiProviderMode.GOOGLE_HTTP -> false
        AiProviderMode.LOCAL_ONLY -> localReady
        AiProviderMode.AUTO -> hasGemini || localReady
    }
}

@Composable
internal fun SubtitleStyleTab(
    settings: SubtitleSettings,
    isServiceRunning: Boolean = false,
    hasReadyLocalModel: Boolean = false,
    is64Bit: Boolean = true
) {
    Column(modifier = Modifier.fillMaxSize()) {
        // Ghim cố định khung Xem trước ở trên cùng để thấy ngay thay đổi khi chỉnh bên dưới
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Text(
                text = "Xem trước trực tiếp",
                style = MaterialTheme.typography.labelMedium,
                color = Color.Gray,
                modifier = Modifier.padding(bottom = 6.dp)
            )
            SubtitleLivePreview(settings = settings)
        }
        HorizontalDivider()

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            Text(
                text = "Kiểu hiển thị bản dịch",
                style = MaterialTheme.typography.labelMedium,
                color = Color.Gray,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SubtitleDisplayMode.entries.forEach { mode ->
                    ModeChoiceButton(
                        label = mode.displayName,
                        selected = settings.subtitleDisplayMode == mode,
                        enabled = !isServiceRunning,
                        modifier = Modifier.weight(1f)
                    ) {
                        SettingsRepository.update { it.copy(subtitleDisplayModeCode = mode.code) }
                    }
                }
            }
            if (isServiceRunning) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Dừng dịch để đổi giữa Hybrid và 100% AI (các mục hiển thị bên dưới vẫn chỉnh trực tiếp được).",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF6D4C41),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = if (settings.subtitleDisplayMode == SubtitleDisplayMode.HYBRID) {
                    "Hiện dịch nhanh mờ (68%) ở dòng dưới để đọc tức thì, sáng 100% khi AI chốt xong."
                } else {
                    "Ẩn bản nháp & dịch nhanh, chỉ hiện sau khi AI dịch xong (không bao giờ nhảy hay sửa chữ)."
                },
                style = MaterialTheme.typography.bodySmall,
                color = Color.Gray,
                modifier = Modifier.fillMaxWidth()
            )
            if (
                settings.subtitleDisplayMode == SubtitleDisplayMode.AI_ONLY &&
                !isAiAvailableForDisplayMode(settings, hasReadyLocalModel, is64Bit)
            ) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "⚠ AI chưa sẵn sàng (đang tắt, đang chọn Google HTTP hoặc chưa có API key/model local) — phụ đề sẽ tự lùi về Hybrid cho đến khi bật AI.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFFFB74D),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            Text(
                text = "Số dòng hộp phụ đề (tự giữ 2 dòng khi xoay ngang xem phim)",
                style = MaterialTheme.typography.labelMedium,
                color = Color.Gray,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(2, 3, 4).forEach { count ->
                    ModeChoiceButton(
                        label = "$count dòng",
                        selected = settings.maxSubtitleLines == count,
                        modifier = Modifier.weight(1f)
                    ) {
                        SettingsRepository.update { it.copy(maxSubtitleLines = count) }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            Text(
                text = "Vị trí hộp Live Caption",
                style = MaterialTheme.typography.labelMedium,
                color = Color.Gray,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LiveCaptionDisplayStyle.entries.forEach { style ->
                    ModeChoiceButton(
                        label = style.displayName,
                        selected = settings.liveCaptionDisplayStyle == style,
                        modifier = Modifier.weight(1f)
                    ) {
                        SettingsRepository.update { it.copy(liveCaptionDisplayStyleCode = style.code) }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            SettingSwitchRow(
                title = "Viền chữ & bóng đổ (Outline)",
                subtitle = "Đọc sắc nét ngay cả khi nền trong suốt trên cảnh sáng",
                checked = settings.textOutlineEnabled,
                onCheckedChange = { checked ->
                    SettingsRepository.update { it.copy(textOutlineEnabled = checked) }
                }
            )

            Spacer(modifier = Modifier.height(12.dp))

            Text("Cỡ chữ: ${settings.textSize.toInt()}sp", modifier = Modifier.fillMaxWidth())
            Slider(
                value = settings.textSize,
                onValueChange = { value ->
                    SettingsRepository.update(persist = false) { it.copy(textSize = value) }
                },
                onValueChangeFinished = {
                    SettingsRepository.update(persist = true) { it }
                },
                valueRange = 14f..40f
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "Độ mờ nền hộp: ${(settings.bgOpacity * 100).toInt()}%",
                modifier = Modifier.fillMaxWidth()
            )
            Slider(
                value = settings.bgOpacity,
                onValueChange = { value ->
                    SettingsRepository.update(persist = false) { it.copy(bgOpacity = value) }
                },
                onValueChangeFinished = {
                    SettingsRepository.update(persist = true) { it }
                },
                valueRange = 0f..1f
            )

            Spacer(modifier = Modifier.height(10.dp))

            ColorPicker("Màu phụ đề chính", settings.finalColor) { c ->
                SettingsRepository.update { it.copy(finalColor = c) }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

internal data class SubtitlePreviewSpec(
    val spans: List<FormattedSubtitleSpan>,
    val visibleLines: Int,
    val colorLong: Long,
    val fontSizeSp: Float,
    val outlineEnabled: Boolean
) {
    val text: String
        get() = spans.joinToString("") { it.text }
}

internal fun buildSubtitlePreviewSpec(settings: SubtitleSettings): SubtitlePreviewSpec {
    val aiOnly = settings.subtitleDisplayMode == SubtitleDisplayMode.AI_ONLY
    val sampleSegments = if (aiOnly) {
        listOf(
            SubtitleDisplaySegment("Ừ. Này, cậu có chắc là ổn không?", isSettled = true),
            SubtitleDisplaySegment("- Không hề, đi mau kẻo trễ chuyến tàu cuối cùng mất!", isSettled = true)
        )
    } else {
        listOf(
            SubtitleDisplaySegment("Ừ. Này, cậu có chắc là ổn không?", isSettled = true),
            SubtitleDisplaySegment("- Không hề, đi mau kẻo trễ!", isSettled = true),
            SubtitleDisplaySegment("Đang chờ AI tinh chỉnh câu tiếp theo...", isSettled = false)
        )
    }
    return SubtitlePreviewSpec(
        spans = TranslationPipeline.buildRollingDisplaySpans(sampleSegments, aiOnlyMode = aiOnly),
        visibleLines = settings.maxSubtitleLines.coerceIn(2, 4),
        colorLong = settings.finalColor,
        fontSizeSp = settings.textSize,
        outlineEnabled = settings.textOutlineEnabled
    )
}

@Composable
private fun SubtitleLivePreview(settings: SubtitleSettings) {
    val spec = buildSubtitlePreviewSpec(settings)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(
                Brush.horizontalGradient(
                    colors = listOf(Color(0xFF263238), Color(0xFFB0BEC5), Color(0xFFF5F5F5))
                )
            )
            .padding(10.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    color = Color.Black.copy(alpha = settings.bgOpacity),
                    shape = RoundedCornerShape(10.dp)
                )
                .padding(horizontal = 12.dp, vertical = 8.dp),
            contentAlignment = Alignment.TopStart
        ) {
            RollingSubtitleTextBox(
                spans = spec.spans,
                visibleLines = spec.visibleLines,
                color = Color(spec.colorLong),
                fontSizeSp = spec.fontSizeSp,
                outlineEnabled = spec.outlineEnabled,
                animateScroll = false
            )
        }
    }
}
