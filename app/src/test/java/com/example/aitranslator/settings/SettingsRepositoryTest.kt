package com.example.aitranslator.settings

import android.content.SharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SettingsRepositoryTest {

    @Before
    fun setUp() {
        SettingsRepository.resetForTest(
            SubtitleSettings(aiDailyLimit = 3, geminiApiKey = "", geminiApiKeys = emptyList()),
            quotaDate = "2026-12-22"
        )
    }

    @After
    fun tearDown() {
        SettingsRepository.resetForTest()
    }

    @Test
    fun `SourceLanguage and TranslationMode map codes properly`() {
        assertEquals(
            listOf(SourceLanguage.ENGLISH, SourceLanguage.CHINESE, SourceLanguage.JAPANESE),
            SourceLanguage.entries
        )
        assertEquals(SourceLanguage.ENGLISH, SourceLanguage.fromCode("en"))
        assertEquals(SourceLanguage.CHINESE, SourceLanguage.fromVoskModel("model-cn"))
        assertEquals(SourceLanguage.JAPANESE, SourceLanguage.fromVoskModel("model-ja"))
        assertEquals(SourceLanguage.ENGLISH, SourceLanguage.fromCode("ru"))
        assertEquals(SourceLanguage.ENGLISH, SourceLanguage.fromVoskModel("model-ru"))
        assertEquals(SourceLanguage.ENGLISH, SourceLanguage.fromCode("unknown"))

        assertEquals(TranslationMode.AUDIO, TranslationMode.fromCode("AUDIO"))
        assertEquals(TranslationMode.OCR, TranslationMode.fromCode("ocr"))
        assertEquals(TranslationMode.LIVE_CAPTION, TranslationMode.fromCode("LIVE_CAPTION"))
        assertEquals(TranslationMode.LIVE_TRANSLATE, TranslationMode.fromCode("LIVE_TRANSLATE"))
        assertEquals(TranslationMode.LIVE_TRANSLATE, TranslationMode.fromCode("live_translate"))
        assertEquals(TranslationMode.AUDIO, TranslationMode.fromCode("invalid"))
    }

    @Test
    fun `atomic update preserves daily quota and rolls over on new date`() {
        assertTrue(SettingsRepository.tryConsumeAiDailyQuota(today = "2026-12-22"))
        assertTrue(SettingsRepository.tryConsumeAiDailyQuota(today = "2026-12-22"))

        // Cập nhật cài đặt khác không ghi đè mất aiCallsToday
        SettingsRepository.update(persist = false) { it.copy(textSize = 26f) }
        assertEquals(2, SettingsRepository.settings.value.aiCallsToday)
        assertEquals(26f, SettingsRepository.settings.value.textSize, 0.001f)

        assertTrue(SettingsRepository.tryConsumeAiDailyQuota(today = "2026-12-22"))
        assertTrue(SettingsRepository.tryConsumeAiDailyQuota(today = "2026-12-22"))
        assertEquals(4, SettingsRepository.settings.value.aiCallsToday)

        // Qua ngày mới -> reset về 1 lượt cho ngày mới
        assertTrue(SettingsRepository.tryConsumeAiDailyQuota(today = "2026-12-23"))
        assertEquals(1, SettingsRepository.settings.value.aiCallsToday)
    }

    @Test
    fun `multi-key management supports add, multi-line paste, dedupe, primary switch, and remove`() {
        SettingsRepository.resetForTest(SubtitleSettings(geminiApiKey = "", geminiApiKeys = emptyList()))

        assertFalse(SettingsRepository.addGeminiApiKey("   "))
        assertTrue(SettingsRepository.addGeminiApiKey("AIzaKeyOne123456"))
        assertFalse(SettingsRepository.addGeminiApiKey("AIzaKeyOne123456"))
        assertTrue(SettingsRepository.addGeminiApiKey("AIzaKeyTwo654321\nAIzaKeyThree9999\nAIzaKeyOne123456"))

        val afterAdd = SettingsRepository.settings.value
        assertEquals(
            listOf("AIzaKeyOne123456", "AIzaKeyTwo654321", "AIzaKeyThree9999"),
            afterAdd.effectiveGeminiApiKeys
        )
        assertEquals("AIzaKeyOne123456", afterAdd.geminiApiKey)

        SettingsRepository.setPrimaryGeminiApiKey("AIzaKeyThree9999")
        assertEquals(
            listOf("AIzaKeyThree9999", "AIzaKeyOne123456", "AIzaKeyTwo654321"),
            SettingsRepository.settings.value.effectiveGeminiApiKeys
        )
        assertEquals("AIzaKeyThree9999", SettingsRepository.settings.value.geminiApiKey)

        SettingsRepository.removeGeminiApiKey("AIzaKeyThree9999")
        assertEquals(
            listOf("AIzaKeyOne123456", "AIzaKeyTwo654321"),
            SettingsRepository.settings.value.effectiveGeminiApiKeys
        )
        assertEquals("AIzaKeyOne123456", SettingsRepository.settings.value.geminiApiKey)
        assertEquals(
            listOf("AIzaKeyOne123456", "AIzaKeyTwo654321"),
            SettingsRepository.parseApiKeys(" AIzaKeyOne123456 , AIzaKeyTwo654321 ; AIzaKeyOne123456 ")
        )
        assertEquals("AIzaKe...3456", SettingsRepository.maskApiKey("AIzaKeyOne123456"))
    }

    @Test
    fun `empty key list reports zero capacity and zero remaining instead of phantom quota`() {
        SettingsRepository.resetForTest(
            SubtitleSettings(geminiApiKey = "", geminiApiKeys = emptyList(), aiDailyLimit = 150)
        )
        assertEquals(0, SettingsRepository.settings.value.totalAiDailyCapacity)
        assertEquals(0, SettingsRepository.settings.value.totalAiRemainingToday)
    }

    @Test
    fun `refreshQuotaDateIfNeeded resets stale counters on a new day and keeps them on the same day`() {
        val k1 = "AIzaRolloverKey01"
        val fp = SettingsRepository.keyFingerprint(k1)
        SettingsRepository.resetForTest(
            SubtitleSettings(
                geminiApiKey = k1,
                geminiApiKeys = listOf(k1),
                aiDailyLimit = 2,
                aiCallsToday = 2,
                aiCallsByKeyToday = mapOf(fp to 2)
            ),
            quotaDate = "2026-12-22"
        )

        SettingsRepository.refreshQuotaDateIfNeeded(today = "2026-12-22")
        assertEquals(0, SettingsRepository.settings.value.remainingTodayForKey(k1))

        SettingsRepository.refreshQuotaDateIfNeeded(today = "2026-12-23")
        assertEquals(2, SettingsRepository.settings.value.remainingTodayForKey(k1))
        assertEquals(0, SettingsRepository.settings.value.aiCallsToday)
        assertTrue(SettingsRepository.settings.value.aiCallsByKeyToday.isEmpty())
    }

    @Test
    fun `materializeLegacyCalls moves single-key legacy counter onto the primary key fingerprint`() {
        val primary = "AIzaLegacyPrimary1"
        val fp = SettingsRepository.keyFingerprint(primary)

        assertEquals(
            mapOf(fp to 140),
            SettingsRepository.materializeLegacyCalls(140, emptyMap(), primary)
        )
        // Đã có đếm theo key -> giữ nguyên, không ghi đè
        assertEquals(
            mapOf("abc123" to 5),
            SettingsRepository.materializeLegacyCalls(140, mapOf("abc123" to 5), primary)
        )
        // Không có key hoặc chưa dùng lượt nào -> không tạo dữ liệu giả
        assertTrue(SettingsRepository.materializeLegacyCalls(140, emptyMap(), "").isEmpty())
        assertTrue(SettingsRepository.materializeLegacyCalls(0, emptyMap(), primary).isEmpty())
    }

    @Test
    fun `per-key daily quota tracks each key independently and rolls over on new date`() {
        val k1 = "AIzaFirstKey0001"
        val k2 = "AIzaSecondKey002"
        SettingsRepository.resetForTest(
            SubtitleSettings(
                geminiApiKey = k1,
                geminiApiKeys = listOf(k1, k2),
                aiDailyLimit = 2
            ),
            quotaDate = "2026-12-22"
        )

        assertEquals(4, SettingsRepository.settings.value.totalAiDailyCapacity)
        assertEquals(4, SettingsRepository.settings.value.totalAiRemainingToday)

        assertTrue(SettingsRepository.tryConsumeAiDailyQuotaForKey(k1, today = "2026-12-22"))
        assertTrue(SettingsRepository.tryConsumeAiDailyQuotaForKey(k1, today = "2026-12-22"))
        assertTrue(SettingsRepository.tryConsumeAiDailyQuotaForKey(k1, today = "2026-12-22"))

        // Key 1 tăng tự do (không chặn theo giới hạn cứng phía app), Key 2 vẫn độc lập ở 0
        assertEquals(3, SettingsRepository.settings.value.callsTodayForKey(k1))
        assertEquals(0, SettingsRepository.settings.value.callsTodayForKey(k2))

        assertTrue(SettingsRepository.tryConsumeAiDailyQuotaForKey(k2, today = "2026-12-22"))
        assertEquals(1, SettingsRepository.settings.value.callsTodayForKey(k2))
        assertEquals(4, SettingsRepository.settings.value.aiCallsToday)

        // Qua ngày mới -> reset toàn bộ counter theo key
        assertTrue(SettingsRepository.tryConsumeAiDailyQuotaForKey(k1, today = "2026-12-23"))
        assertEquals(1, SettingsRepository.settings.value.callsTodayForKey(k1))
        assertEquals(0, SettingsRepository.settings.value.callsTodayForKey(k2))
        assertEquals(1, SettingsRepository.settings.value.aiCallsToday)
    }

    @Test
    fun `AiProviderMode and LocalLlmBackendPreference map codes and default safely`() {
        assertEquals(AiProviderMode.GEMINI_ONLY, AiProviderMode.fromCode(null))
        assertEquals(AiProviderMode.GEMINI_ONLY, AiProviderMode.fromCode("unknown"))
        assertEquals(AiProviderMode.AUTO, AiProviderMode.fromCode("auto"))
        assertEquals(AiProviderMode.GOOGLE_HTTP, AiProviderMode.fromCode("google_http"))
        assertEquals(AiProviderMode.LOCAL_ONLY, AiProviderMode.fromCode("LOCAL"))

        assertEquals(LocalLlmBackendPreference.GPU, LocalLlmBackendPreference.fromCode(null))
        assertEquals(LocalLlmBackendPreference.CPU, LocalLlmBackendPreference.fromCode("cpu"))
        assertEquals(LocalLlmBackendPreference.GPU, LocalLlmBackendPreference.fromCode("invalid"))

        val defaults = SubtitleSettings()
        assertEquals(AiProviderMode.GEMINI_ONLY, defaults.aiProviderMode)
        assertEquals(LocalLlmBackendPreference.GPU, defaults.localLlmBackend)
        assertEquals("gemma-4-e2b-it", defaults.localLlmModelId)
        assertEquals("", defaults.localLlmCustomModelPath)
    }

    @Test
    fun `MovieGenre covers expanded genres with unique codes and non-empty prompt guidance`() {
        val genres = MovieGenre.entries
        assertEquals(genres.size, genres.map { it.code }.distinct().size)
        assertTrue(genres.size >= 10)
        genres.forEach { genre ->
            assertEquals(genre, MovieGenre.fromCode(genre.code))
            assertTrue(genre.displayName.isNotBlank())
            assertTrue(genre.subtitle.isNotBlank())
            assertTrue(genre.promptGuidance.isNotBlank())
        }
        assertEquals(MovieGenre.MULTI_SPEAKER, MovieGenre.fromCode("multi_speaker"))
        assertEquals(MovieGenre.ACTION_CRIME, MovieGenre.fromCode("action"))
        assertEquals(MovieGenre.CASUAL, MovieGenre.fromCode("unknown"))
    }

    @Test
    fun `init removes legacy movieContextNote and persist does not write it back`() {
        val mainPrefs = InMemorySharedPreferences(
            mutableMapOf("movieContextNote" to "legacy prompt note")
        )
        val secretPrefs = InMemorySharedPreferences()

        SettingsRepository.initForTest(mainPrefs, secretPrefs)

        assertFalse(mainPrefs.contains("movieContextNote"))
        assertEquals("", SettingsRepository.settings.value.movieContextNote)

        SettingsRepository.update(persist = true) {
            it.copy(textSize = 24f, movieContextNote = "should not persist")
        }

        assertFalse(mainPrefs.contains("movieContextNote"))
        assertEquals(24f, mainPrefs.getFloat("textSize", 0f), 0.001f)
    }

    private class InMemorySharedPreferences(
        private val data: MutableMap<String, Any?> = linkedMapOf()
    ) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<*>)?.filterIsInstance<String>()?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int =
            (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long =
            (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float =
            (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = InMemoryEditor(data)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private class InMemoryEditor(
            private val target: MutableMap<String, Any?>
        ) : SharedPreferences.Editor {
            private val updates = linkedMapOf<String, Any?>()
            private val removals = linkedSetOf<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) {
                    if (value == null) removals.add(key) else updates[key] = value
                }
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) {
                    if (values == null) removals.add(key) else updates[key] = values.toSet()
                }
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) updates[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) removals.add(key)
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) target.clear()
                removals.forEach { target.remove(it) }
                target.putAll(updates)
            }
        }
    }
}
