package com.example.aitranslator.livecaption

import android.graphics.Rect
import android.util.Log
import com.example.aitranslator.BuildConfig
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.translation.AiDialogueBatcher
import com.example.aitranslator.translation.SubtitleDisplaySegment
import com.example.aitranslator.translation.TranslationPipeline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private class SimpleLruCache<K, V>(private val maxSize: Int) {
    private val map = object : LinkedHashMap<K, V>(maxSize, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > maxSize
    }

    @Synchronized
    fun get(key: K): V? = map[key]

    @Synchronized
    fun put(key: K, value: V) {
        map[key] = value
    }

    @Synchronized
    fun evictAll() {
        map.clear()
    }
}

class LiveCaptionCoordinator internal constructor(
    private val scope: CoroutineScope,
    private val translationPipeline: TranslationPipeline,
    private val isLiveCaptionActive: () -> Boolean,
    private val onUpdateOverlayBounds: suspend (Rect) -> Unit,
    cacheCapacity: Int = 250,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    constructor(
        scope: CoroutineScope,
        translationPipeline: TranslationPipeline,
        isLiveCaptionActive: () -> Boolean,
        onUpdateOverlayBounds: suspend (Rect) -> Unit
    ) : this(
        scope = scope,
        translationPipeline = translationPipeline,
        isLiveCaptionActive = isLiveCaptionActive,
        onUpdateOverlayBounds = onUpdateOverlayBounds,
        cacheCapacity = 250,
        clockMs = { System.currentTimeMillis() }
    )

    internal data class RollingEntry(
        val source: String,
        val key: String,
        val translation: String? = null,
        val isAiRefined: Boolean = false,
        val isSettled: Boolean = false
    )

    companion object {
        private const val TAG = "AITranslator"
        private const val AUTO_CLEAR_DELAY_MS = 12_000L
        private const val MOVIE_DRAFT_DEBOUNCE_LATIN_MS = 450L
        private const val MOVIE_DRAFT_DEBOUNCE_CJK_MS = 500L
        private const val MOVIE_DRAFT_MAX_WAIT_MS = 1_000L
        private const val GOOGLE_UPGRADE_GRACE_MS = 260L
        private const val TRIVIAL_RETRY_BACKOFF_MS = 2_000L
        const val MAX_ROLLING_HISTORY_SENTENCES = TranslationPipeline.ROLLING_HISTORY_MAX_SENTENCES

        private val ENGLISH_TRAILING_STOPWORDS = setOf(
            "a", "an", "the", "to", "of", "in", "on", "at", "for", "and", "or", "but",
            "is", "are", "was", "were", "be", "that", "this", "with", "from"
        )

        internal fun normalizeCacheKey(text: String): String =
            AiDialogueBatcher.normalizeCacheKey(text)

        internal fun countUnits(text: String, sourceLanguage: SourceLanguage): Int =
            AiDialogueBatcher.countUnits(text, sourceLanguage)

        internal fun needsAiContextRefinement(
            sourceText: String,
            key: String,
            alreadyRefined: Boolean,
            sourceLanguage: SourceLanguage = SourceLanguage.ENGLISH
        ): Boolean = AiDialogueBatcher.needsAiContextRefinement(
            sourceText = sourceText,
            key = key,
            alreadyRefined = alreadyRefined,
            sourceLanguage = sourceLanguage
        )

        internal fun adaptEndingPunctuation(rawSource: String, translated: String): String {
            val s = rawSource.trim()
            val t = translated.trim()
            if (s.isEmpty() || t.isEmpty()) return t
            val sourceLast = s.last()
            val targetLast = t.last()
            return when {
                (sourceLast == '?' || sourceLast == '？') && (targetLast == '.' || targetLast == ',') ->
                    t.dropLast(1) + '?'
                (sourceLast == '!' || sourceLast == '！') && (targetLast == '.' || targetLast == ',') ->
                    t.dropLast(1) + '!'
                (sourceLast == '.' || sourceLast == '。') && targetLast == ',' ->
                    t.dropLast(1) + '.'
                else -> t
            }
        }

        internal fun isCompleteSentence(
            line: String,
            index: Int,
            totalLines: Int
        ): Boolean {
            val t = line.trim()
            if (t.isEmpty()) return false
            if (
                t.endsWith(".") || t.endsWith("?") || t.endsWith("!") || t.endsWith("…") ||
                t.endsWith("。") || t.endsWith("？") || t.endsWith("！")
            ) {
                return true
            }
            return index < totalLines - 1
        }

        internal fun isCacheWorthy(line: String, index: Int, totalLines: Int): Boolean {
            val t = line.trim()
            return t.endsWith(".") || t.endsWith("?") || t.endsWith("!") || t.endsWith("…") || t.endsWith(",") ||
                t.endsWith("。") || t.endsWith("？") || t.endsWith("！") || t.endsWith("，") || t.endsWith("、") ||
                index < totalLines - 1
        }

        /**
         * Chống nhấp nháy/đảo nghĩa bản nháp trong Movie Mode:
         * - Bỏ qua câu đang nói dở quá ngắn (1 từ EN hoặc < 3 ký tự CJK).
         * - Bỏ qua re-translate nếu câu mới chỉ vừa thêm đúng 1 từ nối/mạo từ tiếng Anh (a, the, to, of...).
         */
        internal fun shouldSkipUnstableDraft(
            line: String,
            prevDraftLine: String,
            sourceLanguage: SourceLanguage
        ): Boolean {
            val trimmed = line.trim()
            val minUnits = if (sourceLanguage.usesSpaceSeparatedWords) 2 else 3
            if (countUnits(trimmed, sourceLanguage) < minUnits) return true

            if (sourceLanguage == SourceLanguage.ENGLISH && prevDraftLine.isNotEmpty()) {
                val prevNorm = prevDraftLine.trim().lowercase(Locale.ROOT)
                val currNorm = trimmed.lowercase(Locale.ROOT)
                if (currNorm.startsWith("$prevNorm ")) {
                    val appended = currNorm.removePrefix("$prevNorm ").trim()
                    if (appended in ENGLISH_TRAILING_STOPWORDS) {
                        return true
                    }
                }
            }
            return false
        }

        private fun isKeyExtension(
            baseKey: String,
            candidateKey: String,
            sourceLanguage: SourceLanguage
        ): Boolean {
            if (candidateKey.length <= baseKey.length) return false
            return if (sourceLanguage.usesSpaceSeparatedWords) {
                candidateKey.startsWith("$baseKey ")
            } else {
                baseKey.length >= 2 && candidateKey.startsWith(baseKey)
            }
        }

        private fun isLikelyAsrRevision(
            oldKey: String,
            newKey: String,
            sourceLanguage: SourceLanguage
        ): Boolean {
            if (oldKey == newKey) return true
            if (isKeyExtension(oldKey, newKey, sourceLanguage) || isKeyExtension(newKey, oldKey, sourceLanguage)) {
                return true
            }
            return if (sourceLanguage.usesSpaceSeparatedWords) {
                val oldWords = oldKey.split(' ').filter { it.isNotEmpty() }.toSet()
                val newWords = newKey.split(' ').filter { it.isNotEmpty() }.toSet()
                if (oldWords.isEmpty() || newWords.isEmpty()) return false
                val common = oldWords.count { it in newWords }
                val minSize = minOf(oldWords.size, newWords.size)
                common >= 1 && (common * 2 >= minSize || common >= 2)
            } else {
                val oldChars = oldKey.filterNot { it.isWhitespace() }.toSet()
                val newChars = newKey.filterNot { it.isWhitespace() }.toSet()
                if (oldChars.isEmpty() || newChars.isEmpty()) return false
                val common = oldChars.count { it in newChars }
                val minSize = minOf(oldChars.size, newChars.size)
                common >= 2 && common * 2 >= minSize
            }
        }

        /**
         * Gộp các câu đã hoàn tất từ khung Live Caption mới vào bộ đệm lịch sử cuộn (~15 câu gần nhất)
         * để không mất nội dung trước đó khi xuất hiện nhiều câu rất ngắn ("Ok.", "Hey.", "Ừ.").
         */
        internal fun mergeIntoRollingHistory(
            existing: List<RollingEntry>,
            incomingSources: List<String>,
            sourceLanguage: SourceLanguage = SourceLanguage.ENGLISH,
            maxEntries: Int = MAX_ROLLING_HISTORY_SENTENCES,
            activeDraftSource: String? = null,
            popReopenedLast: Boolean = true
        ): List<RollingEntry> {
            val draftKey = activeDraftSource?.trim()?.takeIf { it.isNotEmpty() }?.let { normalizeCacheKey(it) } ?: ""
            val incoming = incomingSources.mapNotNull { raw ->
                val trimmed = raw.trim()
                val key = normalizeCacheKey(trimmed)
                if (trimmed.isEmpty() || key.isEmpty()) null else RollingEntry(source = trimmed, key = key)
            }
            if (incoming.isEmpty()) {
                if (existing.isEmpty()) return emptyList()
                val lastKey = existing.last().key
                val draftReopensLast = draftKey.isNotEmpty() &&
                    (draftKey == lastKey || isKeyExtension(lastKey, draftKey, sourceLanguage))
                val trimmedExisting = if (draftReopensLast && popReopenedLast) existing.dropLast(1) else existing
                return trimmedExisting.takeLast(maxEntries)
            }
            if (existing.isEmpty()) return incoming.takeLast(maxEntries)

            val result = existing.toMutableList()

            // 1. Tìm đoạn hậu tố dài nhất của lịch sử khớp với tiền tố của khung mới
            val maxOverlap = minOf(result.size, incoming.size)
            var overlap = 0
            for (k in maxOverlap downTo 1) {
                var matches = true
                for (i in 0 until k) {
                    if (result[result.size - k + i].key != incoming[i].key) {
                        matches = false
                        break
                    }
                }
                if (matches) {
                    overlap = k
                    break
                }
            }

            if (overlap > 0) {
                for (i in 0 until overlap) {
                    val idx = result.size - overlap + i
                    result[idx] = result[idx].copy(source = incoming[i].source)
                }
                result.addAll(incoming.drop(overlap))
            } else {
                // 2. Khớp lùi về trước câu cuối của lịch sử:
                //    - Khi ASR bỏ dấu chấm tạm để mở lại câu cuối thành nháp ([A, B, C.] -> [A, B] + nháp "C...")
                //    - Hoặc khi ASR sửa nhẹ câu cuối vừa chốt ([A, B, C] -> [A, B, C'])
                var handledTailRevision = false
                if (result.size >= 2) {
                    val maxTailOverlap = minOf(result.size - 1, incoming.size)
                    var tailOverlap = 0
                    for (k in maxTailOverlap downTo 1) {
                        var matches = true
                        for (i in 0 until k) {
                            if (result[result.size - 1 - k + i].key != incoming[i].key) {
                                matches = false
                                break
                            }
                        }
                        if (matches) {
                            tailOverlap = k
                            break
                        }
                    }

                    if (tailOverlap > 0) {
                        val baseIdx = result.size - 1 - tailOverlap
                        if (tailOverlap == incoming.size) {
                            val lastKey = result.last().key
                            val draftReopensLast = draftKey.isNotEmpty() &&
                                isLikelyAsrRevision(lastKey, draftKey, sourceLanguage)
                            if (draftReopensLast) {
                                for (i in 0 until tailOverlap) {
                                    result[baseIdx + i] = result[baseIdx + i].copy(source = incoming[i].source)
                                }
                                if (popReopenedLast) {
                                    result.removeAt(result.lastIndex)
                                }
                                handledTailRevision = true
                            } else if (tailOverlap >= 2) {
                                for (i in 0 until tailOverlap) {
                                    result[baseIdx + i] = result[baseIdx + i].copy(source = incoming[i].source)
                                }
                                handledTailRevision = true
                            }
                        } else {
                            val replacement = incoming[tailOverlap]
                            val isRevision = tailOverlap >= 2 ||
                                isLikelyAsrRevision(result.last().key, replacement.key, sourceLanguage)
                            if (isRevision) {
                                for (i in 0 until tailOverlap) {
                                    result[baseIdx + i] = result[baseIdx + i].copy(source = incoming[i].source)
                                }
                                result[result.lastIndex] = replacement
                                result.addAll(incoming.drop(tailOverlap + 1))
                                handledTailRevision = true
                            }
                        }
                    }
                }

                if (!handledTailRevision) {
                    // 3. Nếu ASR sửa nhẹ 1 câu ở giữa khung nhưng câu sau vẫn khớp với cuối lịch sử
                    val anchorInIncoming = (1 until incoming.size).lastOrNull { idx ->
                        incoming[idx].key == result.last().key
                    }
                    if (anchorInIncoming != null) {
                        val replaceCount = minOf(anchorInIncoming + 1, result.size)
                        val startReplaceIdx = result.size - replaceCount
                        val alignedIncomingStart = anchorInIncoming + 1 - replaceCount
                        for (offset in 0 until replaceCount) {
                            val inc = incoming[alignedIncomingStart + offset]
                            val prev = result[startReplaceIdx + offset]
                            result[startReplaceIdx + offset] = if (prev.key == inc.key) {
                                prev.copy(source = inc.source)
                            } else {
                                inc
                            }
                        }
                        result.addAll(incoming.drop(anchorInIncoming + 1))
                    } else {
                        // 4. Nếu ASR nối dài câu cuối cùng thay vì tách câu mới (vd: "I went." -> "I went home.")
                        //    Hoặc lịch sử chỉ có 1 câu duy nhất và ASR sửa lại câu đó mà không giữ tiền tố
                        val lastKey = result.last().key
                        val firstIncoming = incoming.first()
                        if (
                            isKeyExtension(lastKey, firstIncoming.key, sourceLanguage) ||
                            (result.size == 1 && isLikelyAsrRevision(lastKey, firstIncoming.key, sourceLanguage))
                        ) {
                            result[result.lastIndex] = firstIncoming
                            result.addAll(incoming.drop(1))
                        } else {
                            result.addAll(incoming)
                        }
                    }
                }
            }

            return if (result.size > maxEntries) result.takeLast(maxEntries) else result
        }
    }

    private data class CachedLine(
        val translation: String,
        val isHighQuality: Boolean,
        val isAiRefined: Boolean = false,
        val isSettled: Boolean = false
    )

    private val liveCaptionLineCache = SimpleLruCache<String, CachedLine>(cacheCapacity)
    private val draftLineCache = SimpleLruCache<String, String>(60)
    private val pendingGoogleJobs = ConcurrentHashMap<String, Job>()
    private val trivialFailureTimestamps = ConcurrentHashMap<String, Long>()
    private val historyStateLock = Any()
    private val overlayDisplayLock = Any()
    private val jobStateLock = Any()
    private val languageGeneration = AtomicLong(0L)
    private val historyEpoch = AtomicLong(0L)

    init {
        translationPipeline.attachLiveCaptionAdapter(
            onInput = { data, skipDebounce -> handleCaptionData(data, skipDebounce) },
            resolveTranslation = { key -> liveCaptionLineCache.get(key)?.translation },
            onAiBatchRefined = { refinedItems, duration -> handleAiBatchRefined(refinedItems, duration) },
            onKeysSettledWithoutAi = { keys -> handleKeysSettledWithoutAi(keys) }
        )
    }

    private suspend fun handleKeysSettledWithoutAi(keys: Set<String>) {
        if (!isLiveCaptionActive() || keys.isEmpty()) return
        val gen = languageGeneration.get()

        // Cứu hộ ML Kit cho các câu ở chế độ 100% AI chưa từng dịch nhanh mà AI + HTTP đều lỗi
        val missingEntries = synchronized(historyStateLock) {
            if (gen != languageGeneration.get()) return
            for (key in keys) {
                val cached = liveCaptionLineCache.get(key)
                if (cached != null && !cached.isSettled) {
                    liveCaptionLineCache.put(key, cached.copy(isSettled = true))
                }
            }
            committedHistory
                .filter { entry ->
                    entry.key in keys &&
                        entry.translation.isNullOrBlank() &&
                        liveCaptionLineCache.get(entry.key) == null
                }
                .distinctBy { it.key }
        }
        val emergencyTranslations = HashMap<String, String>()
        for (entry in missingEntries) {
            val fallbackVi = translationPipeline.translateFast(entry.source)
            if (gen != languageGeneration.get()) return
            if (!fallbackVi.isNullOrBlank()) {
                emergencyTranslations[entry.key] = fallbackVi
            }
        }

        var updatedVisible = false
        applyTranslationResults {
            if (gen != languageGeneration.get()) return
            for ((key, fallbackVi) in emergencyTranslations) {
                liveCaptionLineCache.put(
                    key,
                    CachedLine(fallbackVi, isHighQuality = false, isAiRefined = false, isSettled = true)
                )
            }
            committedHistory = committedHistory.map { entry ->
                if (entry.key in keys && !entry.isSettled) {
                    updatedVisible = true
                    val resolved = entry.translation?.takeIf { it.isNotBlank() }
                        ?: emergencyTranslations[entry.key]?.let { adaptEndingPunctuation(entry.source, it) }
                    entry.copy(translation = resolved, isSettled = true)
                } else {
                    entry
                }
            }
        }
        if (updatedVisible && isLiveCaptionActive() && gen == languageGeneration.get()) {
            refreshOverlay()
        }
    }

    private suspend fun handleAiBatchRefined(
        refinedItems: List<AiDialogueBatcher.RefinedItem>,
        duration: Long
    ) {
        if (!isLiveCaptionActive()) return
        val gen = languageGeneration.get()
        val refinedMap = HashMap<String, CachedLine>(refinedItems.size)

        for (item in refinedItems) {
            val isAi = item.engineTag != "GOOGLE_HTTP_FALLBACK"
            refinedMap[item.key] = CachedLine(
                translation = item.translated,
                isHighQuality = true,
                isAiRefined = isAi,
                isSettled = true
            )
        }

        var updatedVisible = false
        applyTranslationResults {
            if (gen != languageGeneration.get()) return
            for (item in refinedItems) {
                val cachedLine = refinedMap[item.key] ?: continue
                liveCaptionLineCache.put(item.key, cachedLine)
                LiveCaptionLogger.logTranslateResult(
                    item.sourceText, item.translated, duration, isCached = true, engine = item.engineTag
                )
            }
            committedHistory = committedHistory.map { entry ->
                val refined = refinedMap[entry.key]
                if (refined != null) {
                    updatedVisible = true
                    entry.copy(
                        translation = adaptEndingPunctuation(entry.source, refined.translation),
                        isAiRefined = refined.isAiRefined,
                        isSettled = true
                    )
                } else {
                    entry
                }
            }
        }

        if (updatedVisible && isLiveCaptionActive() && gen == languageGeneration.get()) {
            refreshOverlay()
        }
    }

    @Volatile
    private var committedHistory: List<RollingEntry> = emptyList()

    @Volatile
    private var activeDraftLine: String? = null
    private var liveCaptionAutoClearJob: Job? = null
    private var liveCaptionTranslationJob: Job? = null
    private var inFlightTrivialKeys: Set<String> = emptySet()
    private var lastDisplayedSegments: List<SubtitleDisplaySegment> = emptyList()
    private var lastDisplayedHasDraft: Boolean = false

    private var lastDraftSourceLine: String = ""
    private var firstPendingDraftTimeMs: Long = 0L

    private fun replaceTranslationJob(
        trivialKeys: Set<String> = emptySet(),
        block: suspend CoroutineScope.() -> Unit
    ) {
        synchronized(jobStateLock) {
            liveCaptionTranslationJob?.cancel()
            inFlightTrivialKeys = trivialKeys
            liveCaptionTranslationJob = scope.launch {
                val selfJob = coroutineContext[Job]
                try {
                    block()
                } finally {
                    synchronized(jobStateLock) {
                        if (liveCaptionTranslationJob === selfJob) {
                            liveCaptionTranslationJob = null
                            inFlightTrivialKeys = emptySet()
                        }
                    }
                }
            }
        }
    }

    private fun cancelTranslationJob() {
        synchronized(jobStateLock) {
            liveCaptionTranslationJob?.cancel()
            liveCaptionTranslationJob = null
            inFlightTrivialKeys = emptySet()
        }
    }

    private fun cancelAutoClearJob() {
        synchronized(jobStateLock) {
            liveCaptionAutoClearJob?.cancel()
            liveCaptionAutoClearJob = null
        }
    }

    // Công bố kết quả và gia hạn thời gian đọc trong cùng khóa với bộ đếm im lặng.
    private inline fun applyTranslationResults(update: () -> Unit) {
        synchronized(jobStateLock) {
            val firstTranslation = synchronized(historyStateLock) {
                val before = committedHistory
                update()
                before.indices.any { i ->
                    before[i].translation.isNullOrBlank() && !committedHistory[i].translation.isNullOrBlank()
                }
            }
            if (firstTranslation) scheduleAutoClear()
        }
    }

    private fun hydrateHistoryEntries(entries: List<RollingEntry>): List<RollingEntry> =
        entries.map { entry ->
            val cached = liveCaptionLineCache.get(entry.key)
            val alreadyRefined = entry.isAiRefined || cached?.isAiRefined == true
            val settled = entry.isSettled ||
                cached?.isSettled == true ||
                !translationPipeline.willSentenceAwaitAi(entry.source, alreadyRefined = alreadyRefined)
            if (cached != null && (!entry.isAiRefined || cached.isAiRefined)) {
                entry.copy(
                    translation = adaptEndingPunctuation(entry.source, cached.translation),
                    isAiRefined = cached.isAiRefined,
                    isSettled = settled
                )
            } else if (settled != entry.isSettled) {
                entry.copy(isSettled = settled)
            } else {
                entry
            }
        }

    private fun hydrateCommittedHistory() {
        synchronized(historyStateLock) {
            committedHistory = hydrateHistoryEntries(committedHistory)
        }
    }

    private fun clearHistoryStateLockedAndBumpEpoch() {
        synchronized(historyStateLock) {
            historyEpoch.incrementAndGet()
            committedHistory = emptyList()
            activeDraftLine = null
        }
    }

    suspend fun handleCaptionData(captionData: CaptionData, skipDebounce: Boolean = false) {
        if (!isLiveCaptionActive()) return

        if (!captionData.isVisible) {
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "LiveCaption hidden/closed: xóa phụ đề floating window")
            }
            LiveCaptionLogger.logOverlayCleared("LiveCaption đóng / isVisible=false")
            cancelAutoClearJob()
            cancelTranslationJob()
            translationPipeline.updateAiActiveDraft(null)
            synchronized(jobStateLock) {
                lastDraftSourceLine = ""
                firstPendingDraftTimeMs = 0L
            }
            clearHistoryStateLockedAndBumpEpoch()
            synchronized(overlayDisplayLock) {
                lastDisplayedSegments = emptyList()
                lastDisplayedHasDraft = false
                translationPipeline.updateDirectSubtitle(
                    "",
                    hasDraftLastLine = false,
                    reason = "LIVE_CAPTION_HIDDEN",
                    segments = emptyList()
                )
            }
            return
        }

        val b = captionData.bounds
        val text = captionData.text.trim()
        if (text.isEmpty()) return
        scheduleAutoClear()

        if (b.width() > 0 && b.height() > 0) {
            onUpdateOverlayBounds(b)
        }

        val settings = SettingsRepository.settings.value
        val lang = translationPipeline.currentSourceLanguage
        val allLines = text.split("\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (allLines.isEmpty()) return

        val lastRawComplete = isCompleteSentence(allLines.last(), allLines.lastIndex, allLines.size)
        val incomingCommitted = if (lastRawComplete) allLines else allLines.dropLast(1)
        val rawDraft = if (lastRawComplete) null else allLines.last()

        val directAiOnly = translationPipeline.isDirectAiOnlyActive()
        val (committedSnapshot, clearedOldDraft) = synchronized(historyStateLock) {
            val prevHadDraft = activeDraftLine != null
            committedHistory = hydrateHistoryEntries(
                mergeIntoRollingHistory(
                    existing = committedHistory,
                    incomingSources = incomingCommitted,
                    sourceLanguage = lang,
                    maxEntries = MAX_ROLLING_HISTORY_SENTENCES,
                    activeDraftSource = rawDraft,
                    popReopenedLast = !directAiOnly
                )
            )
            if (directAiOnly) {
                activeDraftLine = null
            }
            committedHistory to (directAiOnly && prevHadDraft)
        }

        // Báo câu đang nói dở cho AI batcher để cắt sớm các câu đã hoàn chỉnh khi pending + draft >= ngưỡng từ
        // (bỏ qua nếu rawDraft chỉ là ASR mở lại chính câu cuối cùng vừa chốt)
        val draftReopensLast = rawDraft != null && committedSnapshot.isNotEmpty() && run {
            val dKey = normalizeCacheKey(rawDraft)
            val lastKey = committedSnapshot.last().key
            dKey.isNotEmpty() && isLikelyAsrRevision(lastKey, dKey, lang)
        }
        translationPipeline.updateAiActiveDraft(if (draftReopensLast) null else rawDraft)

        // Chế độ 100% AI: bỏ hoàn toàn dịch nháp đang nói dở & đẩy thẳng câu hoàn tất vào AI (0ms debounce, không qua ML Kit)
        if (directAiOnly) {
            synchronized(jobStateLock) {
                lastDraftSourceLine = ""
                firstPendingDraftTimeMs = 0L
            }
            val unsettledHistoryEntries = committedSnapshot.filter { entry ->
                val cached = liveCaptionLineCache.get(entry.key)
                val alreadySettled = entry.isSettled || cached?.isAiRefined == true || cached?.isSettled == true
                !alreadySettled && translationPipeline.willSentenceAwaitAi(entry.source, alreadyRefined = false)
            }
            if (incomingCommitted.isEmpty() && !clearedOldDraft && unsettledHistoryEntries.isEmpty()) return

            val gen = languageGeneration.get()
            val enqueuedKeys = HashSet<String>()
            for (entry in unsettledHistoryEntries) {
                if (enqueuedKeys.add(entry.key)) {
                    val cachedVi = liveCaptionLineCache.get(entry.key)?.translation ?: entry.translation.orEmpty()
                    recordDialogueAndMaybeEnqueueAi(entry.source, entry.key, currentVi = cachedVi)
                }
            }
            for (line in incomingCommitted) {
                val key = normalizeCacheKey(line)
                if (!enqueuedKeys.add(key)) continue
                val cached = liveCaptionLineCache.get(key)
                val alreadySettled = cached != null && (cached.isAiRefined || cached.isSettled)
                if (alreadySettled) continue
                if (translationPipeline.willSentenceAwaitAi(line, alreadyRefined = false)) {
                    recordDialogueAndMaybeEnqueueAi(line, key, currentVi = cached?.translation.orEmpty())
                }
            }

            // Quét toàn bộ committedSnapshot để không đánh rơi câu ngắn miễn AI ("Ok.") nếu job cũ vừa bị hủy
            val nowMs = clockMs()
            val needFastForTrivial = committedSnapshot
                .filter { entry ->
                    entry.translation.isNullOrBlank() &&
                        liveCaptionLineCache.get(entry.key) == null &&
                        !translationPipeline.willSentenceAwaitAi(entry.source, alreadyRefined = false) &&
                        run {
                            val failedAt = trivialFailureTimestamps[entry.key]
                            failedAt == null || (nowMs - failedAt) >= TRIVIAL_RETRY_BACKOFF_MS
                        }
                }
                .distinctBy { it.key }
                .map { entry ->
                    committedSnapshot.indexOfFirst { it.key == entry.key }.coerceAtLeast(0) to entry.source
                }

            if (needFastForTrivial.isNotEmpty()) {
                val targetTrivialKeys = needFastForTrivial.map { (_, line) -> normalizeCacheKey(line) }.toSet()
                val alreadyTranslatingSame = synchronized(jobStateLock) {
                    liveCaptionTranslationJob?.isActive == true &&
                        inFlightTrivialKeys.isNotEmpty() &&
                        inFlightTrivialKeys.containsAll(targetTrivialKeys)
                }
                if (alreadyTranslatingSame) {
                    refreshOverlay()
                } else {
                    replaceTranslationJob(trivialKeys = targetTrivialKeys) {
                        if (gen != languageGeneration.get()) return@replaceTranslationJob
                        val needGoogleFallback = mutableListOf<Pair<Int, String>>()
                        val fallbackLock = Mutex()
                        coroutineScope {
                            needFastForTrivial.map { (idx, line) ->
                                async {
                                    val ok = translateLineFastOrCached(line, idx, committedSnapshot.size, gen, waitForFastGoogle = false)
                                    if (!ok) {
                                        fallbackLock.withLock { needGoogleFallback.add(idx to line) }
                                    }
                                }
                            }.awaitAll()
                        }
                        if (gen != languageGeneration.get()) return@replaceTranslationJob
                        if (needGoogleFallback.isNotEmpty() && !translationPipeline.isLocalOnly()) {
                            val sortedMissing = needGoogleFallback.sortedBy { it.first }
                            val batchResults = translationPipeline.translateAccurateBatch(sortedMissing.map { it.second })
                            if (gen != languageGeneration.get()) return@replaceTranslationJob
                            sortedMissing.forEachIndexed { batchIdx, (_, line) ->
                                val translated = batchResults[batchIdx] ?: translationPipeline.translateAccurate(line)
                                if (!translated.isNullOrBlank()) {
                                    val key = normalizeCacheKey(line)
                                    liveCaptionLineCache.put(key, CachedLine(translated, isHighQuality = true, isSettled = true))
                                }
                            }
                        }
                        ensureActive()
                        val finishedAt = clockMs()
                        for ((_, line) in needFastForTrivial) {
                            val key = normalizeCacheKey(line)
                            if (liveCaptionLineCache.get(key) != null) {
                                trivialFailureTimestamps.remove(key)
                            } else {
                                trivialFailureTimestamps[key] = finishedAt
                            }
                        }
                        hydrateCommittedHistory()
                        refreshOverlay()
                    }
                }
            } else {
                refreshOverlay()
            }
            return
        }

        val currentLastDraft = synchronized(jobStateLock) { lastDraftSourceLine }
        val skipUnstableDraft = rawDraft != null &&
            settings.movieMode &&
            !skipDebounce &&
            shouldSkipUnstableDraft(rawDraft, currentLastDraft, lang)

        val preservedPrevDraft = if (skipUnstableDraft) {
            if (
                currentLastDraft.isNotEmpty() &&
                rawDraft.trim().lowercase(Locale.ROOT).startsWith("${currentLastDraft.trim().lowercase(Locale.ROOT)} ")
            ) {
                currentLastDraft
            } else {
                null
            }
        } else {
            null
        }

        val translatableDraft = if (skipUnstableDraft) null else rawDraft
        synchronized(historyStateLock) {
            activeDraftLine = translatableDraft ?: preservedPrevDraft
        }

        val linesToProcess = buildList {
            addAll(incomingCommitted)
            if (translatableDraft != null) add(translatableDraft)
        }
        val effectiveDraftPresent = translatableDraft != null

        if (linesToProcess.isEmpty()) {
            refreshOverlay()
            return
        }

        val allCached = linesToProcess.all { liveCaptionLineCache.get(normalizeCacheKey(it)) != null }

        if (allCached) {
            synchronized(jobStateLock) {
                lastDraftSourceLine = if (!effectiveDraftPresent) {
                    preservedPrevDraft ?: ""
                } else {
                    translatableDraft
                }
                firstPendingDraftTimeMs = 0L
            }
            linesToProcess.forEachIndexed { idx, line ->
                val key = normalizeCacheKey(line)
                val cached = liveCaptionLineCache.get(key)
                if (cached != null) {
                    LiveCaptionLogger.logTranslateCacheHit(line, adaptEndingPunctuation(line, cached.translation))
                    if (translationPipeline.shouldUseGoogleHttpDirectly()) {
                        scheduleGoogleUpgradeIfNeeded(line, idx, linesToProcess.size)
                    } else if (
                        !cached.isAiRefined &&
                        !cached.isSettled &&
                        isCompleteSentence(line, idx, linesToProcess.size) &&
                        translationPipeline.willSentenceAwaitAi(line, alreadyRefined = false)
                    ) {
                        recordDialogueAndMaybeEnqueueAi(line, key, cached.translation)
                    }
                }
            }
            hydrateCommittedHistory()
            refreshOverlay()
        } else {
            val lastLineComplete = !effectiveDraftPresent

            if (lastLineComplete || skipDebounce || !settings.movieMode) {
                synchronized(jobStateLock) {
                    firstPendingDraftTimeMs = 0L
                }
            }

            val gen = languageGeneration.get()
            val waitForFastGoogle = settings.movieMode && !skipDebounce
            replaceTranslationJob {
                val debounceMs = when {
                    skipDebounce -> 0L
                    !settings.movieMode -> 60L
                    lastLineComplete -> 80L
                    else -> {
                        val baseMs = if (!lang.usesSpaceSeparatedWords) {
                            MOVIE_DRAFT_DEBOUNCE_CJK_MS
                        } else {
                            MOVIE_DRAFT_DEBOUNCE_LATIN_MS
                        }
                        val now = clockMs()
                        synchronized(jobStateLock) {
                            if (firstPendingDraftTimeMs == 0L) {
                                firstPendingDraftTimeMs = now
                                baseMs
                            } else {
                                val elapsed = (now - firstPendingDraftTimeMs).coerceAtLeast(0L)
                                val remainingCap = (MOVIE_DRAFT_MAX_WAIT_MS - elapsed).coerceAtLeast(0L)
                                minOf(baseMs, remainingCap)
                            }
                        }
                    }
                }
                if (debounceMs > 0L) delay(debounceMs)
                if (gen != languageGeneration.get()) return@replaceTranslationJob

                // Dịch nhanh song song bằng ML Kit (và gom batch Google HTTP cho các dòng ML Kit chưa dịch được)
                val needGoogleFallback = mutableListOf<Pair<Int, String>>()
                val fallbackLock = Mutex()

                coroutineScope {
                    linesToProcess.mapIndexed { idx, line ->
                        async {
                            val ok = translateLineFastOrCached(line, idx, linesToProcess.size, gen, waitForFastGoogle)
                            if (!ok) {
                                fallbackLock.withLock { needGoogleFallback.add(idx to line) }
                            }
                        }
                    }.awaitAll()
                }
                if (gen != languageGeneration.get()) return@replaceTranslationJob

                if (translationPipeline.isLocalOnly()) {
                    // ML Kit có thể chưa tải xong model. AI Local dịch trực tiếp câu đã chốt.
                    for ((idx, line) in needGoogleFallback.sortedBy { it.first }) {
                        if (isCompleteSentence(line, idx, linesToProcess.size) &&
                            translationPipeline.willSentenceAwaitAi(line)
                        ) {
                            recordDialogueAndMaybeEnqueueAi(line, normalizeCacheKey(line), currentVi = "")
                        }
                    }
                } else if (needGoogleFallback.isNotEmpty()) {
                    // Gộp các dòng còn thiếu vào một yêu cầu Google HTTP.
                    val sortedMissing = needGoogleFallback.sortedBy { it.first }
                    val missingTexts = sortedMissing.map { it.second }
                    val t0 = clockMs()
                    val batchResults = translationPipeline.translateAccurateBatch(missingTexts)
                    val duration = (clockMs() - t0).coerceAtLeast(0L)
                    if (gen != languageGeneration.get()) return@replaceTranslationJob

                    sortedMissing.forEachIndexed { batchIdx, (origIdx, line) ->
                        val translated = batchResults[batchIdx] ?: translationPipeline.translateAccurate(line)
                        if (gen != languageGeneration.get()) return@replaceTranslationJob
                        if (!translated.isNullOrBlank()) {
                            val key = normalizeCacheKey(line)
                            val willCache = isCacheWorthy(line, origIdx, linesToProcess.size)
                            if (willCache) {
                                if (liveCaptionLineCache.get(key)?.isAiRefined != true) {
                                    val settled = !translationPipeline.willSentenceAwaitAi(line, alreadyRefined = false)
                                    liveCaptionLineCache.put(
                                        key,
                                        CachedLine(translated, isHighQuality = true, isSettled = settled)
                                    )
                                }
                            } else {
                                draftLineCache.put(key, translated)
                            }
                            LiveCaptionLogger.logTranslateResult(line, translated, duration, willCache, "GOOGLE_HTTP")
                            if (isCompleteSentence(line, origIdx, linesToProcess.size)) {
                                recordDialogueAndMaybeEnqueueAi(line, key, translated)
                            }
                        } else {
                            LiveCaptionLogger.logTranslateFailed(line, "Kết quả rỗng hoặc chưa phải tiếng Việt")
                            if (
                                isCompleteSentence(line, origIdx, linesToProcess.size) &&
                                translationPipeline.willSentenceAwaitAi(line)
                            ) {
                                recordDialogueAndMaybeEnqueueAi(line, normalizeCacheKey(line), currentVi = "")
                            }
                        }
                    }
                }

                ensureActive()
                hydrateCommittedHistory()
                synchronized(jobStateLock) {
                    if (liveCaptionTranslationJob === coroutineContext[Job]) {
                        lastDraftSourceLine = translatableDraft ?: preservedPrevDraft ?: ""
                        firstPendingDraftTimeMs = 0L
                    }
                }
                refreshOverlay()
            }
        }
    }

    private suspend fun translateLineFastOrCached(
        line: String,
        idx: Int,
        totalLines: Int,
        gen: Long,
        waitForFastGoogle: Boolean
    ): Boolean {
        val key = normalizeCacheKey(line)
        val cached = liveCaptionLineCache.get(key)
        if (cached != null) {
            LiveCaptionLogger.logTranslateCacheHit(line, adaptEndingPunctuation(line, cached.translation))
            if (translationPipeline.shouldUseGoogleHttpDirectly()) {
                scheduleGoogleUpgradeIfNeeded(line, idx, totalLines)
            } else if (
                !cached.isAiRefined &&
                !cached.isSettled &&
                isCompleteSentence(line, idx, totalLines) &&
                translationPipeline.willSentenceAwaitAi(line, alreadyRefined = false)
            ) {
                recordDialogueAndMaybeEnqueueAi(line, key, cached.translation)
            }
            return true
        }

        return try {
            val lang = translationPipeline.currentSourceLanguage
            val t0 = clockMs()
            val translated = translationPipeline.translateFast(line)
            val duration = (clockMs() - t0).coerceAtLeast(0L)
            if (gen != languageGeneration.get() || translated.isNullOrBlank()) return false

            val willCache = isCacheWorthy(line, idx, totalLines)
            val minUnitsForUpgrade = if (lang.usesSpaceSeparatedWords) 2 else 3
            val unitCount = countUnits(line, lang)
            val isHighQ = unitCount < minUnitsForUpgrade

            if (willCache) {
                if (liveCaptionLineCache.get(key)?.isAiRefined != true) {
                    val settled = !translationPipeline.willSentenceAwaitAi(line, alreadyRefined = false)
                    liveCaptionLineCache.put(
                        key,
                        CachedLine(translated, isHighQuality = isHighQ, isSettled = settled)
                    )
                }
            } else {
                draftLineCache.put(key, translated)
            }
            LiveCaptionLogger.logTranslateResult(line, translated, duration, willCache, "ML_KIT")

            var upgradedDirectly = false
            val useGoogleHttp = translationPipeline.shouldUseGoogleHttpDirectly()
            if (!isHighQ && useGoogleHttp) {
                val deferRefresh = AtomicBoolean(waitForFastGoogle)
                val googleJob = scheduleGoogleUpgradeIfNeeded(line, idx, totalLines, deferRefresh)
                if (waitForFastGoogle && googleJob != null) {
                    try {
                        withTimeoutOrNull(GOOGLE_UPGRADE_GRACE_MS) {
                            googleJob.join()
                        }
                    } finally {
                        deferRefresh.set(false)
                    }
                    upgradedDirectly = !googleJob.isActive && liveCaptionLineCache.get(key)?.isHighQuality == true
                }
            }
            // Nếu không dùng Google HTTP trực tiếp (Gemini / Local AI đang bật) hoặc Google chưa kịp xong -> đẩy vào AI ngay
            if (!upgradedDirectly && isCompleteSentence(line, idx, totalLines)) {
                recordDialogueAndMaybeEnqueueAi(line, key, translated)
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LiveCaptionLogger.logTranslateFailed(line, e.message ?: "Exception")
            Log.w(TAG, "Dịch dòng lỗi: ${e.message}")
            false
        }
    }

    private fun scheduleAutoClear() = synchronized(jobStateLock) {
        liveCaptionAutoClearJob?.cancel()
        liveCaptionAutoClearJob = scope.launch {
            val selfJob = coroutineContext[Job]
            delay(AUTO_CLEAR_DELAY_MS)
            translationPipeline.updateAiActiveDraft(null)
            ensureActive()
            synchronized(jobStateLock) {
                if (liveCaptionAutoClearJob !== selfJob) return@launch
                liveCaptionAutoClearJob = null
                cancelTranslationJob()
                lastDraftSourceLine = ""
                firstPendingDraftTimeMs = 0L
                synchronized(historyStateLock) {
                    historyEpoch.incrementAndGet()
                    // Im lặng chỉ xóa câu đã hiển thị. Đóng Live Caption vẫn xóa toàn bộ.
                    committedHistory = committedHistory.filter { !it.isSettled && it.translation.isNullOrBlank() }
                    activeDraftLine = null
                }
                LiveCaptionLogger.logOverlayCleared("Im lặng không có phụ đề mới")
                synchronized(overlayDisplayLock) {
                    lastDisplayedSegments = emptyList()
                    lastDisplayedHasDraft = false
                    translationPipeline.updateDirectSubtitle(
                        "",
                        hasDraftLastLine = false,
                        reason = "LIVE_CAPTION_HIDDEN",
                        segments = emptyList()
                    )
                }
            }
        }
    }

    private fun refreshOverlay() {
        val (snapshotHistory, draftSource, renderEpoch) = synchronized(historyStateLock) {
            Triple(committedHistory, activeDraftLine, historyEpoch.get())
        }

        var appendedDraftSegment = false
        val displaySegments = buildList {
            for (entry in snapshotHistory) {
                val cached = liveCaptionLineCache.get(entry.key)
                val keepEntryAi = entry.isAiRefined && !entry.translation.isNullOrBlank() && cached?.isAiRefined != true
                val rawVi = if (keepEntryAi) entry.translation else (cached?.translation ?: entry.translation)
                val isAiRefined = if (keepEntryAi) true else (cached?.isAiRefined ?: entry.isAiRefined)
                val isSettled = entry.isSettled ||
                    cached?.isSettled == true ||
                    !translationPipeline.willSentenceAwaitAi(entry.source, alreadyRefined = isAiRefined)
                if (!rawVi.isNullOrBlank()) {
                    val adapted = adaptEndingPunctuation(entry.source, rawVi)
                    val formatted = TranslationPipeline.formatDisplayTranslation(adapted)
                    if (formatted.isNotEmpty()) {
                        add(SubtitleDisplaySegment(text = formatted, isSettled = isSettled))
                    }
                } else if (!isSettled) {
                    // Giữ rào chặn thứ tự khi câu đang chờ AI trực tiếp (chế độ 100% AI, chưa có bản ML Kit)
                    add(SubtitleDisplaySegment(text = "", isSettled = false))
                }
            }
            if (!draftSource.isNullOrBlank()) {
                val draftKey = normalizeCacheKey(draftSource)
                val cached = liveCaptionLineCache.get(draftKey)
                val rawDraftVi = cached?.translation ?: draftLineCache.get(draftKey)
                if (!rawDraftVi.isNullOrBlank()) {
                    val adapted = adaptEndingPunctuation(draftSource, rawDraftVi)
                    val formatted = TranslationPipeline.formatDisplayTranslation(adapted)
                    if (formatted.isNotEmpty()) {
                        add(SubtitleDisplaySegment(text = formatted, isSettled = false))
                        appendedDraftSegment = true
                    }
                }
            }
        }

        if (displaySegments.isNotEmpty()) {
            val finalVietnamese = TranslationPipeline.joinRollingTranscript(displaySegments.map { it.text })
            val hasDraftLastLine = appendedDraftSegment

            synchronized(overlayDisplayLock) {
                if (
                    isLiveCaptionActive() &&
                    renderEpoch == historyEpoch.get() &&
                    (displaySegments != lastDisplayedSegments || hasDraftLastLine != lastDisplayedHasDraft)
                ) {
                    lastDisplayedSegments = displaySegments
                    lastDisplayedHasDraft = hasDraftLastLine
                    translationPipeline.updateDirectSubtitle(
                        finalVietnamese,
                        hasDraftLastLine = hasDraftLastLine,
                        reason = "LIVE_CAPTION_RENDER",
                        segments = displaySegments
                    )
                }
            }
        } else {
            synchronized(overlayDisplayLock) {
                if (
                    isLiveCaptionActive() &&
                    renderEpoch == historyEpoch.get() &&
                    (lastDisplayedSegments.isNotEmpty() || lastDisplayedHasDraft)
                ) {
                    lastDisplayedSegments = emptyList()
                    lastDisplayedHasDraft = false
                    translationPipeline.updateDirectSubtitle(
                        "",
                        hasDraftLastLine = false,
                        reason = "LIVE_CAPTION_RENDER",
                        segments = emptyList()
                    )
                }
            }
        }
    }

    private fun scheduleGoogleUpgradeIfNeeded(
        line: String,
        index: Int,
        totalLines: Int,
        deferOverlayRefresh: AtomicBoolean? = null
    ): Job? {
        val lang = translationPipeline.currentSourceLanguage
        if (!isCompleteSentence(line, index, totalLines)) return null
        val minUnits = if (lang.usesSpaceSeparatedWords) 2 else 3
        if (countUnits(line, lang) < minUnits) return null

        val key = normalizeCacheKey(line)
        if (liveCaptionLineCache.get(key)?.isHighQuality == true) return null
        pendingGoogleJobs[key]?.let { existing ->
            if (existing.isActive) return existing
        }

        val gen = languageGeneration.get()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val selfJob = coroutineContext[Job]
            try {
                val t0 = clockMs()
                val googleResult = translationPipeline.translateAccurate(line)
                val duration = (clockMs() - t0).coerceAtLeast(0L)
                if (googleResult != null && gen == languageGeneration.get() && isLiveCaptionActive()) {
                    // Không ghi đè nếu Gemini AI đã tinh chỉnh xong câu này trước đó
                    if (liveCaptionLineCache.get(key)?.isAiRefined != true) {
                        val settled = !translationPipeline.willSentenceAwaitAi(line, alreadyRefined = false)
                        liveCaptionLineCache.put(
                            key,
                            CachedLine(googleResult, isHighQuality = true, isSettled = settled)
                        )
                    }
                    LiveCaptionLogger.logTranslateResult(
                        line, googleResult, duration, isCached = true, engine = "GOOGLE_HTTP"
                    )
                    recordDialogueAndMaybeEnqueueAi(line, key, googleResult)
                    val hasMatchingEntry = synchronized(historyStateLock) {
                        var matched = false
                        committedHistory = committedHistory.map { entry ->
                            if (entry.key == key && !entry.isAiRefined) {
                                matched = true
                                entry.copy(translation = adaptEndingPunctuation(entry.source, googleResult))
                            } else {
                                entry
                            }
                        }
                        matched
                    }
                    if (
                        deferOverlayRefresh?.get() != true &&
                        isLiveCaptionActive() &&
                        hasMatchingEntry
                    ) {
                        refreshOverlay()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Google upgrade failed: ${e.message}")
            } finally {
                if (selfJob != null) {
                    pendingGoogleJobs.remove(key, selfJob)
                }
            }
        }
        val prev = pendingGoogleJobs.putIfAbsent(key, job)
        if (prev != null && prev.isActive) {
            job.cancel()
            return prev
        }
        if (prev != null) {
            pendingGoogleJobs[key] = job
        }
        job.start()
        return job
    }

    private suspend fun recordDialogueAndMaybeEnqueueAi(sourceText: String, key: String, currentVi: String) {
        val alreadyRefined = liveCaptionLineCache.get(key)?.isAiRefined == true
        translationPipeline.recordAndMaybeEnqueueAi(
            key = key,
            sourceText = sourceText,
            currentVi = currentVi,
            alreadyRefined = alreadyRefined
        )
    }

    fun cancelActiveJobs() {
        cancelAutoClearJob()
        cancelTranslationJob()
        pendingGoogleJobs.values.forEach { it.cancel() }
        pendingGoogleJobs.clear()
        trivialFailureTimestamps.clear()
        translationPipeline.cancelAiBatchTimer()
        historyEpoch.incrementAndGet()
        synchronized(jobStateLock) {
            lastDraftSourceLine = ""
            firstPendingDraftTimeMs = 0L
        }
        if (!isLiveCaptionActive()) {
            clearHistoryStateLockedAndBumpEpoch()
        }
        synchronized(overlayDisplayLock) {
            if (!isLiveCaptionActive()) {
                lastDisplayedSegments = emptyList()
                lastDisplayedHasDraft = false
            }
        }
        scope.launch {
            translationPipeline.updateAiActiveDraft(null)
        }
    }

    fun clearLanguageState(resetPipeline: Boolean = true) {
        languageGeneration.incrementAndGet()
        historyEpoch.incrementAndGet()
        cancelAutoClearJob()
        cancelTranslationJob()
        pendingGoogleJobs.values.forEach { it.cancel() }
        pendingGoogleJobs.clear()
        trivialFailureTimestamps.clear()
        synchronized(jobStateLock) {
            lastDraftSourceLine = ""
            firstPendingDraftTimeMs = 0L
        }
        synchronized(historyStateLock) {
            liveCaptionLineCache.evictAll()
            draftLineCache.evictAll()
            historyEpoch.incrementAndGet()
            committedHistory = emptyList()
            activeDraftLine = null
        }
        synchronized(overlayDisplayLock) {
            lastDisplayedSegments = emptyList()
            lastDisplayedHasDraft = false
        }
        if (resetPipeline) {
            translationPipeline.resetInputSession()
        }
    }
}
