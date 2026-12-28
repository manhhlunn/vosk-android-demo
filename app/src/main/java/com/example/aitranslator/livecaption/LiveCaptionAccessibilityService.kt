package com.example.aitranslator.livecaption

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.example.aitranslator.BuildConfig
import java.lang.ref.WeakReference

class LiveCaptionAccessibilityService : AccessibilityService() {

    internal data class CaptionBoundsCandidate(
        val text: String,
        val width: Int,
        val height: Int
    )

    companion object {
        private const val TAG = "LiveCaptionInterceptor"
        private const val PACKAGE_GOOGLE_AS = "com.google.android.as"
        private const val HIDE_DEBOUNCE_WINDOW_GONE_MS = 500L
        private const val HIDE_DEBOUNCE_EMPTY_TEXT_MS = 1200L
        private const val DOT_PLACEHOLDER = "\uE000"

        // Loại bỏ mọi thẻ hiệu ứng âm thanh trong ngoặc (...) hoặc [...] của Live Caption (nhưng giữ nguyên lời thoại đi kèm)
        private val BRACKETED_SOUND_CUE_REGEX = Regex("\\s*[(\\[]\\s*[^()\\[\\]]{1,45}\\s*[)\\]]\\s*")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val SENTENCE_SPLIT_REGEX = Regex("(?<=[.!?…\\n])\\s+|(?<=[。！？])\\s*|\\n+|\\s+(?=[-–—]\\s+)")
        // Bảo vệ các danh xưng/từ viết tắt phổ biến trong phim để không cắt gãy câu
        private val ABBREVIATION_REGEX = Regex(
            "\\b(?:Mr|Mrs|Ms|Dr|Prof|Sr|Jr|St|Mt|vs|No|Capt|Lt|Sgt|Gen|Col|Rev|etc)\\.|\\b(?:U\\.S|a\\.m|p\\.m|e\\.g|i\\.e)\\.",
            RegexOption.IGNORE_CASE
        )
        private val SYSTEM_CONTROLS = setOf(
            "Live Caption", "Phụ đề trực tiếp", "Settings", "Cài đặt",
            "Close", "Đóng", "Expand", "Mở rộng", "Collapse", "Thu gọn",
            "Tiếng Anh", "Tiếng Trung", "Tiếng Nhật", "Tiếng Nga",
            "Tiếng Việt", "Tiếng Hàn", "Tiếng Pháp", "Tiếng Đức", "Tiếng Tây Ban Nha",
            "English", "Chinese", "Japanese", "Russian", "Korean",
            "Vietnamese", "French", "German", "Spanish"
        )
        private val SYSTEM_HEADER_PREFIXES = listOf("Live Caption", "Phụ đề trực tiếp")
        private val TRAILING_LOCALE_SUFFIX_REGEX = Regex("\\s*\\([^()]{1,35}\\)\\s*$")

        /**
         * Chọn node chính của Live Caption (nội dung thoại dài nhất, hòa thì ưu tiên khung rộng hơn)
         * để các nút/nhãn phụ thoáng qua không cướp tọa độ khung phụ đề.
         */
        internal fun pickPrimaryCaptionIndex(candidates: List<CaptionBoundsCandidate>): Int {
            var bestIdx = -1
            var bestLen = -1
            var bestWidth = -1
            candidates.forEachIndexed { idx, candidate ->
                if (candidate.width <= 0 || candidate.height <= 0) return@forEachIndexed
                val len = candidate.text.trim().length
                if (len > bestLen || (len == bestLen && candidate.width > bestWidth)) {
                    bestIdx = idx
                    bestLen = len
                    bestWidth = candidate.width
                }
            }
            return bestIdx
        }

        @Volatile
        private var instanceRef: WeakReference<LiveCaptionAccessibilityService>? = null

        fun requestSnapshot() {
            instanceRef?.get()?.triggerWindowScanAsync()
        }

        fun resetState() {
            instanceRef?.get()?.resetInternalStateAsync()
        }

        internal fun isSystemControl(text: String): Boolean {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return false
            if (SYSTEM_CONTROLS.any { trimmed.equals(it, ignoreCase = true) }) return true
            val withoutLocale = trimmed.replace(TRAILING_LOCALE_SUFFIX_REGEX, "").trim()
            if (
                withoutLocale.isNotEmpty() &&
                withoutLocale != trimmed &&
                SYSTEM_CONTROLS.any { withoutLocale.equals(it, ignoreCase = true) }
            ) {
                return true
            }
            return SYSTEM_HEADER_PREFIXES.any { trimmed.startsWith(it, ignoreCase = true) }
        }

        internal fun shouldHandleEvent(eventType: Int, packageName: CharSequence?): Boolean {
            return eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || packageName?.toString() == PACKAGE_GOOGLE_AS
        }

        private fun isIncompleteSoundCue(line: String): Boolean {
            if (line.startsWith("(") && !line.contains(")")) return true
            if (line.startsWith("[") && !line.contains("]")) return true
            return false
        }

        internal fun cleanCollectedLines(collectedLines: List<String>): String {
            val cleanedLines = mutableListOf<String>()
            var lastNodeLines: List<String>? = null

            for (rawNode in collectedLines) {
                val nodeLines = rawNode.split("\n")
                    .map { raw ->
                        raw.trim()
                            .replace(BRACKETED_SOUND_CUE_REGEX, " ")
                            .replace(WHITESPACE_REGEX, " ")
                            .trim()
                    }
                    .filter { line ->
                        line.isNotEmpty() &&
                            !isIncompleteSoundCue(line) &&
                            !isSystemControl(line) &&
                            !line.contains("Tải Tiếng", ignoreCase = true)
                    }
                if (nodeLines.isEmpty()) continue
                if (nodeLines == lastNodeLines) continue
                lastNodeLines = nodeLines

                for (line in nodeLines) {
                    if (cleanedLines.isEmpty() || cleanedLines.last() != line) {
                        cleanedLines.add(line)
                    }
                }
            }

            return cleanedLines.joinToString(" ")
        }

        /**
         * Tách câu thông minh (bảo vệ danh xưng viết tắt như Mr./Dr./Capt./U.S.) và giữ lại tối đa [maxSentences] câu mới nhất.
         */
        internal fun extractSmartChunk(
            fullText: String,
            maxSentences: Int = 12,
            maxChars: Int = 900
        ): String {
            if (fullText.isBlank()) return ""

            val protected = ABBREVIATION_REGEX.replace(fullText) { m ->
                m.value.replace(".", DOT_PLACEHOLDER)
            }

            val sentences = protected.split(SENTENCE_SPLIT_REGEX)
                .map { it.replace(DOT_PLACEHOLDER, ".").trim() }
                .filter { it.isNotEmpty() }

            if (sentences.isEmpty()) return ""

            val selected = mutableListOf<String>()
            var currentLength = 0

            for (i in sentences.indices.reversed()) {
                val s = sentences[i]
                val addedLen = if (currentLength == 0) s.length else s.length + 1

                if (currentLength + addedLen <= maxChars && selected.size < maxSentences) {
                    selected.add(0, s)
                    currentLength += addedLen
                } else {
                    if (selected.isEmpty()) {
                        selected.add(s)
                    }
                    break
                }
            }

            return selected.joinToString("\n")
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastCaptionText: String = ""
    private var lastBounds = Rect()
    private var isCurrentlyVisible = false
    private var lastDiagLogTime = 0L
    private var hideScheduled = false
    private var scheduledHideDelayMs = Long.MAX_VALUE

    private val pendingHideRunnable = Runnable {
        hideScheduled = false
        scheduledHideDelayMs = Long.MAX_VALUE
        if (isCurrentlyVisible) {
            isCurrentlyVisible = false
            lastCaptionText = ""
            LiveCaptionLogger.logInterceptWindowClosed()
            LiveCaptionBridge.emitCaption("", Rect(), isVisible = false)
        }
    }

    private fun scheduleHide(delayMs: Long) {
        if (!isCurrentlyVisible) return
        if (!hideScheduled || delayMs < scheduledHideDelayMs) {
            mainHandler.removeCallbacks(pendingHideRunnable)
            hideScheduled = true
            scheduledHideDelayMs = delayMs
            mainHandler.postDelayed(pendingHideRunnable, delayMs)
        }
    }

    private fun cancelScheduledHide() {
        if (hideScheduled) {
            mainHandler.removeCallbacks(pendingHideRunnable)
            hideScheduled = false
            scheduledHideDelayMs = Long.MAX_VALUE
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
        try {
            val info = serviceInfo ?: AccessibilityServiceInfo()
            info.eventTypes =
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOWS_CHANGED
            info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            info.flags = info.flags or
                AccessibilityServiceInfo.DEFAULT or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            info.notificationTimeout = 60
            serviceInfo = info
        } catch (e: Exception) {
            Log.w(TAG, "Lỗi cập nhật serviceInfo: ${e.message}")
        }
        if (BuildConfig.DEBUG) {
            Log.i(TAG, "✅ LiveCaptionAccessibilityService connected")
        }
        if (LiveCaptionBridge.isActive) {
            triggerWindowScanAsync()
        }
    }

    private fun resetInternalStateAsync() {
        mainHandler.post {
            cancelScheduledHide()
            isCurrentlyVisible = false
            lastCaptionText = ""
            lastBounds.setEmpty()
        }
    }

    private fun triggerWindowScanAsync() {
        mainHandler.post {
            if (LiveCaptionBridge.isActive) {
                scanWindowsAndEmit(event = null)
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (!LiveCaptionBridge.isActive) {
            return
        }
        if (!shouldHandleEvent(event.eventType, event.packageName)) {
            return
        }
        scanWindowsAndEmit(event)
    }

    private fun scanWindowsAndEmit(event: AccessibilityEvent?) {
        try {
            val allWindows = try { windows } catch (_: Exception) { emptyList() }
            val collectedLines = mutableListOf<String>()
            val allBoundsCandidates = mutableListOf<Pair<CaptionBoundsCandidate, Rect>>()
            val detectedBounds = Rect()
            var foundGoogleAsWindow = false

            for (window in allWindows) {
                val root = try { window.root } catch (_: Exception) { null } ?: continue
                if (root.packageName == PACKAGE_GOOGLE_AS) {
                    foundGoogleAsWindow = true
                    val candidateLines = mutableListOf<String>()
                    val windowBoundsCandidates = mutableListOf<Pair<CaptionBoundsCandidate, Rect>>()
                    traverseCaptionWindow(root, candidateLines, windowBoundsCandidates)
                    if (windowBoundsCandidates.isEmpty() && candidateLines.isNotEmpty()) {
                        val fallbackRect = Rect()
                        try { window.getBoundsInScreen(fallbackRect) } catch (_: Exception) {}
                        if (!fallbackRect.isEmpty) {
                            windowBoundsCandidates.add(
                                CaptionBoundsCandidate(
                                    text = candidateLines.joinToString(" "),
                                    width = fallbackRect.width(),
                                    height = fallbackRect.height()
                                ) to fallbackRect
                            )
                        }
                    }
                    if (candidateLines.isNotEmpty()) {
                        collectedLines.addAll(candidateLines)
                        allBoundsCandidates.addAll(windowBoundsCandidates)
                    }
                }
            }

            if (!foundGoogleAsWindow && collectedLines.isEmpty() && event?.packageName == PACKAGE_GOOGLE_AS) {
                foundGoogleAsWindow = true
                var curr: AccessibilityNodeInfo? = try { event.source } catch (_: Exception) { null }
                while (curr != null) {
                    val nextParent = try { curr.parent } catch (_: Exception) { null } ?: break
                    curr = nextParent
                }
                if (curr != null) {
                    traverseCaptionWindow(curr, collectedLines, allBoundsCandidates)
                }
            }

            val primaryIdx = pickPrimaryCaptionIndex(allBoundsCandidates.map { it.first })
            if (primaryIdx >= 0) {
                detectedBounds.set(allBoundsCandidates[primaryIdx].second)
            }

            if (collectedLines.isEmpty()) {
                val delayMs = if (foundGoogleAsWindow) HIDE_DEBOUNCE_EMPTY_TEXT_MS else HIDE_DEBOUNCE_WINDOW_GONE_MS
                scheduleHide(delayMs)
                if (BuildConfig.DEBUG && event != null) {
                    val now = System.currentTimeMillis()
                    if (now - lastDiagLogTime > 3000L) {
                        lastDiagLogTime = now
                        val pkgList = allWindows.mapNotNull {
                            try { it.root?.packageName?.toString() } catch (_: Exception) { null }
                        }.distinct()
                        Log.d(
                            TAG,
                            "onAccessibilityEvent(${AccessibilityEvent.eventTypeToString(event.eventType)}, pkg=${event.packageName}) | foundAs=$foundGoogleAsWindow | windows=$pkgList"
                        )
                    }
                }
                return
            }

            if (detectedBounds.isEmpty && !lastBounds.isEmpty) {
                detectedBounds.set(lastBounds)
            }

            val fullRawText = cleanCollectedLines(collectedLines)
            val latestCleanText = extractSmartChunk(fullText = fullRawText, maxSentences = 12, maxChars = 900)

            if (latestCleanText.isNotEmpty()) {
                cancelScheduledHide()

                val boundsChanged = detectedBounds != lastBounds
                val textChanged = latestCleanText != lastCaptionText
                val bridgeNotVisible = LiveCaptionBridge.lastCaptionData?.isVisible != true

                if (textChanged || boundsChanged || !isCurrentlyVisible || bridgeNotVisible) {
                    val reason = when {
                        textChanged -> "Text thay đổi"
                        boundsChanged -> "Tọa độ thay đổi"
                        !isCurrentlyVisible -> "Mới xuất hiện"
                        else -> "Bridge cần sync"
                    }
                    isCurrentlyVisible = true
                    lastCaptionText = latestCleanText
                    lastBounds.set(detectedBounds)

                    val smartChunkLines = latestCleanText.split("\n").filter { it.isNotBlank() }
                    LiveCaptionLogger.logIntercept(
                        rawNodes = collectedLines,
                        fullRawText = fullRawText,
                        smartChunks = smartChunkLines,
                        bounds = detectedBounds,
                        reason = reason
                    )
                    LiveCaptionBridge.emitCaption(
                        text = latestCleanText,
                        bounds = detectedBounds,
                        isVisible = true
                    )
                }
            } else {
                scheduleHide(HIDE_DEBOUNCE_EMPTY_TEXT_MS)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Lỗi onAccessibilityEvent: ${e.message}", e)
        }
    }

    private fun traverseCaptionWindow(
        node: AccessibilityNodeInfo?,
        collector: MutableList<String>,
        boundsCandidates: MutableList<Pair<CaptionBoundsCandidate, Rect>>
    ) {
        if (node == null) return

        try {
            val text = node.text?.toString()?.trim()

            if (!text.isNullOrEmpty() && !isSystemControl(text)) {
                collector.add(text)

                val nodeRect = Rect()
                node.getBoundsInScreen(nodeRect)

                val parent = try { node.parent } catch (_: Exception) { null }
                val parentRect = Rect()
                parent?.getBoundsInScreen(parentRect)

                val chosenRect = when {
                    parentRect.width() > 100 && parentRect.height() > 30 -> parentRect
                    nodeRect.width() > 0 && nodeRect.height() > 0 -> nodeRect
                    else -> null
                }
                if (chosenRect != null) {
                    boundsCandidates.add(
                        CaptionBoundsCandidate(
                            text = text,
                            width = chosenRect.width(),
                            height = chosenRect.height()
                        ) to chosenRect
                    )
                }
            }

            for (i in 0 until node.childCount) {
                val child = try { node.getChild(i) } catch (_: Exception) { null }
                if (child != null) {
                    traverseCaptionWindow(child, collector, boundsCandidates)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Lỗi duyệt node: ${e.message}")
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "Dịch vụ bị gián đoạn")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cancelScheduledHide()
        instanceRef = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelScheduledHide()
        instanceRef = null
        if (BuildConfig.DEBUG) {
            Log.i(TAG, "Dịch vụ đã hủy")
        }
    }
}
