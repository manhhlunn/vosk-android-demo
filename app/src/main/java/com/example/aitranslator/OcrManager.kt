package com.example.aitranslator

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class OcrManager {
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private var lastText = ""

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

    fun processBitmap(bitmap: Bitmap, cropRect: Rect, onResult: (String) -> Unit) {
        val cropped = try {
            // Giới hạn cropRect nằm trong bitmap để tránh crash
            val safeLeft = cropRect.left.coerceIn(0, bitmap.width)
            val safeTop = cropRect.top.coerceIn(0, bitmap.height)
            val safeRight = cropRect.right.coerceIn(0, bitmap.width)
            val safeBottom = cropRect.bottom.coerceIn(0, bitmap.height)
            
            val safeWidth = safeRight - safeLeft
            val safeHeight = safeBottom - safeTop
            
            if (safeWidth <= 0 || safeHeight <= 0) return
            
            Bitmap.createBitmap(bitmap, safeLeft, safeTop, safeWidth, safeHeight)
        } catch (e: Exception) {
            e.printStackTrace()
            return
        }
        
        val image = InputImage.fromBitmap(cropped, 0)
        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                // Nối tất cả các khối chữ lại thành một đoạn văn
                val text = visionText.text.trim().replace("\n", " ")
                if (text.isNotBlank() && text != lastText) {
                    val isAppend = text.startsWith(lastText) || lastText.startsWith(text)
                    val distance = levenshteinDistance(text, lastText)
                    val maxLength = maxOf(text.length, lastText.length)
                    val similarity = if (maxLength == 0) 1f else 1f - (distance.toFloat() / maxLength)
                    
                    // Cập nhật nếu text thay đổi nhiều (như cuộn trang) hoặc đang gõ thêm chữ.
                    // Bỏ qua nếu chỉ là thay đổi nhỏ do nhiễu OCR (similarity cao)
                    if (isAppend || similarity < 0.85f) {
                        lastText = text
                        Log.d("AITranslator", "OCR Found (Sim: $similarity): $text")
                        onResult(text)
                    } else {
                        Log.d("AITranslator", "OCR Ignored noise (Sim: $similarity): $text")
                    }
                }
            }
            .addOnFailureListener { e ->
                Log.e("AITranslator", "OCR Failed", e)
            }
            .addOnCompleteListener {
                // Optimize: Giải phóng memory sau khi ML Kit lấy xong dữ liệu
                if (cropped != bitmap) {
                    cropped.recycle()
                }
                // KHÔNG recycle ảnh gốc (bitmap) vì nó được dùng chung (Reusable Pool) ở ScreenCaptureManager
            }
    }
    
    fun close() {
        recognizer.close()
    }
}
