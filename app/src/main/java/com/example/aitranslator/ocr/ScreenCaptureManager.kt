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
import java.nio.ByteBuffer

class ScreenCaptureManager(
    private val mediaProjection: MediaProjection,
    initialWidth: Int,
    initialHeight: Int,
    initialDensityDpi: Int,
    private val onProjectionStopped: () -> Unit = {}
) {
    companion object {
        private const val RGBA_BYTES_PER_PIXEL = 4

        /**
         * Sao chép trực tiếp duy nhất vùng cắt [cropRect] từ RGBA [srcBuffer] vào mảng byte đích
         * (không cấp phát hay copy Bitmap toàn màn hình), an toàn với mọi rowStride/padding dòng cuối.
         */
        internal fun copyCroppedRgbaRegion(
            srcBuffer: ByteBuffer,
            frameWidth: Int,
            frameHeight: Int,
            pixelStride: Int,
            rowStride: Int,
            cropLeft: Int,
            cropTop: Int,
            cropRight: Int,
            cropBottom: Int,
            outBytes: ByteArray
        ): Boolean {
            if (frameWidth <= 0 || frameHeight <= 0 || pixelStride != RGBA_BYTES_PER_PIXEL || rowStride < frameWidth * pixelStride) {
                return false
            }
            val safeLeft = cropLeft.coerceIn(0, frameWidth)
            val safeTop = cropTop.coerceIn(0, frameHeight)
            val safeRight = cropRight.coerceIn(0, frameWidth)
            val safeBottom = cropBottom.coerceIn(0, frameHeight)
            val safeWidth = safeRight - safeLeft
            val safeHeight = safeBottom - safeTop
            if (safeWidth <= 0 || safeHeight <= 0) return false

            val rowBytes = safeWidth * pixelStride
            val requiredOutBytes = rowBytes * safeHeight
            if (outBytes.size < requiredOutBytes) return false

            val lastRowEndOffset = (safeBottom - 1) * rowStride + (safeLeft + safeWidth) * pixelStride
            if (lastRowEndOffset > srcBuffer.limit()) return false

            val dup = srcBuffer.duplicate()
            if (safeLeft == 0 && safeWidth == frameWidth && rowStride == rowBytes) {
                dup.position(safeTop * rowStride)
                dup.get(outBytes, 0, requiredOutBytes)
            } else {
                var dstOffset = 0
                val leftByteOffset = safeLeft * pixelStride
                for (row in safeTop until safeBottom) {
                    dup.position(row * rowStride + leftByteOffset)
                    dup.get(outBytes, dstOffset, rowBytes)
                    dstOffset += rowBytes
                }
            }
            return true
        }
    }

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
    private var reusableCropBytes: ByteArray? = null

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
                    reusableCropBytes = null
                }
                closeReaderSafelyOnHandler(oldReader, handler)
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

                val safeLeft = cropRect.left.coerceIn(0, frameWidth)
                val safeTop = cropRect.top.coerceIn(0, frameHeight)
                val safeRight = cropRect.right.coerceIn(0, frameWidth)
                val safeBottom = cropRect.bottom.coerceIn(0, frameHeight)
                val safeWidth = safeRight - safeLeft
                val safeHeight = safeBottom - safeTop
                if (safeWidth <= 0 || safeHeight <= 0) return@setOnImageAvailableListener

                // Copy duy nhất vùng cắt (giảm ~85-95% RAM & băng thông so với Bitmap toàn màn hình)
                val cropped: Bitmap? = synchronized(bitmapLock) {
                    if (isStopped) return@synchronized null
                    val neededBytes = safeWidth * safeHeight * RGBA_BYTES_PER_PIXEL
                    var cropBytes = reusableCropBytes
                    if (cropBytes == null || cropBytes.size < neededBytes) {
                        cropBytes = ByteArray(neededBytes)
                        reusableCropBytes = cropBytes
                    }
                    val copied = copyCroppedRgbaRegion(
                        srcBuffer = buffer,
                        frameWidth = frameWidth,
                        frameHeight = frameHeight,
                        pixelStride = pixelStride,
                        rowStride = rowStride,
                        cropLeft = safeLeft,
                        cropTop = safeTop,
                        cropRight = safeRight,
                        cropBottom = safeBottom,
                        outBytes = cropBytes
                    )
                    if (!copied) {
                        null
                    } else {
                        createBitmap(safeWidth, safeHeight).also { bmp ->
                            bmp.copyPixelsFromBuffer(ByteBuffer.wrap(cropBytes, 0, neededBytes))
                        }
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

    private fun closeReaderSafelyOnHandler(reader: ImageReader?, handler: Handler?) {
        if (reader == null) return
        val closeAction = Runnable {
            try {
                reader.setOnImageAvailableListener(null, null)
                reader.close()
            } catch (_: Exception) {}
        }
        val posted = try {
            handler?.post(closeAction) == true
        } catch (_: Exception) {
            false
        }
        if (!posted) {
            closeAction.run()
        }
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

            val readerToClose = imageReader
            imageReader = null
            val handler = captureHandler
            val thread = captureThread
            captureHandler = null
            captureThread = null

            synchronized(bitmapLock) {
                reusableCropBytes = null
            }

            if (readerToClose != null) {
                // Đóng ImageReader trên chính ScreenCaptureThread trước khi quitSafely để không race với acquireLatestImage()
                closeReaderSafelyOnHandler(readerToClose, handler)
            }
            thread?.quitSafely()
        }
    }
}
