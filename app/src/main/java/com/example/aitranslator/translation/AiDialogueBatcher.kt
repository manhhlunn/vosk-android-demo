package com.example.aitranslator.translation

import com.example.aitranslator.settings.AiSpeedProfile
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale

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
    private val maxHistory: Int = 30,
    private val contextWindow: Int = 8,
    private val maxPending: Int = 6,
    private val batchSize: Int = 4,
    private val maxRetries: Int = 1,
    private val speedProfileProvider: () -> AiSpeedProfile = { SettingsRepository.settings.value.aiSpeedProfile },
    private val batchConfigProvider: () -> AiBatchConfig = {
        val profile = speedProfileProvider()
        AiBatchConfig(
            minBatchWaitMs = profile.minBatchWaitMs,
            fastBatchWaitMs = profile.fastBatchWaitMs,
            batchSize = batchSize,
            contextWindow = contextWindow
        )
    },
    private val isRefineEnabledProvider: () -> Boolean = {
        val s = SettingsRepository.settings.value
        s.aiRefineEnabled && s.effectiveGeminiApiKeys.isNotEmpty()
    }
) {
    companion object {
        private const val LONG_RATE_LIMIT_THRESHOLD_MS = 15_000L
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val TRIVIAL_GREETING_SET = setOf(
            "hi", "hello", "hey", "ok", "okay", "yes", "no", "yeah", "nope", "thanks", "thank you", "bye"
        )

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
    }

    data class RefinedItem(
        val key: String,
        val sourceText: String,
        val translated: String,
        val engineTag: String = "GEMINI_AI"
    )

    private data class PendingItem(
        val sourceText: String,
        val retryCount: Int = 0
    )

    private val queueMutex = Mutex()
    private val dialogueHistory = mutableListOf<AiContextPair>()
    private val pendingBatch = linkedMapOf<String, PendingItem>()

    private var timerJob: Job? = null
    private var isFlushing = false
    private var scheduledFastWait = false
    private var generation = 0L

    suspend fun recordAndMaybeEnqueue(
        key: String,
        sourceText: String,
        currentVi: String,
        alreadyRefined: Boolean,
        sourceLanguage: SourceLanguage
    ) {
        val cleanSource = sourceText.trim()
        if (cleanSource.isEmpty()) return

        queueMutex.withLock {
            val idx = dialogueHistory.indexOfFirst { normalizeCacheKey(it.sourceText) == key }
            if (idx >= 0) {
                if (!alreadyRefined) {
                    dialogueHistory[idx] = AiContextPair(cleanSource, currentVi)
                }
            } else {
                dialogueHistory.add(AiContextPair(cleanSource, currentVi))
                if (dialogueHistory.size > maxHistory) dialogueHistory.removeAt(0)
            }

            if (!isRefineEnabledProvider()) return
            if (!needsAiContextRefinement(cleanSource, key, alreadyRefined, sourceLanguage)) {
                return
            }

            if (!pendingBatch.containsKey(key)) {
                pendingBatch[key] = PendingItem(cleanSource)
                while (pendingBatch.size > maxPending) {
                    val oldestKey = pendingBatch.keys.firstOrNull() ?: break
                    pendingBatch.remove(oldestKey)
                }
            }

            scheduleLocked()
        }
    }

    private fun scheduleLocked() {
        if (pendingBatch.isEmpty() || isFlushing || !isActive()) return
        val cfg = batchConfigProvider()
        val shouldFlushSoon = pendingBatch.size >= 2
        val cooldownMs = cooldownRemainingMs()
        val waitMs = maxOf(
            if (shouldFlushSoon) cfg.fastBatchWaitMs else cfg.minBatchWaitMs,
            cooldownMs
        )
        val wantsFastUpgrade = shouldFlushSoon && !scheduledFastWait && cooldownMs == 0L

        if (timerJob?.isActive != true || wantsFastUpgrade) {
            timerJob?.cancel()
            scheduledFastWait = shouldFlushSoon && cooldownMs == 0L
            timerJob = scope.launch {
                if (waitMs > 0L) delay(waitMs)
                flush()
            }
        }
    }

    private suspend fun flush() {
        val batchSnapshot: List<Pair<String, PendingItem>>
        val contextSnapshot: List<AiContextPair>
        val batchGeneration: Long

        queueMutex.withLock {
            if (isFlushing || pendingBatch.isEmpty() || !isActive()) return
            isFlushing = true
            scheduledFastWait = false
            batchGeneration = generation

            val cfg = batchConfigProvider()
            val takeSize = cfg.batchSize.coerceAtLeast(1)
            val takeContext = cfg.contextWindow.coerceAtLeast(0)
            batchSnapshot = pendingBatch.entries.take(takeSize).map { it.key to it.value }
            val batchKeySet = batchSnapshot.map { it.first }.toSet()
            batchSnapshot.forEach { pendingBatch.remove(it.first) }
            contextSnapshot = dialogueHistory
                .filter { normalizeCacheKey(it.sourceText) !in batchKeySet }
                .takeLast(takeContext)
        }

        try {
            val targets = batchSnapshot.mapIndexed { idx, (key, item) ->
                val currentVi = resolveCurrentTranslation(key, item.sourceText)
                AiTargetItem(id = idx, sourceText = item.sourceText, currentVietnamese = currentVi)
            }

            val t0 = System.currentTimeMillis()
            val result = refineBatch(contextSnapshot, targets)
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
            var staleGeneration = false

            queueMutex.withLock {
                if (batchGeneration != generation) {
                    staleGeneration = true
                } else {
                    when (result) {
                        is AiRefineResult.Success -> {
                            result.translations.forEach { (id, aiVi) ->
                                val pair = batchSnapshot.getOrNull(id) ?: return@forEach
                                val (key, item) = pair
                                val hIdx = dialogueHistory.indexOfFirst {
                                    normalizeCacheKey(it.sourceText) == key
                                }
                                if (hIdx >= 0) {
                                    dialogueHistory[hIdx] = AiContextPair(item.sourceText, aiVi)
                                }
                                refinedItems.add(RefinedItem(key, item.sourceText, aiVi, result.engineTag))
                            }
                        }
                        AiRefineResult.TransientFailure -> {
                            for ((key, item) in batchSnapshot) {
                                if (item.retryCount < maxRetries && !pendingBatch.containsKey(key)) {
                                    pendingBatch[key] = item.copy(retryCount = item.retryCount + 1)
                                } else {
                                    fallbackItems.add(key to item.sourceText)
                                }
                            }
                            while (pendingBatch.size > maxPending) {
                                val oldestKey = pendingBatch.keys.firstOrNull() ?: break
                                pendingBatch.remove(oldestKey)
                            }
                        }
                        AiRefineResult.RateLimited -> {
                            val longCooldown = cooldownRemainingMs() > LONG_RATE_LIMIT_THRESHOLD_MS
                            for ((key, item) in batchSnapshot) {
                                if (!longCooldown && item.retryCount < maxRetries && !pendingBatch.containsKey(key)) {
                                    pendingBatch[key] = item.copy(retryCount = item.retryCount + 1)
                                } else {
                                    fallbackItems.add(key to item.sourceText)
                                }
                            }
                            while (pendingBatch.size > maxPending) {
                                val oldestKey = pendingBatch.keys.firstOrNull() ?: break
                                pendingBatch.remove(oldestKey)
                            }
                        }
                        AiRefineResult.Skipped -> {
                            // Quota cạn / bị tắt / lỗi xác thực -> không retry, chuyển fallback HTTP nếu được bật
                            for ((key, item) in batchSnapshot) {
                                fallbackItems.add(key to item.sourceText)
                            }
                        }
                    }
                }
            }

            if (!staleGeneration && refinedItems.isNotEmpty()) {
                onBatchRefined(refinedItems, duration)
            } else if (!staleGeneration && fallbackItems.isNotEmpty()) {
                onBatchFallback?.invoke(fallbackItems)
            }
        } finally {
            withContext(NonCancellable) {
                queueMutex.withLock {
                    isFlushing = false
                    timerJob = null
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
                val hIdx = dialogueHistory.indexOfFirst { normalizeCacheKey(it.sourceText) == item.key }
                if (hIdx >= 0) {
                    dialogueHistory[hIdx] = AiContextPair(item.sourceText, item.translated)
                }
            }
        }
    }

    fun cancelTimer() {
        timerJob?.cancel()
        timerJob = null
    }

    suspend fun clear() {
        queueMutex.withLock {
            generation++
            timerJob?.cancel()
            timerJob = null
            scheduledFastWait = false
            dialogueHistory.clear()
            pendingBatch.clear()
        }
    }
}
