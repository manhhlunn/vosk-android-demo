package com.example.aitranslator.ui

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.aitranslator.settings.LocalLlmBackendPreference
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SubtitleSettings
import com.example.aitranslator.translation.LocalLlmModelCatalog
import com.example.aitranslator.translation.LocalLlmModelPreset
import com.example.aitranslator.translation.LocalModelDownloadState
import com.example.aitranslator.translation.LocalModelManager
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LocalAiSection(
    settings: SubtitleSettings,
    localModelManager: LocalModelManager,
    inventoryVersion: Int,
    downloadState: LocalModelDownloadState,
    isServiceRunning: Boolean,
    isTestingLocalModel: Boolean,
    localTestStatus: String?,
    onDownloadPreset: (LocalLlmModelPreset) -> Unit,
    onCancelDownload: () -> Unit,
    onImportCustomModel: () -> Unit,
    onDeleteActiveModel: () -> Unit,
    onTestLocalModel: () -> Unit
) {
    val context = LocalContext.current
    val is64Bit = remember { Process.is64Bit() }
    val totalRamGb = remember(context) { readTotalRamGb(context) }
    val recommendedPreset = remember(totalRamGb) {
        LocalLlmModelCatalog.recommendedForDeviceRamGb(totalRamGb)
    }

    val customFiles = remember(inventoryVersion) { localModelManager.listCustomModelFiles() }
    val activeFile = remember(
        inventoryVersion,
        settings.localLlmModelId,
        settings.localLlmCustomModelPath
    ) {
        localModelManager.resolveActiveModelFile(settings)
    }
    val selectedPreset = remember(settings.localLlmModelId) {
        LocalLlmModelCatalog.findById(settings.localLlmModelId)
    }
    val activeLabel = remember(
        settings.localLlmModelId,
        settings.localLlmCustomModelPath
    ) {
        localModelManager.resolveActiveModelLabel(settings)
    }

    var modelMenuExpanded by remember { mutableStateOf(false) }
    val isBusyTransfer = downloadState is LocalModelDownloadState.Downloading ||
        downloadState is LocalModelDownloadState.Importing
    val canEditConfig = !isServiceRunning
    val canMutateLocalModel = canEditConfig && !isTestingLocalModel && !isBusyTransfer
    val effectiveModelMenuExpanded = modelMenuExpanded && canMutateLocalModel

    LaunchedEffect(canMutateLocalModel) {
        if (!canMutateLocalModel) modelMenuExpanded = false
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "AI Local (Offline · LiteRT-LM)",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.fillMaxWidth()
        )

        if (!is64Bit) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Color(0xFFFFEBEE),
                border = BorderStroke(1.dp, Color(0xFFEF9A9A)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "⚠️ Thiết bị 32-bit không hỗ trợ thư viện LiteRT-LM (yêu cầu arm64-v8a). Hãy chọn chế độ Chỉ Gemini.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFC62828),
                    modifier = Modifier.padding(10.dp)
                )
            }
            return
        }

        Surface(
            shape = RoundedCornerShape(10.dp),
            color = Color(0xFFE8F5E9),
            border = BorderStroke(1.dp, Color(0xFFA5D6A7)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = "✓ 64-bit · RAM ~${totalRamGb}GB · Gợi ý cho máy này: ${recommendedPreset.displayName}",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF1B5E20),
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
            )
        }

        Text(
            text = "Bộ tăng tốc phần cứng AI Local",
            style = MaterialTheme.typography.labelMedium,
            color = Color.Gray,
            modifier = Modifier.fillMaxWidth()
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LocalLlmBackendPreference.entries.forEach { pref ->
                ModeChoiceButton(
                    label = pref.displayName,
                    selected = settings.localLlmBackend == pref,
                    enabled = canMutateLocalModel,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp)
                ) {
                    SettingsRepository.update { it.copy(localLlmBackendCode = pref.code) }
                }
            }
        }

        ExposedDropdownMenuBox(
            expanded = effectiveModelMenuExpanded,
            onExpandedChange = {
                if (canMutateLocalModel) modelMenuExpanded = !modelMenuExpanded
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            OutlinedTextField(
                value = activeLabel,
                onValueChange = {},
                readOnly = true,
                enabled = canMutateLocalModel,
                singleLine = true,
                label = { Text("Model AI Local (.litertlm)") },
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(expanded = effectiveModelMenuExpanded)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(
                        type = ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                        enabled = canMutateLocalModel
                    )
            )
            ExposedDropdownMenu(
                expanded = effectiveModelMenuExpanded,
                onDismissRequest = { modelMenuExpanded = false }
            ) {
                LocalLlmModelCatalog.presets.forEach { preset ->
                    val downloaded = localModelManager.isPresetDownloaded(preset)
                    DropdownMenuItem(
                        text = {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = preset.displayName,
                                        fontWeight = if (preset.id == settings.localLlmModelId) {
                                            FontWeight.SemiBold
                                        } else {
                                            FontWeight.Normal
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    Box(
                                        modifier = Modifier
                                            .background(
                                                if (downloaded) Color(0xFFE8F5E9) else Color(0xFFEEEEEE),
                                                shape = RoundedCornerShape(6.dp)
                                            )
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = if (downloaded) "✓ Đã tải" else preset.sizeDisplay,
                                            color = if (downloaded) Color(0xFF1B5E20) else Color(0xFF616161),
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                                Text(
                                    text = preset.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color.Gray
                                )
                            }
                        },
                        onClick = {
                            if (canMutateLocalModel) {
                                if (settings.localLlmModelId != preset.id) {
                                    localModelManager.clearError()
                                }
                                SettingsRepository.update {
                                    it.copy(
                                        localLlmModelId = preset.id,
                                        localLlmCustomModelPath = ""
                                    )
                                }
                            }
                            modelMenuExpanded = false
                        }
                    )
                }

                customFiles.forEach { file: File ->
                    DropdownMenuItem(
                        text = {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = "File nhập: ${file.name}",
                                    fontWeight = if (
                                        settings.localLlmModelId == LocalLlmModelCatalog.CUSTOM_MODEL_ID &&
                                        settings.localLlmCustomModelPath == file.absolutePath
                                    ) {
                                        FontWeight.SemiBold
                                    } else {
                                        FontWeight.Normal
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = formatBytesSize(file.length()),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color.Gray
                                )
                            }
                        },
                        onClick = {
                            if (canMutateLocalModel) {
                                if (
                                    settings.localLlmModelId != LocalLlmModelCatalog.CUSTOM_MODEL_ID ||
                                    settings.localLlmCustomModelPath != file.absolutePath
                                ) {
                                    localModelManager.clearError()
                                }
                                SettingsRepository.update {
                                    it.copy(
                                        localLlmModelId = LocalLlmModelCatalog.CUSTOM_MODEL_ID,
                                        localLlmCustomModelPath = file.absolutePath
                                    )
                                }
                            }
                            modelMenuExpanded = false
                        }
                    )
                }
            }
        }

        val statusLine = if (activeFile != null) {
            "✓ Đã sẵn sàng trên máy (${formatBytesSize(activeFile.length())}) · Lưu ngoài APK, không chiếm dung lượng cài đặt."
        } else if (selectedPreset != null) {
            "Chưa tải file model (${selectedPreset.sizeDisplay}). Hãy bấm Tải model hoặc Nhập file .litertlm."
        } else {
            "Chưa chọn file model hợp lệ."
        }
        Text(
            text = statusLine,
            style = MaterialTheme.typography.bodySmall,
            color = if (activeFile != null) Color(0xFF1B5E20) else Color(0xFF6D4C41),
            modifier = Modifier.fillMaxWidth()
        )

        when (downloadState) {
            is LocalModelDownloadState.Downloading -> {
                val pct = (downloadState.progressFraction * 100f).toInt()
                val downloadingLabel = LocalLlmModelCatalog.findById(downloadState.modelId)?.displayName
                    ?: downloadState.modelId
                val downloadPrefix = if (downloadState.modelId != settings.localLlmModelId) {
                    "Đang tải $downloadingLabel: "
                } else {
                    "Đang tải: "
                }
                LinearProgressIndicator(
                    progress = { downloadState.progressFraction },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "$downloadPrefix${formatBytesSize(downloadState.downloadedBytes)} / ${formatBytesSize(downloadState.totalBytes)} ($pct%)",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF1565C0),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = onCancelDownload,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text("Hủy tải", fontSize = 12.sp)
                    }
                }
            }

            is LocalModelDownloadState.Importing -> {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    text = "Đang nhập file ${downloadState.fileName}...",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF1565C0)
                )
            }

            is LocalModelDownloadState.Error -> {
                if (
                    downloadState.modelId == settings.localLlmModelId ||
                    downloadState.modelId == LocalLlmModelCatalog.CUSTOM_MODEL_ID
                ) {
                    Text(
                        text = "⚠️ ${downloadState.message}",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFD32F2F),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            LocalModelDownloadState.Idle -> Unit
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (activeFile == null && selectedPreset != null) {
                Button(
                    enabled = canMutateLocalModel,
                    onClick = { onDownloadPreset(selectedPreset) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Tải model (${selectedPreset.sizeDisplay})", fontSize = 12.sp, maxLines = 1)
                }
            } else if (activeFile != null) {
                Button(
                    enabled = canMutateLocalModel,
                    onClick = onTestLocalModel,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = if (isTestingLocalModel) "Đang chạy thử..." else "Thử dịch nhanh",
                        fontSize = 12.sp,
                        maxLines = 1
                    )
                }
                OutlinedButton(
                    enabled = canMutateLocalModel,
                    onClick = onDeleteActiveModel,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFD32F2F)),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Text("Xóa", fontSize = 12.sp)
                }
            }

            OutlinedButton(
                enabled = canMutateLocalModel,
                onClick = onImportCustomModel,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Text("Nhập .litertlm", fontSize = 12.sp, maxLines = 1)
            }
        }

        if (localTestStatus != null) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = localTestStatus,
                style = MaterialTheme.typography.bodySmall,
                color = if (localTestStatus.startsWith("Lỗi") || localTestStatus.startsWith("⚠️")) {
                    Color(0xFFD32F2F)
                } else {
                    Color(0xFF1B5E20)
                },
                modifier = Modifier.fillMaxWidth()
            )
        }

        Spacer(modifier = Modifier.height(4.dp))
        HorizontalDivider()

        val isDefaultLocalBatch =
            settings.localTriggerWords == SettingsRepository.DEFAULT_LOCAL_TRIGGER_WORDS &&
                settings.localBatchSize == SettingsRepository.DEFAULT_LOCAL_BATCH_SIZE &&
                settings.localIdleFlushMs == SettingsRepository.DEFAULT_LOCAL_IDLE_FLUSH_MS &&
                settings.localCountDraftTowardsWords == SettingsRepository.DEFAULT_LOCAL_COUNT_DRAFT

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Gom lô & độ trễ AI Local",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            TextButton(
                enabled = canEditConfig && !isDefaultLocalBatch,
                onClick = {
                    SettingsRepository.update {
                        it.copy(
                            localTriggerWords = SettingsRepository.DEFAULT_LOCAL_TRIGGER_WORDS,
                            localBatchSize = SettingsRepository.DEFAULT_LOCAL_BATCH_SIZE,
                            localIdleFlushMs = SettingsRepository.DEFAULT_LOCAL_IDLE_FLUSH_MS,
                            localCountDraftTowardsWords = SettingsRepository.DEFAULT_LOCAL_COUNT_DRAFT
                        )
                    }
                },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Text("Mặc định", fontSize = 12.sp)
            }
        }

        Text(
            text = "Ngưỡng từ gọi AI Local: ${settings.localTriggerWords} từ",
            style = MaterialTheme.typography.labelMedium,
            color = Color.Gray,
            modifier = Modifier.fillMaxWidth()
        )
        Slider(
            value = settings.localTriggerWords.toFloat(),
            enabled = canEditConfig,
            onValueChange = { value ->
                val words = value.roundToInt().coerceIn(6, 24)
                SettingsRepository.update(persist = false) { it.copy(localTriggerWords = words) }
            },
            onValueChangeFinished = {
                SettingsRepository.update(persist = true) { it }
            },
            valueRange = 6f..24f,
            steps = 17
        )

        Text(
            text = "Số câu tối đa mỗi lô Local: ${settings.localBatchSize} câu",
            style = MaterialTheme.typography.labelMedium,
            color = Color.Gray,
            modifier = Modifier.fillMaxWidth()
        )
        Slider(
            value = settings.localBatchSize.toFloat(),
            enabled = canEditConfig,
            onValueChange = { value ->
                val batch = value.roundToInt().coerceIn(1, 4)
                SettingsRepository.update(persist = false) { it.copy(localBatchSize = batch) }
            },
            onValueChangeFinished = {
                SettingsRepository.update(persist = true) { it }
            },
            valueRange = 1f..4f,
            steps = 2
        )

        val localIdleLabel = if (settings.localIdleFlushMs >= 1_000L) {
            String.format(Locale.US, "%.2f giây", settings.localIdleFlushMs / 1000.0).replace('.', ',')
        } else {
            "${settings.localIdleFlushMs}ms"
        }
        Text(
            text = "Chờ gom câu lẻ Local: $localIdleLabel",
            style = MaterialTheme.typography.labelMedium,
            color = Color.Gray,
            modifier = Modifier.fillMaxWidth()
        )
        Slider(
            value = settings.localIdleFlushMs.toFloat(),
            enabled = canEditConfig,
            onValueChange = { value ->
                val ms = ((value / 50f).roundToInt() * 50L).coerceIn(50L, 1_500L)
                SettingsRepository.update(persist = false) { it.copy(localIdleFlushMs = ms) }
            },
            onValueChangeFinished = {
                SettingsRepository.update(persist = true) { it }
            },
            valueRange = 50f..1_500f,
            steps = 28
        )

        SettingSwitchRow(
            title = "Tính từ đang nói dở (draft) để cắt sớm",
            subtitle = "Mặc định tắt vì AI Local xả câu lẻ nhanh ($localIdleLabel); bật nếu bạn tăng thời gian chờ gom cao hơn",
            checked = settings.localCountDraftTowardsWords,
            enabled = canEditConfig,
            onCheckedChange = { checked ->
                SettingsRepository.update { it.copy(localCountDraftTowardsWords = checked) }
            }
        )

        Text(
            text = "AI Local chạy miễn phí trên máy nhưng giới hạn KV-cache & timeout 6s — khuyên giữ 1–2 câu/lô để phản hồi nhanh nhất.",
            style = MaterialTheme.typography.bodySmall,
            color = Color.Gray,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

private fun readTotalRamGb(context: Context): Int {
    return try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 8
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        ((info.totalMem + (512L * 1024L * 1024L)) / (1024L * 1024L * 1024L)).toInt().coerceAtLeast(1)
    } catch (_: Exception) {
        8
    }
}

internal fun formatBytesSize(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val gb = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
    return if (gb >= 1.0) {
        String.format(Locale.US, "%.2f GB", gb)
    } else {
        val mb = (bytes / (1024L * 1024L)).coerceAtLeast(1L)
        "$mb MB"
    }
}
