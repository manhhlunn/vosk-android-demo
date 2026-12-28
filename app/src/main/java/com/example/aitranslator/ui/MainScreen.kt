package com.example.aitranslator.ui

import android.content.Intent
import android.os.Process
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import com.example.aitranslator.overlay.SubtitleOverlayService
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.TranslationMode
import com.example.aitranslator.translation.GeminiKeyProbeStatus
import com.example.aitranslator.translation.GeminiKeyQuotaReport
import com.example.aitranslator.translation.GeminiModelFetcher
import com.example.aitranslator.translation.GeminiQuotaChecker
import com.example.aitranslator.translation.LiteRtLmEngineAdapter
import com.example.aitranslator.translation.LocalLlmModelCatalog
import com.example.aitranslator.translation.LocalLlmRefiner
import com.example.aitranslator.translation.LocalModelManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MainScreen(
    permissionNotice: String?,
    permissionStatus: AppPermissionStatus,
    onDismissPermissionNotice: () -> Unit,
    onStartTranslation: (TranslationMode) -> Unit,
    onStopTranslation: () -> Unit,
    onUnlockTouch: () -> Unit,
    onOpenOverlayPermission: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestAudioPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val settings by SettingsRepository.settings.collectAsState()
    val isServiceRunning by SubtitleOverlayService.isRunning.collectAsState()
    val activeServiceMode by SubtitleOverlayService.activeMode.collectAsState()
    val isTouchLocked by SubtitleOverlayService.isTouchLocked.collectAsState()
    val is64Bit = remember { Process.is64Bit() }

    val availableVoskModels = remember {
        try {
            context.assets.list("")?.filter { it.startsWith("model-") }?.toSet() ?: setOf("model-en")
        } catch (_: Exception) {
            setOf("model-en")
        }
    }

    var selectedTab by rememberSaveable { mutableStateOf(AppTab.TRANSLATE) }
    var isFetchingGeminiModels by remember { mutableStateOf(false) }
    var geminiModelStatus by remember { mutableStateOf<String?>(null) }
    var isCheckingQuota by remember { mutableStateOf(false) }
    var quotaReportsByFingerprint by remember { mutableStateOf<Map<String, GeminiKeyQuotaReport>>(emptyMap()) }
    var quotaCheckSummary by remember { mutableStateOf<String?>(null) }

    val localModelManager = remember(context) { LocalModelManager.getInstance(context) }
    val localDownloadState by localModelManager.downloadState.collectAsState()
    val localModelInventoryVersion by localModelManager.inventoryVersion.collectAsState()
    val localManagerNotice by localModelManager.lastNotice.collectAsState()
    var isStartingTranslation by remember { mutableStateOf(false) }
    var isTestingLocalModel by remember { mutableStateOf(false) }
    var localTestStatus by remember { mutableStateOf<String?>(null) }
    var sampleTestJob by remember { mutableStateOf<Job?>(null) }
    var fetchModelsJob by remember { mutableStateOf<Job?>(null) }
    var quotaCheckJob by remember { mutableStateOf<Job?>(null) }

    val importLocalModelLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null && !SubtitleOverlayService.isRunning.value) {
            localTestStatus = null
            localModelManager.startImportCustomModel(uri) { imported ->
                if (!SubtitleOverlayService.isRunning.value) {
                    SettingsRepository.update {
                        it.copy(
                            localLlmModelId = LocalLlmModelCatalog.CUSTOM_MODEL_ID,
                            localLlmCustomModelPath = imported.absolutePath
                        )
                    }
                }
            }
        }
    }

    LaunchedEffect(isServiceRunning) {
        if (isServiceRunning) {
            isStartingTranslation = false
            sampleTestJob?.cancel()
            sampleTestJob = null
            if (localTestStatus?.startsWith("⏳") == true) localTestStatus = null
            fetchModelsJob?.cancel()
            fetchModelsJob = null
            if (geminiModelStatus?.startsWith("Đang") == true) geminiModelStatus = null
            quotaCheckJob?.cancel()
            quotaCheckJob = null
            if (quotaCheckSummary?.startsWith("Đang") == true) quotaCheckSummary = null
            localModelManager.cancelActiveDownload()
        }
    }

    val activeLocalModelFile = remember(
        localModelInventoryVersion,
        settings.localLlmModelId,
        settings.localLlmCustomModelPath
    ) {
        localModelManager.resolveActiveModelFile(settings)
    }
    val activeLocalModelLabel = remember(
        settings.localLlmModelId,
        settings.localLlmCustomModelPath
    ) {
        localModelManager.resolveActiveModelLabel(settings)
    }

    val missingRequiredPermissions = permissionStatus.missingRequiredFor(settings.translationMode)

    val currentKeyFingerprints = settings.effectiveGeminiApiKeys
        .map { SettingsRepository.keyFingerprint(it) }
        .toSet()
    val visibleQuotaReports = quotaReportsByFingerprint.filterValues {
        it.modelId == settings.geminiModel && it.keyFingerprint in currentKeyFingerprints
    }

    LaunchedEffect(selectedTab) {
        SettingsRepository.refreshQuotaDateIfNeeded()
    }
    LaunchedEffect(settings.geminiModel, currentKeyFingerprints) {
        quotaCheckSummary = null
    }

    BackHandler(enabled = selectedTab != AppTab.TRANSLATE) {
        selectedTab = AppTab.TRANSLATE
    }

    if (permissionNotice != null) {
        AlertDialog(
            onDismissRequest = onDismissPermissionNotice,
            title = { Text("Thiếu quyền cần thiết") },
            text = { Text(permissionNotice) },
            confirmButton = {
                TextButton(onClick = onDismissPermissionNotice) {
                    Text("Đã hiểu")
                }
            }
        )
    }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Text(
                            text = selectedTab.topBarTitle,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    actions = {
                        if (isServiceRunning) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(end = 4.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .background(Color(0xFFE8F5E9), shape = RoundedCornerShape(8.dp))
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        text = "● ${activeServiceMode.displayName}",
                                        color = Color(0xFF1B5E20),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1
                                    )
                                }
                                if (isTouchLocked) {
                                    TextButton(onClick = onUnlockTouch) {
                                        Text(
                                            text = "Mở khóa",
                                            color = Color(0xFFE65100),
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                                TextButton(onClick = onStopTranslation) {
                                    Text(
                                        text = "Dừng",
                                        color = Color(0xFFD32F2F),
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }
                    }
                )
                HorizontalDivider()
            }
        },
        bottomBar = {
            NavigationBar {
                AppTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = selectedTab == tab,
                        onClick = { selectedTab = tab },
                        icon = {
                            if (tab == AppTab.PERMISSIONS) {
                                BadgedBox(
                                    badge = {
                                        if (missingRequiredPermissions.isNotEmpty()) {
                                            Badge {
                                                Text("${missingRequiredPermissions.size}")
                                            }
                                        }
                                    }
                                ) {
                                    Icon(
                                        painter = painterResource(tab.iconRes),
                                        contentDescription = tab.label
                                    )
                                }
                            } else {
                                Icon(
                                    painter = painterResource(tab.iconRes),
                                    contentDescription = tab.label
                                )
                            }
                        },
                        label = {
                            Text(
                                text = tab.label,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding()
        ) {
            when (selectedTab) {
                AppTab.TRANSLATE -> TranslateTab(
                    settings = settings,
                    availableVoskModels = availableVoskModels,
                    isServiceRunning = isServiceRunning,
                    isTouchLocked = isTouchLocked,
                    isStartingTranslation = isStartingTranslation,
                    activeServiceMode = activeServiceMode,
                    isLocalModelReady = activeLocalModelFile != null,
                    localModelLabel = activeLocalModelLabel,
                    missingPermissions = missingRequiredPermissions,
                    onStartTranslation = { _ ->
                        if (isServiceRunning || isStartingTranslation) return@TranslateTab
                        fetchModelsJob?.cancel()
                        fetchModelsJob = null
                        if (geminiModelStatus?.startsWith("Đang") == true) geminiModelStatus = null
                        quotaCheckJob?.cancel()
                        quotaCheckJob = null
                        if (quotaCheckSummary?.startsWith("Đang") == true) quotaCheckSummary = null
                        localModelManager.cancelActiveDownload()
                        val runningTest = sampleTestJob
                        if (runningTest != null && runningTest.isActive) {
                            isStartingTranslation = true
                            coroutineScope.launch {
                                try {
                                    runningTest.cancelAndJoin()
                                    sampleTestJob = null
                                    if (localTestStatus?.startsWith("⏳") == true) {
                                        localTestStatus = null
                                    }
                                    if (!SubtitleOverlayService.isRunning.value) {
                                        onStartTranslation(SettingsRepository.settings.value.translationMode)
                                    }
                                } finally {
                                    isStartingTranslation = false
                                }
                            }
                        } else {
                            sampleTestJob = null
                            onStartTranslation(SettingsRepository.settings.value.translationMode)
                        }
                    },
                    onStopTranslation = onStopTranslation,
                    onUnlockTouch = onUnlockTouch,
                    onNavigateToTab = { target -> selectedTab = target }
                )

                AppTab.AI_MOVIE -> AiMovieTab(
                    settings = settings,
                    isServiceRunning = isServiceRunning,
                    onStopTranslation = onStopTranslation,
                    isFetchingGeminiModels = isFetchingGeminiModels,
                    geminiModelStatus = geminiModelStatus,
                    isCheckingQuota = isCheckingQuota,
                    quotaReportsByFingerprint = visibleQuotaReports,
                    quotaCheckSummary = quotaCheckSummary,
                    localModelManager = localModelManager,
                    localModelInventoryVersion = localModelInventoryVersion,
                    localDownloadState = localDownloadState,
                    isTestingLocalModel = isTestingLocalModel,
                    localTestStatus = localTestStatus ?: localManagerNotice,
                    onFetchGeminiModels = {
                        val apiKeys = settings.effectiveGeminiApiKeys
                        if (isServiceRunning || isFetchingGeminiModels || apiKeys.isEmpty()) return@AiMovieTab
                        isFetchingGeminiModels = true
                        geminiModelStatus = "Đang tải danh sách model từ Gemini API..."
                        fetchModelsJob = coroutineScope.launch {
                            try {
                                val result = GeminiModelFetcher.fetchAvailableModels(apiKeys)
                                if (SubtitleOverlayService.isRunning.value) {
                                    geminiModelStatus = "Đã bỏ qua cập nhật danh sách model vì đang dịch."
                                    return@launch
                                }
                                result.onSuccess { models ->
                                    val ids = models.map { it.id }
                                    val updated = SettingsRepository.update { current ->
                                        val nextSelected = if (current.geminiModel in ids) {
                                            current.geminiModel
                                        } else {
                                            GeminiModelFetcher.pickBestSubtitleModel(ids) ?: ids.first()
                                        }
                                        current.copy(
                                            geminiModel = nextSelected,
                                            cachedGeminiModels = ids
                                        )
                                    }
                                    val newCount = ids.count { GeminiModelFetcher.isNewModel(it) }
                                    val newSuffix = if (newCount > 0) " · $newCount model NEW" else ""
                                    geminiModelStatus = "Đã tải ${ids.size} model$newSuffix (đang chọn: ${updated.geminiModel})"
                                }.onFailure { err ->
                                    geminiModelStatus = "Lỗi tải model: ${err.message}"
                                }
                            } catch (e: CancellationException) {
                                if (geminiModelStatus?.startsWith("Đang") == true) {
                                    geminiModelStatus = null
                                }
                                throw e
                            } finally {
                                isFetchingGeminiModels = false
                                fetchModelsJob = null
                            }
                        }
                    },
                    onCheckQuota = {
                        val apiKeys = settings.effectiveGeminiApiKeys
                        if (isServiceRunning || isCheckingQuota || apiKeys.isEmpty()) return@AiMovieTab
                        val modelId = settings.geminiModel
                        isCheckingQuota = true
                        quotaCheckSummary = "Đang kiểm tra ${apiKeys.size} API Key với $modelId..."
                        quotaCheckJob = coroutineScope.launch {
                            try {
                                val reports = GeminiQuotaChecker.checkAllKeys(apiKeys, modelId)
                                if (SubtitleOverlayService.isRunning.value) {
                                    if (quotaCheckSummary?.startsWith("Đang") == true) {
                                        quotaCheckSummary = null
                                    }
                                    return@launch
                                }
                                quotaReportsByFingerprint = reports.associateBy { it.keyFingerprint }
                                val okCount = reports.count { it.status == GeminiKeyProbeStatus.AVAILABLE }
                                val latest = SettingsRepository.settings.value
                                val usageText = if (latest.aiDailyLimit > 0) {
                                    "Tổng hạn mức app còn ${latest.totalAiRemainingToday}/${latest.totalAiDailyCapacity} lượt."
                                } else {
                                    "Đã dùng hôm nay: ${latest.aiCallsToday} lượt (tự đổi key khi 429)."
                                }
                                quotaCheckSummary =
                                    "Đã kiểm tra ${reports.size} key ($modelId): $okCount/${reports.size} sẵn sàng · $usageText"
                            } catch (e: CancellationException) {
                                if (quotaCheckSummary?.startsWith("Đang") == true) {
                                    quotaCheckSummary = null
                                }
                                throw e
                            } finally {
                                isCheckingQuota = false
                                quotaCheckJob = null
                            }
                        }
                    },
                    onOpenAiStudioRateLimits = {
                        try {
                            val intent = Intent(
                                Intent.ACTION_VIEW,
                                GeminiQuotaChecker.AI_STUDIO_RATE_LIMITS_URL.toUri()
                            )
                            context.startActivity(intent)
                        } catch (_: Exception) {
                            quotaCheckSummary = "Lỗi: Không mở được trình duyệt tới AI Studio."
                        }
                    },
                    onDownloadLocalPreset = { preset ->
                        if (isServiceRunning || isTestingLocalModel) return@AiMovieTab
                        localTestStatus = null
                        localModelManager.startDownloadPreset(preset)
                    },
                    onCancelLocalDownload = {
                        localModelManager.cancelActiveDownload()
                    },
                    onImportLocalModel = {
                        if (isServiceRunning || isTestingLocalModel) return@AiMovieTab
                        localTestStatus = null
                        importLocalModelLauncher.launch(arrayOf("*/*"))
                    },
                    onDeleteActiveLocalModel = {
                        if (isServiceRunning || isTestingLocalModel) return@AiMovieTab
                        localTestStatus = null
                        localModelManager.clearNotice()
                        val deleted = if (settings.localLlmModelId == LocalLlmModelCatalog.CUSTOM_MODEL_ID) {
                            localModelManager.deleteCustomModel(settings.localLlmCustomModelPath).also { ok ->
                                if (ok) {
                                    SettingsRepository.update {
                                        it.copy(
                                            localLlmModelId = LocalLlmModelCatalog.DEFAULT_MODEL_ID,
                                            localLlmCustomModelPath = ""
                                        )
                                    }
                                }
                            }
                        } else {
                            LocalLlmModelCatalog.findById(settings.localLlmModelId)?.let { preset ->
                                localModelManager.deletePreset(preset)
                            } ?: false
                        }
                        localModelManager.clearError()
                        localTestStatus = if (deleted) {
                            "Đã xóa file model local."
                        } else {
                            "⚠️ Không thể xóa file model local (có thể đang được sử dụng)."
                        }
                    },
                    onTestLocalModel = {
                        if (isTestingLocalModel || isServiceRunning) return@AiMovieTab
                        isTestingLocalModel = true
                        localModelManager.clearNotice()
                        localTestStatus = "⏳ Đang nạp model & chạy dịch thử (lần đầu mất vài giây)..."
                        sampleTestJob = coroutineScope.launch {
                            try {
                                val samplePair = when (settings.sourceLanguage) {
                                    SourceLanguage.ENGLISH ->
                                        "We need to get out of here before they find us!" to
                                            "Chúng ta cần ra khỏi đây trước khi họ tìm thấy chúng ta!"
                                    SourceLanguage.CHINESE ->
                                        "我们得在他们发现之前离开这里！" to
                                            "Chúng ta phải rời khỏi đây trước khi họ phát hiện!"
                                    SourceLanguage.JAPANESE ->
                                        "見つかる前にここから逃げないと！" to
                                            "Phải chạy khỏi đây trước khi bị phát hiện!"
                                }
                                val result = withContext(Dispatchers.IO) {
                                    val adapter = LiteRtLmEngineAdapter(context)
                                    val refiner = LocalLlmRefiner(
                                        engineAdapter = adapter,
                                        activeModelPathProvider = {
                                            localModelManager.resolveActiveModelFile(SettingsRepository.settings.value)?.absolutePath
                                        },
                                        activeModelLabelProvider = {
                                            localModelManager.resolveActiveModelLabel(SettingsRepository.settings.value)
                                        }
                                    )
                                    try {
                                        refiner.testTranslateSample(
                                            sourceText = samplePair.first,
                                            draftVietnamese = samplePair.second,
                                            sourceLanguage = settings.sourceLanguage
                                        )
                                    } finally {
                                        try {
                                            withContext(NonCancellable) {
                                                refiner.unload()
                                            }
                                        } finally {
                                            refiner.close()
                                        }
                                    }
                                }
                                result.onSuccess { r ->
                                    localTestStatus =
                                        "✓ \"${r.translatedText}\" · ${r.latencyMs}ms · ${r.backendName}"
                                }.onFailure { err ->
                                    localTestStatus = "Lỗi thử AI Local: ${err.message ?: "Không xác định"}"
                                }
                            } catch (e: CancellationException) {
                                if (localTestStatus?.startsWith("⏳") == true) {
                                    localTestStatus = null
                                }
                                throw e
                            } finally {
                                isTestingLocalModel = false
                                sampleTestJob = null
                            }
                        }
                    }
                )

                AppTab.SUBTITLE -> SubtitleStyleTab(
                    settings = settings,
                    isServiceRunning = isServiceRunning,
                    hasReadyLocalModel = activeLocalModelFile != null,
                    is64Bit = is64Bit
                )

                AppTab.PERMISSIONS -> PermissionsTab(
                    currentMode = settings.translationMode,
                    permissionStatus = permissionStatus,
                    availableVoskModels = availableVoskModels,
                    onOpenOverlayPermission = onOpenOverlayPermission,
                    onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                    onRequestAudioPermission = onRequestAudioPermission,
                    onRequestNotificationPermission = onRequestNotificationPermission
                )
            }
        }
    }
}
