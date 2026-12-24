package com.example.aitranslator.ocr

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.core.graphics.createBitmap

class ScreenCaptureManager(
    private val mediaProjection: MediaProjection,
    initialWidth: Int,
    initialHeight: Int,
    initialDensityDpi: Int,
    private val onProjectionStopped: () -> Unit = {}
) {
    private val bitmapLock = Any()
    private val captureLock = Any()

    @Volatile
    private var displayWidth: Int = initialWidth.coerceAtLeast(1)

    @Volatile
    private var displayHeight: Int = initialHeight.coerceAtLeast(1)

    @Volatile
    private var displayDensityDpi: Int = initialDensityDpi.coerceAtLeast(1)

    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var lastTime = 0L
    private var reusableBitmap: Bitmap? = null

    private var cropRectProviderRef: (() -> Rect?)? = null
    private var canAcceptFrameRef: (() -> Boolean)? = null
    private var onCroppedFrameAvailableRef: ((Bitmap) -> Unit)? = null

    @Volatile
    private var isPaused = false

    @Volatile
    private var isStopped = false

    @Volatile
    private var isProjectionRevoked = false

    fun setPaused(paused: Boolean) {
        isPaused = paused
    }

    @SuppressLint("WrongConstant")
    fun updateDisplayMetrics(width: Int, height: Int, densityDpi: Int) {
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        val safeDpi = densityDpi.coerceAtLeast(1)

        synchronized(captureLock) {
            if (displayWidth == safeW && displayHeight == safeH && displayDensityDpi == safeDpi) {
                return
            }
            displayWidth = safeW
            displayHeight = safeH
            displayDensityDpi = safeDpi

            val activeDisplay = virtualDisplay ?: return
            val handler = captureHandler ?: return
            if (isStopped || isProjectionRevoked) return

            val oldReader = imageReader
            val newReader = ImageReader.newInstance(safeW, safeH, PixelFormat.RGBA_8888, 2)
            attachImageListener(newReader, handler)

            try {
                activeDisplay.resize(safeW, safeH, safeDpi)
                activeDisplay.surface = newReader.surface
                imageReader = newReader
                synchronized(bitmapLock) {
                    reusableBitmap?.recycle()
                    reusableBitmap = null
                }
                try {
                    oldReader?.setOnImageAvailableListener(null, null)
                    oldReader?.close()
                } catch (_: Exception) {}
            } catch (e: Exception) {
                Log.e("AITranslator", "Failed to resize VirtualDisplay", e)
                try { newReader.close() } catch (_: Exception) {}
            }
        }
    }

    @SuppressLint("WrongConstant")
    fun startCapturing(
        cropRectProvider: () -> Rect?,
        canAcceptFrame: () -> Boolean,
        onCroppedFrameAvailable: (Bitmap) -> Unit
    ) {
        synchronized(captureLock) {
            if (isProjectionRevoked) {
                onProjectionStopped()
                return
            }

            cropRectProviderRef = cropRectProvider
            canAcceptFrameRef = canAcceptFrame
            onCroppedFrameAvailableRef = onCroppedFrameAvailable

            if (virtualDisplay != null) {
                isStopped = false
                isPaused = false
                return
            }

            isStopped = false
            isPaused = false

            val thread = HandlerThread("ScreenCaptureThread").apply { start() }
            val handler = Handler(thread.looper)
            captureThread = thread
            captureHandler = handler

            val reader = ImageReader.newInstance(
                displayWidth,
                displayHeight,
                PixelFormat.RGBA_8888,
                2
            )
            imageReader = reader

            val callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    super.onStop()
                    val shouldNotify = !isProjectionRevoked
                    isProjectionRevoked = true
                    stopCapturing()
                    if (shouldNotify) {
                        onProjectionStopped()
                    }
                }
            }
            projectionCallback = callback

            try {
                mediaProjection.registerCallback(callback, handler)
            } catch (e: Exception) {
                Log.e("AITranslator", "Failed to register MediaProjection callback", e)
            }

            val createdDisplay = try {
                mediaProjection.createVirtualDisplay(
                    "ScreenCapture",
                    displayWidth,
                    displayHeight,
                    displayDensityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.surface,
                    null,
                    handler
                )
            } catch (e: Exception) {
                Log.e("AITranslator", "Failed to create VirtualDisplay", e)
                isProjectionRevoked = true
                stopCapturing()
                onProjectionStopped()
                return
            }

            if (createdDisplay == null) {
                isProjectionRevoked = true
                stopCapturing()
                onProjectionStopped()
                return
            }

            virtualDisplay = createdDisplay
            attachImageListener(reader, handler)
        }
    }

    private fun attachImageListener(reader: ImageReader, handler: Handler) {
        reader.setOnImageAvailableListener({ r ->
            val image = try {
                r.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return@setOnImageAvailableListener

            try {
                val canAccept = canAcceptFrameRef?.invoke() ?: false
                if (isStopped || isPaused || !canAccept) return@setOnImageAvailableListener

                val currentTime = System.currentTimeMillis()
                // Quét tối đa 1 FPS (1000ms) để tiết kiệm pin & CPU
                if (currentTime - lastTime < 1000L) return@setOnImageAvailableListener

                val cropRect = cropRectProviderRef?.invoke() ?: return@setOnImageAvailableListener
                lastTime = currentTime

                val frameWidth = image.width
                val frameHeight = image.height
                val planes = image.planes
                val buffer = planes[0].buffer
                val pixelStride = planes[0].pixelStride
                val rowStride = planes[0].rowStride
                if (pixelStride <= 0) return@setOnImageAvailableListener
                val rowPadding = rowStride - pixelStride * frameWidth
                val bitmapWidth = frameWidth + rowPadding / pixelStride

                // Đồng bộ hóa truy cập reusableBitmap và cắt ảnh ngay trên luồng nền
                // để tạo bản sao độc lập (không race với recycle hay frame tiếp theo).
                val cropped: Bitmap? = synchronized(bitmapLock) {
                    if (isStopped) return@synchronized null
                    var bmp = reusableBitmap
                    if (bmp == null || bmp.isRecycled || bmp.width != bitmapWidth || bmp.height != frameHeight) {
                        bmp?.recycle()
                        bmp = createBitmap(bitmapWidth, frameHeight)
                        reusableBitmap = bmp
                    }
                    bmp.copyPixelsFromBuffer(buffer)

                    val maxW = frameWidth.coerceAtMost(bmp.width)
                    val safeLeft = cropRect.left.coerceIn(0, maxW)
                    val safeTop = cropRect.top.coerceIn(0, bmp.height)
                    val safeRight = cropRect.right.coerceIn(0, maxW)
                    val safeBottom = cropRect.bottom.coerceIn(0, bmp.height)
                    val safeWidth = safeRight - safeLeft
                    val safeHeight = safeBottom - safeTop
                    if (safeWidth <= 0 || safeHeight <= 0) {
                        null
                    } else {
                        Bitmap.createBitmap(bmp, safeLeft, safeTop, safeWidth, safeHeight)
                    }
                }

                if (cropped != null) {
                    onCroppedFrameAvailableRef?.invoke(cropped)
                }
            } catch (e: Exception) {
                Log.e("AITranslator", "Screen frame processing failed", e)
            } finally {
                image.close()
            }
        }, handler)
    }

    fun stopCapturing() {
        synchronized(captureLock) {
            isStopped = true
            isPaused = true

            projectionCallback?.let { cb ->
                try {
                    mediaProjection.unregisterCallback(cb)
                } catch (_: Exception) {}
            }
            projectionCallback = null

            try {
                virtualDisplay?.release()
            } catch (_: Exception) {}
            virtualDisplay = null

            try {
                imageReader?.setOnImageAvailableListener(null, null)
                imageReader?.close()
            } catch (_: Exception) {}
            imageReader = null

            synchronized(bitmapLock) {
                reusableBitmap?.recycle()
                reusableBitmap = null
            }

            captureThread?.quitSafely()
            captureThread = null
            captureHandler = null
        }
    }
}
