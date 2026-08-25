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
                    lastText = text
                    Log.d("AITranslator", "OCR Found: $text")
                    onResult(text)
                }
            }
            .addOnFailureListener { e ->
                Log.e("AITranslator", "OCR Failed", e)
            }
            .addOnCompleteListener {
                // Optimize: Giải phóng memory sau khi ML Kit lấy xong dữ liệu
                cropped.recycle()
                bitmap.recycle()
            }
    }
    
    fun close() {
        recognizer.close()
    }
}
