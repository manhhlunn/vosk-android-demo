package com.example.aitranslator.livecaption

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * Điều khiển tự động bật/tắt quyền Accessibility của app và Live Caption hệ thống (Android)
 * khi người dùng đã cấp quyền `android.permission.WRITE_SECURE_SETTINGS` 1 lần qua ADB.
 *
 * - Khi bật Live Caption: thêm `LiveCaptionAccessibilityService` vào `ENABLED_ACCESSIBILITY_SERVICES`
 *   (giữ nguyên các dịch vụ Accessibility khác), bật `ACCESSIBILITY_ENABLED = 1` và `odi_captions_enabled = 1`.
 * - Khi dừng Live Caption: tắt `odi_captions_enabled = 0`, gỡ đúng `LiveCaptionAccessibilityService`
 *   khỏi `ENABLED_ACCESSIBILITY_SERVICES` (chỉ đặt `ACCESSIBILITY_ENABLED = 0` nếu không còn dịch vụ nào khác).
 */
object LiveCaptionSystemController {
    private const val TAG = "AITranslator"
    const val SETTING_ODI_CAPTIONS_ENABLED = "odi_captions_enabled"
    const val ADB_GRANT_COMMAND =
        "adb shell pm grant com.example.aitranslator android.permission.WRITE_SECURE_SETTINGS"

    data class AutoStartResult(
        val hasWriteSecurePermission: Boolean,
        val accessibilityEnabled: Boolean,
        val deviceLiveCaptionEnabled: Boolean
    )

    fun hasWriteSecureSettings(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED

    fun isDeviceLiveCaptionEnabled(context: Context): Boolean = try {
        Settings.Secure.getInt(context.contentResolver, SETTING_ODI_CAPTIONS_ENABLED, 0) == 1
    } catch (_: Exception) {
        false
    }

    internal fun matchesComponentEntry(
        rawEntry: String,
        expectedPackage: String,
        expectedClass: String
    ): Boolean {
        val entry = rawEntry.trim()
        if (entry.isEmpty()) return false
        val shortClass = if (expectedClass.startsWith("$expectedPackage.")) {
            expectedClass.removePrefix(expectedPackage)
        } else {
            expectedClass
        }
        val parsed = ComponentName.unflattenFromString(entry)
        if (parsed != null && parsed.packageName.isNotEmpty()) {
            return parsed.packageName == expectedPackage && parsed.className == expectedClass
        }
        val parts = entry.split('/')
        if (parts.size != 2) return false
        return parts[0] == expectedPackage && (parts[1] == expectedClass || parts[1] == shortClass)
    }

    internal fun addAccessibilityComponent(
        currentSetting: String?,
        packageName: String,
        className: String
    ): String {
        val entries = currentSetting
            .orEmpty()
            .split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()

        val alreadyPresent = entries.any { matchesComponentEntry(it, packageName, className) }
        if (!alreadyPresent) {
            entries.add("$packageName/$className")
        }
        return entries.joinToString(":")
    }

    internal fun removeAccessibilityComponent(
        currentSetting: String?,
        packageName: String,
        className: String
    ): String {
        return currentSetting
            .orEmpty()
            .split(':')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !matchesComponentEntry(it, packageName, className) }
            .joinToString(":")
    }

    fun onStartLiveCaptionSession(context: Context): AutoStartResult {
        if (!hasWriteSecureSettings(context)) {
            return AutoStartResult(
                hasWriteSecurePermission = false,
                accessibilityEnabled = false,
                deviceLiveCaptionEnabled = isDeviceLiveCaptionEnabled(context)
            )
        }
        val cr = context.contentResolver
        val pkg = context.packageName
        val cls = LiveCaptionAccessibilityService::class.java.name

        var accOk = false
        var captionOk = false
        try {
            val currentServices = Settings.Secure.getString(
                cr,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
            val updatedServices = addAccessibilityComponent(currentServices, pkg, cls)
            Settings.Secure.putString(
                cr,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                updatedServices
            )
            Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
            accOk = true
            Log.i(TAG, "Auto-enabled LiveCaptionAccessibilityService via WRITE_SECURE_SETTINGS")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to auto-enable AccessibilityService: ${e.message}")
        }

        try {
            Settings.Secure.putInt(cr, SETTING_ODI_CAPTIONS_ENABLED, 1)
            captionOk = true
            Log.i(TAG, "Auto-enabled device Live Caption (odi_captions_enabled=1)")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to auto-enable device Live Caption: ${e.message}")
        }

        return AutoStartResult(
            hasWriteSecurePermission = true,
            accessibilityEnabled = accOk,
            deviceLiveCaptionEnabled = captionOk
        )
    }

    fun onStopLiveCaptionSession(context: Context): Boolean {
        if (!hasWriteSecureSettings(context)) return false
        val cr = context.contentResolver
        val pkg = context.packageName
        val cls = LiveCaptionAccessibilityService::class.java.name

        var revokedAny = false
        try {
            Settings.Secure.putInt(cr, SETTING_ODI_CAPTIONS_ENABLED, 0)
            revokedAny = true
            Log.i(TAG, "Auto-disabled device Live Caption (odi_captions_enabled=0)")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to auto-disable device Live Caption: ${e.message}")
        }

        try {
            val currentServices = Settings.Secure.getString(
                cr,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
            val updatedServices = removeAccessibilityComponent(currentServices, pkg, cls)
            Settings.Secure.putString(
                cr,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                updatedServices
            )
            if (updatedServices.isEmpty()) {
                Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            }
            revokedAny = true
            Log.i(TAG, "Auto-revoked LiveCaptionAccessibilityService via WRITE_SECURE_SETTINGS")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to auto-revoke AccessibilityService: ${e.message}")
        }

        return revokedAny
    }
}
