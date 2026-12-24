package com.example.aitranslator.livecaption

import android.graphics.Rect
import android.util.Log
import com.example.aitranslator.BuildConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object LiveCaptionLogger {
    private const val TAG = "LC_METRICS"

    private val timeFormatThreadLocal = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }

    private fun currentTime(): String = timeFormatThreadLocal.get()!!.format(Date())

    // ==========================================
    // 1. LOG ĐỌC TỪ SERVICE (ACCESSIBILITY INTERCEPT)
    // ==========================================
    fun logIntercept(
        rawNodes: List<String>,
        fullRawText: String,
        smartChunks: List<String>,
        bounds: Rect,
        reason: String
    ) {
        if (!BuildConfig.DEBUG) return
        val t = currentTime()
        val sb = StringBuilder()
        sb.appendLine("[$t] 📥 [INTERCEPT] Accessibility Event:")
        sb.appendLine("   ├─ Raw Nodes (${rawNodes.size}): ${rawNodes.joinToString(" | ") { "\"$it\"" }}")
        sb.appendLine("   ├─ Full Raw Text: \"$fullRawText\"")
        sb.appendLine("   ├─ Bounds: [${bounds.left}, ${bounds.top}, ${bounds.width()}x${bounds.height()}]")
        sb.appendLine("   ├─ Smart Chunks (${smartChunks.size}): ${smartChunks.joinToString(" ↵ ") { "\"$it\"" }}")
        sb.appendLine("   └─ 🚀 EMITTED TO BRIDGE ($reason)")
        Log.i(TAG, sb.toString().trimEnd())
    }

    fun logInterceptWindowClosed() {
        if (!BuildConfig.DEBUG) return
        val t = currentTime()
        Log.i(TAG, "[$t] 🛑 [INTERCEPT] Live Caption window closed/hidden -> emit isVisible = false")
    }

    // ==========================================
    // 2. LOG DỊCH (TRANSLATION PIPELINE)
    // ==========================================
    fun logTranslateCacheHit(input: String, cachedTranslation: String) {
        if (!BuildConfig.DEBUG) return
        val t = currentTime()
        Log.i(TAG, "[$t] ⚡ [TRANSLATE:CACHE_HIT] \"$input\" -> \"$cachedTranslation\"")
    }

    fun logTranslateResult(
        input: String,
        output: String,
        durationMs: Long,
        isCached: Boolean,
        engine: String = "ML_KIT"
    ) {
        if (!BuildConfig.DEBUG) return
        val t = currentTime()
        val cacheTag = if (isCached) " [SAVED_TO_CACHE]" else " [DRAFT_NO_CACHE]"
        Log.i(TAG, "[$t] 🌐 [TRANSLATE:$engine in ${durationMs}ms] \"$input\" -> \"$output\"$cacheTag")
    }

    fun logTranslateFailed(input: String, error: String) {
        if (!BuildConfig.DEBUG) return
        val t = currentTime()
        Log.w(TAG, "[$t] ❌ [TRANSLATE:FAILED] \"$input\" | Error: $error")
    }

    // ==========================================
    // 3. LOG HIỂN THỊ MÀN HÌNH & THỜI GIAN HIỆN (DISPLAY DWELL TIME)
    // ==========================================
    data class LineDisplayInfo(
        val text: String,
        val firstShownMs: Long
    )

    private val activeLines = mutableListOf<LineDisplayInfo>()

    @Synchronized
    fun logDisplayUpdate(renderedText: String) {
        if (!BuildConfig.DEBUG) return
        val now = System.currentTimeMillis()
        val t = currentTime()
        val newLines = if (renderedText.isBlank()) emptyList() else renderedText.split("\n").map { it.trim() }.filter { it.isNotEmpty() }

        val sb = StringBuilder()
        sb.appendLine("[$t] 🖥️ [DISPLAY_UPDATE] Cập nhật giao diện phụ đề:")

        val remaining = mutableListOf<LineDisplayInfo>()
        for (active in activeLines) {
            val stillPresent = newLines.contains(active.text)
            if (stillPresent) {
                remaining.add(active)
            } else {
                val dwellMs = now - active.firstShownMs
                val status = if (dwellMs < 1200L) "⚠️ [QUÁ NHANH < 1.2s - KHÓ ĐỌC!]" else if (dwellMs < 2000L) "⚡ [VỪA ĐỦ 1.2s-2.0s]" else "✅ [TỐT >= 2.0s]"
                sb.appendLine("   ├─ 🔻 [BIẾN MẤT] \"${active.text}\"")
                sb.appendLine("   │    └─ Thời gian hiện: ${dwellMs}ms (~${String.format(Locale.US, "%.1f", dwellMs / 1000f)}s) $status")
            }
        }

        val updatedActive = mutableListOf<LineDisplayInfo>()
        newLines.forEachIndexed { index, lineText ->
            val existing = remaining.find { it.text == lineText }
            if (existing != null) {
                val currentAgeMs = now - existing.firstShownMs
                sb.appendLine("   ├─ 🔁 [DUY TRÌ] Dòng #${index + 1}: \"$lineText\" (Đã hiện: ${currentAgeMs}ms)")
                updatedActive.add(existing)
            } else {
                sb.appendLine("   ├─ 🟢 [MỚI HIỆN] Dòng #${index + 1}: \"$lineText\"")
                updatedActive.add(LineDisplayInfo(lineText, now))
            }
        }

        activeLines.clear()
        activeLines.addAll(updatedActive)

        if (newLines.isNotEmpty()) {
            sb.appendLine("   └─ 📺 [MÀN HÌNH HIỆN TẠI - ${newLines.size} dòng]:")
            newLines.forEachIndexed { idx, s ->
                val lineInfo = updatedActive.getOrNull(idx)
                val ageMs = if (lineInfo != null) now - lineInfo.firstShownMs else 0L
                sb.appendLine("       [Dòng ${idx + 1} (${ageMs}ms)]: \"$s\"")
            }
        } else {
            sb.appendLine("   └─ 📺 [MÀN HÌNH HIỆN TẠI]: TRỐNG (Đã xóa hết phụ đề)")
        }

        Log.i(TAG, sb.toString().trimEnd())
    }

    @Synchronized
    fun logOverlayCleared(reason: String) {
        if (!BuildConfig.DEBUG) {
            activeLines.clear()
            return
        }
        val now = System.currentTimeMillis()
        val t = currentTime()
        val sb = StringBuilder()
        sb.appendLine("[$t] 🧹 [DISPLAY_CLEAR] Lý do: $reason")
        for ((text, firstShownMs) in activeLines) {
            val dwellMs = now - firstShownMs
            val status = if (dwellMs < 1200L) "⚠️ [QUÁ NHANH < 1.2s]" else "✅ [TỐT >= 1.2s]"
            sb.appendLine("   ├─ 🔻 [XÓA] \"$text\" | Đã hiển thị: ${dwellMs}ms $status")
        }
        activeLines.clear()
        sb.appendLine("   └─ 📺 Màn hình đã xóa sạch")
        Log.i(TAG, sb.toString().trimEnd())
    }
}
