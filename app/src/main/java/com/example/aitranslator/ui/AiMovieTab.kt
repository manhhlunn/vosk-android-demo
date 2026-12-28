package com.example.aitranslator.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.aitranslator.settings.AiProviderMode
import com.example.aitranslator.settings.MovieGenre
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SubtitleSettings
import com.example.aitranslator.settings.TranslationMode
import kotlin.math.roundToInt
import com.example.aitranslator.translation.GeminiKeyProbeStatus
import com.example.aitranslator.translation.GeminiKeyQuotaReport
import com.example.aitranslator.translation.GeminiModelFetcher
import com.example.aitranslator.translation.GeminiModelRecommendation
import com.example.aitranslator.translation.LocalLlmModelPreset
import com.example.aitranslator.translation.LocalModelDownloadState
import com.example.aitranslator.translation.LocalModelManager

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AiMovieTab(
    settings: SubtitleSettings,
    isServiceRunning: Boolean,
    onStopTranslation: () -> Unit,
    isFetchingGeminiModels: Boolean,
    geminiModelStatus: String?,
    isCheckingQuota: Boolean,
    quotaReportsByFingerprint: Map<String, GeminiKeyQuotaReport>,
    quotaCheckSummary: String?,
    localModelManager: LocalModelManager,
    localModelInventoryVersion: Int,
    localDownloadState: LocalModelDownloadState,
    isTestingLocalModel: Boolean,
    localTestStatus: String?,
    onFetchGeminiModels: () -> Unit,
    onCheckQuota: () -> Unit,
    onOpenAiStudioRateLimits: () -> Unit,
    onDownloadLocalPreset: (LocalLlmModelPreset) -> Unit,
    onCancelLocalDownload: () -> Unit,
    onImportLocalModel: () -> Unit,
    onDeleteActiveLocalModel: () -> Unit,
    onTestLocalModel: () -> Unit
) {
    var genreMenuExpanded by remember { mutableStateOf(false) }
    var geminiModelMenuExpanded by remember { mutableStateOf(false) }
    var newApiKeyInput by remember { mutableStateOf("") }
    var showNewApiKey by remember { mutableStateOf(false) }
    var keyActionNotice by remember { mutableStateOf<String?>(null) }
    val canEditConfig = !isServiceRunning
    val effectiveGenreMenuExpanded = genreMenuExpanded && canEditConfig
    val effectiveGeminiModelMenuExpanded = geminiModelMenuExpanded && canEditConfig

    LaunchedEffect(canEditConfig) {
        if (!canEditConfig) {
            genreMenuExpanded = false
            geminiModelMenuExpanded = false
        }
    }

    val selectedGenre = settings.movieGenre
    val apiKeys = settings.effectiveGeminiApiKeys
    val isLocalModelReady = remember(
        localModelInventoryVersion,
        settings.localLlmModelId,
        settings.localLlmCustomModelPath
    ) {
        localModelManager.resolveActiveModelFile(settings) != null
    }
    val providerMode = settings.aiProviderMode
    val isLiveTranslateMode = settings.translationMode == TranslationMode.LIVE_TRANSLATE
    val showGeminiControls = providerMode == AiProviderMode.GEMINI_ONLY || providerMode == AiProviderMode.AUTO
    val showStandaloneLiveTranslateKeyCard = isLiveTranslateMode && (!settings.aiRefineEnabled || !showGeminiControls)
    val showLocalControls = providerMode == AiProviderMode.LOCAL_ONLY || providerMode == AiProviderMode.AUTO
    val selectableGeminiModels = remember(settings.cachedGeminiModels, settings.geminiModel) {
        (listOf(settings.geminiModel) + settings.cachedGeminiModels)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }
    val selectedModelRec = remember(settings.geminiModel) {
        GeminiModelFetcher.recommendModel(settings.geminiModel)
    }
    val suggestedBestModel = remember(selectableGeminiModels) {
        GeminiModelFetcher.pickBestSubtitleModel(selectableGeminiModels)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (isServiceRunning) {
            RunningConfigLockBanner(
                message = "Đang dịch · Dừng dịch trước khi thay đổi cấu hình Phim & AI.",
                onStopTranslation = onStopTranslation
            )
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
                    .padding(14.dp)
            ) {
                SectionTitle("Phim & Ngữ cảnh hội thoại")

                SettingSwitchRow(
                    title = "Chế độ Phim / Hội thoại",
                    subtitle = "Chống nháy nháp, từ điển khẩu ngữ phim, tự ẩn khi im lặng",
                    checked = settings.movieMode,
                    enabled = canEditConfig,
                    onCheckedChange = { checked -> SettingsRepository.update { it.copy(movieMode = checked) } }
                )

                Spacer(modifier = Modifier.height(10.dp))

                ExposedDropdownMenuBox(
                    expanded = effectiveGenreMenuExpanded,
                    onExpandedChange = {
                        if (canEditConfig) genreMenuExpanded = !genreMenuExpanded
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedTextField(
                        value = selectedGenre.displayName,
                        onValueChange = {},
                        readOnly = true,
                        enabled = canEditConfig,
                        label = { Text("Thể loại phim / Phong cách xưng hô") },
                        trailingIcon = {
                            ExposedDropdownMenuDefaults.TrailingIcon(expanded = effectiveGenreMenuExpanded)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor(
                                type = ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                                enabled = canEditConfig
                            )
                    )
                    ExposedDropdownMenu(
                        expanded = effectiveGenreMenuExpanded,
                        onDismissRequest = { genreMenuExpanded = false }
                    ) {
                        MovieGenre.entries.forEach { genre ->
                            val isSelected = genre == selectedGenre
                            DropdownMenuItem(
                                text = {
                                    Column(modifier = Modifier.fillMaxWidth()) {
                                        Text(
                                            text = genre.displayName,
                                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = genre.subtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = Color.Gray,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                },
                                onClick = {
                                    if (canEditConfig) {
                                        SettingsRepository.update { it.copy(movieGenreCode = genre.code) }
                                    }
                                    genreMenuExpanded = false
                                }
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = selectedGenre.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.Gray,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        if (showStandaloneLiveTranslateKeyCard) {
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
                    SectionTitle("Gemini API Key (Live Translate)")
                    GeminiApiKeysSection(
                        settings = settings,
                        apiKeys = apiKeys,
                        enabled = canEditConfig,
                        newApiKeyInput = newApiKeyInput,
                        showNewApiKey = showNewApiKey,
                        keyActionNotice = keyActionNotice,
                        isCheckingQuota = isCheckingQuota,
                        quotaCheckSummary = quotaCheckSummary,
                        quotaReportsByFingerprint = quotaReportsByFingerprint,
                        onNewApiKeyInputChange = {
                            newApiKeyInput = it
                            keyActionNotice = null
                        },
                        onToggleShowNewApiKey = { showNewApiKey = !showNewApiKey },
                        onAddApiKey = {
                            if (!canEditConfig) return@GeminiApiKeysSection
                            val added = SettingsRepository.addGeminiApiKey(newApiKeyInput)
                            if (added) {
                                newApiKeyInput = ""
                                keyActionNotice = "Đã thêm API Key vào danh sách."
                            } else {
                                keyActionNotice = "Key đã tồn tại hoặc không hợp lệ."
                            }
                        },
                        onCheckQuota = onCheckQuota,
                        onOpenAiStudioRateLimits = onOpenAiStudioRateLimits
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Lưu ý: Nút \"Kiểm tra hạn mức\" kiểm tra tính hợp lệ của key qua ${settings.geminiModel} (REST), còn Live Translate truyền âm thanh trực tiếp qua gemini-4-live-translate (WebSocket).",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.Gray,
                        modifier = Modifier.fillMaxWidth()
                    )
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
                    .padding(14.dp)
            ) {
                SectionTitle("Nguồn dịch nâng cao (AI / HTTP)")

                val aiSubtitle = when (providerMode) {
                    AiProviderMode.GEMINI_ONLY -> {
                        val idleSec = String.format(
                            java.util.Locale.US,
                            "%.1f",
                            settings.geminiIdleFlushMs / 1000.0
                        ).replace('.', ',')
                        "Gemini Cloud · Đã dùng ${settings.aiCallsToday} lượt (${apiKeys.size} key) · ${settings.geminiTriggerWords} từ / tối đa ${settings.geminiBatchSize} câu / ${idleSec}s"
                    }
                    AiProviderMode.GOOGLE_HTTP ->
                        "Google Dịch (HTTP) · Miễn phí, nhanh ~300ms, không cần API key"
                    AiProviderMode.LOCAL_ONLY ->
                        "AI Local (Offline) · ${if (isLocalModelReady) "Model sẵn sàng" else "Chưa tải model"}"
                    AiProviderMode.AUTO ->
                        "Tự động · Gemini (${settings.aiCallsToday} lượt) → ${if (isLocalModelReady) "AI Local" else "Google HTTP"}"
                }

                SettingSwitchRow(
                    title = "Bật dịch nâng cao (AI / Google HTTP)",
                    subtitle = aiSubtitle,
                    checked = settings.aiRefineEnabled,
                    enabled = canEditConfig,
                    onCheckedChange = { checked -> SettingsRepository.update { it.copy(aiRefineEnabled = checked) } }
                )

                if (!settings.aiRefineEnabled && providerMode == AiProviderMode.LOCAL_ONLY) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Color(0xFFFFF8E1),
                        border = BorderStroke(1.dp, Color(0xFFFFE082)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Chế độ Offline (AI Local) vẫn đang chặn Google HTTP — chỉ dùng ML Kit.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF6D4C41),
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 8.dp)
                            )
                            TextButton(
                                enabled = canEditConfig,
                                onClick = {
                                    SettingsRepository.update { it.copy(aiProviderModeCode = AiProviderMode.AUTO.code) }
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text("Bật lại HTTP", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }

                if (settings.aiRefineEnabled) {
                    Spacer(modifier = Modifier.height(10.dp))

                    Text(
                        text = "Chọn nguồn dịch nâng cao",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.Gray,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        AiProviderMode.entries.chunked(2).forEach { rowModes ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                rowModes.forEach { mode ->
                                    ModeChoiceButton(
                                        label = mode.buttonLabel,
                                        selected = providerMode == mode,
                                        enabled = canEditConfig,
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                    ) {
                                        SettingsRepository.update { it.copy(aiProviderModeCode = mode.code) }
                                    }
                                }
                            }
                        }
                    }

                    when (providerMode) {
                        AiProviderMode.GOOGLE_HTTP -> {
                            Spacer(modifier = Modifier.height(8.dp))
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = Color(0xFFE3F2FD),
                                border = BorderStroke(1.dp, Color(0xFF90CAF9)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = "Chế độ Google Dịch (HTTP): bỏ qua Gemini & AI Local, dịch trực tiếp qua Google Translate (~300ms), không tốn API key hay RAM.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF0D47A1),
                                    modifier = Modifier.padding(10.dp)
                                )
                            }
                        }
                        AiProviderMode.GEMINI_ONLY -> {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Chạy thẳng ML Kit → Gemini (bỏ trễ HTTP ở giữa); chỉ tự dự phòng sang Google HTTP nếu mọi key/model đều 429.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.Gray,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        AiProviderMode.AUTO -> {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Ưu tiên Gemini Cloud; tự chuyển sang AI Local (nếu đã tải) hoặc Google HTTP khi hết lượt/429 mà không làm đứt phụ đề.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.Gray,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        AiProviderMode.LOCAL_ONLY -> Unit
                    }

                    if (showLocalControls) {
                        Spacer(modifier = Modifier.height(14.dp))
                        LocalAiSection(
                            settings = settings,
                            localModelManager = localModelManager,
                            inventoryVersion = localModelInventoryVersion,
                            downloadState = localDownloadState,
                            isServiceRunning = isServiceRunning,
                            isTestingLocalModel = isTestingLocalModel,
                            localTestStatus = localTestStatus,
                            onDownloadPreset = onDownloadLocalPreset,
                            onCancelDownload = onCancelLocalDownload,
                            onImportCustomModel = onImportLocalModel,
                            onDeleteActiveModel = onDeleteActiveLocalModel,
                            onTestLocalModel = onTestLocalModel
                        )
                    }

                    if (showLocalControls && showGeminiControls) {
                        Spacer(modifier = Modifier.height(14.dp))
                        HorizontalDivider()
                    }

                    if (showGeminiControls) {
                    Spacer(modifier = Modifier.height(12.dp))

                    val isDefaultGeminiBatch =
                        settings.geminiTriggerWords == SettingsRepository.DEFAULT_GEMINI_TRIGGER_WORDS &&
                            settings.geminiBatchSize == SettingsRepository.DEFAULT_GEMINI_BATCH_SIZE &&
                            settings.geminiIdleFlushMs == SettingsRepository.DEFAULT_GEMINI_IDLE_FLUSH_MS &&
                            settings.geminiCountDraftTowardsWords == SettingsRepository.DEFAULT_GEMINI_COUNT_DRAFT

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Gom lô & độ trễ Gemini",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        TextButton(
                            enabled = canEditConfig && !isDefaultGeminiBatch,
                            onClick = {
                                SettingsRepository.update {
                                    it.copy(
                                        geminiTriggerWords = SettingsRepository.DEFAULT_GEMINI_TRIGGER_WORDS,
                                        geminiBatchSize = SettingsRepository.DEFAULT_GEMINI_BATCH_SIZE,
                                        geminiIdleFlushMs = SettingsRepository.DEFAULT_GEMINI_IDLE_FLUSH_MS,
                                        geminiCountDraftTowardsWords = SettingsRepository.DEFAULT_GEMINI_COUNT_DRAFT
                                    )
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("Mặc định", fontSize = 12.sp)
                        }
                    }

                    Text(
                        text = "Ngưỡng từ gọi Gemini: ${settings.geminiTriggerWords} từ",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.Gray,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Slider(
                        value = settings.geminiTriggerWords.toFloat(),
                        enabled = canEditConfig,
                        onValueChange = { value ->
                            val words = value.roundToInt().coerceIn(6, 30)
                            SettingsRepository.update(persist = false) { it.copy(geminiTriggerWords = words) }
                        },
                        onValueChangeFinished = {
                            SettingsRepository.update(persist = true) { it }
                        },
                        valueRange = 6f..30f,
                        steps = 23
                    )

                    Text(
                        text = "Trần số câu tối đa mỗi lô: ${settings.geminiBatchSize} câu",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.Gray,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Slider(
                        value = settings.geminiBatchSize.toFloat(),
                        enabled = canEditConfig,
                        onValueChange = { value ->
                            val batch = value.roundToInt().coerceIn(2, 6)
                            SettingsRepository.update(persist = false) { it.copy(geminiBatchSize = batch) }
                        },
                        onValueChangeFinished = {
                            SettingsRepository.update(persist = true) { it }
                        },
                        valueRange = 2f..6f,
                        steps = 3
                    )

                    val idleFlushSecLabel = String.format(
                        java.util.Locale.US,
                        "%.1f",
                        settings.geminiIdleFlushMs / 1000.0
                    ).replace('.', ',')
                    Text(
                        text = "Tự xả câu lẻ khi im lặng: $idleFlushSecLabel giây",
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.Gray,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Slider(
                        value = settings.geminiIdleFlushMs.toFloat(),
                        enabled = canEditConfig,
                        onValueChange = { value ->
                            val ms = ((value / 100f).roundToInt() * 100L).coerceIn(500L, 3_000L)
                            SettingsRepository.update(persist = false) { it.copy(geminiIdleFlushMs = ms) }
                        },
                        onValueChangeFinished = {
                            SettingsRepository.update(persist = true) { it }
                        },
                        valueRange = 500f..3_000f,
                        steps = 24
                    )

                    SettingSwitchRow(
                        title = "Tính từ đang nói dở (draft) để cắt sớm",
                        subtitle = "Khi câu đã xong + câu đang nói chạm ${settings.geminiTriggerWords} từ, cắt ngay câu đã xong gửi lên Gemini (không cắt giữa câu nháp)",
                        checked = settings.geminiCountDraftTowardsWords,
                        enabled = canEditConfig,
                        onCheckedChange = { checked ->
                            SettingsRepository.update { it.copy(geminiCountDraftTowardsWords = checked) }
                        }
                    )

                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Tự gửi khi đủ ${settings.geminiTriggerWords} từ${if (settings.geminiCountDraftTowardsWords) " (gồm cả từ đang nói dở)" else ""} hoặc chạm trần ${settings.geminiBatchSize} câu; 1 câu dài hơn vẫn đợi hết câu. Câu lẻ ngắn tự xả sau $idleFlushSecLabel giây im lặng; OCR luôn gửi ngay.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.Gray,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    GeminiApiKeysSection(
                        settings = settings,
                        apiKeys = apiKeys,
                        enabled = canEditConfig,
                        newApiKeyInput = newApiKeyInput,
                        showNewApiKey = showNewApiKey,
                        keyActionNotice = keyActionNotice,
                        isCheckingQuota = isCheckingQuota,
                        quotaCheckSummary = quotaCheckSummary,
                        quotaReportsByFingerprint = quotaReportsByFingerprint,
                        onNewApiKeyInputChange = {
                            newApiKeyInput = it
                            keyActionNotice = null
                        },
                        onToggleShowNewApiKey = { showNewApiKey = !showNewApiKey },
                        onAddApiKey = {
                            if (!canEditConfig) return@GeminiApiKeysSection
                            val added = SettingsRepository.addGeminiApiKey(newApiKeyInput)
                            if (added) {
                                newApiKeyInput = ""
                                keyActionNotice = "Đã thêm API Key vào danh sách."
                            } else {
                                keyActionNotice = "Key đã tồn tại hoặc không hợp lệ."
                            }
                        },
                        onCheckQuota = onCheckQuota,
                        onOpenAiStudioRateLimits = onOpenAiStudioRateLimits
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ExposedDropdownMenuBox(
                            expanded = effectiveGeminiModelMenuExpanded,
                            onExpandedChange = {
                                if (canEditConfig) geminiModelMenuExpanded = !geminiModelMenuExpanded
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            OutlinedTextField(
                                value = settings.geminiModel,
                                onValueChange = {},
                                readOnly = true,
                                enabled = canEditConfig,
                                singleLine = true,
                                label = { Text("Model Gemini") },
                                trailingIcon = {
                                    ExposedDropdownMenuDefaults.TrailingIcon(
                                        expanded = effectiveGeminiModelMenuExpanded
                                    )
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .menuAnchor(
                                        type = ExposedDropdownMenuAnchorType.PrimaryNotEditable,
                                        enabled = canEditConfig
                                    )
                            )
                            ExposedDropdownMenu(
                                expanded = effectiveGeminiModelMenuExpanded,
                                onDismissRequest = { geminiModelMenuExpanded = false }
                            ) {
                                selectableGeminiModels.forEach { modelId ->
                                    val rec = GeminiModelFetcher.recommendModel(modelId)
                                    val isNew = GeminiModelFetcher.isNewModel(modelId)
                                    val hint = GeminiModelFetcher.modelHintText(modelId)
                                    val isSelected = modelId == settings.geminiModel
                                    DropdownMenuItem(
                                        text = {
                                            Column(modifier = Modifier.fillMaxWidth()) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    Text(
                                                        text = modelId,
                                                        fontWeight = if (isSelected || rec.isRecommended) {
                                                            FontWeight.SemiBold
                                                        } else {
                                                            FontWeight.Normal
                                                        },
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        modifier = Modifier.weight(1f, fill = false)
                                                    )
                                                    if (isNew) {
                                                        NewModelBadge()
                                                    }
                                                    ModelRecommendationBadge(rec)
                                                }
                                                Text(
                                                    text = hint,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = Color.Gray
                                                )
                                            }
                                        },
                                        onClick = {
                                            if (canEditConfig) {
                                                SettingsRepository.update { it.copy(geminiModel = modelId) }
                                            }
                                            geminiModelMenuExpanded = false
                                        }
                                    )
                                }
                            }
                        }

                        Spacer(modifier = Modifier.width(8.dp))

                        OutlinedButton(
                            enabled = canEditConfig && !isFetchingGeminiModels && apiKeys.isNotEmpty(),
                            onClick = onFetchGeminiModels
                        ) {
                            Text(if (isFetchingGeminiModels) "..." else "Tải mới")
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (GeminiModelFetcher.isNewModel(settings.geminiModel)) {
                            NewModelBadge()
                        }
                        ModelRecommendationBadge(selectedModelRec)
                        Text(
                            text = GeminiModelFetcher.modelHintText(settings.geminiModel),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.DarkGray,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    if (
                        !selectedModelRec.isRecommended &&
                        suggestedBestModel != null &&
                        suggestedBestModel != settings.geminiModel
                    ) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "💡 Gợi ý tối ưu cho phụ đề phim: chọn $suggestedBestModel (chạm để áp dụng)",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (canEditConfig) Color(0xFF1565C0) else Color.Gray,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = canEditConfig) {
                                    SettingsRepository.update { it.copy(geminiModel = suggestedBestModel) }
                                }
                                .padding(vertical = 2.dp)
                        )
                    }

                    if (geminiModelStatus != null) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = geminiModelStatus,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (geminiModelStatus.startsWith("Lỗi")) Color(0xFFD32F2F) else Color.Gray,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    }
                }
            }
        }
    }
}

@Composable
private fun GeminiKeyItemCard(
    index: Int,
    maskedKey: String,
    isPrimary: Boolean,
    enabled: Boolean,
    usedToday: Int,
    report: GeminiKeyQuotaReport?,
    onSetPrimary: () -> Unit,
    onRemove: () -> Unit
) {
    val borderColor = when (report?.status) {
        GeminiKeyProbeStatus.AVAILABLE -> Color(0xFF81C784)
        GeminiKeyProbeStatus.RATE_LIMITED -> Color(0xFFFFB74D)
        GeminiKeyProbeStatus.INVALID_KEY, GeminiKeyProbeStatus.ERROR -> Color(0xFFE57373)
        GeminiKeyProbeStatus.MODEL_NOT_FOUND -> Color(0xFFFFCC80)
        null -> Color(0xFFE0E0E0)
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Color(0xFFFAFAFA),
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = "#${index + 1} · $maskedKey",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (isPrimary) {
                        Box(
                            modifier = Modifier
                                .background(Color(0xFFE3F2FD), shape = RoundedCornerShape(6.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = "Chính",
                                color = Color(0xFF0D47A1),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(0.dp)) {
                    if (!isPrimary) {
                        TextButton(
                            enabled = enabled,
                            onClick = onSetPrimary,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.heightIn(min = 40.dp)
                        ) {
                            Text(text = "Đặt chính", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                    TextButton(
                        enabled = enabled,
                        onClick = onRemove,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 40.dp)
                    ) {
                        Text(
                            text = "Xóa",
                            color = if (enabled) Color(0xFFD32F2F) else Color.Gray,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            Text(
                text = "Đã dùng hôm nay: $usedToday lượt · Tự dừng/chuyển key khi 429",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF616161)
            )

            if (report != null) {
                val (badgeText, badgeBg, badgeFg) = when (report.status) {
                    GeminiKeyProbeStatus.AVAILABLE -> Triple(
                        "✓ Còn hạn mức · ${report.latencyMs}ms",
                        Color(0xFFE8F5E9),
                        Color(0xFF1B5E20)
                    )
                    GeminiKeyProbeStatus.RATE_LIMITED -> Triple(
                        "⏳ Hết hạn mức (429)",
                        Color(0xFFFFF3E0),
                        Color(0xFFE65100)
                    )
                    GeminiKeyProbeStatus.INVALID_KEY -> Triple(
                        "✗ Key lỗi",
                        Color(0xFFFFEBEE),
                        Color(0xFFC62828)
                    )
                    GeminiKeyProbeStatus.MODEL_NOT_FOUND -> Triple(
                        "⚠ Model 404",
                        Color(0xFFFFF3E0),
                        Color(0xFFE65100)
                    )
                    GeminiKeyProbeStatus.ERROR -> Triple(
                        "⚠ Lỗi",
                        Color(0xFFFFEBEE),
                        Color(0xFFC62828)
                    )
                }
                Column(
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(
                        modifier = Modifier
                            .background(badgeBg, shape = RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = badgeText,
                            color = badgeFg,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                    Text(
                        text = report.detailMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = badgeFg,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }
}

@Composable
private fun NewModelBadge() {
    Box(
        modifier = Modifier
            .background(Color(0xFFFBE9E7), shape = RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text = "NEW",
            color = Color(0xFFD84315),
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}

@Composable
private fun ModelRecommendationBadge(rec: GeminiModelRecommendation) {
    val (bgColor, textColor) = when (rec) {
        GeminiModelRecommendation.BEST_FOR_SUBTITLES -> Color(0xFFE8F5E9) to Color(0xFF1B5E20)
        GeminiModelRecommendation.BALANCED -> Color(0xFFE3F2FD) to Color(0xFF0D47A1)
        GeminiModelRecommendation.HIGH_ACCURACY -> Color(0xFFFFF3E0) to Color(0xFFE65100)
        GeminiModelRecommendation.PREVIEW -> Color(0xFFF3E5F5) to Color(0xFF6A1B9A)
        GeminiModelRecommendation.LEGACY -> Color(0xFFEEEEEE) to Color(0xFF616161)
    }
    Box(
        modifier = Modifier
            .background(bgColor, shape = RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text = if (rec.isRecommended) "⭐ ${rec.badge}" else rec.badge,
            color = textColor,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
private fun GeminiApiKeysSection(
    settings: SubtitleSettings,
    apiKeys: List<String>,
    enabled: Boolean,
    newApiKeyInput: String,
    showNewApiKey: Boolean,
    keyActionNotice: String?,
    isCheckingQuota: Boolean,
    quotaCheckSummary: String?,
    quotaReportsByFingerprint: Map<String, GeminiKeyQuotaReport>,
    onNewApiKeyInputChange: (String) -> Unit,
    onToggleShowNewApiKey: () -> Unit,
    onAddApiKey: () -> Unit,
    onCheckQuota: () -> Unit,
    onOpenAiStudioRateLimits: () -> Unit
) {
    Text(
        text = "Danh sách Gemini API Key (${apiKeys.size} key · Tự chuyển key khi 429)",
        style = MaterialTheme.typography.labelMedium,
        color = Color.Gray,
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(modifier = Modifier.height(6.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        OutlinedTextField(
            value = newApiKeyInput,
            onValueChange = onNewApiKeyInputChange,
            enabled = enabled,
            label = { Text("Thêm Gemini API Key") },
            placeholder = { Text("Dán 1 hoặc nhiều key (mỗi dòng 1 key)") },
            maxLines = 2,
            visualTransformation = if (showNewApiKey) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            trailingIcon = {
                TextButton(enabled = enabled, onClick = onToggleShowNewApiKey) {
                    Text(if (showNewApiKey) "Ẩn" else "Hiện")
                }
            },
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(8.dp))
        OutlinedButton(
            enabled = enabled && newApiKeyInput.isNotBlank(),
            onClick = onAddApiKey
        ) {
            Text("Thêm")
        }
    }

    if (keyActionNotice != null) {
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = keyActionNotice,
            style = MaterialTheme.typography.bodySmall,
            color = Color.Gray,
            modifier = Modifier.fillMaxWidth()
        )
    }

    Spacer(modifier = Modifier.height(4.dp))
    Text(
        text = "Mẹo: Dùng key từ các Google Cloud Project khác nhau để tăng hạn mức thực tế.",
        style = MaterialTheme.typography.bodySmall,
        color = Color.Gray,
        modifier = Modifier.fillMaxWidth()
    )

    Spacer(modifier = Modifier.height(8.dp))

    if (apiKeys.isEmpty()) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = Color(0xFFFFF8E1),
            border = BorderStroke(1.dp, Color(0xFFFFE082)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = "Chưa có API Key nào. Hãy thêm ít nhất 1 key để dùng Gemini Cloud / Live Translate.",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF6D4C41),
                modifier = Modifier.padding(10.dp)
            )
        }
    } else {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            apiKeys.forEachIndexed { index, key ->
                val fp = SettingsRepository.keyFingerprint(key)
                GeminiKeyItemCard(
                    index = index,
                    maskedKey = SettingsRepository.maskApiKey(key),
                    isPrimary = index == 0,
                    enabled = enabled,
                    usedToday = settings.callsTodayForKey(key),
                    report = quotaReportsByFingerprint[fp],
                    onSetPrimary = { SettingsRepository.setPrimaryGeminiApiKey(key) },
                    onRemove = { SettingsRepository.removeGeminiApiKey(key) }
                )
            }
        }
    }

    Spacer(modifier = Modifier.height(10.dp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Button(
            enabled = enabled && !isCheckingQuota && apiKeys.isNotEmpty(),
            onClick = onCheckQuota,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            modifier = Modifier.weight(1f)
        ) {
            Text(
                text = if (isCheckingQuota) "Đang kiểm tra..." else "Kiểm tra hạn mức",
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        OutlinedButton(
            onClick = onOpenAiStudioRateLimits,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
        ) {
            Text("AI Studio ↗", fontSize = 12.sp, maxLines = 1)
        }
    }

    if (quotaCheckSummary != null) {
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = quotaCheckSummary,
            style = MaterialTheme.typography.bodySmall,
            color = if (quotaCheckSummary.startsWith("Lỗi")) Color(0xFFD32F2F) else Color(0xFF37474F),
            modifier = Modifier.fillMaxWidth()
        )
    }
}
