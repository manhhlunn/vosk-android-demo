package com.example.aitranslator.translation

import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Hàng đợi gom lô AI ngữ cảnh dùng chung cho Live Caption và Audio/OCR:
 * - Không hủy request Gemini đang chạy khi có câu mới tới.
 * - Chỉ rút ngắn bộ đếm một lần khi chuyển từ chế độ chờ chậm sang chờ nhanh (không reset liên tục).
 * - Tự thử lại tối đa [maxRetries] lần khi gặp lỗi tạm thời / rate-limit và tự xả tiếp phần tồn.
 */
class AiDialogueBatcher(
    private val scope: CoroutineScope,
    private val cooldownRemainingMs: () -> Long,
    private val isActive: () -> Boolean,
    private val resolveCurrentTranslation: (key: String, sourceText: String) -> String,
    private val refineBatch: suspend (List<AiContextPair>, List<AiTargetItem>) -> AiRefineResult,
    private val onBatchRefined: suspend (List<RefinedItem>, Long) -> Unit,
    private val onBatchFallback: (suspend (List<Pair<String, String>>) -> Unit)? = null,
    private val onItemsSettledWithoutAi: (suspend (Set<String>) -> Unit)? = null,
    private val maxHistory: Int = 30,
    private val contextWindow: Int = 8,
    private val maxPending: Int = 6,
    private val batchSize: Int = 4,
    private val maxRetries: Int = 1,
    private val batchConfigProvider: () -> AiBatchConfig = {
        val settings = SettingsRepository.settings.value
        AiBatchConfig(
            minBatchWaitMs = settings.geminiIdleFlushMs.coerceIn(500L, 3_000L),
            fastBatchWaitMs = 0L,
            batchSize = settings.geminiBatchSize.coerceIn(2, 6),
            contextWindow = contextWindow,
            triggerSentences = null,
            triggerWords = settings.geminiTriggerWords.coerceIn(6, 30),
            countActiveDraftTowardsWords = settings.geminiCountDraftTowardsWords
        )
    },
    private val isRefineEnabledProvider: () -> Boolean = {
        val s = SettingsRepository.settings.value
        s.aiRefineEnabled && s.effectiveGeminiApiKeys.isNotEmpty()
    },
    private val refineBatchStreaming: (
        suspend (
            List<AiContextPair>,
            List<AiTargetItem>,
            suspend (id: Int, translated: String, engineTag: String) -> Unit
        ) -> AiRefineResult
    )? = null
) {
    companion object {
        const val DEFAULT_IDLE_FLUSH_MS = 1_100L
        private const val LONG_RATE_LIMIT_THRESHOLD_MS = 15_000L
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val TRIVIAL_GREETING_SET = setOf(
            "hi", "hello", "hey", "ok", "okay", "alright", "all right",
            "yes", "no", "yeah", "yep", "yup", "nope", "nah",
            "thanks", "thank you", "thanks a lot", "thank you very much",
            "bye", "goodbye", "good morning", "good afternoon", "good evening", "good night",
            "excuse me", "uh-huh", "mm-hmm", "huh"
        )
        private val TRIVIAL_CONTEXT_FILLERS = TRIVIAL_GREETING_SET + setOf(
            "uh", "um", "er", "ah", "oh", "hmm", "hm", "mm", "mhm",
            "well", "right", "sure", "wow", "whoa", "what", "really"
        )

        /**
         * Chuẩn hóa khóa cache bằng cách bỏ dấu câu kết thúc (`.`, `?`, `!`, ...) để câu ASR
         * tiến hóa dần ("Really" -> "Really?" -> "Really.") khớp cùng một mục trong Live Caption
         * và không kích hoạt dịch lặp; dấu câu cuối được đồng bộ riêng ở tầng hiển thị.
         */
        fun normalizeCacheKey(text: String): String {
            val cleaned = text.trim()
                .replace(WHITESPACE_REGEX, " ")
                .trimEnd('.', '?', '!', '…', ',', ':', ';', ' ', '。', '？', '！', '，', '、', '：')
                .lowercase(Locale.ROOT)
            return cleaned.ifEmpty { text.trim().lowercase(Locale.ROOT) }
        }

        fun countUnits(text: String, sourceLanguage: SourceLanguage): Int {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return 0
            return if (sourceLanguage.usesSpaceSeparatedWords) {
                trimmed.split(WHITESPACE_REGEX).count { it.isNotBlank() }
            } else {
                trimmed.count { !it.isWhitespace() }
            }
        }

        /**
         * Quy đổi độ dài đoạn text sang số từ tương đương tiếng Anh:
         * - Ngôn ngữ tách từ bằng dấu cách (EN): giữ nguyên số từ.
         * - Ngôn ngữ CJK (ZH/JA): quy đổi ~2 ký tự ≈ 1 từ tiếng Anh.
         */
        fun equivalentWordCount(text: String, sourceLanguage: SourceLanguage): Int {
            val units = countUnits(text, sourceLanguage)
            if (units <= 0) return 0
            return if (sourceLanguage.usesSpaceSeparatedWords) {
                units
            } else {
                (units + 1) / 2
            }
        }

        fun needsAiContextRefinement(
            sourceText: String,
            key: String,
            alreadyRefined: Boolean,
            sourceLanguage: SourceLanguage = SourceLanguage.ENGLISH
        ): Boolean {
            if (alreadyRefined) return false
            if (sourceLanguage == SourceLanguage.ENGLISH && TRIVIAL_GREETING_SET.contains(key)) return false

            val trimmed = sourceText.trim()
            if (!sourceLanguage.usesSpaceSeparatedWords) {
                val charCount = countUnits(trimmed, sourceLanguage)
                return charCount >= 3 || trimmed.contains("?") || trimmed.contains("？") || trimmed.startsWith("-")
            }

            val wordCount = countUnits(trimmed, sourceLanguage)
            return wordCount >= 2 || trimmed.contains("?") || trimmed.startsWith("-")
        }

        /**
         * Lọc lịch sử ngữ cảnh sạch trước khi gửi cho LLM:
         * - Bỏ các mục nằm trong lô hiện tại và các mục chưa có bản dịch tiếng Việt.
         * - Loại các câu đệm vô nghĩa ("Okay.", "Yeah.", "Oh.", "Huh.") khỏi cửa sổ 6-8 câu
         *   để toàn bộ slot ngữ cảnh giữ được tên nhân vật, mối quan hệ và mạch hội thoại thật.
         */
        internal fun selectMeaningfulContext(
            history: List<AiContextPair>,
            excludedKeys: Set<String>,
            maxItems: Int
        ): List<AiContextPair> {
            if (maxItems <= 0 || history.isEmpty()) return emptyList()
            val candidates = history.filter { pair ->
                pair.vietnamese.isNotBlank() && normalizeCacheKey(pair.sourceText) !in excludedKeys
            }
            if (candidates.isEmpty()) return emptyList()
            val meaningful = candidates.filter { pair ->
                val normKey = normalizeCacheKey(pair.sourceText)
                normKey !in TRIVIAL_CONTEXT_FILLERS
            }
            return (if (meaningful.isNotEmpty()) meaningful else candidates).takeLast(maxItems)
        }
    }

    data class RefinedItem(
        val key: String,
        val sourceText: String,
        val translated: String,
        val engineTag: String = "GEMINI_AI"
    )

    private data class HistoryEntry(
        val key: String,
        val pair: AiContextPair,
        val isAiRefined: Boolean = false
    )

    private data class PendingItem(
        val sourceText: String,
        val sourceLanguage: SourceLanguage = SourceLanguage.ENGLISH,
        val retryCount: Int = 0,
        val immediateFlush: Boolean = false
    )

    private val queueMutex = Mutex()
    private val jobLock = Any()
    private val dialogueHistory = mutableListOf<HistoryEntry>()
    private val pendingBatch = linkedMapOf<String, PendingItem>()
    private val inFlightKeys = mutableSetOf<String>()
    private val inFlightStreamedTranslations = mutableMapOf<String, RefinedItem>()

    private var timerJob: Job? = null
    private var flushJob: Job? = null
    private var isFlushing = false
    private var scheduledFastWait = false
    private var activeDraftEquivalentWords = 0
    private val generation = AtomicLong(0L)

    /**
     * Cập nhật câu đang nói dở (chưa kết thúc câu) để tính tổng từ (pending + draft >= triggerWords).
     * Khi đã có ít nhất 1 câu hoàn chỉnh trong [pendingBatch] và tổng từ chạm ngưỡng, lập tức xả
     * các câu ĐÃ HOÀN CHỈNH lên AI (tuyệt đối không cắt ngang giữa câu đang nói dở).
     */
    suspend fun updateActiveDraft(draftText: String?, sourceLanguage: SourceLanguage) {
        val draftWords = draftText?.let { equivalentWordCount(it, sourceLanguage) } ?: 0
        queueMutex.withLock {
            if (activeDraftEquivalentWords == draftWords) return
            activeDraftEquivalentWords = draftWords
            if (pendingBatch.isNotEmpty() && !isFlushing && isActive()) {
                scheduleLocked()
            }
        }
    }

    suspend fun recordAndMaybeEnqueue(
        key: String,
        sourceText: String,
        currentVi: String,
        alreadyRefined: Boolean,
        sourceLanguage: SourceLanguage,
        immediateFlush: Boolean = false
    ) {
        val cleanSource = sourceText.trim()
        if (cleanSource.isEmpty()) return

        val evictedItems = mutableListOf<Pair<String, String>>()
        var replayStreamedItem: RefinedItem? = null
        var settleWithoutAi = false
        var genSnapshot = 0L
        queueMutex.withLock {
            genSnapshot = generation.get()
            val idx = dialogueHistory.indexOfFirst { it.key == key }
            if (idx >= 0) {
                val existingEntry = dialogueHistory[idx]
                // Không để bản dịch nháp ghi đè ngược lên bản đã được AI tinh chỉnh trong lịch sử ngữ cảnh
                val shouldUpdate = when {
                    alreadyRefined && currentVi.isNotBlank() -> true
                    existingEntry.isAiRefined -> false
                    currentVi.isNotBlank() || existingEntry.pair.vietnamese.isBlank() -> true
                    else -> false
                }
                if (shouldUpdate) {
                    dialogueHistory[idx] = HistoryEntry(
                        key = key,
                        pair = AiContextPair(cleanSource, currentVi),
                        isAiRefined = existingEntry.isAiRefined || alreadyRefined
                    )
                }
            } else {
                dialogueHistory.add(
                    HistoryEntry(
                        key = key,
                        pair = AiContextPair(cleanSource, currentVi),
                        isAiRefined = alreadyRefined
                    )
                )
                if (dialogueHistory.size > maxHistory) dialogueHistory.removeAt(0)
            }

            if (!isRefineEnabledProvider()) {
                if (!alreadyRefined) settleWithoutAi = true
                return@withLock
            }
            if (!needsAiContextRefinement(cleanSource, key, alreadyRefined, sourceLanguage)) {
                return@withLock
            }
            if (key in inFlightKeys) {
                val alreadyStreamed = inFlightStreamedTranslations[key]
                if (alreadyStreamed != null) {
                    replayStreamedItem = alreadyStreamed.copy(sourceText = cleanSource)
                }
                return@withLock
            }

            val existing = pendingBatch[key]
            if (existing == null) {
                pendingBatch[key] = PendingItem(cleanSource, sourceLanguage, immediateFlush = immediateFlush)
                val effectiveMaxPending = maxOf(maxPending, batchConfigProvider().batchSize + 2)
                while (pendingBatch.size > effectiveMaxPending) {
                    val oldestEntry = pendingBatch.entries.firstOrNull() ?: break
                    pendingBatch.remove(oldestEntry.key)
                    evictedItems.add(oldestEntry.key to oldestEntry.value.sourceText)
                }
            } else if (immediateFlush && !existing.immediateFlush) {
                pendingBatch[key] = existing.copy(immediateFlush = true)
            }

            scheduleLocked(forceImmediate = immediateFlush)
        }
        val replay = replayStreamedItem
        if (replay != null) {
            if (isActive() && genSnapshot == generation.get()) {
                onBatchRefined(listOf(replay), 0L)
            }
            return
        }
        if (settleWithoutAi) {
            if (isActive() && genSnapshot == generation.get()) {
                onItemsSettledWithoutAi?.invoke(setOf(key))
            }
            return
        }
        if (evictedItems.isNotEmpty() && isActive()) {
            scope.launch {
                if (!isActive()) return@launch
                val fallback = onBatchFallback
                if (fallback != null) {
                    fallback.invoke(evictedItems)
                } else {
                    onItemsSettledWithoutAi?.invoke(evictedItems.map { it.first }.toSet())
                }
            }
        }
    }

    private fun isPendingThresholdReachedLocked(cfg: AiBatchConfig): Boolean {
        if (pendingBatch.isEmpty()) return false
        val sentenceLimit = (cfg.triggerSentences ?: cfg.batchSize).coerceAtLeast(1)
        if (pendingBatch.size >= sentenceLimit) return true
        val wordThreshold = cfg.triggerWords.coerceAtLeast(1)
        var totalEquivalentWords = 0
        for (item in pendingBatch.values) {
            totalEquivalentWords += equivalentWordCount(item.sourceText, item.sourceLanguage)
            if (totalEquivalentWords >= wordThreshold) return true
        }
        if (cfg.countActiveDraftTowardsWords && activeDraftEquivalentWords > 0) {
            if (totalEquivalentWords + activeDraftEquivalentWords >= wordThreshold) {
                return true
            }
        }
        return false
    }

    private fun scheduleLocked(forceImmediate: Boolean = false) {
        if (pendingBatch.isEmpty() || isFlushing || !isActive()) return
        val cfg = batchConfigProvider()
        val hasImmediateItem = forceImmediate || pendingBatch.values.any { it.immediateFlush }
        val shouldFlushSoon = hasImmediateItem || isPendingThresholdReachedLocked(cfg)
        // Chỉ chờ giới hạn ngắn. Khi hết quota lâu, vẫn gom lô để dịch dự phòng.
        val cooldownMs = cooldownRemainingMs().takeIf { it <= LONG_RATE_LIMIT_THRESHOLD_MS } ?: 0L
        val waitMs = maxOf(
            if (shouldFlushSoon) cfg.fastBatchWaitMs else cfg.minBatchWaitMs,
            cooldownMs
        )
        val wantsFastUpgrade = shouldFlushSoon && !scheduledFastWait && cooldownMs == 0L

        val needsLaunch = synchronized(jobLock) {
            timerJob?.isActive != true || wantsFastUpgrade
        }
        if (needsLaunch) {
            scheduledFastWait = shouldFlushSoon && cooldownMs == 0L
            val newTimer = scope.launch(start = CoroutineStart.LAZY) {
                if (waitMs > 0L) delay(waitMs)
                val nextFlushJob: Job? = queueMutex.withLock {
                    val isCurrentTimer = synchronized(jobLock) {
                        if (timerJob === coroutineContext[Job]) {
                            timerJob = null
                            true
                        } else {
                            false
                        }
                    }
                    val flushAlreadyScheduled = synchronized(jobLock) {
                        flushJob?.isCompleted == false
                    }
                    if (!isCurrentTimer || isFlushing || flushAlreadyScheduled || pendingBatch.isEmpty() || !isActive()) {
                        null
                    } else {
                        val candidateFlush = scope.launch(start = CoroutineStart.LAZY) {
                            flush()
                        }
                        synchronized(jobLock) {
                            flushJob = candidateFlush
                        }
                        candidateFlush
                    }
                }
                nextFlushJob?.start()
            }
            val oldTimer = synchronized(jobLock) {
                val prev = timerJob
                timerJob = newTimer
                prev
            }
            oldTimer?.cancel()
            newTimer.start()
        }
    }

    private suspend fun flush() {
        val selfFlushJob = currentCoroutineContext()[Job]
        val batchSnapshot: List<Pair<String, PendingItem>>
        val batchKeySet: Set<String>
        val contextSnapshot: List<AiContextPair>
        val batchGeneration: Long

        queueMutex.withLock {
            if (isFlushing || pendingBatch.isEmpty() || !isActive()) {
                synchronized(jobLock) {
                    if (flushJob === selfFlushJob) {
                        flushJob = null
                    }
                }
                return
            }
            isFlushing = true
            scheduledFastWait = false
            batchGeneration = generation.get()

            val cfg = batchConfigProvider()
            val takeSize = cfg.batchSize.coerceAtLeast(1)
            val takeContext = cfg.contextWindow.coerceAtLeast(0)
            batchSnapshot = pendingBatch.entries.take(takeSize).map { it.key to it.value }
            batchKeySet = batchSnapshot.map { it.first }.toSet()
            batchSnapshot.forEach { pendingBatch.remove(it.first) }
            inFlightKeys.addAll(batchKeySet)
            inFlightStreamedTranslations.keys.removeAll(batchKeySet)
            contextSnapshot = selectMeaningfulContext(
                history = dialogueHistory.map { it.pair },
                excludedKeys = batchKeySet,
                maxItems = takeContext
            )
        }

        try {
            val targets = batchSnapshot.mapIndexed { idx, (key, item) ->
                val currentVi = resolveCurrentTranslation(key, item.sourceText)
                AiTargetItem(id = idx, sourceText = item.sourceText, currentVietnamese = currentVi)
            }

            val t0 = System.currentTimeMillis()
            val streamedIds = mutableSetOf<Int>()
            val streamingFn = refineBatchStreaming
            val result = if (cooldownRemainingMs() > LONG_RATE_LIMIT_THRESHOLD_MS) {
                AiRefineResult.Skipped
            } else if (streamingFn != null) {
                streamingFn(contextSnapshot, targets) { id, aiVi, engineTag ->
                    val pair = batchSnapshot.getOrNull(id) ?: return@streamingFn
                    val (key, item) = pair
                    val refinedItem = RefinedItem(key, item.sourceText, aiVi, engineTag)
                    var shouldEmit = false
                    queueMutex.withLock {
                        if (batchGeneration == generation.get() && streamedIds.add(id)) {
                            val hIdx = dialogueHistory.indexOfFirst { it.key == key }
                            if (hIdx >= 0) {
                                dialogueHistory[hIdx] = HistoryEntry(
                                    key = key,
                                    pair = AiContextPair(item.sourceText, aiVi),
                                    isAiRefined = true
                                )
                            }
                            inFlightStreamedTranslations[key] = refinedItem
                            shouldEmit = true
                        }
                    }
                    if (shouldEmit) {
                        val partialDuration = (System.currentTimeMillis() - t0).coerceAtLeast(0L)
                        onBatchRefined(listOf(refinedItem), partialDuration)
                    }
                }
            } else {
                refineBatch(contextSnapshot, targets)
            }
            val duration = System.currentTimeMillis() - t0
            val settings = SettingsRepository.settings.value

            when (result) {
                is AiRefineResult.Success -> TranslationTraceLogger.logAiBatchSuccess(
                    mode = settings.translationMode,
                    genre = settings.movieGenre,
                    engineTag = result.engineTag,
                    modelDetail = result.modelDetail,
                    durationMs = duration,
                    contextCount = contextSnapshot.size,
                    targets = targets,
                    translations = result.translations
                )
                AiRefineResult.RateLimited -> TranslationTraceLogger.logAiBatchStatus(
                    mode = settings.translationMode,
                    status = "RATE_LIMITED",
                    durationMs = duration,
                    contextCount = contextSnapshot.size,
                    targetCount = targets.size
                )
                AiRefineResult.TransientFailure -> TranslationTraceLogger.logAiBatchStatus(
                    mode = settings.translationMode,
                    status = "TRANSIENT_FAILURE",
                    durationMs = duration,
                    contextCount = contextSnapshot.size,
                    targetCount = targets.size
                )
                AiRefineResult.Skipped -> TranslationTraceLogger.logAiBatchStatus(
                    mode = settings.translationMode,
                    status = "SKIPPED",
                    durationMs = duration,
                    contextCount = contextSnapshot.size,
                    targetCount = targets.size
                )
            }

            val refinedItems = mutableListOf<RefinedItem>()
            val fallbackItems = mutableListOf<Pair<String, String>>()
            val unsettledDroppedKeys = mutableSetOf<String>()
            var staleGeneration = false

            queueMutex.withLock {
                if (batchGeneration != generation.get()) {
                    staleGeneration = true
                } else {
                    when (result) {
                        is AiRefineResult.Success -> {
                            val returnedIds = result.translations.keys + streamedIds
                            result.translations.forEach { (id, aiVi) ->
                                if (id in streamedIds) return@forEach
                                val pair = batchSnapshot.getOrNull(id) ?: return@forEach
                                val (key, item) = pair
                                val hIdx = dialogueHistory.indexOfFirst { it.key == key }
                                if (hIdx >= 0) {
                                    dialogueHistory[hIdx] = HistoryEntry(
                                        key = key,
                                        pair = AiContextPair(item.sourceText, aiVi),
                                        isAiRefined = true
                                    )
                                }
                                val refinedItem = RefinedItem(key, item.sourceText, aiVi, result.engineTag)
                                inFlightStreamedTranslations[key] = refinedItem
                                refinedItems.add(refinedItem)
                            }
                            batchSnapshot.forEachIndexed { idx, (key, item) ->
                                if (idx !in returnedIds) {
                                    inFlightKeys.remove(key)
                                    fallbackItems.add(key to item.sourceText)
                                }
                            }
                        }
                        AiRefineResult.TransientFailure -> {
                            for ((idx, entry) in batchSnapshot.withIndex()) {
                                if (idx in streamedIds) continue
                                val (key, item) = entry
                                inFlightKeys.remove(key)
                                if (item.retryCount < maxRetries && !pendingBatch.containsKey(key)) {
                                    pendingBatch[key] = item.copy(retryCount = item.retryCount + 1)
                                } else {
                                    fallbackItems.add(key to item.sourceText)
                                }
                            }
                            val effectiveMaxPending = maxOf(maxPending, batchConfigProvider().batchSize + 2)
                            while (pendingBatch.size > effectiveMaxPending) {
                                val oldestEntry = pendingBatch.entries.firstOrNull() ?: break
                                pendingBatch.remove(oldestEntry.key)
                                fallbackItems.add(oldestEntry.key to oldestEntry.value.sourceText)
                            }
                        }
                        AiRefineResult.RateLimited -> {
                            val longCooldown = cooldownRemainingMs() > LONG_RATE_LIMIT_THRESHOLD_MS
                            for ((idx, entry) in batchSnapshot.withIndex()) {
                                if (idx in streamedIds) continue
                                val (key, item) = entry
                                inFlightKeys.remove(key)
                                if (!longCooldown && item.retryCount < maxRetries && !pendingBatch.containsKey(key)) {
                                    pendingBatch[key] = item.copy(retryCount = item.retryCount + 1)
                                } else {
                                    fallbackItems.add(key to item.sourceText)
                                }
                            }
                            val effectiveMaxPending = maxOf(maxPending, batchConfigProvider().batchSize + 2)
                            while (pendingBatch.size > effectiveMaxPending) {
                                val oldestEntry = pendingBatch.entries.firstOrNull() ?: break
                                pendingBatch.remove(oldestEntry.key)
                                fallbackItems.add(oldestEntry.key to oldestEntry.value.sourceText)
                            }
                        }
                        AiRefineResult.Skipped -> {
                            // Quota cạn / bị tắt / lỗi xác thực -> không retry, chuyển fallback HTTP nếu được bật
                            for ((idx, entry) in batchSnapshot.withIndex()) {
                                if (idx in streamedIds) continue
                                val (key, item) = entry
                                inFlightKeys.remove(key)
                                fallbackItems.add(key to item.sourceText)
                            }
                        }
                    }
                }
            }

            if (!staleGeneration && refinedItems.isNotEmpty()) {
                onBatchRefined(refinedItems, duration)
            }
            if (!staleGeneration && fallbackItems.isNotEmpty()) {
                val fallback = onBatchFallback
                if (fallback != null) {
                    fallback.invoke(fallbackItems)
                } else {
                    unsettledDroppedKeys.addAll(fallbackItems.map { it.first })
                }
            }
            if (!staleGeneration && unsettledDroppedKeys.isNotEmpty()) {
                onItemsSettledWithoutAi?.invoke(unsettledDroppedKeys)
            }
        } finally {
            withContext(NonCancellable) {
                queueMutex.withLock {
                    if (batchGeneration == generation.get()) {
                        inFlightKeys.removeAll(batchKeySet)
                        inFlightStreamedTranslations.keys.removeAll(batchKeySet)
                    }
                    isFlushing = false
                    synchronized(jobLock) {
                        if (flushJob === selfFlushJob) {
                            flushJob = null
                        }
                    }
                    if (pendingBatch.isNotEmpty() && isActive()) {
                        scheduleLocked()
                    }
                }
            }
        }
    }

    suspend fun updateHistoryTranslations(items: List<RefinedItem>) {
        if (items.isEmpty()) return
        queueMutex.withLock {
            for (item in items) {
                val hIdx = dialogueHistory.indexOfFirst { it.key == item.key }
                if (hIdx >= 0) {
                    val isAi = item.engineTag != "GOOGLE_HTTP_FALLBACK"
                    dialogueHistory[hIdx] = HistoryEntry(
                        key = item.key,
                        pair = AiContextPair(item.sourceText, item.translated),
                        isAiRefined = dialogueHistory[hIdx].isAiRefined || isAi
                    )
                }
            }
        }
    }

    /**
     * Chỉ hủy bộ đếm chờ gom lô đang đợi, tuyệt đối không hủy request AI đang in-flight.
     */
    fun cancelTimer() {
        val toCancel = synchronized(jobLock) {
            val prev = timerJob
            timerJob = null
            prev
        }
        toCancel?.cancel()
    }

    fun invalidateGeneration() {
        generation.incrementAndGet()
        val (t, f) = synchronized(jobLock) {
            val prevT = timerJob
            val prevF = flushJob
            timerJob = null
            flushJob = null
            prevT to prevF
        }
        t?.cancel()
        f?.cancel()
    }

    suspend fun clear() {
        val (t, f) = queueMutex.withLock {
            generation.incrementAndGet()
            scheduledFastWait = false
            activeDraftEquivalentWords = 0
            dialogueHistory.clear()
            pendingBatch.clear()
            inFlightKeys.clear()
            inFlightStreamedTranslations.clear()
            synchronized(jobLock) {
                val prevT = timerJob
                val prevF = flushJob
                timerJob = null
                flushJob = null
                prevT to prevF
            }
        }
        t?.cancel()
        f?.cancel()
    }
}
