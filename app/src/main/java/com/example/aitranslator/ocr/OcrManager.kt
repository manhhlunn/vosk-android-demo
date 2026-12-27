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
import java.util.concurrent.atomic.AtomicBoolean

import kotlin.math.abs

internal sealed class OcrFilterAction {
    data class Emit(val text: String) : OcrFilterAction()
    data object ClearOverlay : OcrFilterAction()
    data object Ignore : OcrFilterAction()
}

internal class OcrTextFilter(private val blankFramesToClear: Int = 2) {
    private var lastText: String = ""
    private var consecutiveBlankFrames: Int = 0

    @Synchronized
    fun reset() {
        lastText = ""
        consecutiveBlankFrames = 0
    }

    @Synchronized
    fun onRecognized(rawText: String, usesSpaceSeparatedWords: Boolean): OcrFilterAction {
        val separator = if (usesSpaceSeparatedWords) " " else ""
        val text = rawText.trim().replace("\n", separator).trim()

        if (text.isBlank()) {
            consecutiveBlankFrames++
            if (consecutiveBlankFrames >= blankFramesToClear && lastText.isNotEmpty()) {
                lastText = ""
                return OcrFilterAction.ClearOverlay
            }
            return OcrFilterAction.Ignore
        }

        consecutiveBlankFrames = 0
        if (text == lastText) return OcrFilterAction.Ignore

        val prev = lastText
        val isAppend = prev.isNotEmpty() && (text.startsWith(prev) || prev.startsWith(text))
        if (prev.isEmpty() || isAppend) {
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

class OcrManager(initialLanguage: SourceLanguage = SourceLanguage.ENGLISH) {
    private class ManagedRecognizer(
        val recognizer: TextRecognizer,
        val language: SourceLanguage,
        val generation: Long
    ) {
        var inFlight: Int = 0
        var closeRequested: Boolean = false
    }

    private val recognizerLock = Any()

    @Volatile
    private var currentLanguage: SourceLanguage = initialLanguage
    private var generationCounter: Long = 0L
    private var activeManaged: ManagedRecognizer = ManagedRecognizer(
        recognizer = createRecognizer(initialLanguage),
        language = initialLanguage,
        generation = 0L
    )
    private var isClosed = false

    private val isProcessing = AtomicBoolean(false)
    private val textFilter = OcrTextFilter(blankFramesToClear = 2)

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
        }
    }

    fun updateLanguage(language: SourceLanguage) {
        val toCloseNow: TextRecognizer?
        synchronized(recognizerLock) {
            if (isClosed || currentLanguage == language) return
            currentLanguage = language
            val old = activeManaged
            old.closeRequested = true
            toCloseNow = if (old.inFlight == 0) old.recognizer else null
            val nextGen = ++generationCounter
            activeManaged = ManagedRecognizer(
                recognizer = createRecognizer(language),
                language = language,
                generation = nextGen
            )
            textFilter.reset()
        }
        try {
            toCloseNow?.close()
        } catch (_: Exception) {}
    }

    fun isBusy(): Boolean = isProcessing.get()

    fun resetLastText() {
        textFilter.reset()
    }

    /**
     * Nhận bản sao [cropped] độc lập (OcrManager chịu trách nhiệm recycle sau khi ML Kit xong).
     */
    fun processCroppedBitmap(
        cropped: Bitmap,
        onBlank: () -> Unit = {},
        onResult: (String) -> Unit
    ) {
        if (cropped.isRecycled) return
        if (!isProcessing.compareAndSet(false, true)) {
            cropped.recycle()
            return
        }

        val managed: ManagedRecognizer? = synchronized(recognizerLock) {
            if (isClosed) {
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
                .addOnSuccessListener { visionText ->
                    val stillValid = synchronized(recognizerLock) {
                        !isClosed && managed.generation == generationCounter
                    }
                    if (!stillValid) return@addOnSuccessListener
                    when (val action = textFilter.onRecognized(visionText.text, managed.language.usesSpaceSeparatedWords)) {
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
                .addOnFailureListener { e ->
                    Log.e("AITranslator", "OCR Failed", e)
                }
                .addOnCompleteListener {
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
            activeManaged.closeRequested = true
            toCloseNow = if (activeManaged.inFlight == 0) activeManaged.recognizer else null
        }
        try {
            toCloseNow?.close()
        } catch (_: Exception) {}
    }
}
