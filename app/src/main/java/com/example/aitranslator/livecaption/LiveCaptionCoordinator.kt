package com.example.aitranslator.livecaption

import android.graphics.Rect
import android.util.Log
import com.example.aitranslator.BuildConfig
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.translation.AiDialogueBatcher
import com.example.aitranslator.translation.TranslationPipeline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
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

    companion object {
        private const val TAG = "AITranslator"
        private const val AUTO_CLEAR_DELAY_MS = 12_000L
        private const val MOVIE_DRAFT_DEBOUNCE_LATIN_MS = 450L
        private const val MOVIE_DRAFT_DEBOUNCE_CJK_MS = 500L
        private const val MOVIE_DRAFT_MAX_WAIT_MS = 1_000L
        private const val GOOGLE_UPGRADE_GRACE_MS = 260L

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
            totalLines: Int,
            sourceLanguage: SourceLanguage = SourceLanguage.ENGLISH
        ): Boolean {
            val t = line.trim()
            if (t.isEmpty()) return false
            if (
                t.endsWith(".") || t.endsWith("?") || t.endsWith("!") || t.endsWith("…") ||
                t.endsWith("。") || t.endsWith("？") || t.endsWith("！")
            ) {
                return true
            }
            val minUnits = if (sourceLanguage.usesSpaceSeparatedWords) 2 else 3
            return index < totalLines - 1 && countUnits(t, sourceLanguage) >= minUnits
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

        /**
         * Chọn tối đa [maxLines] dòng hiển thị.
         * Trong Movie Mode (khi không skipDebounce), nếu câu mới cuối cùng chỉ có 1 từ EN (hoặc < 3 ký tự CJK)
         * và chưa kết thúc câu thì tạm bỏ dòng nháp quá ngắn này TRƯỚC khi cắt [maxLines],
         * tránh đẩy mất dòng trên (gây tụt 2 dòng -> 1 dòng -> 2 dòng) và tránh lưu nháp rác ("Và").
         */
        internal fun selectDisplayLines(
            allLines: List<String>,
            maxLines: Int,
            movieMode: Boolean,
            skipDebounce: Boolean,
            sourceLanguage: SourceLanguage
        ): List<String> {
            if (allLines.isEmpty()) return emptyList()
            val effective = if (movieMode && !skipDebounce) {
                val last = allLines.last()
                val lastComplete = isCompleteSentence(last, allLines.lastIndex, allLines.size, sourceLanguage)
                val minUnits = if (sourceLanguage.usesSpaceSeparatedWords) 2 else 3
                if (!lastComplete && countUnits(last, sourceLanguage) < minUnits) {
                    allLines.dropLast(1)
                } else {
                    allLines
                }
            } else {
                allLines
            }
            return effective.takeLast(maxLines)
        }
    }

    private data class CachedLine(
        val translation: String,
        val isHighQuality: Boolean,
        val isAiRefined: Boolean = false
    )

    private val liveCaptionLineCache = SimpleLruCache<String, CachedLine>(cacheCapacity)
    private val draftLineCache = SimpleLruCache<String, String>(60)
    private val pendingGoogleJobs = ConcurrentHashMap<String, Job>()
    private val overlayDisplayMutex = Mutex()
    private val languageGeneration = AtomicLong(0L)

    init {
        translationPipeline.attachLiveCaptionAdapter(
            onInput = { data, skipDebounce -> handleCaptionData(data, skipDebounce) },
            resolveTranslation = { key -> liveCaptionLineCache.get(key)?.translation },
            onAiBatchRefined = { refinedItems, duration -> handleAiBatchRefined(refinedItems, duration) }
        )
    }

    private suspend fun handleAiBatchRefined(
        refinedItems: List<AiDialogueBatcher.RefinedItem>,
        duration: Long
    ) {
        if (!isLiveCaptionActive()) return
        var updatedVisible = false
        val currentLines = latestCaptionLines
        val visibleKeys = currentLines.map { normalizeCacheKey(it) }.toSet()

        for (item in refinedItems) {
            val isAi = item.engineTag != "GOOGLE_HTTP_FALLBACK"
            liveCaptionLineCache.put(
                item.key,
                CachedLine(item.translated, isHighQuality = true, isAiRefined = isAi)
            )
            LiveCaptionLogger.logTranslateResult(
                item.sourceText, item.translated, duration, isCached = true, engine = item.engineTag
            )
            if (item.key in visibleKeys) updatedVisible = true
        }

        if (updatedVisible && isLiveCaptionActive()) {
            refreshOverlay(currentLines)
        }
    }

    @Volatile
    private var latestCaptionLines: List<String> = emptyList()
    private var liveCaptionAutoClearJob: Job? = null
    private var liveCaptionTranslationJob: Job? = null
    private var lastDisplayedVietnamese: String = ""
    private var lastDisplayedHasDraft: Boolean = false
    private var lastDraftSourceLine: String = ""
    private var firstPendingDraftTimeMs: Long = 0L

    suspend fun handleCaptionData(captionData: CaptionData, skipDebounce: Boolean = false) {
        if (!isLiveCaptionActive()) return

        if (!captionData.isVisible) {
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "LiveCaption hidden/closed: xóa phụ đề floating window")
            }
            LiveCaptionLogger.logOverlayCleared("LiveCaption đóng / isVisible=false")
            liveCaptionAutoClearJob?.cancel()
            liveCaptionTranslationJob?.cancel()
            lastDraftSourceLine = ""
            firstPendingDraftTimeMs = 0L
            overlayDisplayMutex.withLock {
                latestCaptionLines = emptyList()
                lastDisplayedVietnamese = ""
                lastDisplayedHasDraft = false
                translationPipeline.updateDirectSubtitle(
                    "",
                    hasDraftLastLine = false,
                    reason = "LIVE_CAPTION_HIDDEN"
                )
            }
            return
        }

        val b = captionData.bounds
        val text = captionData.text.trim()
        if (text.isEmpty()) return

        liveCaptionAutoClearJob?.cancel()
        liveCaptionAutoClearJob = scope.launch {
            delay(AUTO_CLEAR_DELAY_MS)
            LiveCaptionLogger.logOverlayCleared("Im lặng không có phụ đề mới")
            lastDraftSourceLine = ""
            firstPendingDraftTimeMs = 0L
            overlayDisplayMutex.withLock {
                latestCaptionLines = emptyList()
                lastDisplayedVietnamese = ""
                lastDisplayedHasDraft = false
                translationPipeline.updateDirectSubtitle(
                    "",
                    hasDraftLastLine = false,
                    reason = "LIVE_CAPTION_HIDDEN"
                )
            }
        }

        if (b.width() > 0 && b.height() > 0) {
            onUpdateOverlayBounds(b)
        }

        val settings = SettingsRepository.settings.value
        val maxLines = settings.maxSubtitleLines.coerceIn(2, 4)
        val lang = translationPipeline.currentSourceLanguage
        val allLines = text.split("\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val lines = selectDisplayLines(
            allLines = allLines,
            maxLines = maxLines,
            movieMode = settings.movieMode,
            skipDebounce = skipDebounce,
            sourceLanguage = lang
        )
        if (lines.isEmpty()) return

        latestCaptionLines = lines
        val allCached = lines.all { liveCaptionLineCache.get(normalizeCacheKey(it)) != null }

        if (allCached) {
            lastDraftSourceLine = ""
            firstPendingDraftTimeMs = 0L
            lines.forEachIndexed { idx, line ->
                val key = normalizeCacheKey(line)
                val cached = liveCaptionLineCache.get(key)
                if (cached != null) {
                    LiveCaptionLogger.logTranslateCacheHit(line, adaptEndingPunctuation(line, cached.translation))
                    if (translationPipeline.shouldUseGoogleHttpDirectly()) {
                        scheduleGoogleUpgradeIfNeeded(line, idx, lines.size)
                    }
                }
            }
            refreshOverlay(lines)
        } else {
            val lastLine = lines.last()
            val lastLineComplete = isCompleteSentence(lastLine, lines.lastIndex, lines.size, lang)

            // Nếu các dòng trên đều đã cache và dòng cuối chỉ là từ nối/nháp quá ngắn trong Movie Mode -> giữ nguyên bản nháp trước, tránh nháy mất chữ
            if (settings.movieMode && !skipDebounce && !lastLineComplete) {
                val upperAllCached = lines.dropLast(1).all { liveCaptionLineCache.get(normalizeCacheKey(it)) != null }
                if (upperAllCached && shouldSkipUnstableDraft(lastLine, lastDraftSourceLine, lang)) {
                    val prevDraft = lastDraftSourceLine
                    val keepsPrevDraft = prevDraft.isNotEmpty() &&
                        lastLine.trim().lowercase(Locale.ROOT).startsWith("${prevDraft.trim().lowercase(Locale.ROOT)} ")
                    refreshOverlay(lines, fallbackLastDraftSource = if (keepsPrevDraft) prevDraft else null)
                    return
                }
            }

            if (lastLineComplete || skipDebounce || !settings.movieMode) {
                firstPendingDraftTimeMs = 0L
            }

            val gen = languageGeneration.get()
            val waitForFastGoogle = settings.movieMode && !skipDebounce
            liveCaptionTranslationJob?.cancel()
            liveCaptionTranslationJob = scope.launch {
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
                if (debounceMs > 0L) delay(debounceMs)
                if (gen != languageGeneration.get()) return@launch

                // Dịch nhanh song song bằng ML Kit (và gom batch Google HTTP cho các dòng ML Kit chưa dịch được)
                val needGoogleFallback = mutableListOf<Pair<Int, String>>()
                val fallbackLock = Mutex()

                coroutineScope {
                    lines.mapIndexed { idx, line ->
                        async {
                            val ok = translateLineFastOrCached(line, idx, lines.size, gen, waitForFastGoogle)
                            if (!ok) {
                                fallbackLock.withLock { needGoogleFallback.add(idx to line) }
                            }
                        }
                    }.awaitAll()
                }
                if (gen != languageGeneration.get()) return@launch

                // Gọi Google HTTP theo batch (1 request duy nhất cho nhiều dòng) để tận dụng ngữ cảnh
                if (needGoogleFallback.isNotEmpty()) {
                    val sortedMissing = needGoogleFallback.sortedBy { it.first }
                    val missingTexts = sortedMissing.map { it.second }
                    val t0 = clockMs()
                    val batchResults = translationPipeline.translateAccurateBatch(missingTexts)
                    val duration = (clockMs() - t0).coerceAtLeast(0L)
                    if (gen != languageGeneration.get()) return@launch

                    sortedMissing.forEachIndexed { batchIdx, (origIdx, line) ->
                        val translated = batchResults[batchIdx] ?: translationPipeline.translateAccurate(line)
                        if (gen != languageGeneration.get()) return@launch
                        if (!translated.isNullOrBlank()) {
                            val key = normalizeCacheKey(line)
                            val willCache = isCacheWorthy(line, origIdx, lines.size)
                            if (willCache) {
                                if (liveCaptionLineCache.get(key)?.isAiRefined != true) {
                                    liveCaptionLineCache.put(key, CachedLine(translated, isHighQuality = true))
                                }
                            } else {
                                draftLineCache.put(key, translated)
                            }
                            LiveCaptionLogger.logTranslateResult(line, translated, duration, willCache, "GOOGLE_HTTP")
                            if (isCompleteSentence(line, origIdx, lines.size, lang)) {
                                recordDialogueAndMaybeEnqueueAi(line, key, translated)
                            }
                        } else {
                            LiveCaptionLogger.logTranslateFailed(line, "Kết quả rỗng hoặc chưa phải tiếng Việt")
                        }
                    }
                }

                lastDraftSourceLine = if (lastLineComplete) "" else lastLine
                firstPendingDraftTimeMs = 0L
                refreshOverlay(lines)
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
                    liveCaptionLineCache.put(key, CachedLine(translated, isHighQuality = isHighQ))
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
            if (!upgradedDirectly && isCompleteSentence(line, idx, totalLines, lang)) {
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

    private suspend fun refreshOverlay(lines: List<String>, fallbackLastDraftSource: String? = null) {
        if (lines.isEmpty()) return
        val lang = translationPipeline.currentSourceLanguage
        val translatedList = lines.mapIndexedNotNull { idx, line ->
            val key = normalizeCacheKey(line)
            val cached = liveCaptionLineCache.get(key)
            if (cached != null) {
                val adapted = adaptEndingPunctuation(line, cached.translation)
                TranslationPipeline.formatDisplayTranslation(adapted, cached.isAiRefined)
            } else if (idx == lines.lastIndex && !fallbackLastDraftSource.isNullOrEmpty()) {
                val prevKey = normalizeCacheKey(fallbackLastDraftSource)
                draftLineCache.get(prevKey)?.let { adaptEndingPunctuation(fallbackLastDraftSource, it) }
                    ?: draftLineCache.get(key)?.let { adaptEndingPunctuation(line, it) }
            } else {
                draftLineCache.get(key)?.let { adaptEndingPunctuation(line, it) }
            }
        }
        if (translatedList.isNotEmpty()) {
            val finalVietnamese = translatedList.joinToString("\n")
            val lastLine = lines.last()
            val lastLineKey = normalizeCacheKey(lastLine)
            val hasDraftLastLine = !isCompleteSentence(lastLine, lines.lastIndex, lines.size, lang) &&
                liveCaptionLineCache.get(lastLineKey) == null

            overlayDisplayMutex.withLock {
                if (
                    isLiveCaptionActive() &&
                    latestCaptionLines.isNotEmpty() &&
                    (finalVietnamese != lastDisplayedVietnamese || hasDraftLastLine != lastDisplayedHasDraft)
                ) {
                    lastDisplayedVietnamese = finalVietnamese
                    lastDisplayedHasDraft = hasDraftLastLine
                    translationPipeline.updateDirectSubtitle(
                        finalVietnamese,
                        hasDraftLastLine = hasDraftLastLine,
                        reason = "LIVE_CAPTION_RENDER"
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
        if (!isCompleteSentence(line, index, totalLines, lang)) return null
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
                if (googleResult != null && gen == languageGeneration.get()) {
                    // Không ghi đè nếu Gemini AI đã tinh chỉnh xong câu này trước đó
                    if (liveCaptionLineCache.get(key)?.isAiRefined != true) {
                        liveCaptionLineCache.put(key, CachedLine(googleResult, isHighQuality = true))
                    }
                    LiveCaptionLogger.logTranslateResult(
                        line, googleResult, duration, isCached = true, engine = "GOOGLE_HTTP"
                    )
                    recordDialogueAndMaybeEnqueueAi(line, key, googleResult)
                    val currentLines = latestCaptionLines
                    if (
                        deferOverlayRefresh?.get() != true &&
                        isLiveCaptionActive() &&
                        currentLines.any { normalizeCacheKey(it) == key }
                    ) {
                        refreshOverlay(currentLines)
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
        liveCaptionAutoClearJob?.cancel()
        liveCaptionTranslationJob?.cancel()
        translationPipeline.cancelAiBatchTimer()
        latestCaptionLines = emptyList()
        lastDraftSourceLine = ""
        firstPendingDraftTimeMs = 0L
        scope.launch {
            overlayDisplayMutex.withLock {
                if (!isLiveCaptionActive()) {
                    latestCaptionLines = emptyList()
                    lastDisplayedVietnamese = ""
                    lastDisplayedHasDraft = false
                }
            }
        }
    }

    fun clearLanguageState() {
        languageGeneration.incrementAndGet()
        liveCaptionTranslationJob?.cancel()
        liveCaptionLineCache.evictAll()
        draftLineCache.evictAll()
        pendingGoogleJobs.values.forEach { it.cancel() }
        pendingGoogleJobs.clear()
        lastDraftSourceLine = ""
        firstPendingDraftTimeMs = 0L
        scope.launch {
            translationPipeline.clearAiHistory()
            overlayDisplayMutex.withLock {
                lastDisplayedVietnamese = ""
                lastDisplayedHasDraft = false
            }
        }
    }
}
