package com.example.aitranslator.ui

import com.example.aitranslator.livecaption.LiveCaptionSystemController
import com.example.aitranslator.settings.TranslationMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionStatusCheckerTest {

    @Test
    fun `matchesEnabledAccessibilitySetting matches full and short component names`() {
        val pkg = "com.example.aitranslator"
        val fullClass = "com.example.aitranslator.livecaption.LiveCaptionAccessibilityService"

        assertTrue(
            PermissionStatusChecker.matchesEnabledAccessibilitySetting(
                "com.other.app/.Svc:$pkg/$fullClass",
                pkg,
                fullClass
            )
        )
        assertTrue(
            PermissionStatusChecker.matchesEnabledAccessibilitySetting(
                "$pkg/.livecaption.LiveCaptionAccessibilityService",
                pkg,
                fullClass
            )
        )
        assertFalse(
            PermissionStatusChecker.matchesEnabledAccessibilitySetting(
                "com.other.app/.OtherService",
                pkg,
                fullClass
            )
        )
        assertFalse(
            PermissionStatusChecker.matchesEnabledAccessibilitySetting(
                "",
                pkg,
                fullClass
            )
        )
    }

    @Test
    fun `matchesEnabledAccessibilitySetting returns false when master accessibility toggle is off`() {
        val pkg = "com.example.aitranslator"
        val fullClass = "com.example.aitranslator.livecaption.LiveCaptionAccessibilityService"

        assertFalse(
            PermissionStatusChecker.matchesEnabledAccessibilitySetting(
                enabledServicesSetting = "$pkg/$fullClass",
                expectedPackage = pkg,
                expectedClass = fullClass,
                accessibilityMasterEnabled = false
            )
        )
        assertTrue(
            PermissionStatusChecker.matchesEnabledAccessibilitySetting(
                enabledServicesSetting = "$pkg/$fullClass",
                expectedPackage = pkg,
                expectedClass = fullClass,
                accessibilityMasterEnabled = true
            )
        )
    }

    @Test
    fun `missingRequiredFor returns mode-specific missing permissions`() {
        val noneGranted = AppPermissionStatus(
            overlayGranted = false,
            accessibilityGranted = false,
            audioGranted = false,
            notificationGranted = false
        )
        assertEquals(
            listOf(AppPermissionType.OVERLAY, AppPermissionType.AUDIO, AppPermissionType.NOTIFICATION),
            noneGranted.missingRequiredFor(TranslationMode.AUDIO)
        )
        assertEquals(
            listOf(AppPermissionType.OVERLAY, AppPermissionType.NOTIFICATION),
            noneGranted.missingRequiredFor(TranslationMode.OCR)
        )
        assertEquals(
            listOf(AppPermissionType.OVERLAY, AppPermissionType.ACCESSIBILITY, AppPermissionType.NOTIFICATION),
            noneGranted.missingRequiredFor(TranslationMode.LIVE_CAPTION)
        )
        assertEquals(
            listOf(AppPermissionType.OVERLAY, AppPermissionType.AUDIO, AppPermissionType.NOTIFICATION),
            noneGranted.missingRequiredFor(TranslationMode.LIVE_TRANSLATE)
        )

        val overlayAndNotifOnly = AppPermissionStatus(
            overlayGranted = true,
            accessibilityGranted = false,
            audioGranted = false,
            notificationGranted = true
        )
        assertEquals(
            listOf(AppPermissionType.AUDIO),
            overlayAndNotifOnly.missingRequiredFor(TranslationMode.AUDIO)
        )
        assertEquals(
            emptyList<AppPermissionType>(),
            overlayAndNotifOnly.missingRequiredFor(TranslationMode.OCR)
        )
        assertEquals(
            listOf(AppPermissionType.ACCESSIBILITY),
            overlayAndNotifOnly.missingRequiredFor(TranslationMode.LIVE_CAPTION)
        )
        assertEquals(
            listOf(AppPermissionType.AUDIO),
            overlayAndNotifOnly.missingRequiredFor(TranslationMode.LIVE_TRANSLATE)
        )

        val allGranted = AppPermissionStatus(
            overlayGranted = true,
            accessibilityGranted = true,
            audioGranted = true,
            notificationGranted = true
        )
        assertTrue(allGranted.missingRequiredFor(TranslationMode.AUDIO).isEmpty())
        assertTrue(allGranted.missingRequiredFor(TranslationMode.OCR).isEmpty())
        assertTrue(allGranted.missingRequiredFor(TranslationMode.LIVE_CAPTION).isEmpty())
        assertTrue(allGranted.missingRequiredFor(TranslationMode.LIVE_TRANSLATE).isEmpty())

        val autoAccessibilityViaWriteSecure = AppPermissionStatus(
            overlayGranted = true,
            accessibilityGranted = false,
            audioGranted = false,
            notificationGranted = true,
            writeSecureSettingsGranted = true
        )
        assertTrue(autoAccessibilityViaWriteSecure.missingRequiredFor(TranslationMode.LIVE_CAPTION).isEmpty())
    }

    @Test
    fun `LiveCaptionSystemController adds and removes only our accessibility service without touching others`() {
        val pkg = "com.example.aitranslator"
        val cls = "com.example.aitranslator.livecaption.LiveCaptionAccessibilityService"
        val other1 = "com.other.app/.FirstService"
        val other2 = "com.another.app/com.another.app.SecondService"

        // Thêm vào chuỗi rỗng
        assertEquals(
            "$pkg/$cls",
            LiveCaptionSystemController.addAccessibilityComponent(null, pkg, cls)
        )

        // Thêm vào chuỗi đã có service khác -> giữ nguyên thứ tự và không trùng lặp
        val added = LiveCaptionSystemController.addAccessibilityComponent("$other1:$other2", pkg, cls)
        assertEquals("$other1:$other2:$pkg/$cls", added)
        assertEquals(added, LiveCaptionSystemController.addAccessibilityComponent(added, pkg, cls))

        // Nhận diện cả dạng tên rút gọn (.livecaption...) -> không thêm trùng
        val shortForm = "$other1:$pkg/.livecaption.LiveCaptionAccessibilityService"
        assertEquals(shortForm, LiveCaptionSystemController.addAccessibilityComponent(shortForm, pkg, cls))

        // Gỡ chỉ xóa đúng service của app, giữ nguyên service của app khác
        assertEquals("$other1:$other2", LiveCaptionSystemController.removeAccessibilityComponent(added, pkg, cls))
        assertEquals(other1, LiveCaptionSystemController.removeAccessibilityComponent(shortForm, pkg, cls))
        assertEquals("", LiveCaptionSystemController.removeAccessibilityComponent("$pkg/$cls", pkg, cls))
    }
}
