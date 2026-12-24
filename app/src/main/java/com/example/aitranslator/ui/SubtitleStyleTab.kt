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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.aitranslator.overlay.OutlinedSubtitleText
import com.example.aitranslator.settings.LiveCaptionDisplayStyle
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SubtitleSettings

@Composable
internal fun SubtitleStyleTab(settings: SubtitleSettings) {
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
                text = "Số dòng tối đa (tự giữ 2 dòng khi xoay ngang xem phim)",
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
                title = "Căn giữa phụ đề phim",
                subtitle = "Chuẩn Netflix / rạp chiếu phim, đỡ mỏi mắt màn hình ngang",
                checked = settings.centerSubtitleText,
                onCheckedChange = { checked ->
                    SettingsRepository.update { it.copy(centerSubtitleText = checked) }
                }
            )

            Spacer(modifier = Modifier.height(8.dp))

            SettingSwitchRow(
                title = "Viền chữ & bóng đổ (Outline)",
                subtitle = "Đọc sắc nét ngay cả khi nền trong suốt trên cảnh sáng",
                checked = settings.textOutlineEnabled,
                onCheckedChange = { checked ->
                    SettingsRepository.update { it.copy(textOutlineEnabled = checked) }
                }
            )

            Spacer(modifier = Modifier.height(8.dp))

            SettingSwitchRow(
                title = "Hiện câu gốc (Audio / OCR)",
                subtitle = "Hiển thị thêm dòng ngôn ngữ gốc phía trên bản dịch",
                checked = settings.showOriginalText,
                onCheckedChange = { checked ->
                    SettingsRepository.update { it.copy(showOriginalText = checked) }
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

            ColorPicker("Màu chữ gốc (Original)", settings.originalColor) { c ->
                SettingsRepository.update { it.copy(originalColor = c) }
            }
            ColorPicker("Màu bản nháp (Draft)", settings.draftColor) { c ->
                SettingsRepository.update { it.copy(draftColor = c) }
            }
            ColorPicker("Màu phụ đề chính (Final)", settings.finalColor) { c ->
                SettingsRepository.update { it.copy(finalColor = c) }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

internal data class SubtitlePreviewLine(
    val text: String,
    val colorLong: Long,
    val fontScale: Float,
    val isBold: Boolean
)

internal fun buildSubtitlePreviewLines(settings: SubtitleSettings): List<SubtitlePreviewLine> =
    buildList {
        if (settings.showOriginalText) {
            add(
                SubtitlePreviewLine(
                    text = "- Hang on! Are you kidding me?",
                    colorLong = settings.originalColor,
                    fontScale = 0.7f,
                    isBold = false
                )
            )
        }
        add(
            SubtitlePreviewLine(
                text = "- Không hề, đi mau kẻo trễ!",
                colorLong = settings.finalColor,
                fontScale = 1f,
                isBold = true
            )
        )
        add(
            SubtitlePreviewLine(
                text = "Đang nghe bản nháp tiếp theo...",
                colorLong = settings.draftColor,
                fontScale = 0.9f,
                isBold = false
            )
        )
    }

@Composable
private fun SubtitleLivePreview(settings: SubtitleSettings) {
    val textAlign = if (settings.centerSubtitleText) TextAlign.Center else TextAlign.Start
    val previewLines = buildSubtitlePreviewLines(settings)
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
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    color = Color.Black.copy(alpha = settings.bgOpacity),
                    shape = RoundedCornerShape(10.dp)
                )
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalAlignment = if (settings.centerSubtitleText) {
                Alignment.CenterHorizontally
            } else {
                Alignment.Start
            }
        ) {
            previewLines.forEachIndexed { index, line ->
                if (index > 0) {
                    Spacer(modifier = Modifier.height(3.dp))
                }
                OutlinedSubtitleText(
                    text = line.text,
                    color = Color(line.colorLong),
                    fontSizeSp = settings.textSize * line.fontScale,
                    fontWeight = if (line.isBold) FontWeight.SemiBold else FontWeight.Normal,
                    textAlign = textAlign,
                    outlineEnabled = settings.textOutlineEnabled
                )
            }
        }
    }
}
