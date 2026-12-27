package com.example.aitranslator.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.aitranslator.livecaption.LiveCaptionSystemController
import com.example.aitranslator.overlay.SubtitleOverlayService
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.TranslationMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val permissionNoticeState = mutableStateOf<String?>(null)
    private val permissionStatusState = mutableStateOf(AppPermissionStatus())
    private var lastRequestedRuntimePermission: String? = null

    private val requestPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        refreshPermissionStatus()
        val mode = SettingsRepository.settings.value.translationMode
        if (mode == TranslationMode.AUDIO || mode == TranslationMode.LIVE_TRANSLATE) {
            val audioGranted = grants[Manifest.permission.RECORD_AUDIO] == true ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (!audioGranted) {
                permissionNoticeState.value =
                    "Cần cấp quyền Micro (RECORD_AUDIO) để thu âm thanh nội bộ hệ thống trong chế độ ${mode.displayName}."
                return@registerForActivityResult
            }
        }
        permissionNoticeState.value = null
        checkOverlayAndStart(mode)
    }

    private val singlePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshPermissionStatus()
        val perm = lastRequestedRuntimePermission
        lastRequestedRuntimePermission = null
        if (!granted && perm != null && !ActivityCompat.shouldShowRequestPermissionRationale(this, perm)) {
            openAppSettings()
        }
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val currentSettings = SettingsRepository.settings.value
            val serviceIntent = Intent(this, SubtitleOverlayService::class.java).apply {
                putExtra("resultCode", result.resultCode)
                putExtra("data", result.data)
                putExtra("source_language", currentSettings.sourceLanguageCode)
                putExtra("selected_model", currentSettings.sourceLanguage.voskModelDir)
                putExtra("mode", currentSettings.translationMode.code)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SettingsRepository.init(applicationContext)
        refreshPermissionStatus()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SubtitleOverlayService.isRunning.collectLatest {
                    // Đợi hệ thống cập nhật Settings.Secure sau khi tự bật/tắt Accessibility rồi làm mới UI quyền
                    delay(250L)
                    refreshPermissionStatus()
                }
            }
        }
        setContent {
            MaterialTheme {
                val permissionNotice by permissionNoticeState
                val permissionStatus by permissionStatusState
                MainScreen(
                    permissionNotice = permissionNotice,
                    permissionStatus = permissionStatus,
                    onDismissPermissionNotice = { permissionNoticeState.value = null },
                    onStartTranslation = { mode -> startTranslation(mode) },
                    onStopTranslation = { stopTranslation() },
                    onOpenOverlayPermission = { openOverlayPermissionSettings() },
                    onOpenAccessibilitySettings = {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                    onRequestAudioPermission = {
                        requestOrOpenSettings(Manifest.permission.RECORD_AUDIO)
                    },
                    onRequestNotificationPermission = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            requestOrOpenSettings(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            openAppSettings()
                        }
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
    }

    private fun refreshPermissionStatus() {
        permissionStatusState.value = PermissionStatusChecker.check(this)
    }

    private fun requestOrOpenSettings(permission: String) {
        val granted = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            openAppSettings()
        } else {
            lastRequestedRuntimePermission = permission
            singlePermissionLauncher.launch(permission)
        }
    }

    private fun openOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            "package:$packageName".toUri()
        )
        startActivity(intent)
    }

    private fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            "package:$packageName".toUri()
        )
        startActivity(intent)
    }

    private fun stopTranslation() {
        stopService(Intent(this, SubtitleOverlayService::class.java))
    }

    private fun validateModePrerequisites(mode: TranslationMode): Boolean {
        if (mode == TranslationMode.AUDIO && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            permissionNoticeState.value = "Chế độ Audio thu âm nội bộ yêu cầu Android 10 trở lên."
            return false
        }
        if (mode == TranslationMode.LIVE_TRANSLATE) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                permissionNoticeState.value = "Chế độ Live Translate thu âm nội bộ yêu cầu Android 10 trở lên."
                return false
            }
            if (SettingsRepository.settings.value.effectiveGeminiApiKeys.isEmpty()) {
                permissionNoticeState.value =
                    "Chế độ Live Translate cần ít nhất 1 Gemini API Key.\n\nHãy mở tab Phim & AI để thêm API Key rồi thử lại."
                return false
            }
        }
        return true
    }

    private fun startTranslation(mode: TranslationMode) {
        if (!validateModePrerequisites(mode)) {
            return
        }
        val missingPermissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                missingPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (mode == TranslationMode.AUDIO || mode == TranslationMode.LIVE_TRANSLATE) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                missingPermissions.add(Manifest.permission.RECORD_AUDIO)
            }
        }
        if (missingPermissions.isNotEmpty()) {
            requestPermissionsLauncher.launch(missingPermissions.toTypedArray())
            return
        }
        checkOverlayAndStart(mode)
    }

    private fun checkOverlayAndStart(mode: TranslationMode) {
        if (!Settings.canDrawOverlays(this)) {
            openOverlayPermissionSettings()
            return
        }

        val currentSettings = SettingsRepository.settings.value
        if (!validateModePrerequisites(mode)) {
            return
        }
        if (mode == TranslationMode.LIVE_CAPTION) {
            if (
                !LiveCaptionSystemController.hasWriteSecureSettings(this) &&
                !PermissionStatusChecker.isAccessibilityServiceEnabled(this)
            ) {
                permissionNoticeState.value =
                    "Chưa bật quyền Accessibility cho Live Caption.\n\nBạn có thể bật thủ công trong Cài đặt → Hỗ trợ tiếp cận, hoặc cấp WRITE_SECURE_SETTINGS 1 lần qua ADB (xem tab Quyền) để app tự động bật/tắt cả Accessibility và Live Caption của máy."
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                return
            }
            val serviceIntent = Intent(this, SubtitleOverlayService::class.java).apply {
                putExtra("mode", TranslationMode.LIVE_CAPTION.code)
                putExtra("source_language", currentSettings.sourceLanguageCode)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            return
        }

        val mpManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = mpManager.createScreenCaptureIntent()
        screenCaptureLauncher.launch(intent)
    }
}
