package com.example.aitranslator.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat
import com.example.aitranslator.livecaption.LiveCaptionAccessibilityService
import com.example.aitranslator.livecaption.LiveCaptionSystemController
import com.example.aitranslator.settings.TranslationMode

internal enum class AppPermissionType(
    val label: String,
    val modeUsageHint: String
) {
    OVERLAY(
        label = "Xuất hiện trên cùng",
        modeUsageHint = "Bắt buộc cho mọi chế độ để hiển thị phụ đề nổi"
    ),
    ACCESSIBILITY(
        label = "Accessibility",
        modeUsageHint = "Bắt buộc cho chế độ Live Caption để đọc phụ đề hệ thống"
    ),
    AUDIO(
        label = "Micro (Audio)",
        modeUsageHint = "Bắt buộc cho chế độ Audio & Live Translate để thu âm thanh nội bộ"
    ),
    NOTIFICATION(
        label = "Thông báo",
        modeUsageHint = "Hiển thị thông báo điều khiển nhanh (Android 13+)"
    )
}

data class AppPermissionStatus(
    val overlayGranted: Boolean = false,
    val accessibilityGranted: Boolean = false,
    val audioGranted: Boolean = false,
    val notificationGranted: Boolean = true,
    val writeSecureSettingsGranted: Boolean = false
) {
    internal fun isGranted(type: AppPermissionType): Boolean = when (type) {
        AppPermissionType.OVERLAY -> overlayGranted
        AppPermissionType.ACCESSIBILITY -> accessibilityGranted
        AppPermissionType.AUDIO -> audioGranted
        AppPermissionType.NOTIFICATION -> notificationGranted
    }

    internal fun requiredFor(mode: TranslationMode): List<AppPermissionType> = when (mode) {
        TranslationMode.AUDIO,
        TranslationMode.LIVE_TRANSLATE -> listOf(
            AppPermissionType.OVERLAY,
            AppPermissionType.AUDIO,
            AppPermissionType.NOTIFICATION
        )
        TranslationMode.OCR -> listOf(
            AppPermissionType.OVERLAY,
            AppPermissionType.NOTIFICATION
        )
        TranslationMode.LIVE_CAPTION -> listOf(
            AppPermissionType.OVERLAY,
            AppPermissionType.ACCESSIBILITY,
            AppPermissionType.NOTIFICATION
        )
    }

    internal fun missingRequiredFor(mode: TranslationMode): List<AppPermissionType> =
        requiredFor(mode).filterNot { type ->
            isGranted(type) || (type == AppPermissionType.ACCESSIBILITY && writeSecureSettingsGranted)
        }
}

internal object PermissionStatusChecker {

    fun check(context: Context): AppPermissionStatus {
        val overlay = Settings.canDrawOverlays(context)
        val accessibility = isAccessibilityServiceEnabled(context)
        val audio = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        return AppPermissionStatus(
            overlayGranted = overlay,
            accessibilityGranted = accessibility,
            audioGranted = audio,
            notificationGranted = notification,
            writeSecureSettingsGranted = LiveCaptionSystemController.hasWriteSecureSettings(context)
        )
    }

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val expectedPackage = context.packageName
        val expectedClass = LiveCaptionAccessibilityService::class.java.name
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        val enabledServices = try {
            am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        } catch (_: Exception) {
            null
        }
        if (enabledServices != null) {
            val matched = enabledServices.any { info ->
                val si = info.resolveInfo?.serviceInfo
                si != null && si.packageName == expectedPackage && si.name == expectedClass
            }
            if (matched) return true
        }

        val masterEnabled = try {
            Settings.Secure.getInt(
                context.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0
            ) == 1
        } catch (_: Exception) {
            false
        }
        if (!masterEnabled) return false

        val enabledSetting = try {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        } catch (_: Exception) {
            null
        }
        return matchesEnabledAccessibilitySetting(
            enabledServicesSetting = enabledSetting,
            expectedPackage = expectedPackage,
            expectedClass = expectedClass,
            accessibilityMasterEnabled = masterEnabled
        )
    }

    internal fun matchesEnabledAccessibilitySetting(
        enabledServicesSetting: String?,
        expectedPackage: String,
        expectedClass: String,
        accessibilityMasterEnabled: Boolean = true
    ): Boolean {
        if (!accessibilityMasterEnabled || enabledServicesSetting.isNullOrBlank()) return false
        val shortClass = if (expectedClass.startsWith("$expectedPackage.")) {
            expectedClass.removePrefix(expectedPackage)
        } else {
            expectedClass
        }
        return enabledServicesSetting.split(':').any { rawEntry ->
            val entry = rawEntry.trim()
            if (entry.isEmpty()) return@any false
            val parsed = ComponentName.unflattenFromString(entry)
            if (parsed != null && parsed.packageName.isNotEmpty()) {
                parsed.packageName == expectedPackage && parsed.className == expectedClass
            } else {
                val parts = entry.split('/')
                if (parts.size != 2) return@any false
                val pkg = parts[0]
                val cls = parts[1]
                pkg == expectedPackage && (cls == expectedClass || cls == shortClass)
            }
        }
    }
}
