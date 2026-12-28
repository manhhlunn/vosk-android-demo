package com.example.aitranslator.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.example.aitranslator.BuildConfig
import com.example.aitranslator.translation.LocalLlmModelCatalog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SubtitleSettings(
    val textSize: Float = 20f,
    val bgOpacity: Float = 0.55f,
    val finalColor: Long = 0xFFFFFFFF,    // White
    val captionX: Int = 0,
    val captionY: Int = 100,
    val ocrX: Int = 200,
    val ocrY: Int = 500,
    val ocrWidth: Int = 800,
    val ocrHeight: Int = 400,
    val movieMode: Boolean = true,
    val movieGenreCode: String = MovieGenre.CASUAL.code,
    val movieContextNote: String = "",
    val geminiTriggerWords: Int = SettingsRepository.DEFAULT_GEMINI_TRIGGER_WORDS,
    val geminiBatchSize: Int = SettingsRepository.DEFAULT_GEMINI_BATCH_SIZE,
    val geminiIdleFlushMs: Long = SettingsRepository.DEFAULT_GEMINI_IDLE_FLUSH_MS,
    val geminiCountDraftTowardsWords: Boolean = SettingsRepository.DEFAULT_GEMINI_COUNT_DRAFT,
    val localTriggerWords: Int = SettingsRepository.DEFAULT_LOCAL_TRIGGER_WORDS,
    val localBatchSize: Int = SettingsRepository.DEFAULT_LOCAL_BATCH_SIZE,
    val localIdleFlushMs: Long = SettingsRepository.DEFAULT_LOCAL_IDLE_FLUSH_MS,
    val localCountDraftTowardsWords: Boolean = SettingsRepository.DEFAULT_LOCAL_COUNT_DRAFT,
    val maxSubtitleLines: Int = 3,
    val textOutlineEnabled: Boolean = true,
    val liveCaptionDisplayStyleCode: String = LiveCaptionDisplayStyle.ADJACENT.code,
    val subtitleDisplayModeCode: String = SubtitleDisplayMode.HYBRID.code,
    val aiRefineEnabled: Boolean = true,
    val aiProviderModeCode: String = AiProviderMode.GEMINI_ONLY.code,
    val localLlmModelId: String = LocalLlmModelCatalog.DEFAULT_MODEL_ID,
    val localLlmCustomModelPath: String = "",
    val localLlmBackendCode: String = LocalLlmBackendPreference.GPU.code,
    val geminiApiKey: String = SettingsRepository.parseApiKeys(BuildConfig.DEFAULT_GEMINI_API_KEY).firstOrNull() ?: "",
    val geminiApiKeys: List<String> = SettingsRepository.parseApiKeys(BuildConfig.DEFAULT_GEMINI_API_KEY),
    val geminiModel: String = SettingsRepository.DEFAULT_GEMINI_MODEL,
    val cachedGeminiModels: List<String> = SettingsRepository.DEFAULT_GEMINI_MODELS,
    val aiCallsToday: Int = 0,
    val aiCallsByKeyToday: Map<String, Int> = emptyMap(),
    val aiDailyLimit: Int = 0,
    val lastMode: String = TranslationMode.AUDIO.code,
    val sourceLanguageCode: String = SourceLanguage.ENGLISH.code
) {
    val translationMode: TranslationMode
        get() = TranslationMode.fromCode(lastMode)

    val sourceLanguage: SourceLanguage
        get() = SourceLanguage.fromCode(sourceLanguageCode)

    val movieGenre: MovieGenre
        get() = MovieGenre.fromCode(movieGenreCode)

    val aiProviderMode: AiProviderMode
        get() = AiProviderMode.fromCode(aiProviderModeCode)

    val localLlmBackend: LocalLlmBackendPreference
        get() = LocalLlmBackendPreference.fromCode(localLlmBackendCode)

    val liveCaptionDisplayStyle: LiveCaptionDisplayStyle
        get() = LiveCaptionDisplayStyle.fromCode(liveCaptionDisplayStyleCode)

    val subtitleDisplayMode: SubtitleDisplayMode
        get() = SubtitleDisplayMode.fromCode(subtitleDisplayModeCode)

    val useTechGlossary: Boolean
        get() = !movieMode || movieGenre == MovieGenre.TECH_DOC

    val effectiveGeminiApiKeys: List<String>
        get() = (geminiApiKeys + geminiApiKey)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    fun callsTodayForKey(apiKey: String): Int {
        val clean = apiKey.trim()
        if (clean.isEmpty()) return 0
        val fp = SettingsRepository.keyFingerprint(clean)
        aiCallsByKeyToday[fp]?.let { return it }
        return if (aiCallsByKeyToday.isEmpty() && effectiveGeminiApiKeys.size <= 1) aiCallsToday else 0
    }

    fun remainingTodayForKey(apiKey: String): Int =
        if (aiDailyLimit <= 0) Int.MAX_VALUE else (aiDailyLimit - callsTodayForKey(apiKey)).coerceAtLeast(0)

    val totalAiDailyCapacity: Int
        get() = if (aiDailyLimit <= 0) 0 else effectiveGeminiApiKeys.size * aiDailyLimit

    val totalAiRemainingToday: Int
        get() = if (aiDailyLimit <= 0) 0 else effectiveGeminiApiKeys.sumOf { remainingTodayForKey(it) }
}

object SettingsRepository {
    private const val PREFS_NAME = "subtitle_prefs"
    private const val SECRETS_PREFS_NAME = "subtitle_secrets"

    const val DEFAULT_GEMINI_MODEL = "gemini-3.1-flash-lite"
    const val DEFAULT_GEMINI_TRIGGER_WORDS = 10
    const val DEFAULT_GEMINI_BATCH_SIZE = 4
    const val DEFAULT_GEMINI_IDLE_FLUSH_MS = 1_100L
    const val DEFAULT_GEMINI_COUNT_DRAFT = true

    const val DEFAULT_LOCAL_TRIGGER_WORDS = 12
    const val DEFAULT_LOCAL_BATCH_SIZE = 2
    const val DEFAULT_LOCAL_IDLE_FLUSH_MS = 150L
    const val DEFAULT_LOCAL_COUNT_DRAFT = false
    val DEFAULT_GEMINI_MODELS = listOf(
        "gemini-3.1-flash-lite",
        "gemini-3.5-flash-lite",
        "gemini-flash-lite-latest",
        "gemini-3.6-flash",
        "gemini-3.8-flash",
        "gemini-flash-latest",
        "gemini-3-flash-preview",
        "gemini-4-hydrogen",
        "gemini-4-helium"
    )

    private val KEY_SPLIT_REGEX = Regex("[\\r\\n,;]+")

    internal fun parseApiKeys(raw: String?): List<String> =
        raw.orEmpty()
            .split(KEY_SPLIT_REGEX)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    private var prefs: SharedPreferences? = null
    private var secretPrefs: SharedPreferences? = null
    private var lastQuotaDate: String = ""
    private var lastPersistedSecretKeys: List<String>? = null

    private val dateFormatThreadLocal = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    }

    private val _settings = MutableStateFlow(SubtitleSettings())
    val settings: StateFlow<SubtitleSettings> = _settings.asStateFlow()

    private fun todayString(): String = dateFormatThreadLocal.get()!!.format(Date())

    fun keyFingerprint(apiKey: String): String {
        val clean = apiKey.trim()
        if (clean.isEmpty()) return ""
        val digest = MessageDigest.getInstance("SHA-256").digest(clean.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(12)
        for (i in 0 until 6) {
            val b = digest[i].toInt() and 0xFF
            sb.append(HEX_CHARS[b ushr 4])
            sb.append(HEX_CHARS[b and 0x0F])
        }
        return sb.toString()
    }

    fun maskApiKey(apiKey: String): String {
        val clean = apiKey.trim()
        return when {
            clean.length >= 12 -> "${clean.take(6)}...${clean.takeLast(4)}"
            clean.length > 4 -> "••••${clean.takeLast(4)}"
            clean.isNotEmpty() -> "••••"
            else -> ""
        }
    }

    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    )

    private fun serializeCallsByKey(map: Map<String, Int>): String =
        map.entries
            .filter { it.key.isNotBlank() && it.value > 0 }
            .joinToString("|") { "${it.key}=${it.value}" }

    private fun deserializeCallsByKey(raw: String?): Map<String, Int> {
        if (raw.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, Int>()
        raw.split("|").forEach { entry ->
            val parts = entry.split("=", limit = 2)
            if (parts.size == 2) {
                val fp = parts[0].trim()
                val count = parts[1].trim().toIntOrNull()
                if (fp.isNotEmpty() && count != null && count >= 0) {
                    out[fp] = count
                }
            }
        }
        return out
    }

    /**
     * Bộ đếm cũ (1 con số tổng/ngày) được chuyển sang đếm theo key chính, để khi thêm/xóa key
     * sau nâng cấp thì lượt đã dùng không bị mất hoặc chuyển nhầm sang key khác.
     */
    internal fun materializeLegacyCalls(
        callsToday: Int,
        callsByKey: Map<String, Int>,
        primaryKey: String
    ): Map<String, Int> {
        if (callsByKey.isNotEmpty() || callsToday <= 0) return callsByKey
        val fp = keyFingerprint(primaryKey)
        if (fp.isEmpty()) return callsByKey
        return mapOf(fp to callsToday)
    }

    /**
     * Reset bộ đếm theo ngày nếu process sống qua nửa đêm (ví dụ service overlay chạy liên tục),
     * tránh việc AI bị kẹt "hết hạn mức" của ngày hôm qua.
     */
    @Synchronized
    fun refreshQuotaDateIfNeeded(today: String = todayString()) {
        val p = prefs
        val savedDate = p?.getString("aiCallsDate", "") ?: lastQuotaDate
        if (savedDate == today) return
        lastQuotaDate = today
        p?.edit {
            putString("aiCallsDate", today)
            putInt("aiCallsToday", 0)
            putString("aiCallsByKeyToday", "")
        }
        val current = _settings.value
        if (current.aiCallsToday != 0 || current.aiCallsByKeyToday.isNotEmpty()) {
            _settings.value = current.copy(aiCallsToday = 0, aiCallsByKeyToday = emptyMap())
        }
    }

    @Synchronized
    fun init(context: Context) {
        if (prefs != null && secretPrefs != null) return
        val appContext = context.applicationContext
        val p = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val sp = appContext.getSharedPreferences(SECRETS_PREFS_NAME, Context.MODE_PRIVATE)
        initWithPreferencesLocked(p, sp)
    }

    @Synchronized
    internal fun initForTest(mainPrefs: SharedPreferences, secretsPrefs: SharedPreferences) {
        resetForTest()
        initWithPreferencesLocked(mainPrefs, secretsPrefs)
    }

    private fun initWithPreferencesLocked(p: SharedPreferences, sp: SharedPreferences) {
        prefs = p
        secretPrefs = sp

        // Migrate legacy single key out of backed-up preferences into excluded secrets preferences
        val buildDefaultKeys = parseApiKeys(BuildConfig.DEFAULT_GEMINI_API_KEY)
        val secretKeysRaw = sp.getString("geminiApiKeys", null)
        val secretKey = sp.getString("geminiApiKey", null)
        val legacyKey = p.getString("geminiApiKey", null)
        val baseKeys = when {
            secretKeysRaw != null -> parseApiKeys(secretKeysRaw)
            secretKey != null -> parseApiKeys(secretKey)
            legacyKey != null -> {
                val migrated = parseApiKeys(legacyKey)
                // commit đồng bộ: key phải nằm chắc chắn trong secrets trước khi xóa khỏi prefs có backup
                sp.edit(commit = true) {
                    putString("geminiApiKey", migrated.firstOrNull() ?: "")
                    putString("geminiApiKeys", migrated.joinToString("\n"))
                }
                migrated
            }
            else -> buildDefaultKeys
        }
        // Tự động bổ sung các key mặc định mới thêm vào local.properties đúng 1 lần khi nâng cấp app
        val seededFps = p.getString("seededDefaultGeminiKeyFps", "")
            .orEmpty()
            .split("|")
            .filter { it.isNotBlank() }
            .toMutableSet()
        val newlyAddedDefaults = buildDefaultKeys.filter { key ->
            val fp = keyFingerprint(key)
            fp.isNotEmpty() && fp !in seededFps && key !in baseKeys
        }
        val effectiveKeys = (baseKeys + newlyAddedDefaults).distinct()
        if (buildDefaultKeys.isNotEmpty()) {
            val updatedSeeded = seededFps + buildDefaultKeys.map(::keyFingerprint).filter { it.isNotEmpty() }
            if (updatedSeeded != seededFps || newlyAddedDefaults.isNotEmpty()) {
                p.edit { putString("seededDefaultGeminiKeyFps", updatedSeeded.joinToString("|")) }
                if (newlyAddedDefaults.isNotEmpty()) {
                    sp.edit {
                        putString("geminiApiKey", effectiveKeys.firstOrNull() ?: "")
                        putString("geminiApiKeys", effectiveKeys.joinToString("\n"))
                    }
                }
            }
        }
        // Luôn dọn key thô còn sót trong subtitle_prefs (được backup), kể cả khi secrets đã có sẵn
        if (legacyKey != null) {
            p.edit(commit = true) { remove("geminiApiKey") }
        }
        lastPersistedSecretKeys = effectiveKeys
        val effectivePrimaryKey = effectiveKeys.firstOrNull() ?: ""

        val today = todayString()
        val savedDate = p.getString("aiCallsDate", "") ?: ""
        val callsToday = if (savedDate == today) p.getInt("aiCallsToday", 0) else 0
        val callsByKeyToday = if (savedDate == today) {
            materializeLegacyCalls(
                callsToday,
                deserializeCallsByKey(p.getString("aiCallsByKeyToday", null)),
                effectivePrimaryKey
            )
        } else {
            emptyMap()
        }
        lastQuotaDate = if (savedDate == today) today else ""

        val savedModelsRaw = p.getString("cachedGeminiModels", null)
        val cachedModels = savedModelsRaw
            ?.split("|")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_GEMINI_MODELS

        val savedGeminiModel = p.getString("geminiModel", null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_GEMINI_MODEL

        // Dọn ghi chú phim cũ (đã bỏ khỏi UI) để tránh tồn đọng ngầm trong prompt AI
        if (p.contains("movieContextNote")) {
            p.edit { remove("movieContextNote") }
        }
        val loaded = SubtitleSettings(
            textSize = p.getFloat("textSize", 20f),
            bgOpacity = p.getFloat("bgOpacity", 0.55f),
            finalColor = p.getLong("finalColor", 0xFFFFFFFF),
            captionX = p.getInt("captionX", 0),
            captionY = p.getInt("captionY", 100),
            ocrX = p.getInt("ocrX", 200),
            ocrY = p.getInt("ocrY", 500),
            ocrWidth = p.getInt("ocrWidth", 800),
            ocrHeight = p.getInt("ocrHeight", 400),
            movieMode = p.getBoolean("movieMode", true),
            movieGenreCode = MovieGenre.fromCode(p.getString("movieGenreCode", null)).code,
            movieContextNote = "",
            geminiTriggerWords = p.getInt("geminiTriggerWords", DEFAULT_GEMINI_TRIGGER_WORDS).coerceIn(6, 30),
            geminiBatchSize = p.getInt("geminiBatchSize", DEFAULT_GEMINI_BATCH_SIZE).coerceIn(2, 6),
            geminiIdleFlushMs = p.getLong("geminiIdleFlushMs", DEFAULT_GEMINI_IDLE_FLUSH_MS).coerceIn(500L, 3_000L),
            geminiCountDraftTowardsWords = p.getBoolean("geminiCountDraftTowardsWords", DEFAULT_GEMINI_COUNT_DRAFT),
            localTriggerWords = p.getInt("localTriggerWords", DEFAULT_LOCAL_TRIGGER_WORDS).coerceIn(6, 24),
            localBatchSize = p.getInt("localBatchSize", DEFAULT_LOCAL_BATCH_SIZE).coerceIn(1, 4),
            localIdleFlushMs = p.getLong("localIdleFlushMs", DEFAULT_LOCAL_IDLE_FLUSH_MS).coerceIn(50L, 1_500L),
            localCountDraftTowardsWords = p.getBoolean("localCountDraftTowardsWords", DEFAULT_LOCAL_COUNT_DRAFT),
            maxSubtitleLines = p.getInt("maxSubtitleLines", 3).coerceIn(2, 4),
            textOutlineEnabled = p.getBoolean("textOutlineEnabled", true),
            liveCaptionDisplayStyleCode = LiveCaptionDisplayStyle.fromCode(
                p.getString("liveCaptionDisplayStyleCode", null)
            ).code,
            subtitleDisplayModeCode = SubtitleDisplayMode.fromCode(
                p.getString("subtitleDisplayModeCode", null)
            ).code,
            aiRefineEnabled = p.getBoolean("aiRefineEnabled", true),
            aiProviderModeCode = AiProviderMode.fromCode(p.getString("aiProviderModeCode", null)).code,
            localLlmModelId = p.getString("localLlmModelId", null)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: LocalLlmModelCatalog.DEFAULT_MODEL_ID,
            localLlmCustomModelPath = p.getString("localLlmCustomModelPath", "") ?: "",
            localLlmBackendCode = LocalLlmBackendPreference.fromCode(p.getString("localLlmBackendCode", null)).code,
            geminiApiKey = effectivePrimaryKey,
            geminiApiKeys = effectiveKeys,
            geminiModel = savedGeminiModel,
            cachedGeminiModels = cachedModels,
            aiCallsToday = callsToday,
            aiCallsByKeyToday = callsByKeyToday,
            aiDailyLimit = 0,
            lastMode = TranslationMode.fromCode(p.getString("lastMode", null)).code,
            sourceLanguageCode = SourceLanguage.fromCode(p.getString("sourceLanguageCode", null)).code
        )
        _settings.value = loaded
    }

    @Synchronized
    fun update(persist: Boolean = true, transform: (SubtitleSettings) -> SubtitleSettings): SubtitleSettings {
        val updated = transform(_settings.value)
        _settings.value = updated
        if (persist) persistSettingsLocked(updated)
        return updated
    }

    @Synchronized
    fun addGeminiApiKey(rawInput: String): Boolean {
        val incoming = rawInput.split(KEY_SPLIT_REGEX)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (incoming.isEmpty()) return false

        val current = _settings.value
        val existing = current.effectiveGeminiApiKeys
        val merged = (existing + incoming).distinct()
        if (merged.size == existing.size) return false

        val updated = current.copy(
            geminiApiKey = merged.firstOrNull() ?: "",
            geminiApiKeys = merged
        )
        _settings.value = updated
        persistSettingsLocked(updated)
        return true
    }

    @Synchronized
    fun removeGeminiApiKey(apiKey: String) {
        val target = apiKey.trim()
        val current = _settings.value
        val remaining = current.effectiveGeminiApiKeys.filterNot { it == target }
        val updated = current.copy(
            geminiApiKey = remaining.firstOrNull() ?: "",
            geminiApiKeys = remaining
        )
        _settings.value = updated
        persistSettingsLocked(updated)
    }

    @Synchronized
    fun setPrimaryGeminiApiKey(apiKey: String) {
        val target = apiKey.trim()
        val current = _settings.value
        val existing = current.effectiveGeminiApiKeys
        if (target !in existing) return
        val reordered = listOf(target) + existing.filterNot { it == target }
        val updated = current.copy(
            geminiApiKey = target,
            geminiApiKeys = reordered
        )
        _settings.value = updated
        persistSettingsLocked(updated)
    }

    private fun persistSettingsLocked(newSettings: SubtitleSettings) {
        val normalizedKeys = newSettings.effectiveGeminiApiKeys
        val primaryKey = normalizedKeys.firstOrNull() ?: ""
        prefs?.edit {
            putFloat("textSize", newSettings.textSize)
            putFloat("bgOpacity", newSettings.bgOpacity)
            putLong("finalColor", newSettings.finalColor)
            putInt("captionX", newSettings.captionX)
            putInt("captionY", newSettings.captionY)
            putInt("ocrX", newSettings.ocrX)
            putInt("ocrY", newSettings.ocrY)
            putInt("ocrWidth", newSettings.ocrWidth)
            putInt("ocrHeight", newSettings.ocrHeight)
            putBoolean("movieMode", newSettings.movieMode)
            putString("movieGenreCode", newSettings.movieGenreCode)
            putInt("geminiTriggerWords", newSettings.geminiTriggerWords.coerceIn(6, 30))
            putInt("geminiBatchSize", newSettings.geminiBatchSize.coerceIn(2, 6))
            putLong("geminiIdleFlushMs", newSettings.geminiIdleFlushMs.coerceIn(500L, 3_000L))
            putBoolean("geminiCountDraftTowardsWords", newSettings.geminiCountDraftTowardsWords)
            putInt("localTriggerWords", newSettings.localTriggerWords.coerceIn(6, 24))
            putInt("localBatchSize", newSettings.localBatchSize.coerceIn(1, 4))
            putLong("localIdleFlushMs", newSettings.localIdleFlushMs.coerceIn(50L, 1_500L))
            putBoolean("localCountDraftTowardsWords", newSettings.localCountDraftTowardsWords)
            putInt("maxSubtitleLines", newSettings.maxSubtitleLines.coerceIn(2, 4))
            putBoolean("textOutlineEnabled", newSettings.textOutlineEnabled)
            putString("liveCaptionDisplayStyleCode", newSettings.liveCaptionDisplayStyleCode)
            putString("subtitleDisplayModeCode", newSettings.subtitleDisplayModeCode)
            putBoolean("aiRefineEnabled", newSettings.aiRefineEnabled)
            putString("aiProviderModeCode", newSettings.aiProviderModeCode)
            putString("localLlmModelId", newSettings.localLlmModelId)
            putString("localLlmCustomModelPath", newSettings.localLlmCustomModelPath)
            putString("localLlmBackendCode", newSettings.localLlmBackendCode)
            putString("geminiModel", newSettings.geminiModel)
            putString("cachedGeminiModels", newSettings.cachedGeminiModels.distinct().joinToString("|"))
            putInt("aiDailyLimit", newSettings.aiDailyLimit)
            putString("lastMode", newSettings.lastMode)
            putString("sourceLanguageCode", newSettings.sourceLanguageCode)
        }
        if (lastPersistedSecretKeys != normalizedKeys) {
            lastPersistedSecretKeys = normalizedKeys
            secretPrefs?.edit {
                putString("geminiApiKey", primaryKey)
                putString("geminiApiKeys", normalizedKeys.joinToString("\n"))
            }
        }
    }

    /**
     * Ghi nhận 1 lượt gọi AI trong ngày (thread-safe). Không chặn theo hạn mức cứng;
     * việc dừng/chuyển key dựa trên phản hồi HTTP 429 thực tế từ Google.
     */
    @Synchronized
    fun tryConsumeAiDailyQuota(today: String = todayString()): Boolean {
        val p = prefs
        val savedDate = p?.getString("aiCallsDate", "") ?: lastQuotaDate
        val sameDay = savedDate == today
        val currentCount = if (sameDay) _settings.value.aiCallsToday else 0

        val updatedCount = currentCount + 1
        lastQuotaDate = today
        p?.edit {
            putString("aiCallsDate", today)
            putInt("aiCallsToday", updatedCount)
            if (!sameDay) putString("aiCallsByKeyToday", "")
        }
        _settings.value = if (sameDay) {
            _settings.value.copy(aiCallsToday = updatedCount)
        } else {
            _settings.value.copy(aiCallsToday = updatedCount, aiCallsByKeyToday = emptyMap())
        }
        return true
    }

    /**
     * Ghi nhận 1 lượt gọi AI thành công trong ngày cho riêng [apiKey] (thread-safe).
     * Không giới hạn cứng phía app — chỉ dừng hoặc chuyển key khi nhận 429 từ API.
     */
    @Synchronized
    fun tryConsumeAiDailyQuotaForKey(apiKey: String, today: String = todayString()): Boolean {
        val clean = apiKey.trim()
        if (clean.isEmpty()) return false
        val fp = keyFingerprint(clean)
        val p = prefs
        val savedDate = p?.getString("aiCallsDate", "") ?: lastQuotaDate
        val sameDay = savedDate == today
        val current = _settings.value

        val baseMap = if (sameDay) current.aiCallsByKeyToday.toMutableMap() else mutableMapOf()
        val currentForKey = if (sameDay) {
            baseMap[fp] ?: if (baseMap.isEmpty() && current.effectiveGeminiApiKeys.size <= 1) current.aiCallsToday else 0
        } else {
            0
        }

        baseMap[fp] = currentForKey + 1
        val totalToday = baseMap.values.sum()
        lastQuotaDate = today
        p?.edit {
            putString("aiCallsDate", today)
            putInt("aiCallsToday", totalToday)
            putString("aiCallsByKeyToday", serializeCallsByKey(baseMap))
        }
        _settings.value = current.copy(
            aiCallsToday = totalToday,
            aiCallsByKeyToday = baseMap.toMap()
        )
        return true
    }

    @Synchronized
    internal fun resetForTest(settings: SubtitleSettings = SubtitleSettings(), quotaDate: String = todayString()) {
        prefs = null
        secretPrefs = null
        lastQuotaDate = quotaDate
        lastPersistedSecretKeys = null
        _settings.value = settings
    }
}
