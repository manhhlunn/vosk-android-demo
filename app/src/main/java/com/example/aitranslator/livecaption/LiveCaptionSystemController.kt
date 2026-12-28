package com.example.aitranslator.livecaption

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.aitranslator.BuildConfig

/** Phiên dịch chỉ hoàn tác các cài đặt hệ thống mà chính nó đã bật thành công. */
object LiveCaptionSystemController {
    private const val TAG = "AITranslator"
    const val SETTING_ODI_CAPTIONS_ENABLED = "odi_captions_enabled"
    const val ADB_GRANT_COMMAND =
        "adb shell pm grant ${BuildConfig.APPLICATION_ID} android.permission.WRITE_SECURE_SETTINGS"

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

    internal data class PersistedSessionState(
        val addedService: Boolean,
        val enabledAccessibility: Boolean,
        val enabledCaptions: Boolean,
        val initialServices: Set<String>
    )

    internal interface SessionStore {
        fun load(): PersistedSessionState?
        fun save(state: PersistedSessionState)
        fun clear()
    }

    private const val PREFS_NAME = "live_caption_system_session"
    private const val KEY_ACTIVE = "active"
    private const val KEY_ADDED_SERVICE = "added_service"
    private const val KEY_ENABLED_ACCESSIBILITY = "enabled_accessibility"
    private const val KEY_ENABLED_CAPTIONS = "enabled_captions"
    private const val KEY_INITIAL_SERVICES = "initial_services"

    private fun createPrefsStore(context: Context): SessionStore {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return object : SessionStore {
            override fun load(): PersistedSessionState? {
                if (!prefs.getBoolean(KEY_ACTIVE, false)) return null
                return PersistedSessionState(
                    addedService = prefs.getBoolean(KEY_ADDED_SERVICE, false),
                    enabledAccessibility = prefs.getBoolean(KEY_ENABLED_ACCESSIBILITY, false),
                    enabledCaptions = prefs.getBoolean(KEY_ENABLED_CAPTIONS, false),
                    initialServices = prefs.getStringSet(KEY_INITIAL_SERVICES, emptySet()).orEmpty().toSet()
                )
            }

            @SuppressLint("ApplySharedPref")
            override fun save(state: PersistedSessionState) {
                prefs.edit()
                    .putBoolean(KEY_ACTIVE, true)
                    .putBoolean(KEY_ADDED_SERVICE, state.addedService)
                    .putBoolean(KEY_ENABLED_ACCESSIBILITY, state.enabledAccessibility)
                    .putBoolean(KEY_ENABLED_CAPTIONS, state.enabledCaptions)
                    .putStringSet(KEY_INITIAL_SERVICES, state.initialServices)
                    .commit()
            }

            @SuppressLint("ApplySharedPref")
            override fun clear() {
                prefs.edit().clear().commit()
            }
        }
    }

    internal fun startSession(context: Context): Session? {
        if (!hasWriteSecureSettings(context)) return null
        val resolver = context.contentResolver
        return Session(
            packageName = context.packageName,
            className = LiveCaptionAccessibilityService::class.java.name,
            read = { key -> Settings.Secure.getString(resolver, key) },
            write = { key, value -> Settings.Secure.putString(resolver, key, value) },
            store = createPrefsStore(context)
        ).also { it.start() }
    }

    internal fun restorePendingSessionIfAny(context: Context): Boolean {
        val store = createPrefsStore(context)
        if (store.load() == null) return false
        if (!hasWriteSecureSettings(context)) {
            store.clear()
            return false
        }
        val resolver = context.contentResolver
        return Session(
            packageName = context.packageName,
            className = LiveCaptionAccessibilityService::class.java.name,
            read = { key -> Settings.Secure.getString(resolver, key) },
            write = { key, value -> Settings.Secure.putString(resolver, key, value) },
            store = store
        ).restorePersistedIfAny()
    }

    internal class Session(
        private val packageName: String,
        private val className: String,
        private val read: (String) -> String?,
        private val write: (String, String) -> Boolean,
        private val store: SessionStore? = null
    ) {
        private var addedService = false
        private var enabledAccessibility = false
        private var enabledCaptions = false
        private var initialServices = emptySet<String>()
        private val servicesKey = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        private val accessibilityKey = Settings.Secure.ACCESSIBILITY_ENABLED

        fun start() {
            val restored = store?.load()
            if (restored != null) {
                addedService = restored.addedService
                enabledAccessibility = restored.enabledAccessibility
                enabledCaptions = restored.enabledCaptions
                initialServices = restored.initialServices
            }
            try {
                val services = read(servicesKey).orEmpty()
                val currentServices = services.split(':').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                if (restored == null) {
                    initialServices = currentServices
                }
                val alreadyListed = currentServices.any { matchesComponentEntry(it, packageName, className) }
                val wasEnabled = read(accessibilityKey) == "1"
                if (!alreadyListed) {
                    if (write(servicesKey, addAccessibilityComponent(services, packageName, className))) {
                        addedService = true
                    }
                }
                if ((alreadyListed || addedService) && !wasEnabled) {
                    if (write(accessibilityKey, "1")) {
                        enabledAccessibility = true
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Cannot enable Accessibility", e)
            }
            try {
                if (read(SETTING_ODI_CAPTIONS_ENABLED) != "1") {
                    if (write(SETTING_ODI_CAPTIONS_ENABLED, "1")) {
                        enabledCaptions = true
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Cannot enable Live Caption", e)
            }
            if (addedService || enabledAccessibility || enabledCaptions) {
                store?.save(
                    PersistedSessionState(
                        addedService = addedService,
                        enabledAccessibility = enabledAccessibility,
                        enabledCaptions = enabledCaptions,
                        initialServices = initialServices
                    )
                )
            } else {
                store?.clear()
            }
        }

        fun restorePersistedIfAny(): Boolean {
            val restored = store?.load() ?: return false
            addedService = restored.addedService
            enabledAccessibility = restored.enabledAccessibility
            enabledCaptions = restored.enabledCaptions
            initialServices = restored.initialServices
            stop()
            return true
        }

        fun stop() {
            if (enabledCaptions) {
                try {
                    val captionsRestored = read(SETTING_ODI_CAPTIONS_ENABLED) != "1" ||
                        write(SETTING_ODI_CAPTIONS_ENABLED, "0")
                    if (captionsRestored) {
                        enabledCaptions = false
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Cannot restore Live Caption", e)
                }
            }

            if (addedService || enabledAccessibility) {
                try {
                    // Đọc lại danh sách để giữ các dịch vụ được bật thêm trong lúc dịch.
                    val current = read(servicesKey).orEmpty()
                    var serviceRestored = !addedService
                    val remaining = if (addedService) {
                        removeAccessibilityComponent(current, packageName, className)
                    } else {
                        current
                    }
                    if (addedService) {
                        serviceRestored = (remaining == current) || write(servicesKey, remaining)
                        if (serviceRestored) {
                            addedService = false
                        }
                    }
                    if (serviceRestored && enabledAccessibility) {
                        val hasNewService = remaining.split(':').any { it.isNotBlank() && it.trim() !in initialServices }
                        val accRestored = hasNewService ||
                            read(accessibilityKey) != "1" ||
                            write(accessibilityKey, "0")
                        if (accRestored) {
                            enabledAccessibility = false
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Cannot restore Accessibility", e)
                }
            }

            val allRestored = !addedService && !enabledAccessibility && !enabledCaptions
            if (allRestored) {
                initialServices = emptySet()
                store?.clear()
            } else {
                store?.save(
                    PersistedSessionState(
                        addedService = addedService,
                        enabledAccessibility = enabledAccessibility,
                        enabledCaptions = enabledCaptions,
                        initialServices = initialServices
                    )
                )
            }
        }
    }
}
