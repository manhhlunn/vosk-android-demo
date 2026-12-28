package com.example.aitranslator.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.aitranslator.settings.AiProviderMode
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.SubtitleSettings
import com.example.aitranslator.settings.TranslationMode

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TranslateTab(
    settings: SubtitleSettings,
    availableVoskModels: Set<String>,
    isServiceRunning: Boolean,
    isTouchLocked: Boolean = false,
    isStartingTranslation: Boolean = false,
    activeServiceMode: TranslationMode = settings.translationMode,
    isLocalModelReady: Boolean,
    localModelLabel: String,
    missingPermissions: List<AppPermissionType>,
    onStartTranslation: (TranslationMode) -> Unit,
    onStopTranslation: () -> Unit,
    onUnlockTouch: () -> Unit = {},
    onNavigateToTab: (AppTab) -> Unit
) {
    var langMenuExpanded by remember { mutableStateOf(false) }
    val selectedLanguage = settings.sourceLanguage
    val currentMode = settings.translationMode
    val canEditCoreConfig = !isServiceRunning && !isStartingTranslation
    val effectiveLangMenuExpanded = langMenuExpanded && canEditCoreConfig

    LaunchedEffect(canEditCoreConfig) {
        if (!canEditCoreConfig) langMenuExpanded = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, Color(0xFFE0E0E0)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp)
            ) {
                SectionTitle("Điều khiển dịch")

                if (currentMode == TranslationMode.LIVE_TRANSLATE) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Color(0xFFE8F5E9),
                        border = BorderStroke(1.dp, Color(0xFFA5D6A7)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = "Tự động nhận diện (70+ ngôn ngữ) → Tiếng Việt",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF1B5E20)
                            )
                            Text(
                                text = "Stream trực tiếp âm thanh qua WebSocket gemini-4-live-translate (tự ngủ khi im lặng, dùng chung Thể loại phim).",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF2E7D32)
                            )
                        }
                    }
                } else {
                    ExposedDropdownMenuBox(
                        expanded = effectiveLangMenuExpanded,
                        onExpandedChange = {
                            if (canEditCoreConfig) langMenuExpanded = !langMenuExpanded
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        OutlinedTextField(
                            value = "${selectedLanguage.displayName} → Tiếng Việt",
                            onValueChange = {},
                            readOnly = true,
                            enabled = canEditCoreConfig,
                            label = { Text("Ngôn ngữ nguồn (Audio / OCR / Live Caption)") },
                            trailingIcon = {
                                ExposedDropdownMenuDefaults.TrailingIcon(expanded = effectiveLangMenuExpanded)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .menuAnchor(
                                    type = ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                                    enabled = canEditCoreConfig
                                )
                        )
                        ExposedDropdownMenu(
                            expanded = effectiveLangMenuExpanded,
                            onDismissRequest = { langMenuExpanded = false }
                        ) {
                            SourceLanguage.entries.forEach { lang ->
                                val hasVosk = availableVoskModels.contains(lang.voskModelDir)
                                val suffix = if (hasVosk) " · Vosk ✓" else ""
                                DropdownMenuItem(
                                    text = { Text("${lang.displayName}$suffix") },
                                    onClick = {
                                        if (canEditCoreConfig) {
                                            SettingsRepository.update { it.copy(sourceLanguageCode = lang.code) }
                                        }
                                        langMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text(
                    text = "Chế độ thu phụ đề",
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.Gray,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(6.dp))

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ModeChoiceButton(
                            label = TranslationMode.AUDIO.displayName,
                            selected = currentMode == TranslationMode.AUDIO,
                            enabled = canEditCoreConfig,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 44.dp)
                        ) {
                            SettingsRepository.update { it.copy(lastMode = TranslationMode.AUDIO.code) }
                        }
                        ModeChoiceButton(
                            label = TranslationMode.OCR.displayName,
                            selected = currentMode == TranslationMode.OCR,
                            enabled = canEditCoreConfig,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 44.dp)
                        ) {
                            SettingsRepository.update { it.copy(lastMode = TranslationMode.OCR.code) }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        ModeChoiceButton(
                            label = TranslationMode.LIVE_CAPTION.displayName,
                            selected = currentMode == TranslationMode.LIVE_CAPTION,
                            enabled = canEditCoreConfig,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 44.dp)
                        ) {
                            SettingsRepository.update { it.copy(lastMode = TranslationMode.LIVE_CAPTION.code) }
                        }
                        ModeChoiceButton(
                            label = TranslationMode.LIVE_TRANSLATE.displayName,
                            selected = currentMode == TranslationMode.LIVE_TRANSLATE,
                            enabled = canEditCoreConfig,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 44.dp)
                        ) {
                            SettingsRepository.update { it.copy(lastMode = TranslationMode.LIVE_TRANSLATE.code) }
                        }
                    }
                }

                if (isServiceRunning) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Đang dịch (${activeServiceMode.displayName}) · Dừng dịch để đổi ngôn ngữ, chế độ hoặc cấu hình AI.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF6D4C41),
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Button(
                    enabled = isServiceRunning || !isStartingTranslation,
                    onClick = {
                        if (isServiceRunning) onStopTranslation() else onStartTranslation(currentMode)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isServiceRunning) Color(0xFFD32F2F) else MaterialTheme.colorScheme.primary
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                ) {
                    Text(
                        text = when {
                            isServiceRunning -> "Dừng dịch"
                            isStartingTranslation -> "Đang chuẩn bị..."
                            else -> "Bật dịch (${currentMode.displayName})"
                        },
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        if (isServiceRunning && isTouchLocked) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFFFFF3E0),
                border = BorderStroke(1.dp, Color(0xFFFFB74D)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp)
                    ) {
                        Text(
                            text = "Đang khóa xuyên chạm phụ đề",
                            style = MaterialTheme.typography.labelLarge,
                            color = Color(0xFFE65100),
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Khung phụ đề đang cho chạm xuyên qua. Bấm Mở khóa để kéo hoặc chỉnh lại khung.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF6D4C41)
                        )
                    }
                    TextButton(onClick = onUnlockTouch) {
                        Text(
                            text = "Mở khóa",
                            color = Color(0xFFE65100),
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        if (currentMode == TranslationMode.LIVE_TRANSLATE && settings.effectiveGeminiApiKeys.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFFFFF3E0),
                border = BorderStroke(1.dp, Color(0xFFFFB74D)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp)
                    ) {
                        Text(
                            text = "Thiếu Gemini API Key cho Live Translate",
                            style = MaterialTheme.typography.labelLarge,
                            color = Color(0xFFE65100),
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Cần ít nhất 1 Gemini API Key để mở kết nối dịch trực tiếp.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF6D4C41)
                        )
                    }
                    TextButton(onClick = { onNavigateToTab(AppTab.AI_MOVIE) }) {
                        Text("Thêm Key")
                    }
                }
            }
        }

        if (missingPermissions.isNotEmpty()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFFFFF3E0),
                border = BorderStroke(1.dp, Color(0xFFFFB74D)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp)
                    ) {
                        Text(
                            text = "Thiếu quyền cho chế độ ${currentMode.displayName}",
                            style = MaterialTheme.typography.labelLarge,
                            color = Color(0xFFE65100),
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Cần cấp: ${missingPermissions.joinToString(", ") { it.label }}",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF6D4C41)
                        )
                    }
                    TextButton(onClick = { onNavigateToTab(AppTab.PERMISSIONS) }) {
                        Text("Mở tab Quyền")
                    }
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, Color(0xFFE0E0E0)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp)
            ) {
                Text(
                    text = "Cấu hình đang áp dụng",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp)
                )

                Spacer(modifier = Modifier.height(6.dp))

                SummaryShortcutRow(
                    title = "Phim & AI",
                    summary = buildString {
                        append(if (settings.movieMode) "Phim: Bật" else "Phim: Tắt")
                        append(" · ${settings.movieGenre.displayName}")
                        if (currentMode == TranslationMode.LIVE_TRANSLATE) {
                            val keyCount = settings.effectiveGeminiApiKeys.size
                            append("\nSocket: gemini-4-live-translate · $keyCount key")
                        } else {
                            append("\nAI: ")
                            if (!settings.aiRefineEnabled) {
                                if (settings.aiProviderMode == AiProviderMode.LOCAL_ONLY) {
                                    append("Đang tắt (Offline · chỉ ML Kit)")
                                } else {
                                    append("Đang tắt")
                                }
                            } else {
                                when (settings.aiProviderMode) {
                                    AiProviderMode.GEMINI_ONLY -> {
                                        val keyCount = settings.effectiveGeminiApiKeys.size
                                        append("Gemini (${settings.geminiModel}) · $keyCount key · đã dùng ${settings.aiCallsToday} lượt")
                                    }
                                    AiProviderMode.GOOGLE_HTTP -> {
                                        append("Google Dịch (HTTP)")
                                    }
                                    AiProviderMode.LOCAL_ONLY -> {
                                        val status = if (isLocalModelReady) localModelLabel else "Chưa tải model"
                                        append("AI Local · $status")
                                    }
                                    AiProviderMode.AUTO -> {
                                        val fallbackLabel = if (isLocalModelReady) "AI Local" else "Google HTTP"
                                        append("Tự động · Gemini (${settings.aiCallsToday} lượt) → $fallbackLabel")
                                    }
                                }
                            }
                        }
                    },
                    onClick = { onNavigateToTab(AppTab.AI_MOVIE) }
                )

                HorizontalDivider(modifier = Modifier.padding(horizontal = 14.dp))

                SummaryShortcutRow(
                    title = "Hiển thị phụ đề",
                    summary = "Cỡ ${settings.textSize.toInt()}sp · Nền ${(settings.bgOpacity * 100).toInt()}% · Tối đa ${settings.maxSubtitleLines} dòng · ${settings.liveCaptionDisplayStyle.displayName}",
                    onClick = { onNavigateToTab(AppTab.SUBTITLE) }
                )
            }
        }
    }
}

@Composable
private fun SummaryShortcutRow(
    title: String,
    summary: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = Color.Gray,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
        Text(
            text = "Chỉnh ›",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Medium
        )
    }
}
