package com.example.aitranslator.ui

import android.Manifest
import android.content.ActivityNotFoundException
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

    companion object {
        private const val KEY_LAST_REQUESTED_PERMISSION = "last_requested_runtime_permission"
        private const val KEY_PERMISSION_NOTICE = "permission_notice"
        private const val KEY_PERMISSION_NOTICE_REASON = "permission_notice_reason"

        private const val NOTICE_ACCESSIBILITY = "accessibility"
        private const val NOTICE_OVERLAY = "overlay"
        private const val NOTICE_AUDIO = "audio"
    }

    private val permissionNoticeState = mutableStateOf<String?>(null)
    private var permissionNoticeReason: String? = null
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
                showPermissionNotice(
                    "Cần cấp quyền Micro (RECORD_AUDIO) để thu âm thanh nội bộ hệ thống trong chế độ ${mode.displayName}.",
                    reason = NOTICE_AUDIO
                )
                return@registerForActivityResult
            }
        }
        clearPermissionNotice()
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
            if (SubtitleOverlayService.isRunning.value) {
                return@registerForActivityResult
            }
            if (!Settings.canDrawOverlays(this)) {
                showPermissionNotice(
                    "Cần cấp quyền \"Xuất hiện trên cùng\" để hiển thị phụ đề nổi.",
                    reason = NOTICE_OVERLAY
                )
                return@registerForActivityResult
            }
            val currentSettings = SettingsRepository.settings.value
            val mode = currentSettings.translationMode
            if (mode == TranslationMode.LIVE_CAPTION) {
                return@registerForActivityResult
            }
            if (!validateModePrerequisites(mode)) {
                return@registerForActivityResult
            }
            val serviceIntent = Intent(this, SubtitleOverlayService::class.java).apply {
                putExtra("resultCode", result.resultCode)
                putExtra("data", result.data)
                putExtra("source_language", currentSettings.sourceLanguageCode)
                putExtra("selected_model", currentSettings.sourceLanguage.voskModelDir)
                putExtra("mode", mode.code)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            lastRequestedRuntimePermission = savedInstanceState.getString(KEY_LAST_REQUESTED_PERMISSION)
            permissionNoticeState.value = savedInstanceState.getString(KEY_PERMISSION_NOTICE)
            permissionNoticeReason = savedInstanceState.getString(KEY_PERMISSION_NOTICE_REASON)
        }
        SettingsRepository.init(applicationContext)
        if (!SubtitleOverlayService.isRunning.value) {
            LiveCaptionSystemController.restorePendingSessionIfAny(this)
        }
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
                    onDismissPermissionNotice = { clearPermissionNotice() },
                    onStartTranslation = { mode -> startTranslation(mode) },
                    onStopTranslation = { stopTranslation() },
                    onUnlockTouch = { unlockOverlayTouch() },
                    onOpenOverlayPermission = { openOverlayPermissionSettings() },
                    onOpenAccessibilitySettings = { openAccessibilitySettings() },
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_LAST_REQUESTED_PERMISSION, lastRequestedRuntimePermission)
        outState.putString(KEY_PERMISSION_NOTICE, permissionNoticeState.value)
        outState.putString(KEY_PERMISSION_NOTICE_REASON, permissionNoticeReason)
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
        val status = permissionStatusState.value
        val shouldClearNotice = when (permissionNoticeReason) {
            NOTICE_ACCESSIBILITY -> status.accessibilityGranted || status.writeSecureSettingsGranted
            NOTICE_OVERLAY -> status.overlayGranted
            NOTICE_AUDIO -> status.audioGranted
            else -> false
        }
        if (shouldClearNotice) {
            clearPermissionNotice()
        }
    }

    private fun showPermissionNotice(message: String, reason: String? = null) {
        permissionNoticeState.value = message
        permissionNoticeReason = reason
    }

    private fun clearPermissionNotice() {
        permissionNoticeState.value = null
        permissionNoticeReason = null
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
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            showPermissionNotice(
                "Không mở được màn hình cấp quyền \"Xuất hiện trên cùng\". Hãy mở Cài đặt hệ thống để cấp thủ công.",
                reason = NOTICE_OVERLAY
            )
        }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            showPermissionNotice(
                "Không mở được màn hình Hỗ trợ tiếp cận (Accessibility). Hãy mở Cài đặt hệ thống để bật thủ công.",
                reason = NOTICE_ACCESSIBILITY
            )
        }
    }

    private fun openAppSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            "package:$packageName".toUri()
        )
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            showPermissionNotice(
                "Không mở được màn hình Thông tin ứng dụng. Hãy mở Cài đặt hệ thống để kiểm tra quyền thủ công."
            )
        }
    }

    private fun stopTranslation() {
        stopService(Intent(this, SubtitleOverlayService::class.java))
    }

    private fun unlockOverlayTouch() {
        if (SubtitleOverlayService.isRunning.value && SubtitleOverlayService.isTouchLocked.value) {
            val intent = Intent(this, SubtitleOverlayService::class.java).apply {
                action = SubtitleOverlayService.ACTION_TOGGLE_TOUCH_LOCK
            }
            startService(intent)
        }
    }

    private fun validateModePrerequisites(mode: TranslationMode): Boolean {
        if (mode == TranslationMode.AUDIO && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            showPermissionNotice("Chế độ Audio thu âm nội bộ yêu cầu Android 10 trở lên.")
            return false
        }
        if (mode == TranslationMode.LIVE_TRANSLATE) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                showPermissionNotice("Chế độ Live Translate thu âm nội bộ yêu cầu Android 10 trở lên.")
                return false
            }
            if (SettingsRepository.settings.value.effectiveGeminiApiKeys.isEmpty()) {
                showPermissionNotice(
                    "Chế độ Live Translate cần ít nhất 1 Gemini API Key.\n\nHãy mở tab Phim & AI để thêm API Key rồi thử lại."
                )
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
        if (SubtitleOverlayService.isRunning.value) {
            return
        }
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
                showPermissionNotice(
                    "Chưa bật quyền Accessibility cho Live Caption.\n\nBạn có thể bật thủ công trong Cài đặt → Hỗ trợ tiếp cận, hoặc cấp WRITE_SECURE_SETTINGS một lần qua ADB (xem tab Quyền) để ứng dụng tự bật các tính năng còn thiếu và khôi phục cài đặt khi dừng dịch.",
                    reason = NOTICE_ACCESSIBILITY
                )
                openAccessibilitySettings()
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
