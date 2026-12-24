package com.example.aitranslator.ui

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

        val allGranted = AppPermissionStatus(
            overlayGranted = true,
            accessibilityGranted = true,
            audioGranted = true,
            notificationGranted = true
        )
        assertTrue(allGranted.missingRequiredFor(TranslationMode.AUDIO).isEmpty())
        assertTrue(allGranted.missingRequiredFor(TranslationMode.OCR).isEmpty())
        assertTrue(allGranted.missingRequiredFor(TranslationMode.LIVE_CAPTION).isEmpty())
    }
}
