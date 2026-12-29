package com.example.aitranslator.ocr

import android.graphics.Bitmap
import android.util.Log
import com.example.aitranslator.BuildConfig
import com.example.aitranslator.settings.SourceLanguage
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

import kotlin.math.abs

internal sealed class OcrFilterAction {
    data class Emit(val text: String) : OcrFilterAction()
    data object ClearOverlay : OcrFilterAction()
    data object Ignore : OcrFilterAction()
}

internal class OcrTextFilter(private val blankFramesToClear: Int = 2) {
    private var lastText: String = ""
    private var pendingCorrection: String? = null
    private var consecutiveBlankFrames: Int = 0
    private var hasEmittedText = false

    @Synchronized
    fun reset() {
        // Xóa bộ nhớ chống trùng nhưng vẫn cho phép khung trống xóa dòng đã phát.
        lastText = ""
        pendingCorrection = null
        consecutiveBlankFrames = 0
    }

    @Synchronized
    fun onRecognized(rawText: String, usesSpaceSeparatedWords: Boolean): OcrFilterAction {
        val separator = if (usesSpaceSeparatedWords) " " else ""
        val text = rawText.trim().replace("\n", separator).trim()
        val confirmed = text == pendingCorrection
        pendingCorrection = null

        if (text.isBlank()) {
            consecutiveBlankFrames++
            if (consecutiveBlankFrames >= blankFramesToClear && hasEmittedText) {
                hasEmittedText = false
                lastText = ""
                return OcrFilterAction.ClearOverlay
            }
            return OcrFilterAction.Ignore
        }

        consecutiveBlankFrames = 0
        if (text == lastText) return OcrFilterAction.Ignore
        hasEmittedText = true

        val prev = lastText
        val isMeaningfulAppend = if (prev.isNotEmpty() && text.startsWith(prev)) {
            val added = text.substring(prev.length)
            val addedRatio = added.length.toFloat() / text.length
            val addedWordBoundary = usesSpaceSeparatedWords &&
                added.any { it.isWhitespace() } &&
                added.any { it.isLetterOrDigit() }
            added.length >= 3 || addedRatio > 0.15f || addedWordBoundary
        } else {
            false
        }
        if (prev.isEmpty() || isMeaningfulAppend || confirmed) {
            lastText = text
            return OcrFilterAction.Emit(text)
        }

        val maxLength = maxOf(text.length, prev.length)
        // Fast-path O(1): nếu chênh lệch độ dài > 15% thì similarity chắc chắn < 0.85, không cần chạy Levenshtein
        if (maxLength > 0 && abs(text.length - prev.length).toFloat() / maxLength > 0.15f) {
            lastText = text
            return OcrFilterAction.Emit(text)
        }

        val distance = levenshteinDistance(text, prev)
        val similarity = if (maxLength == 0) 1f else 1f - (distance.toFloat() / maxLength)

        return if (similarity < 0.85f) {
            lastText = text
            OcrFilterAction.Emit(text)
        } else {
            // Bỏ qua nhiễu một khung, nhưng chấp nhận thay đổi nhỏ lặp lại liên tiếp.
            pendingCorrection = text
            OcrFilterAction.Ignore
        }
    }

    private fun levenshteinDistance(lhs: String, rhs: String): Int {
        if (lhs == rhs) return 0
        if (lhs.isEmpty()) return rhs.length
        if (rhs.isEmpty()) return lhs.length

        var v0 = IntArray(rhs.length + 1) { it }
        var v1 = IntArray(rhs.length + 1)

        for (i in lhs.indices) {
            v1[0] = i + 1
            for (j in rhs.indices) {
                val cost = if (lhs[i] == rhs[j]) 0 else 1
                v1[j + 1] = minOf(v1[j] + 1, v0[j + 1] + 1, v0[j] + cost)
            }
            val temp = v0
            v0 = v1
            v1 = temp
        }
        return v0[rhs.length]
    }
}

// Việc đổi vùng và chuyển kết quả sang pipeline phải có thứ tự xác định.
internal class OcrRegion {
    private val filter = OcrTextFilter()
    private var generation = 0L

    @Synchronized
    fun begin(): Long {
        filter.reset()
        return ++generation
    }

    @Synchronized
    fun isCurrent(region: Long): Boolean = region == generation

    @Synchronized
    fun deliver(region: Long, text: String, usesSpaces: Boolean, onAction: (OcrFilterAction) -> Unit) {
        if (region != generation) return
        onAction(filter.onRecognized(text, usesSpaces))
    }
}

class OcrManager(initialLanguage: SourceLanguage = SourceLanguage.ENGLISH) {
    private class ManagedRecognizer(
        val recognizer: TextRecognizer,
        val language: SourceLanguage
    ) {
        var inFlight: Int = 0
        var closeRequested: Boolean = false
    }

    private val recognizerLock = Any()
    private val listenerExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "OcrListenerThread").apply { isDaemon = true }
    }

    private val activeManaged: ManagedRecognizer = ManagedRecognizer(
        recognizer = createRecognizer(initialLanguage),
        language = initialLanguage
    )
    private var isClosed = false

    private val isProcessing = AtomicBoolean(false)
    private val regionState = OcrRegion()

    private fun createRecognizer(language: SourceLanguage): TextRecognizer {
        return when (language) {
            SourceLanguage.CHINESE -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            SourceLanguage.JAPANESE -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            SourceLanguage.ENGLISH ->
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        }
    }

    private fun releaseManaged(managed: ManagedRecognizer) {
        val shouldCloseNow = synchronized(recognizerLock) {
            managed.inFlight = (managed.inFlight - 1).coerceAtLeast(0)
            managed.closeRequested && managed.inFlight == 0
        }
        if (shouldCloseNow) {
            try {
                managed.recognizer.close()
            } catch (_: Exception) {}
            listenerExecutor.shutdown()
        }
    }

    fun isBusy(): Boolean = isProcessing.get()

    fun beginRegion(): Long = regionState.begin()

    /**
     * Nhận bản sao [cropped] độc lập (OcrManager chịu trách nhiệm recycle sau khi ML Kit xong).
     */
    fun processCroppedBitmap(
        cropped: Bitmap,
        region: Long,
        onBlank: () -> Unit = {},
        onResult: (String) -> Unit
    ) {
        if (cropped.isRecycled) return
        if (!isProcessing.compareAndSet(false, true)) {
            cropped.recycle()
            return
        }

        val managed: ManagedRecognizer? = synchronized(recognizerLock) {
            if (isClosed || !regionState.isCurrent(region)) {
                null
            } else {
                activeManaged.also { it.inFlight++ }
            }
        }
        if (managed == null) {
            cropped.recycle()
            isProcessing.set(false)
            return
        }

        try {
            val image = InputImage.fromBitmap(cropped, 0)
            managed.recognizer.process(image)
                .addOnSuccessListener(listenerExecutor) { visionText ->
                    regionState.deliver(region, visionText.text, managed.language.usesSpaceSeparatedWords) { action ->
                        when (action) {
                            is OcrFilterAction.Emit -> {
                                if (BuildConfig.DEBUG) {
                                    Log.d("AITranslator", "OCR Found: ${action.text}")
                                }
                                onResult(action.text)
                            }
                            OcrFilterAction.ClearOverlay -> onBlank()
                            OcrFilterAction.Ignore -> {}
                        }
                    }
                }
                .addOnFailureListener(listenerExecutor) { e ->
                    Log.e("AITranslator", "OCR Failed", e)
                }
                .addOnCompleteListener(listenerExecutor) {
                    if (!cropped.isRecycled) {
                        cropped.recycle()
                    }
                    releaseManaged(managed)
                    isProcessing.set(false)
                }
        } catch (e: Exception) {
            Log.e("AITranslator", "OCR dispatch failed", e)
            if (!cropped.isRecycled) {
                cropped.recycle()
            }
            releaseManaged(managed)
            isProcessing.set(false)
        }
    }

    fun close() {
        val toCloseNow: TextRecognizer?
        synchronized(recognizerLock) {
            if (isClosed) return
            isClosed = true
            regionState.begin()
            activeManaged.closeRequested = true
            toCloseNow = if (activeManaged.inFlight == 0) activeManaged.recognizer else null
        }
        if (toCloseNow != null) {
            try {
                toCloseNow.close()
            } catch (_: Exception) {}
            listenerExecutor.shutdown()
        }
    }
}
