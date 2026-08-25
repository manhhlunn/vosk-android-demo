package com.example.aitranslator

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.AudioPlaybackCaptureConfiguration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Build.VERSION.SDK_INT
import android.os.IBinder
import android.os.Parcelable
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class SubtitleOverlayService : Service() {
    companion object {
        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning
    }

    private lateinit var windowManager: WindowManager
    private lateinit var composeView: ComposeView
    private var selectorView: ComposeView? = null
    private var selectorLifecycleOwner: CustomLifecycleOwner? = null

    private var mediaProjection: MediaProjection? = null
    private var audioManager: AudioCaptureManager? = null
    private lateinit var sttManager: VoskSttManager
    private lateinit var translationPipeline: TranslationPipeline

    private var screenCaptureManager: ScreenCaptureManager? = null
    private var ocrManager: OcrManager? = null

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var lifecycleOwner: CustomLifecycleOwner? = null

    @RequiresApi(Build.VERSION_CODES.O)
    override fun onCreate() {
        super.onCreate()
        _isRunning.value = true
        createNotificationChannel()

        val stopIntent = Intent(this, SubtitleOverlayService::class.java).apply { action = "STOP" }
        val stopPendingIntent = android.app.PendingIntent.getService(
            this, 0, stopIntent,
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
        )

        startForeground(
            1, NotificationCompat.Builder(this, "CHANNEL_ID")
                .setContentTitle("AI Translator")
                .setContentText("Listening and translating...")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .addAction(android.R.drawable.ic_delete, "Stop", stopPendingIntent)
                .build()
        )

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        sttManager = VoskSttManager(this)
        translationPipeline = TranslationPipeline(serviceScope)

        initOverlayView()
        Log.d("AITranslator", "Overlay view initialized")

        serviceScope.launch {
            sttManager.sttState.collect { state ->
                when (state) {
                    is SttResult.Partial -> translationPipeline.translateDraft(state.text)
                    is SttResult.Final -> translationPipeline.translateFinal(state.text)
                    else -> {}
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun initOverlayView() {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = 100
        }

        composeView = ComposeView(this).apply {
            setContent {
                val subtitleState by translationPipeline.subtitle.collectAsState()
                val settings by SettingsRepository.settings.collectAsState()

                Box(
                    modifier = Modifier
                        .pointerInput(Unit) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                params.x += dragAmount.x.toInt()
                                params.y -= dragAmount.y.toInt()
                                windowManager.updateViewLayout(this@apply, params)
                            }
                        }
                        .background(Color.Black.copy(alpha = settings.bgOpacity))
                        .padding(16.dp)
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        if (subtitleState.originalText.isNotBlank()) {
                            Text(
                                text = subtitleState.originalText,
                                color = Color(settings.originalColor),
                                fontSize = (settings.textSize * 0.7f).sp
                            )
                            Spacer(modifier = Modifier.padding(2.dp))
                        }
                        Text(
                            text = subtitleState.translatedText,
                            color = if (subtitleState.isDraft) Color(settings.draftColor) else Color(
                                settings.finalColor
                            ),
                            fontSize = settings.textSize.sp
                        )
                    }
                }
            }
        }

        val owner = CustomLifecycleOwner()
        lifecycleOwner = owner
        composeView.setViewTreeLifecycleOwner(owner)
        composeView.setViewTreeSavedStateRegistryOwner(owner)
        windowManager.addView(composeView, params)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun initSelectorOverlay() {
        val params = WindowManager.LayoutParams(
            800, 400,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 200
            y = 500
        }

        selectorView = ComposeView(this).apply {
            setContent {
                var isCapturing by remember { mutableStateOf(false) }

                if (isCapturing) {
                    androidx.compose.runtime.LaunchedEffect(Unit) {
                        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        windowManager.updateViewLayout(this@apply, params)
                    }
                    Box(modifier = Modifier.fillMaxSize())
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .border(4.dp, Color.Yellow)
                            .background(Color.Black.copy(alpha = 0.2f))
                    ) {
                        // Kéo thả toàn bộ box để di chuyển
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(Unit) {
                                    detectDragGestures { change, dragAmount ->
                                        change.consume()
                                        params.x += dragAmount.x.toInt()
                                        params.y += dragAmount.y.toInt()
                                        windowManager.updateViewLayout(this@apply, params)
                                    }
                                }
                        )

                        // Nút Bắt Đầu OCR
                        Button(
                            onClick = {
                                isCapturing = true
                                val location = IntArray(2)
                                this@apply.getLocationOnScreen(location)
                                val rect = Rect(
                                    location[0],
                                    location[1],
                                    location[0] + this@apply.width,
                                    location[1] + this@apply.height
                                )

                                var lastText = ""
                                screenCaptureManager?.startCapturing { bitmap ->
                                    ocrManager?.processBitmap(bitmap, rect) { text ->
                                        if (text.isNotBlank() && text != lastText) {
                                            lastText = text
                                            translationPipeline.translateFinal(text)
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.align(Alignment.Center)
                        ) {
                            Text("Bắt đầu OCR")
                        }

                        // Góc dưới bên phải để Kéo thả Resize
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .size(40.dp)
                                .background(Color.Yellow)
                                .pointerInput(Unit) {
                                    detectDragGestures { change, dragAmount ->
                                        change.consume()
                                        params.width = (params.width + dragAmount.x.toInt()).coerceAtLeast(100)
                                        params.height = (params.height + dragAmount.y.toInt()).coerceAtLeast(100)
                                        windowManager.updateViewLayout(this@apply, params)
                                    }
                                }
                        )
                    }
                }
            }
        }

        selectorLifecycleOwner = CustomLifecycleOwner()
        selectorView!!.setViewTreeLifecycleOwner(selectorLifecycleOwner)
        selectorView!!.setViewTreeSavedStateRegistryOwner(selectorLifecycleOwner)

        windowManager.addView(selectorView, params)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") {
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode =
            intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = intent?.parcelable("data")
        val selectedModel = intent?.getStringExtra("selected_model") ?: "model-en"
        val mode = intent?.getStringExtra("mode") ?: "AUDIO"

        if (resultCode == Activity.RESULT_OK && data != null) {
            Log.d("AITranslator", "MediaProjection intent received. Starting in mode: $mode")

            // Dọn dẹp session cũ nếu đang chạy để tránh đụng độ thread (Crash SIGABRT)
            audioManager?.stopCapturing()
            audioManager = null
            sttManager.stop()
            screenCaptureManager?.stopCapturing()
            screenCaptureManager = null
            ocrManager?.close()
            ocrManager = null
            mediaProjection?.stop()
            selectorView?.let { windowManager.removeView(it) }
            selectorView = null

            val mpManager =
                getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = mpManager.getMediaProjection(resultCode, data)

            if (mode == "AUDIO") {
                sttManager.initModel(selectedModel) {
                    Log.d("AITranslator", "Model loaded, starting audio capture")
                    startAudioCapture()
                }
            } else if (mode == "OCR") {
                ocrManager = OcrManager()
                val metrics = resources.displayMetrics
                screenCaptureManager = ScreenCaptureManager(
                    mediaProjection!!,
                    metrics.widthPixels,
                    metrics.heightPixels,
                    metrics.densityDpi
                )
                initSelectorOverlay()
            }
        } else {
            Log.e("AITranslator", "MediaProjection failed or cancelled")
        }

        return START_NOT_STICKY
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun startAudioCapture() {
        val config = AudioPlaybackCaptureConfiguration.Builder(mediaProjection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .build()

        audioManager = AudioCaptureManager(config)
        audioManager?.startCapturing { buffer, size ->
            sttManager.processAudio(buffer, size)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        _isRunning.value = false
        audioManager?.stopCapturing()
        sttManager.stop()
        screenCaptureManager?.stopCapturing()
        ocrManager?.close()
        translationPipeline.close()
        mediaProjection?.stop()
        serviceScope.cancel()
        lifecycleOwner?.destroy()
        selectorLifecycleOwner?.destroy()
        if (this::composeView.isInitialized) {
            windowManager.removeView(composeView)
        }
        selectorView?.let { windowManager.removeView(it) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @RequiresApi(Build.VERSION_CODES.O)
    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            "CHANNEL_ID",
            "Translate Service",
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }
}

@Suppress("DEPRECATION")
inline fun <reified T : Parcelable> Intent.parcelable(key: String): T? =
    when {
        SDK_INT >= Build.VERSION_CODES.TIRAMISU -> getParcelableExtra(key, T::class.java)
        else -> getParcelableExtra(key) as? T
    }