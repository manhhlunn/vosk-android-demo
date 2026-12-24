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
        val distance = levenshteinDistance(text, prev)
        val maxLength = maxOf(text.length, prev.length)
        val similarity = if (maxLength == 0) 1f else 1f - (distance.toFloat() / maxLength)

        return if (prev.isEmpty() || isAppend || similarity < 0.85f) {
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
    private val recognizerLock = Any()

    @Volatile
    private var currentLanguage: SourceLanguage = initialLanguage
    private var recognizer: TextRecognizer = createRecognizer(initialLanguage)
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

    fun updateLanguage(language: SourceLanguage) {
        val old: TextRecognizer?
        synchronized(recognizerLock) {
            if (isClosed || currentLanguage == language) return
            currentLanguage = language
            old = recognizer
            recognizer = createRecognizer(language)
            textFilter.reset()
        }
        try {
            old?.close()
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

        val (activeRecognizer, lang) = synchronized(recognizerLock) {
            if (isClosed) null to currentLanguage else recognizer to currentLanguage
        }
        if (activeRecognizer == null) {
            cropped.recycle()
            isProcessing.set(false)
            return
        }

        try {
            val image = InputImage.fromBitmap(cropped, 0)
            activeRecognizer.process(image)
                .addOnSuccessListener { visionText ->
                    when (val action = textFilter.onRecognized(visionText.text, lang.usesSpaceSeparatedWords)) {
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
                    isProcessing.set(false)
                }
        } catch (e: Exception) {
            Log.e("AITranslator", "OCR dispatch failed", e)
            if (!cropped.isRecycled) {
                cropped.recycle()
            }
            isProcessing.set(false)
        }
    }

    fun close() {
        synchronized(recognizerLock) {
            if (isClosed) return
            isClosed = true
            try {
                recognizer.close()
            } catch (_: Exception) {}
        }
    }
}
