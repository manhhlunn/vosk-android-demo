package com.example.aitranslator.translation

import android.util.Log
import com.example.aitranslator.BuildConfig
import com.example.aitranslator.settings.MovieGenre
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.TranslationMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Logger cấu trúc theo dõi toàn trình Input -> Tầng 1/2/3 -> Output cho cả 3 chế độ
 * (AUDIO, OCR, LIVE_CAPTION). Chỉ ghi log trên bản DEBUG.
 * Lọc nhanh bằng: adb logcat -s SUB_TRACE
 */
object TranslationTraceLogger {
    const val TAG = "SUB_TRACE"
    private const val MAX_PREVIEW_CHARS = 180

    private val timeFormatThreadLocal = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }

    private fun nowStr(): String = timeFormatThreadLocal.get()!!.format(Date())

    private fun compact(text: String): String {
        val singleLine = text.trim().replace("\r\n", "\n").replace("\n", " ↵ ")
        return if (singleLine.length <= MAX_PREVIEW_CHARS) {
            singleLine
        } else {
            singleLine.take(MAX_PREVIEW_CHARS) + "…"
        }
    }

    fun logInput(
        source: String,
        mode: TranslationMode,
        language: SourceLanguage,
        rawText: String,
        extra: String = ""
    ) {
        if (!BuildConfig.DEBUG) return
        val extraPart = if (extra.isNotBlank()) " ($extra)" else ""
        Log.i(
            TAG,
            "[${nowStr()}] 📥 [INPUT:$source] mode=${mode.code} lang=${language.code}$extraPart | \"${compact(rawText)}\""
        )
    }

    fun logStage(
        stage: String,
        mode: TranslationMode,
        durationMs: Long,
        input: String,
        output: String?
    ) {
        if (!BuildConfig.DEBUG) return
        if (output.isNullOrBlank()) {
            Log.d(
                TAG,
                "[${nowStr()}] ⚪ [STAGE:$stage in ${durationMs}ms] mode=${mode.code} | \"${compact(input)}\" -> <empty/rejected>"
            )
        } else {
            Log.i(
                TAG,
                "[${nowStr()}] ⚙️ [STAGE:$stage in ${durationMs}ms] mode=${mode.code} | \"${compact(input)}\" -> \"${compact(output)}\""
            )
        }
    }

    fun logStageBatch(
        stage: String,
        mode: TranslationMode,
        durationMs: Long,
        inputs: List<String>,
        outputs: Map<Int, String>
    ) {
        if (!BuildConfig.DEBUG) return
        val sb = StringBuilder()
        sb.appendLine("[${nowStr()}] ⚙️ [STAGE:$stage in ${durationMs}ms] mode=${mode.code} count=${outputs.size}/${inputs.size}")
        inputs.forEachIndexed { idx, src ->
            val prefix = if (idx == inputs.lastIndex) "└─" else "├─"
            val out = outputs[idx]?.let { "\"${compact(it)}\"" } ?: "<miss>"
            sb.appendLine("   $prefix [$idx] \"${compact(src)}\" -> $out")
        }
        Log.i(TAG, sb.toString().trimEnd())
    }

    fun logAiBatchSuccess(
        mode: TranslationMode,
        genre: MovieGenre,
        engineTag: String,
        modelDetail: String,
        durationMs: Long,
        contextCount: Int,
        targets: List<AiTargetItem>,
        translations: Map<Int, String>
    ) {
        if (!BuildConfig.DEBUG) return
        val detail = if (modelDetail.isNotBlank()) " | $modelDetail" else ""
        val sb = StringBuilder()
        sb.appendLine(
            "[${nowStr()}] ✨ [AI_BATCH:$engineTag$detail in ${durationMs}ms] " +
                "mode=${mode.code} genre=${genre.code} ctx=$contextCount targets=${targets.size}"
        )
        targets.forEachIndexed { idx, target ->
            val prefix = if (idx == targets.lastIndex) "└─" else "├─"
            val refined = translations[target.id]?.let { "\"${compact(it)}\"" } ?: "<kept draft>"
            sb.appendLine(
                "   $prefix [${target.id}] \"${compact(target.sourceText)}\" | " +
                    "draft=\"${compact(target.currentVietnamese)}\" => ai=$refined"
            )
        }
        Log.i(TAG, sb.toString().trimEnd())
    }

    fun logAiBatchStatus(
        mode: TranslationMode,
        status: String,
        durationMs: Long,
        contextCount: Int,
        targetCount: Int
    ) {
        if (!BuildConfig.DEBUG) return
        Log.w(
            TAG,
            "[${nowStr()}] ⚠️ [AI_BATCH:$status in ${durationMs}ms] mode=${mode.code} ctx=$contextCount targets=$targetCount"
        )
    }

    fun logOutput(
        reason: String,
        mode: TranslationMode,
        state: SubtitleState
    ) {
        if (!BuildConfig.DEBUG) return
        val kind = when {
            state.translatedText.isBlank() -> "EMPTY"
            state.isDraft -> "DRAFT"
            state.hasDraftLastLine -> "MIXED_DRAFT"
            else -> "FINAL"
        }
        val origPart = if (state.originalText.isNotBlank()) {
            "orig=\"${compact(state.originalText)}\" => "
        } else {
            ""
        }
        Log.i(
            TAG,
            "[${nowStr()}] 📤 [OUTPUT:$kind] mode=${mode.code} reason=$reason | ${origPart}out=\"${compact(state.translatedText)}\""
        )
    }
}
