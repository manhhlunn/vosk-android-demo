package com.example.aitranslator.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.aitranslator.livecaption.LiveCaptionSystemController
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.TranslationMode

@Composable
internal fun PermissionsTab(
    currentMode: TranslationMode,
    permissionStatus: AppPermissionStatus,
    availableVoskModels: Set<String>,
    onOpenOverlayPermission: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestAudioPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit
) {
    val requiredForCurrentMode = permissionStatus.requiredFor(currentMode).toSet()
    val context = LocalContext.current
    var copiedAdbCmd by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        SectionTitle("Quyền hệ thống")
        Text(
            text = "Chạm vào từng mục để cấp quyền hoặc mở cài đặt. Chế độ đang chọn: ${currentMode.displayName}.",
            style = MaterialTheme.typography.bodySmall,
            color = Color.Gray
        )

        AppPermissionType.entries.forEach { type ->
            val granted = permissionStatus.isGranted(type)
            val requiredNow = type in requiredForCurrentMode
            val onClick = when (type) {
                AppPermissionType.OVERLAY -> onOpenOverlayPermission
                AppPermissionType.ACCESSIBILITY -> onOpenAccessibilitySettings
                AppPermissionType.AUDIO -> onRequestAudioPermission
                AppPermissionType.NOTIFICATION -> onRequestNotificationPermission
            }
            PermissionDetailCard(
                type = type,
                granted = granted || (type == AppPermissionType.ACCESSIBILITY && permissionStatus.writeSecureSettingsGranted),
                requiredNow = requiredNow,
                customPillText = if (
                    type == AppPermissionType.ACCESSIBILITY &&
                    !granted &&
                    permissionStatus.writeSecureSettingsGranted
                ) {
                    "⚡ Tự bật khi Start"
                } else {
                    null
                },
                onClick = onClick
            )
        }

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = if (permissionStatus.writeSecureSettingsGranted) Color(0xFFF1F8E9) else MaterialTheme.colorScheme.surface,
            border = BorderStroke(
                1.dp,
                if (permissionStatus.writeSecureSettingsGranted) Color(0xFF66BB6A) else Color(0xFFD6D6D6)
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Tự động bật/tắt Accessibility & Live Caption",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 8.dp)
                    )
                    StatusPill(
                        text = if (permissionStatus.writeSecureSettingsGranted) "✓ Đã cấp ADB" else "Chưa cấp",
                        bgColor = if (permissionStatus.writeSecureSettingsGranted) Color(0xFFC8E6C9) else Color(0xFFEEEEEE),
                        textColor = if (permissionStatus.writeSecureSettingsGranted) Color(0xFF1B5E20) else Color(0xFF616161)
                    )
                }
                Text(
                    text = if (permissionStatus.writeSecureSettingsGranted) {
                        "Khi bấm Bật Live Caption, app tự bật Accessibility + Live Caption của máy; khi bấm Dừng, app tự thu hồi cả hai."
                    } else {
                        "Cấp quyền WRITE_SECURE_SETTINGS 1 lần qua ADB trên máy tính (không cần root, bền qua khởi động lại) để app tự bật/tắt cả Accessibility và Live Caption hệ thống:"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF616161)
                )
                if (!permissionStatus.writeSecureSettingsGranted) {
                    Text(
                        text = LiveCaptionSystemController.ADB_GRANT_COMMAND,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF1565C0),
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFFE3F2FD), RoundedCornerShape(8.dp))
                            .padding(8.dp)
                    )
                    OutlinedButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(
                                ClipData.newPlainText(
                                    "ADB Command",
                                    LiveCaptionSystemController.ADB_GRANT_COMMAND
                                )
                            )
                            copiedAdbCmd = true
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = if (copiedAdbCmd) "✓ Đã sao chép lệnh ADB" else "Sao chép lệnh ADB",
                            fontSize = 12.sp
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))
        SectionTitle("Model giọng nói offline (Vosk)")

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, Color(0xFFE0E0E0)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            ) {
                SourceLanguage.entries.forEachIndexed { index, lang ->
                    val available = availableVoskModels.contains(lang.voskModelDir)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = lang.displayName,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "Thư mục gói: ${lang.voskModelDir}",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.Gray
                            )
                        }
                        StatusPill(
                            text = if (available) "✓ Sẵn sàng offline" else "Thiếu asset",
                            bgColor = if (available) Color(0xFFE8F5E9) else Color(0xFFFFEBEE),
                            textColor = if (available) Color(0xFF1B5E20) else Color(0xFFC62828)
                        )
                    }
                    if (index < SourceLanguage.entries.lastIndex) {
                        HorizontalDivider()
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
    }
}

@Composable
private fun PermissionDetailCard(
    type: AppPermissionType,
    granted: Boolean,
    requiredNow: Boolean,
    customPillText: String? = null,
    onClick: () -> Unit
) {
    val borderColor = when {
        granted -> Color(0xFF66BB6A)
        requiredNow -> Color(0xFFFFB74D)
        else -> Color(0xFFD6D6D6)
    }
    val containerColor = when {
        granted -> Color(0xFFF1F8E9)
        requiredNow -> Color(0xFFFFF8E1)
        else -> MaterialTheme.colorScheme.surface
    }
    val (pillText, pillBg, pillTextColor) = when {
        granted -> Triple(customPillText ?: "✓ Đã cấp", Color(0xFFC8E6C9), Color(0xFF1B5E20))
        requiredNow -> Triple("Cần cấp", Color(0xFFFFE0B2), Color(0xFFD84315))
        else -> Triple("Chưa cấp", Color(0xFFEEEEEE), Color(0xFF616161))
    }

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 10.dp)
            ) {
                Text(
                    text = type.label,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = type.modeUsageHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF616161)
                )
            }
            StatusPill(text = pillText, bgColor = pillBg, textColor = pillTextColor)
        }
    }
}

@Composable
private fun StatusPill(
    text: String,
    bgColor: Color,
    textColor: Color
) {
    Box(
        modifier = Modifier
            .background(bgColor, shape = RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Text(
            text = text,
            color = textColor,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}
