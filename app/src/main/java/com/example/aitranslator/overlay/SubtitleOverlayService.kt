package com.example.aitranslator.overlay

import android.app.Activity
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.AudioPlaybackCaptureConfiguration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcelable
import android.util.Log
import android.view.WindowManager
import androidx.annotation.RequiresApi
import com.example.aitranslator.audio.AudioCaptureManager
import com.example.aitranslator.audio.SttResult
import com.example.aitranslator.audio.VoskSttManager
import com.example.aitranslator.livecaption.LiveCaptionAccessibilityService
import com.example.aitranslator.livecaption.LiveCaptionBridge
import com.example.aitranslator.livecaption.LiveCaptionCoordinator
import com.example.aitranslator.livecaption.LiveCaptionSystemController
import com.example.aitranslator.ocr.OcrManager
import com.example.aitranslator.ocr.ScreenCaptureManager
import com.example.aitranslator.settings.AiProviderMode
import com.example.aitranslator.settings.SettingsRepository
import com.example.aitranslator.settings.SourceLanguage
import com.example.aitranslator.settings.TranslationMode
import com.example.aitranslator.translation.GeminiLiveTranslateClient
import com.example.aitranslator.translation.LiveTranslateConnectionState
import com.example.aitranslator.translation.TranslationInput
import com.example.aitranslator.translation.TranslationPipeline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SubtitleOverlayService : Service() {
    companion object {
        private const val TAG = "AITranslator"
        private const val ERROR_STOP_DELAY_MS = 2_500L
        const val ACTION_STOP = "STOP"
        const val ACTION_RESNAP_LIVE_CAPTION = "RESNAP_LIVE_CAPTION"
        const val ACTION_TOGGLE_TOUCH_LOCK = "TOGGLE_TOUCH_LOCK"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _activeMode = MutableStateFlow(TranslationMode.AUDIO)
        val activeMode: StateFlow<TranslationMode> = _activeMode.asStateFlow()
    }

    private lateinit var windowManager: WindowManager
    private lateinit var notificationHelper: OverlayNotificationHelper
    private lateinit var sttManager: VoskSttManager
    private lateinit var translationPipeline: TranslationPipeline
    private lateinit var liveCaptionCoordinator: LiveCaptionCoordinator
    private lateinit var overlayController: OverlayWindowController

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var mediaProjection: MediaProjection? = null
    private var audioProjectionCallback: MediaProjection.Callback? = null
    private var audioManager: AudioCaptureManager? = null
    @Volatile
    private var liveTranslateClient: GeminiLiveTranslateClient? = null
    private var liveTranslateStateJob: Job? = null
    private val _liveTranslateState = MutableStateFlow<LiveTranslateConnectionState>(LiveTranslateConnectionState.Idle)
    private var screenCaptureManager: ScreenCaptureManager? = null

    @Volatile
    private var ocrManager: OcrManager? = null

    @Volatile
    private var activeOcrRect: Rect? = null
    private var lastOcrDisplayMetrics: Triple<Int, Int, Int>? = null

    private var pendingStopJob: Job? = null
    private var managedLiveCaptionSystemSession: Boolean = false
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)

    private fun updateNotification() {
        notificationHelper.notify(
            mode = _activeMode.value,
            isLiveCaptionPinned = overlayController.isLiveCaptionPinned.value,
            isTouchLocked = overlayController.isTouchLocked.value
        )
    }

    private fun startForegroundSpecialUse() {
        val notification = notificationHelper.build(mode = _activeMode.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                OverlayNotificationHelper.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(OverlayNotificationHelper.NOTIFICATION_ID, notification)
        }
    }

    private fun startForegroundForMediaProjection() {
        val notification = notificationHelper.build(mode = _activeMode.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                OverlayNotificationHelper.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                OverlayNotificationHelper.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(OverlayNotificationHelper.NOTIFICATION_ID, notification)
        }
    }

    private fun stopWithNotice(message: String) {
        mainHandler.post {
            stopMediaProjectionResources()
            translationPipeline.updateDirectSubtitle(message)
            pendingStopJob?.cancel()
            pendingStopJob = serviceScope.launch(Dispatchers.Main) {
                delay(ERROR_STOP_DELAY_MS)
                stopSelf()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        SettingsRepository.init(applicationContext)
        _isRunning.value = true
        notificationHelper = OverlayNotificationHelper(this).apply { createChannel() }
        startForegroundSpecialUse()

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val initialLang = SettingsRepository.settings.value.sourceLanguage

        sttManager = VoskSttManager(this)
        translationPipeline = TranslationPipeline(serviceScope, initialLang, applicationContext)

        serviceScope.launch {
            if (SettingsRepository.settings.value.translationMode != TranslationMode.LIVE_TRANSLATE) {
                translationPipeline.warmUpLocalAiIfNeeded()
            }
        }

        overlayController = OverlayWindowController(
            context = this,
            windowManager = windowManager,
            translationPipeline = translationPipeline,
            activeModeFlow = _activeMode,
            liveTranslateStateFlow = _liveTranslateState,
            onOverlayControlStateChanged = { updateNotification() },
            onReopenOcrSelector = { reopenOcrRegionSelector() },
            onToggleOcrPause = { toggleOcrPause() }
        )

        liveCaptionCoordinator = LiveCaptionCoordinator(
            scope = serviceScope,
            translationPipeline = translationPipeline,
            isLiveCaptionActive = { _activeMode.value == TranslationMode.LIVE_CAPTION },
            onUpdateOverlayBounds = { bounds ->
                withContext(Dispatchers.Main) {
                    overlayController.updateLiveCaptionPosition(bounds)
                }
            }
        )

        overlayController.initMainOverlay()

        // Đồng bộ ngôn ngữ nguồn khi người dùng đổi trong Settings lúc service đang chạy
        serviceScope.launch {
            SettingsRepository.settings
                .map { it.sourceLanguage }
                .distinctUntilChanged()
                .drop(1)
                .collect { lang ->
                    translationPipeline.setSourceLanguage(lang)
                    liveCaptionCoordinator.clearLanguageState()
                    ocrManager?.updateLanguage(lang)
                    updateNotification()
                    if (
                        _activeMode.value == TranslationMode.AUDIO &&
                        mediaProjection != null &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ) {
                        withContext(Dispatchers.Main) {
                            reloadAudioModelForLanguage(lang)
                        }
                    }
                }
        }

        // Đồng bộ cấu hình AI Local (bật/tắt, mode, model, backend) khi người dùng đổi lúc service đang chạy
        serviceScope.launch {
            SettingsRepository.settings
                .map {
                    listOf(
                        it.aiRefineEnabled,
                        it.aiProviderMode,
                        it.localLlmModelId,
                        it.localLlmCustomModelPath,
                        it.localLlmBackend
                    )
                }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    val current = SettingsRepository.settings.value
                    translationPipeline.unloadLocalAi()
                    if (
                        _activeMode.value != TranslationMode.LIVE_TRANSLATE &&
                        current.aiRefineEnabled &&
                        current.aiProviderMode == AiProviderMode.LOCAL_ONLY
                    ) {
                        translationPipeline.warmUpLocalAiIfNeeded()
                    }
                }
        }

        // Đồng bộ thể loại phim cho Live Translate khi đang chạy
        serviceScope.launch {
            SettingsRepository.settings
                .map { it.movieGenreCode }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    if (_activeMode.value == TranslationMode.LIVE_TRANSLATE) {
                        liveTranslateClient?.restartSessionForConfigChange()
                    }
                }
        }

        // Tự thử kết nối lại Live Translate & reset cooldown Gemini khi người dùng đổi/thêm API Key
        serviceScope.launch {
            SettingsRepository.settings
                .map { it.effectiveGeminiApiKeys }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    translationPipeline.resetAiSession()
                    if (_activeMode.value == TranslationMode.LIVE_TRANSLATE) {
                        liveTranslateClient?.retryIfInError()
                    }
                }
        }

        // Đồng bộ kiểu hiển thị Live Caption (Đặt dưới/trên vs Full Cover) ngay lập tức
        serviceScope.launch {
            SettingsRepository.settings
                .map { it.liveCaptionDisplayStyle }
                .distinctUntilChanged()
                .drop(1)
                .collect {
                    withContext(Dispatchers.Main) {
                        overlayController.reapplyLiveCaptionLayout()
                    }
                }
        }

        // Luồng STT (AUDIO mode) -> đi qua cổng hợp nhất TranslationPipeline.submitInput
        serviceScope.launch {
            sttManager.sttState.collect { state ->
                if (_activeMode.value == TranslationMode.AUDIO) {
                    when (state) {
                        is SttResult.Partial -> translationPipeline.submitInput(TranslationInput.AudioDraft(state.text))
                        is SttResult.Final -> translationPipeline.submitInput(TranslationInput.AudioFinal(state.text))
                        is SttResult.Error -> translationPipeline.updateDirectSubtitle("⚠️ Lỗi STT: ${state.msg}")
                        SttResult.Idle -> {}
                    }
                }
            }
        }

        // Luồng Live Caption (AccessibilityService -> Bridge) -> đi qua cổng hợp nhất TranslationPipeline.submitInputSuspend
        serviceScope.launch {
            while (coroutineContext[Job]?.isActive == true) {
                try {
                    LiveCaptionBridge.captionFlow.collect { captionData ->
                        try {
                            if (_activeMode.value == TranslationMode.LIVE_CAPTION) {
                                translationPipeline.submitInputSuspend(TranslationInput.LiveCaption(captionData))
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            Log.e(TAG, "Lỗi xử lý caption item: ${e.message}", e)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Log.e(TAG, "Lỗi vòng lặp captionFlow: ${e.message}", e)
                    delay(500L)
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlayController.onConfigurationChanged()

        if (_activeMode.value == TranslationMode.OCR && screenCaptureManager != null) {
            val (widthPixels, heightPixels) = screenDimensions()
            val densityDpi = resources.configuration.densityDpi
            val currentMetrics = Triple(widthPixels, heightPixels, densityDpi)
            if (currentMetrics != lastOcrDisplayMetrics) {
                lastOcrDisplayMetrics = currentMetrics
                screenCaptureManager?.setPaused(true)
                screenCaptureManager?.updateDisplayMetrics(widthPixels, heightPixels, densityDpi)
                overlayController.setOcrPaused(true)
                openOcrSelectorAndCapture()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESNAP_LIVE_CAPTION -> {
                overlayController.unpinLiveCaption()
                return if (_activeMode.value == TranslationMode.LIVE_CAPTION) START_STICKY else START_NOT_STICKY
            }
            ACTION_TOGGLE_TOUCH_LOCK -> {
                overlayController.toggleTouchLocked()
                return if (_activeMode.value == TranslationMode.LIVE_CAPTION) START_STICKY else START_NOT_STICKY
            }
        }

        pendingStopJob?.cancel()
        pendingStopJob = null

        val mode = intent?.getStringExtra("mode")?.let { TranslationMode.fromCode(it) }
            ?: SettingsRepository.settings.value.translationMode
        val language = intent?.getStringExtra("source_language")?.let { SourceLanguage.fromCode(it) }
            ?: intent?.getStringExtra("selected_model")?.let { SourceLanguage.fromVoskModel(it) }
            ?: SettingsRepository.settings.value.sourceLanguage

        _activeMode.value = mode
        if (SettingsRepository.settings.value.translationMode != mode) {
            SettingsRepository.update { it.copy(lastMode = mode.code) }
        }
        LiveCaptionBridge.isActive = mode == TranslationMode.LIVE_CAPTION
        translationPipeline.setSourceLanguage(language)

        if (mode == TranslationMode.LIVE_CAPTION) {
            startForegroundSpecialUse()
            stopMediaProjectionResources()
            overlayController.resetLiveCaptionPin()
            overlayController.setTouchLocked(false)
            updateNotification()

            val autoStart = LiveCaptionSystemController.onStartLiveCaptionSession(this)
            if (autoStart.hasWriteSecurePermission) {
                managedLiveCaptionSystemSession = true
            }

            val latest = LiveCaptionBridge.lastCaptionData
            if (latest != null && latest.isVisible && latest.text.isNotBlank() && latest.bounds.width() > 0) {
                overlayController.updateLiveCaptionPosition(latest.bounds)
                serviceScope.launch {
                    translationPipeline.submitInputSuspend(
                        TranslationInput.LiveCaption(latest, skipDebounce = true)
                    )
                }
            } else {
                overlayController.resetOverlayToBottomDefault()
                translationPipeline.updateDirectSubtitle("🟢 Live Caption: Đang chờ âm thanh / phụ đề...")
                LiveCaptionAccessibilityService.requestSnapshot()
                if (autoStart.hasWriteSecurePermission) {
                    // Đợi hệ thống bind LiveCaptionAccessibilityService (~300-600ms) rồi quét lại cửa sổ
                    serviceScope.launch {
                        delay(600L)
                        if (_activeMode.value == TranslationMode.LIVE_CAPTION) {
                            LiveCaptionAccessibilityService.requestSnapshot()
                        }
                    }
                }
            }
            return START_STICKY
        }

        // AUDIO hoặc OCR
        if (managedLiveCaptionSystemSession) {
            managedLiveCaptionSystemSession = false
            LiveCaptionSystemController.onStopLiveCaptionSession(this)
        }
        liveCaptionCoordinator.cancelActiveJobs()
        LiveCaptionBridge.clear()
        LiveCaptionAccessibilityService.resetState()
        overlayController.resetLiveCaptionPin()
        overlayController.setTouchLocked(false)
        overlayController.resetOverlayToBottomDefault()
        overlayController.ensureAttached()
        updateNotification()

        val resultCode = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = intent?.parcelable("data")

        if (resultCode != Activity.RESULT_OK || data == null) {
            Log.e(TAG, "MediaProjection missing or cancelled; stopping service")
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundForMediaProjection()
        stopMediaProjectionResources()

        val mpManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val acquiredProjection = try {
            mpManager.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to acquire MediaProjection", e)
            null
        }
        if (acquiredProjection == null) {
            stopWithNotice("⚠️ Không thể khởi tạo MediaProjection")
            return START_NOT_STICKY
        }
        mediaProjection = acquiredProjection

        when (mode) {
            TranslationMode.AUDIO -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    registerAudioProjectionCallback(acquiredProjection)
                    reloadAudioModelForLanguage(language)
                } else {
                    stopWithNotice("⚠️ Thu âm nội bộ yêu cầu Android 10+")
                }
            }
            TranslationMode.LIVE_TRANSLATE -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    stopWithNotice("⚠️ Live Translate thu âm nội bộ yêu cầu Android 10+")
                } else if (SettingsRepository.settings.value.effectiveGeminiApiKeys.isEmpty()) {
                    stopWithNotice("⚠️ Chưa có Gemini API Key cho Live Translate")
                } else {
                    registerAudioProjectionCallback(acquiredProjection)
                    startLiveTranslateSession()
                }
            }
            TranslationMode.OCR -> {
                ocrManager = OcrManager(language)
                val (widthPixels, heightPixels) = screenDimensions()
                val densityDpi = resources.configuration.densityDpi
                lastOcrDisplayMetrics = Triple(widthPixels, heightPixels, densityDpi)

                screenCaptureManager = ScreenCaptureManager(
                    mediaProjection = acquiredProjection,
                    initialWidth = widthPixels,
                    initialHeight = heightPixels,
                    initialDensityDpi = densityDpi,
                    onProjectionStopped = {
                        stopWithNotice("⚠️ Quyền chia sẻ màn hình đã bị dừng")
                    }
                )
                overlayController.setOcrPaused(false)
                openOcrSelectorAndCapture()
            }
            TranslationMode.LIVE_CAPTION -> Unit
        }

        return START_NOT_STICKY
    }

    private fun registerAudioProjectionCallback(projection: MediaProjection) {
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                super.onStop()
                val curMode = _activeMode.value
                if (curMode == TranslationMode.AUDIO || curMode == TranslationMode.LIVE_TRANSLATE) {
                    stopWithNotice("⚠️ Quyền chia sẻ âm thanh đã bị dừng")
                }
            }
        }
        audioProjectionCallback = cb
        try {
            projection.registerCallback(cb, mainHandler)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register audio MediaProjection callback: ${e.message}")
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun reloadAudioModelForLanguage(language: SourceLanguage) {
        stopAudioCapture()
        translationPipeline.updateDirectSubtitle("⏳ Đang nạp model giọng nói (${language.displayName})...")
        sttManager.initModel(language.voskModelDir) {
            if (_activeMode.value == TranslationMode.AUDIO && mediaProjection != null) {
                translationPipeline.updateDirectSubtitle("🎙️ Đang lắng nghe (${language.displayName})...")
                startAudioCapture()
            }
        }
    }

    private fun screenDimensions(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = resources.displayMetrics
            metrics.widthPixels to metrics.heightPixels
        }
    }

    private fun openOcrSelectorAndCapture() {
        screenCaptureManager?.setPaused(true)
        overlayController.showOcrSelector { selectedRect ->
            activeOcrRect = selectedRect
            ocrManager?.resetLastText()
            overlayController.setOcrPaused(false)
            screenCaptureManager?.startCapturing(
                cropRectProvider = { activeOcrRect },
                canAcceptFrame = { ocrManager?.isBusy() == false },
                onCroppedFrameAvailable = { croppedBitmap ->
                    ocrManager?.processCroppedBitmap(
                        cropped = croppedBitmap,
                        onBlank = { translationPipeline.submitInput(TranslationInput.OcrBlank) },
                        onResult = { text -> translationPipeline.submitInput(TranslationInput.OcrText(text)) }
                    )
                }
            )
            screenCaptureManager?.setPaused(false)
        }
    }

    private fun reopenOcrRegionSelector() {
        if (_activeMode.value != TranslationMode.OCR || screenCaptureManager == null) return
        openOcrSelectorAndCapture()
    }

    private fun toggleOcrPause() {
        if (_activeMode.value != TranslationMode.OCR) return
        val nextPaused = !overlayController.isOcrPaused.value
        overlayController.setOcrPaused(nextPaused)
        screenCaptureManager?.setPaused(nextPaused)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun startAudioCapture() {
        val mp = mediaProjection ?: return
        stopAudioCapture()
        val config = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        audioManager = AudioCaptureManager(config)
        audioManager?.startCapturing(
            scope = serviceScope,
            onError = { errorMsg -> stopWithNotice("⚠️ $errorMsg") }
        ) { buffer, size ->
            sttManager.processAudio(buffer, size)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun startLiveTranslateSession() {
        val mp = mediaProjection ?: return
        stopAudioCapture()
        stopLiveTranslateClient()
        translationPipeline.clearSubtitleAndHistory()
        serviceScope.launch {
            translationPipeline.unloadLocalAi()
        }

        var createdClient: GeminiLiveTranslateClient? = null
        val client = GeminiLiveTranslateClient(
            scope = serviceScope,
            onSubtitleUpdate = { state, reason ->
                if (_activeMode.value == TranslationMode.LIVE_TRANSLATE && liveTranslateClient === createdClient) {
                    translationPipeline.emitExternalSubtitle(state, reason)
                }
            }
        )
        createdClient = client
        liveTranslateClient = client
        liveTranslateStateJob = serviceScope.launch {
            client.connectionState.collect { st ->
                _liveTranslateState.value = st
            }
        }
        client.start()

        val config = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        audioManager = AudioCaptureManager(config)
        audioManager?.startCapturing(
            scope = serviceScope,
            onError = { errorMsg -> stopWithNotice("⚠️ $errorMsg") }
        ) { buffer, size ->
            client.onAudioChunk(buffer, size)
        }
    }

    private fun stopLiveTranslateClient() {
        liveTranslateStateJob?.cancel()
        liveTranslateStateJob = null
        liveTranslateClient?.close()
        liveTranslateClient = null
        _liveTranslateState.value = LiveTranslateConnectionState.Idle
    }

    private fun stopAudioCapture() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            audioManager?.stopCapturing()
        }
        audioManager = null
    }

    private fun stopMediaProjectionResources() {
        stopAudioCapture()
        stopLiveTranslateClient()
        sttManager.stop()
        screenCaptureManager?.stopCapturing()
        screenCaptureManager = null
        ocrManager?.close()
        ocrManager = null
        activeOcrRect = null
        lastOcrDisplayMetrics = null
        audioProjectionCallback?.let { cb ->
            try {
                mediaProjection?.unregisterCallback(cb)
            } catch (_: Exception) {}
        }
        audioProjectionCallback = null
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {}
        mediaProjection = null
        overlayController.removeSelectorViewSafely()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        val isSeverePressure = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        if (isSeverePressure && SettingsRepository.settings.value.aiProviderMode == AiProviderMode.AUTO) {
            Log.i(TAG, "Memory pressure (level=$level) -> giải phóng AI Local dự phòng để tránh bị kill service")
            serviceScope.launch {
                translationPipeline.unloadLocalAi()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        _isRunning.value = false
        LiveCaptionBridge.isActive = false
        if (managedLiveCaptionSystemSession) {
            managedLiveCaptionSystemSession = false
            LiveCaptionSystemController.onStopLiveCaptionSession(this)
        }
        pendingStopJob?.cancel()
        liveCaptionCoordinator.cancelActiveJobs()
        LiveCaptionBridge.clear()
        LiveCaptionAccessibilityService.resetState()
        stopMediaProjectionResources()
        serviceJob.cancel()
        translationPipeline.close()
        overlayController.destroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

@Suppress("DEPRECATION")
inline fun <reified T : Parcelable> Intent.parcelable(key: String): T? =
    when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> getParcelableExtra(key, T::class.java)
        else -> getParcelableExtra(key) as? T
    }
