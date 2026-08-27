package com.example.aitranslator

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import androidx.core.graphics.createBitmap

class ScreenCaptureManager(
    private val mediaProjection: MediaProjection,
    private val displayMetricsWidth: Int,
    private val displayMetricsHeight: Int,
    private val displayDensityDpi: Int
) {
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var lastTime = 0L
    private var reusableBitmap: Bitmap? = null

    @SuppressLint("WrongConstant")
    fun startCapturing(onFrameAvailable: (Bitmap) -> Unit) {
        if (virtualDisplay != null) return // Tránh Crash khi user Double Tap nhanh

        imageReader = ImageReader.newInstance(
            displayMetricsWidth,
            displayMetricsHeight,
            PixelFormat.RGBA_8888,
            2
        )

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                super.onStop()
                stopCapturing()
            }
        }
        
        try {
            mediaProjection.registerCallback(callback, null)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        virtualDisplay = mediaProjection.createVirtualDisplay(
            "ScreenCapture",
            displayMetricsWidth,
            displayMetricsHeight,
            displayDensityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            null
        )

        imageReader?.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener

            val currentTime = System.currentTimeMillis()
            // Chỉ bắt frame với tần số quét 1 FPS (1000ms) để tiết kiệm pin
            if (currentTime - lastTime < 1000) {
                image.close()
                return@setOnImageAvailableListener
            }
            lastTime = currentTime

            try {
                val planes = image.planes
                val buffer = planes[0].buffer
                val pixelStride = planes[0].pixelStride
                val rowStride = planes[0].rowStride
                val rowPadding = rowStride - pixelStride * displayMetricsWidth
                
                val bitmapWidth = displayMetricsWidth + rowPadding / pixelStride
                
                if (reusableBitmap == null || reusableBitmap!!.width != bitmapWidth || reusableBitmap!!.height != displayMetricsHeight) {
                    reusableBitmap?.recycle()
                    reusableBitmap = Bitmap.createBitmap(bitmapWidth, displayMetricsHeight, Bitmap.Config.ARGB_8888)
                }
                
                reusableBitmap!!.copyPixelsFromBuffer(buffer)
                
                // Truyền trực tiếp ảnh gốc (chưa cắt padding) cho OcrManager để tiết kiệm 10MB phân bổ RAM mỗi giây
                onFrameAvailable(reusableBitmap!!)
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                image.close()
            }
        }, Handler(Looper.getMainLooper()))
    }

    fun stopCapturing() {
        virtualDisplay?.release()
        imageReader?.close()
        virtualDisplay = null
        imageReader = null
        reusableBitmap?.recycle()
        reusableBitmap = null
    }
}
