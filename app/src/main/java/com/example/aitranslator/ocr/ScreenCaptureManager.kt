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
import android.os.Looper
import android.os.SystemClock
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
        private const val FRAME_INTERVAL_MS = 1000L
        private const val MIN_RETRY_DELAY_MS = 150L
        private const val BUSY_RETRY_DELAY_MS = 200L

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

    // Chỉ giữ vùng mới nhất trong bộ đệm dùng lại. Mọi thao tác đều nằm trong bitmapLock.
    internal class PendingCrop {
        var width = 0
            private set
        var height = 0
            private set
        val hasFrame get() = width > 0 && height > 0

        fun replace(width: Int, height: Int) {
            this.width = width
            this.height = height
        }

        fun clear() = replace(0, 0)

        // null khi không cần hẹn lại, 0 khi có thể giao khung ngay.
        fun delayUntilReady(canAccept: Boolean, elapsedMs: Long): Long? {
            if (!hasFrame) return null
            if (!canAccept) return maxOf(FRAME_INTERVAL_MS - elapsedMs, BUSY_RETRY_DELAY_MS)
            if (elapsedMs < FRAME_INTERVAL_MS) return maxOf(FRAME_INTERVAL_MS - elapsedMs, MIN_RETRY_DELAY_MS)
            return 0L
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
    @Volatile
    private var captureHandler: Handler? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var lastTime = 0L
    private var hasDispatchedFrame = false
    private var reusableCropBytes: ByteArray? = null
    private var pendingCropBytes: ByteArray? = null
    private val pendingCrop = PendingCrop()

    @Volatile
    private var cropRectProviderRef: (() -> Rect?)? = null
    @Volatile
    private var canAcceptFrameRef: (() -> Boolean)? = null
    @Volatile
    private var onCroppedFrameAvailableRef: ((Bitmap) -> Unit)? = null

    @Volatile
    private var isPaused = false

    @Volatile
    private var isStopped = false

    @Volatile
    private var isProjectionRevoked = false

    private val pendingRetryRunnable: Runnable = Runnable {
        dispatchPendingFrameIfReady()
    }

    init {
        synchronized(captureLock) {
            ensureProjectionCallbackRegisteredLocked()
        }
    }

    private fun ensureProjectionCallbackRegisteredLocked() {
        if (projectionCallback != null || isProjectionRevoked) return
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                super.onStop()
                val shouldNotify = synchronized(captureLock) {
                    if (isProjectionRevoked) {
                        false
                    } else {
                        isProjectionRevoked = true
                        true
                    }
                }
                stopCapturing()
                if (shouldNotify) {
                    onProjectionStopped()
                }
            }

            override fun onCapturedContentResize(width: Int, height: Int) {
                updateDisplayMetrics(width, height, displayDensityDpi)
            }
        }
        val mainLooper = Looper.getMainLooper()
        try {
            mediaProjection.registerCallback(callback, mainLooper?.let { Handler(it) })
            projectionCallback = callback
        } catch (e: Exception) {
            Log.e("AITranslator", "Failed to register MediaProjection callback", e)
        }
    }

    private fun dispatchPendingFrameIfReady() {
        if (isStopped || isPaused) return
        val onFrame = onCroppedFrameAvailableRef ?: return
        val handler = captureHandler ?: return

        val canAccept = canAcceptFrameRef?.invoke() ?: false
        val now = SystemClock.elapsedRealtime()
        val elapsed = if (hasDispatchedFrame) (now - lastTime).coerceAtLeast(0L) else FRAME_INTERVAL_MS

        val cropped: Bitmap? = synchronized(bitmapLock) {
            if (isStopped || isPaused || onFrame !== onCroppedFrameAvailableRef) return
            val delayMs = pendingCrop.delayUntilReady(canAccept, elapsed) ?: return
            if (delayMs > 0L) {
                handler.removeCallbacks(pendingRetryRunnable)
                handler.postDelayed(pendingRetryRunnable, delayMs)
                return
            }
            val bytes = pendingCropBytes ?: return@synchronized null
            val width = pendingCrop.width
            val height = pendingCrop.height
            val byteCount = width * height * RGBA_BYTES_PER_PIXEL
            pendingCrop.clear()
            if (width <= 0 || height <= 0 || byteCount <= 0 || bytes.size < byteCount) {
                null
            } else {
                createBitmap(width, height).also { bmp ->
                    bmp.copyPixelsFromBuffer(ByteBuffer.wrap(bytes, 0, byteCount))
                }
            }
        }

        if (cropped != null) {
            lastTime = now
            hasDispatchedFrame = true
            onFrame(cropped)
        }
    }

    fun setPaused(paused: Boolean) {
        isPaused = paused
        if (!paused && !isStopped) {
            val hasPending = synchronized(bitmapLock) { pendingCrop.hasFrame }
            if (hasPending) {
                captureHandler?.let { handler ->
                    handler.removeCallbacks(pendingRetryRunnable)
                    handler.post(pendingRetryRunnable)
                }
            }
        }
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

            val activeDisplay = virtualDisplay
            val handler = captureHandler
            if (activeDisplay == null || handler == null || isStopped || isProjectionRevoked) {
                displayWidth = safeW
                displayHeight = safeH
                displayDensityDpi = safeDpi
                return
            }

            val oldReader = imageReader
            val newReader = ImageReader.newInstance(safeW, safeH, PixelFormat.RGBA_8888, 2)
            attachImageListener(newReader, handler)

            try {
                activeDisplay.resize(safeW, safeH, safeDpi)
                activeDisplay.surface = newReader.surface
                imageReader = newReader
                displayWidth = safeW
                displayHeight = safeH
                displayDensityDpi = safeDpi
                handler.removeCallbacks(pendingRetryRunnable)
                synchronized(bitmapLock) {
                    reusableCropBytes = null
                    pendingCropBytes = null
                    pendingCrop.clear()
                }
                closeReaderSafelyOnHandler(oldReader, handler)
            } catch (e: Exception) {
                Log.e("AITranslator", "Failed to resize VirtualDisplay", e)
                try {
                    newReader.setOnImageAvailableListener(null, null)
                } catch (_: Exception) {}
                try {
                    newReader.close()
                } catch (_: Exception) {}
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

            ensureProjectionCallbackRegisteredLocked()

            cropRectProviderRef = cropRectProvider
            canAcceptFrameRef = canAcceptFrame
            onCroppedFrameAvailableRef = onCroppedFrameAvailable

            if (virtualDisplay != null) {
                isStopped = false
                isPaused = false
                hasDispatchedFrame = false
                captureHandler?.removeCallbacks(pendingRetryRunnable)
                synchronized(bitmapLock) {
                    pendingCrop.clear()
                }
                return
            }

            isStopped = false
            isPaused = false
            hasDispatchedFrame = false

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
                if (isStopped || isPaused) return@setOnImageAvailableListener

                // Gắn callback của vùng hiện tại với khung hình trước khi sao chép pixel.
                val onFrame = onCroppedFrameAvailableRef ?: return@setOnImageAvailableListener
                val cropRect = cropRectProviderRef?.invoke() ?: return@setOnImageAvailableListener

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

                val currentTime = SystemClock.elapsedRealtime()
                val elapsed = if (hasDispatchedFrame) {
                    (currentTime - lastTime).coerceAtLeast(0L)
                } else {
                    FRAME_INTERVAL_MS
                }
                val canAccept = canAcceptFrameRef?.invoke() ?: false

                // Quét tối đa 1 FPS (1000ms) để tiết kiệm pin & CPU; nếu bị throttle hoặc ML Kit đang bận,
                // giữ lại vùng cắt mới nhất để xử lý bù khi hết throttle/hết bận (tránh mất chữ trên màn hình tĩnh).
                if (elapsed < FRAME_INTERVAL_MS || !canAccept) {
                    val retryDelay = synchronized(bitmapLock) {
                        if (isStopped || isPaused || onFrame !== onCroppedFrameAvailableRef) return@synchronized null
                        val neededBytes = safeWidth * safeHeight * RGBA_BYTES_PER_PIXEL
                        var pendingBytes = pendingCropBytes
                        if (pendingBytes == null || pendingBytes.size < neededBytes) {
                            pendingBytes = ByteArray(neededBytes)
                            pendingCropBytes = pendingBytes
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
                            outBytes = pendingBytes
                        )
                        if (!copied) return@synchronized null
                        pendingCrop.replace(safeWidth, safeHeight)
                        pendingCrop.delayUntilReady(canAccept, elapsed)
                    }
                    if (retryDelay != null) {
                        handler.removeCallbacks(pendingRetryRunnable)
                        handler.postDelayed(pendingRetryRunnable, retryDelay)
                    }
                    return@setOnImageAvailableListener
                }

                // Copy duy nhất vùng cắt (giảm ~85-95% RAM & băng thông so với Bitmap toàn màn hình)
                val cropped: Bitmap? = synchronized(bitmapLock) {
                    if (isStopped || isPaused || onFrame !== onCroppedFrameAvailableRef) return@synchronized null
                    pendingCrop.clear()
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
                    handler.removeCallbacks(pendingRetryRunnable)
                    lastTime = currentTime
                    hasDispatchedFrame = true
                    onFrame(cropped)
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
            hasDispatchedFrame = false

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

            handler?.removeCallbacks(pendingRetryRunnable)
            synchronized(bitmapLock) {
                reusableCropBytes = null
                pendingCropBytes = null
                pendingCrop.clear()
            }

            if (readerToClose != null) {
                // Đóng ImageReader trên chính ScreenCaptureThread trước khi quitSafely để không race với acquireLatestImage()
                closeReaderSafelyOnHandler(readerToClose, handler)
            }
            thread?.quitSafely()
        }
    }
}
