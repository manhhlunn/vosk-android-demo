package com.example.aitranslator

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class SubtitleSettings(
    val textSize: Float = 20f,
    val bgOpacity: Float = 0.6f,
    val originalColor: Long = 0xFFFFFF00, // Yellow
    val draftColor: Long = 0xFFCCCCCC,    // LightGray
    val finalColor: Long = 0xFFFFFFFF,    // White
    val showOriginalText: Boolean = true,
    val captionX: Int = 0,
    val captionY: Int = 100,
    val ocrX: Int = 200,
    val ocrY: Int = 500,
    val ocrWidth: Int = 800,
    val ocrHeight: Int = 400
)

object SettingsRepository {
    private const val PREFS_NAME = "subtitle_prefs"
    private var prefs: SharedPreferences? = null

    private val _settings = MutableStateFlow(SubtitleSettings())
    val settings: StateFlow<SubtitleSettings> = _settings.asStateFlow()

    fun init(context: Context) {
        if (prefs != null) return
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        
        val loaded = SubtitleSettings(
            textSize = prefs!!.getFloat("textSize", 20f),
            bgOpacity = prefs!!.getFloat("bgOpacity", 0.6f),
            originalColor = prefs!!.getLong("originalColor", 0xFFFFFF00),
            draftColor = prefs!!.getLong("draftColor", 0xFFCCCCCC),
            finalColor = prefs!!.getLong("finalColor", 0xFFFFFFFF),
            showOriginalText = prefs!!.getBoolean("showOriginalText", true),
            captionX = prefs!!.getInt("captionX", 0),
            captionY = prefs!!.getInt("captionY", 100),
            ocrX = prefs!!.getInt("ocrX", 200),
            ocrY = prefs!!.getInt("ocrY", 500),
            ocrWidth = prefs!!.getInt("ocrWidth", 800),
            ocrHeight = prefs!!.getInt("ocrHeight", 400)
        )
        _settings.value = loaded
    }

    fun updateSettings(newSettings: SubtitleSettings) {
        _settings.value = newSettings
        prefs?.edit()?.apply {
            putFloat("textSize", newSettings.textSize)
            putFloat("bgOpacity", newSettings.bgOpacity)
            putLong("originalColor", newSettings.originalColor)
            putLong("draftColor", newSettings.draftColor)
            putLong("finalColor", newSettings.finalColor)
            putBoolean("showOriginalText", newSettings.showOriginalText)
            putInt("captionX", newSettings.captionX)
            putInt("captionY", newSettings.captionY)
            putInt("ocrX", newSettings.ocrX)
            putInt("ocrY", newSettings.ocrY)
            putInt("ocrWidth", newSettings.ocrWidth)
            putInt("ocrHeight", newSettings.ocrHeight)
            apply()
        }
    }
}
