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
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationManagerCompat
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

        private val _isTouchLocked = MutableStateFlow(false)
        val isTouchLocked: StateFlow<Boolean> = _isTouchLocked.asStateFlow()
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
    private var liveCaptionCollectorJob: Job? = null
    private var liveCaptionSession: LiveCaptionSystemController.Session? = null
    private var hasStartedMode = false

    @Volatile
    private var isServiceDestroyed = false

    @Volatile
    private var isStoppingWithNotice = false

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)

    private fun currentNotificationLanguage(): SourceLanguage =
        if (this::translationPipeline.isInitialized) {
            translationPipeline.currentSourceLanguage
        } else {
            SettingsRepository.settings.value.sourceLanguage
        }

    private fun updateNotification() {
        notificationHelper.notify(
            mode = _activeMode.value,
            isLiveCaptionPinned = overlayController.isLiveCaptionPinned.value,
            isTouchLocked = overlayController.isTouchLocked.value,
            sourceLanguage = currentNotificationLanguage()
        )
    }

    private fun handleOverlayControlStateChanged() {
        val wasLocked = _isTouchLocked.value
        val nowLocked = overlayController.isTouchLocked.value
        _isTouchLocked.value = nowLocked
        updateNotification()
        if (!wasLocked && nowLocked && !NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            try {
                Toast.makeText(
                    this,
                    "Đã khóa chạm. Mở ứng dụng AI Translator để mở khóa.",
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Exception) {}
        }
    }

    private fun startForegroundSpecialUse(): Boolean {
        val notification = notificationHelper.build(
            mode = _activeMode.value,
            isLiveCaptionPinned = if (this::overlayController.isInitialized) overlayController.isLiveCaptionPinned.value else false,
            isTouchLocked = if (this::overlayController.isInitialized) overlayController.isTouchLocked.value else false,
            sourceLanguage = currentNotificationLanguage()
        )
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    OverlayNotificationHelper.NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(OverlayNotificationHelper.NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start foreground service (specialUse): ${e.message}", e)
            false
        }
    }

    private fun startForegroundForMediaProjection(): Boolean {
        val notification = notificationHelper.build(
            mode = _activeMode.value,
            isLiveCaptionPinned = if (this::overlayController.isInitialized) overlayController.isLiveCaptionPinned.value else false,
            isTouchLocked = if (this::overlayController.isInitialized) overlayController.isTouchLocked.value else false,
            sourceLanguage = currentNotificationLanguage()
        )
        return try {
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
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start foreground service (mediaProjection): ${e.message}", e)
            false
        }
    }

    private fun stopWithNotice(message: String) {
        isStoppingWithNotice = true
        mainHandler.post {
            if (isServiceDestroyed) return@post
            stopMediaProjectionResources()
            translationPipeline.updateDirectSubtitle(message)
            pendingStopJob?.cancel()
            pendingStopJob = serviceScope.launch(Dispatchers.Main) {
                delay(ERROR_STOP_DELAY_MS)
                if (!isServiceDestroyed) {
                    stopSelf()
                }
            }
        }
    }

    private fun startLiveCaptionCollector(skipDebounceFirst: Boolean): Job {
        var skipFirst = skipDebounceFirst
        return serviceScope.launch {
            while (coroutineContext[Job]?.isActive == true) {
                try {
                    LiveCaptionBridge.captionFlow.collect { captionData ->
                        try {
                            if (_activeMode.value == TranslationMode.LIVE_CAPTION && !isStoppingWithNotice) {
                                val skipDebounce = skipFirst
                                skipFirst = false
                                translationPipeline.submitInputSuspend(
                                    TranslationInput.LiveCaption(captionData, skipDebounce = skipDebounce)
                                )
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

    override fun onCreate() {
        super.onCreate()
        isServiceDestroyed = false
        isStoppingWithNotice = false
        SettingsRepository.init(applicationContext)
        _activeMode.value = SettingsRepository.settings.value.translationMode
        _isTouchLocked.value = false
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
            onOverlayControlStateChanged = { handleOverlayControlStateChanged() },
            onReopenOcrSelector = { reopenOcrRegionSelector() },
            onToggleOcrPause = { toggleOcrPause() }
        )

        liveCaptionCoordinator = LiveCaptionCoordinator(
            scope = serviceScope,
            translationPipeline = translationPipeline,
            isLiveCaptionActive = { _activeMode.value == TranslationMode.LIVE_CAPTION && !isStoppingWithNotice },
            onUpdateOverlayBounds = { bounds ->
                withContext(Dispatchers.Main) {
                    overlayController.updateLiveCaptionPosition(bounds)
                }
            }
        )

        overlayController.initMainOverlay()

        // Chỉ đồng bộ nóng kiểu hiển thị Live Caption (thuần UI overlay).
        // Cấu hình lõi (ngôn ngữ, AI, model, chế độ) được khóa khi đang dịch để tránh race condition.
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
                if (!isStoppingWithNotice && _activeMode.value == TranslationMode.AUDIO) {
                    when (state) {
                        is SttResult.Partial -> translationPipeline.submitInput(TranslationInput.AudioDraft(state.text))
                        is SttResult.Final -> translationPipeline.submitInput(TranslationInput.AudioFinal(state.text))
                        is SttResult.Error -> translationPipeline.updateDirectSubtitle("⚠️ Lỗi STT: ${state.msg}")
                        SttResult.Idle -> {}
                    }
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
                if (!hasStartedMode) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                overlayController.unpinLiveCaption()
                return if (_activeMode.value == TranslationMode.LIVE_CAPTION) START_STICKY else START_NOT_STICKY
            }
            ACTION_TOGGLE_TOUCH_LOCK -> {
                if (!hasStartedMode) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                overlayController.toggleTouchLocked()
                return if (_activeMode.value == TranslationMode.LIVE_CAPTION) START_STICKY else START_NOT_STICKY
            }
        }

        pendingStopJob?.cancel()
        pendingStopJob = null
        isStoppingWithNotice = false

        val mode = intent?.getStringExtra("mode")?.let { TranslationMode.fromCode(it) }
            ?: SettingsRepository.settings.value.translationMode
        val language = intent?.getStringExtra("source_language")?.let { SourceLanguage.fromCode(it) }
            ?: intent?.getStringExtra("selected_model")?.let { SourceLanguage.fromVoskModel(it) }
            ?: SettingsRepository.settings.value.sourceLanguage

        _activeMode.value = mode
        if (SettingsRepository.settings.value.translationMode != mode) {
            SettingsRepository.update { it.copy(lastMode = mode.code) }
        }
        if (language != translationPipeline.currentSourceLanguage) {
            liveCaptionCoordinator.clearLanguageState(resetPipeline = false)
            translationPipeline.setSourceLanguage(language)
        }

        if (mode == TranslationMode.LIVE_CAPTION) {
            liveCaptionCollectorJob?.cancel()
            liveCaptionCollectorJob = null
            LiveCaptionBridge.isActive = false
            startForegroundSpecialUse()
            stopMediaProjectionResources()
            liveCaptionCoordinator.cancelActiveJobs()
            translationPipeline.resetInputSession()
            overlayController.resetLiveCaptionPin()
            overlayController.setTouchLocked(false)
            overlayController.ensureAttached()
            updateNotification()

            if (liveCaptionSession == null) {
                liveCaptionSession = LiveCaptionSystemController.startSession(this)
            }

            val activeLatest = LiveCaptionBridge.lastCaptionData
                ?.takeIf { it.isVisible && it.text.isNotBlank() }
            val hasValidBounds = activeLatest != null &&
                activeLatest.bounds.width() > 0 &&
                activeLatest.bounds.height() > 0

            if (activeLatest != null) {
                if (hasValidBounds) {
                    overlayController.updateLiveCaptionPosition(activeLatest.bounds)
                } else {
                    overlayController.resetOverlayToBottomDefault()
                }
            } else {
                LiveCaptionBridge.clear()
                overlayController.resetOverlayToBottomDefault()
                translationPipeline.updateDirectSubtitle("🟢 Live Caption: Đang chờ âm thanh / phụ đề...")
            }

            LiveCaptionBridge.isActive = true
            liveCaptionCollectorJob = startLiveCaptionCollector(skipDebounceFirst = activeLatest != null)

            if (activeLatest == null || !hasValidBounds) {
                LiveCaptionAccessibilityService.requestSnapshot()
                if (liveCaptionSession != null) {
                    // Đợi hệ thống bind LiveCaptionAccessibilityService (~300-600ms) rồi quét lại cửa sổ
                    serviceScope.launch {
                        delay(600L)
                        if (!isServiceDestroyed && _activeMode.value == TranslationMode.LIVE_CAPTION) {
                            LiveCaptionAccessibilityService.requestSnapshot()
                        }
                    }
                }
            }
            hasStartedMode = true
            return START_STICKY
        }

        // AUDIO, LIVE_TRANSLATE hoặc OCR
        liveCaptionCollectorJob?.cancel()
        liveCaptionCollectorJob = null
        LiveCaptionBridge.isActive = false
        if (liveCaptionSession != null) {
            liveCaptionSession?.stop()
            liveCaptionSession = null
        } else {
            LiveCaptionSystemController.restorePendingSessionIfAny(this)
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

        if (!startForegroundForMediaProjection()) {
            stopWithNotice("⚠️ Không thể khởi chạy quyền chia sẻ màn hình/âm thanh")
            return START_NOT_STICKY
        }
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
                    hasStartedMode = true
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
                    hasStartedMode = true
                    registerAudioProjectionCallback(acquiredProjection)
                    startLiveTranslateSession()
                }
            }
            TranslationMode.OCR -> {
                hasStartedMode = true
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
        overlayController.setOcrPaused(true)
        overlayController.showOcrSelector { selectedRect ->
            val manager = ocrManager ?: return@showOcrSelector
            val region = manager.beginRegion()
            translationPipeline.resetInputSession()
            activeOcrRect = selectedRect
            overlayController.setOcrPaused(false)
            screenCaptureManager?.startCapturing(
                cropRectProvider = { activeOcrRect },
                canAcceptFrame = { !manager.isBusy() },
                onCroppedFrameAvailable = { croppedBitmap ->
                    manager.processCroppedBitmap(
                        cropped = croppedBitmap,
                        region = region,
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
        if (overlayController.isOcrSelectorOpen || activeOcrRect == null) return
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
                if (!isStoppingWithNotice && _activeMode.value == TranslationMode.LIVE_TRANSLATE && liveTranslateClient === createdClient) {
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
        sttManager.stop(emitFinal = false)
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
        isServiceDestroyed = true
        hasStartedMode = false
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
        _isRunning.value = false
        _isTouchLocked.value = false
        liveCaptionCollectorJob?.cancel()
        liveCaptionCollectorJob = null
        LiveCaptionBridge.isActive = false
        liveCaptionSession?.stop()
        liveCaptionSession = null
        pendingStopJob?.cancel()
        liveCaptionCoordinator.cancelActiveJobs()
        LiveCaptionBridge.clear()
        LiveCaptionAccessibilityService.resetState()
        stopMediaProjectionResources()
        if (this::sttManager.isInitialized) sttManager.close()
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
