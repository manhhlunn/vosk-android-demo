# Design: Minimal ML Kit GenAI WebView Movie Subtitle Feature

**Date:** 2026-12-23
**Status:** Ready for User Approval

## 1. Intent & Why

The app (`com.example.aitranslator`) currently translates live audio using an offline 2020 Kaldi Vosk model (`assets/model-en`) inside a floating overlay service (`SubtitleOverlayService`) plus a 3-tier translation pipeline (`mlkit-translate` -> Google HTTP -> Cloud Gemini API).

The user wants to evaluate on-device **ML Kit GenAI Speech Recognition** (`com.google.mlkit:genai-speech-recognition`) paired with **Gemini Nano 4** (`com.google.mlkit:genai-prompt`) on a **Samsung Galaxy S25 Ultra** (Snapdragon 8 Elite `SM8750`, Android 15+, Gemini Nano 4) while watching English web movies, to directly verify how well on-device GenAI speech recognition and Vietnamese movie-dialogue translation perform compared to the existing Vosk setup.

Because Android AICore blocks ML Kit GenAI calls from background contexts—including a Foreground Service while another browser app like Chrome is in the foreground (`GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED`)—this feature must run inside an in-app **Foreground `WebView` movie screen** (`GenAiWebMovieActivity`) rather than the existing floating overlay service.

## 2. Goals, Non-Goals, and Anti-Goals

### Goals
- Add a dedicated, minimalist **GenAI WebView Movie** screen (`GenAiWebMovieActivity`) launched from `TranslateTab.kt` without altering the existing 4-tab navigation or 3 overlay `TranslationMode`s (`AUDIO`, `OCR`, `LIVE_CAPTION`).
- Provide usable movie-watching browser basics inside the Activity: **HTTPS-only** URL bar (auto-normalizing `https://`, rejecting plain `http://` with an explicit hint, persisting last visited HTTPS URL), Back/Forward/Reload controls, page load progress, HTML5 media playback, and full-screen video (`WebChromeClient.onShowCustomView` / `onHideCustomView`) with immersive system bars hidden and Vietnamese subtitles rendered directly over the full-screen video.
- Capture clean internal audio exclusively from the app's own `WebView` using Android `AudioPlaybackCapture` (`MediaProjection` + existing `AudioCaptureManager` at 16 kHz, 16-bit Mono PCM, filtered to `Process.myUid()`), so headphones work and room noise is excluded.
- Run a **pure on-device ML Kit GenAI pipeline** in Foreground:
  1. **STT**: `com.google.mlkit:genai-speech-recognition:1.0.0-beta1` (`Locale.US`), prioritizing `SpeechRecognizerOptions.Mode.MODE_ADVANCED` and automatically falling back to `SpeechRecognizerOptions.Mode.MODE_BASIC` **with an explicit disclosure banner** only if `MODE_ADVANCED` is `UNAVAILABLE` or hits persistent AICore `BUSY` contention with Gemini Nano 4, fed live PCM chunks over `ParcelFileDescriptor.createPipe()` + `AudioSource.fromPfd(readFd, AudioSource.Mode.STREAMING)`.
  2. **Translation**: `com.google.mlkit:genai-prompt:1.0.0` (`Generation.getClient()`, Gemini Nano 4) translating each finalized English utterance into natural Vietnamese movie dialogue using the user's existing `MovieGenre`, `movieContextNote`, and a rolling window of recent `(EN -> VI)` pairs.
- Reuse existing subtitle styling from `SettingsRepository` and `OutlinedSubtitleText` from `OverlayUiComponents.kt` (`textSize`, `bgOpacity`, `originalColor`, `draftColor`, `finalColor`, `showOriginalText`, `maxSubtitleLines`, `centerSubtitleText`, `textOutlineEnabled`, `movieMode` silence auto-clear).
- Handle real-world AICore constraints cleanly: model status/download feedback, `warmup()`, `BUSY` retry with `retryDelay`/backoff, `PER_APP_BATTERY_USE_QUOTA_EXCEEDED` pause with actionable notice, `RESPONSE_GENERATION_ERROR` / `RESPONSE_PROCESSING_ERROR` (movie profanity/safety block) graceful skip, `BACKGROUND_USE_BLOCKED` automatic pause on Activity `onStop()`, and silent-gap STT stream auto-restart.
- Provide comprehensive JVM unit tests for pure logic (PCM byte encoding, URL normalization, prompt/context construction, output cleaning, backpressure coalescing, AICore error classification).

### Non-Goals
- No hot-switch to Vosk inside `GenAiWebMovieActivity` and no benchmark/latency HUD (user selected Approach 2: minimalist pure ML Kit GenAI WebView).
- No `mlkit-translate` or Cloud Gemini API fallback inside the GenAI WebView pipeline, so evaluation reflects pure ML Kit GenAI Speech + Gemini Nano 4 output.
- No `genai-speech-translation` (currently Alpha, requires TTS beta APK and unverified `vi-VN` target support).
- No changes to `TranslationMode`, `SubtitleOverlayService`, `PermissionStatus`, `PermissionsTab`, or the existing 4 bottom tabs.
- No multi-tab browser, bookmarks, download manager, or ad-blocker.
- No DRM bypass (Widevine L1 sites such as Netflix block `AudioPlaybackCapture` at the Android OS level).
- No cleartext `http://` or mixed-content streaming support (app remains strictly HTTPS-only).

### Anti-Goals
- Breaking or altering existing `AUDIO`, `OCR`, or `LIVE_CAPTION` behavior or existing unit tests.
- Requiring `SYSTEM_ALERT_WINDOW` or Accessibility permission to use the GenAI WebView feature.
- Calling ML Kit GenAI APIs while the Activity is stopped/backgrounded, or leaking `SpeechRecognizer`, `GenerativeModel`, `AudioSource`, `ParcelFileDescriptor`, `MediaProjection`, or `WebView` resources.
- Allowing an unbounded Gemini Nano translation queue to lag tens of seconds behind rapid dialogue.
- Reloading/destroying the `WebView` video when rotating the phone between portrait and landscape.

## 3. Constraints

- **Build stack**: AGP `9.3.2`, Kotlin `2.4.10` (`extraWarnings = true` — all new Kotlin code must compile without warnings), Compose BOM `2026.08.00`, Material 3, `compileSdk = 37`, `targetSdk = 37`, Gradle Configuration Cache enabled (`org.gradle.configuration-cache=true`).
- **Minimum SDK bump**: `minSdk` in `app/build.gradle.kts` must increase from `24` to `26` (required by `com.google.mlkit:genai-speech-recognition` and `com.google.mlkit:genai-prompt`).
- **New dependencies** (added via `gradle/libs.versions.toml` and `app/build.gradle.kts`):
  - `com.google.mlkit:genai-speech-recognition:1.0.0-beta1`
  - `com.google.mlkit:genai-prompt:1.0.0`
- **Android 14+ MediaProjection rule**: Acquiring `MediaProjection` requires an active Foreground Service with `android:foregroundServiceType="mediaProjection"` before calling `MediaProjectionManager.getMediaProjection()`.
- **Manifest audio capture flag**: `<application>` must declare `android:allowAudioPlaybackCapture="true"` so the app can capture audio played by its own `WebView`. No cleartext traffic exemption (`usesCleartextTraffic` / custom cleartext `network_security_config`) is added; the app remains strictly HTTPS-only under `targetSdk = 37`.
- **Target device prerequisites (Galaxy S25 Ultra)**: Locked bootloader, up-to-date Android AICore (`com.google.android.aicore`) and Speech Recognition & Synthesis (`com.google.android.tts`), and optional *Bypass quota limits* in *AICore Developer Preview* for uninterrupted 2-hour movie sessions.
- **ML Kit GenAI Terms of Service**: Governed by ML Kit GenAI Additional Terms of Service (18+ users, developer responsible for client safety, beta APIs have no SLA).
- **Existing uncommitted workspace state**: `D:/vosk-android-demo` currently contains uncommitted changes from the 4-tab refactor (`2026-12-22`). All unrelated changes must be preserved untouched.

## 4. Approaches Considered & Selected

| Option | Summary | Trade-off | Decision |
|---|---|---|---|
| **Approach 1**: Standalone `GenAiWebMovieActivity` + GenAI/Vosk hot-switch & latency HUD | Separate WebView Activity with built-in toggle to switch between ML Kit GenAI and Vosk on the same scene plus model/latency diagnostic HUD | Best for structured A/B telemetry, but adds extra controls and wiring | Not selected |
| **Approach 2**: Minimal standalone `GenAiWebMovieActivity` (pure ML Kit GenAI) | Separate WebView Activity launched from `TranslateTab.kt` running only `AudioPlaybackCapture` -> ML Kit GenAI Speech Recognition (`MODE_ADVANCED`) -> Gemini Nano 4 (`genai-prompt`), completely isolated from `SubtitleOverlayService` | Cleanest, smallest surface area; zero changes to overlay modes/permissions; user compares against Vosk by running the existing `AUDIO` mode when desired | **Selected** |
| **Approach 3**: 4th `TranslationMode.WEB_GENAI` in `TranslateTab` | Add `WEB_GENAI` alongside `Audio / OCR / Live Caption` | Forces ripple edits across `PermissionStatus`, `PermissionsTab`, `OverlayNotificationHelper`, and `SubtitleOverlayService`, crowds the 3-button mode row, and conflates non-overlay WebView with overlay permissions | Rejected |

## 5. Detailed Design

All new feature code lives in a dedicated package `com.example.aitranslator.genaiweb` to keep coupling minimal.

### 5.1 Entry Point & Mutual Exclusion
- **`TranslateTab.kt` & `MainScreen.kt` & `MainActivity.kt`**:
  - Add a compact Material 3 card below the existing cards on `TranslateTab.kt`:
    - Title: `"Xem phim WebView (ML Kit GenAI)"`
    - Subtitle: `"Nhận diện giọng nói & dịch phim tiếng Anh trực tiếp bằng Gemini Nano 4 ngay trong app"`
    - Button: `"Mở trình duyệt phim"` -> starts `GenAiWebMovieActivity`.
  - Keep `AppTab`, `TranslationMode`, `PermissionStatus`, and `SubtitleOverlayService` untouched.
  - When the user activates GenAI subtitles inside `GenAiWebMovieActivity`, if `SubtitleOverlayService.isRunning.value == true`, send `SubtitleOverlayService.ACTION_STOP` before requesting/starting `MediaProjection` so two `MediaProjection` / audio sessions never collide.

### 5.2 Manifest, Activity Configuration, and Permissions
- **`AndroidManifest.xml`**:
  - Add `android:allowAudioPlaybackCapture="true"` on `<application>`.
  - Register `GenAiWebMovieActivity`:
    - `android:exported="false"`
    - `android:hardwareAccelerated="true"`
    - `android:configChanges="orientation|screenSize|keyboardHidden|smallestScreenSize|screenLayout"` (prevents `WebView` reload and preserves active video playback + GenAI handles across portrait/landscape rotation).
    - `android:windowSoftInputMode="adjustResize"`
  - Register `WebAudioCaptureService`:
    - `android:exported="false"`
    - `android:foregroundServiceType="mediaProjection"`
- **Runtime Permissions inside `GenAiWebMovieActivity`** (requested only when the user taps **"Bật phụ đề"**):
  1. `RECORD_AUDIO` (required by `AudioRecord` / `AudioPlaybackCapture`).
  2. `POST_NOTIFICATIONS` on Android 13+ (for the MediaProjection FGS notification; if denied, still allow starting capture if the OS permits, or display a brief hint—do not block unnecessarily on Android < 13).
  3. `MediaProjectionManager.createScreenCaptureIntent()` consent dialog -> passes `resultCode` + `data` to `WebAudioCaptureService`.
  - **No** `SYSTEM_ALERT_WINDOW` or Accessibility permission is required.

### 5.3 Internal Audio Capture (`WebAudioCaptureService.kt` + `WebAudioBridge.kt`)
- **`WebAudioBridge`** (process-local object):
  - Holds a `MutableSharedFlow<ByteArray>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)` for 16-bit little-endian Mono 16 kHz PCM chunks (3,200 bytes = 100ms per chunk), plus `isCapturing: StateFlow<Boolean>` and an error/stopped event channel (`MutableSharedFlow<String>`).
- **`WebAudioCaptureService`**:
  - Minimal `Service` dedicated strictly to holding `ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` and running the existing `AudioCaptureManager`.
  - Notification uses a dedicated low-importance channel (`"genai_web_audio"`, notification ID `2` so it never collides with `OverlayNotificationHelper.NOTIFICATION_ID = 1`) with a single `"Dừng"` action (`ACTION_STOP`).
  - Builds `AudioPlaybackCaptureConfiguration.Builder(mediaProjection)`:
    - `addMatchingUsage(AudioAttributes.USAGE_MEDIA)`
    - `addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)`
    - `addMatchingUid(Process.myUid())` so only audio from this app's `WebView` is captured (prevents system sounds or other background apps from polluting movie dialogue).
  - Converts each `ShortArray` callback from `AudioCaptureManager` into a little-endian `ByteArray` via pure helper `PcmCodec.shortsToLittleEndianBytes(buffer, size)` and emits via `WebAudioBridge.tryEmitPcm(bytes)`.
  - Registers `MediaProjection.Callback.onStop()` to cleanly stop capture and notify `WebAudioBridge` if the user revokes screen/audio sharing from the status bar.

### 5.4 Pure ML Kit GenAI Speech Recognition (`GenAiSpeechManager.kt`)
- Wraps `com.google.mlkit.genai.speechrecognition.SpeechRecognizer` (`Locale.US`), supporting two modes with strict preference order:
  1. Primary: `SpeechRecognizerOptions.Mode.MODE_ADVANCED` (GenAI NPU model).
  2. Fallback: `SpeechRecognizerOptions.Mode.MODE_BASIC` (traditional on-device `com.google.android.tts` model outside AICore's GenAI slot), used **only** when `MODE_ADVANCED` is `FeatureStatus.UNAVAILABLE` or hits persistent AICore `BUSY` contention with Gemini Nano 4. Whenever `MODE_BASIC` is active, the UI displays a persistent subtle disclosure banner (`"STT: Basic (dự phòng do thiết bị/AICore bận) · Dịch: Gemini Nano 4"`) so the user knows exact active mode during evaluation.
- **Preparation (`prepare`)**:
  - Creates the `MODE_ADVANCED` client and calls `checkStatus()`:
    - `FeatureStatus.AVAILABLE`: ready immediately (`ActiveSttMode.ADVANCED`).
    - `FeatureStatus.DOWNLOADABLE` / `FeatureStatus.DOWNLOADING`: collects `download()` and reports progress (`DownloadStarted`, `DownloadProgress`, `DownloadCompleted`, `DownloadFailed`).
    - `FeatureStatus.UNAVAILABLE`: closes the `MODE_ADVANCED` client, falls back to creating a `MODE_BASIC` client, runs `checkStatus()` / `download()` on it (`ActiveSttMode.BASIC_FALLBACK`), and surfaces the disclosure banner. If `MODE_BASIC` is also `UNAVAILABLE`, returns a clear Vietnamese failure message explaining device/AICore/Speech Services (`com.google.android.tts`) or unlocked-bootloader requirements.
- **Streaming audio via Pipe & Contention Recovery (`startStreaming`)**:
  - Creates an OS pipe `val (readFd, writeFd) = ParcelFileDescriptor.createPipe()`.
  - Launches a writer coroutine on `Dispatchers.IO` collecting `WebAudioBridge.pcmFlow` and writing chunks into `ParcelFileDescriptor.AutoCloseOutputStream(writeFd)` (catching `IOException`/broken pipe cleanly on stop).
  - Passes `AudioSource.fromPfd(readFd, AudioSource.Mode.STREAMING)` into `speechRecognizerRequest { audioSource = ... }` and collects `recognizer.startRecognition(request)`:
    - `SpeechRecognizerResponse.PartialTextResponse` -> forwards `response.text` as live English draft.
    - `SpeechRecognizerResponse.FinalTextResponse` -> forwards `response.text` as finalized English utterance.
    - `SpeechRecognizerResponse.ErrorResponse` -> maps `response.e` (`GenAiException.errorCode`):
      - `BUSY` *(builder/architect call — reviewable)*: **Recoverable**, never kills the session on a single transient error. Closes the failed pipe, waits `e.retryDelay` (if `> Duration.ZERO`) or exponential backoff (`800ms`, `1600ms`, `3200ms`), and reopens a fresh streaming pipe. Tracks `BUSY` timestamps in a sliding `20s` window: if `MODE_ADVANCED` hits `>= 3` `BUSY` events within `20s` (indicating sustained AICore contention with Gemini Nano 4), automatically closes the `MODE_ADVANCED` client, prepares `MODE_BASIC`, displays the disclosure banner, and resumes streaming seamlessly. If `MODE_BASIC` also exhausts retries (5 consecutive failures), stops and surfaces the error to the UI.
      - `AUDIO_BUFFER_OVERFLOW` / transient stream errors: tears down the current pipe and restarts a fresh pipe after a short backoff (500ms) while active.
      - `BACKGROUND_USE_BLOCKED`: stops streaming and notifies coordinator to pause until Activity returns to foreground.
      - `PER_APP_BATTERY_USE_QUOTA_EXCEEDED` / fatal errors: stops streaming and surfaces actionable status to UI.
    - `SpeechRecognizerResponse.CompletedResponse` -> if capture is still active (e.g., after a long silent action sequence in a movie), automatically closes the old `AudioSource`/pipe and opens a new streaming pipe session seamlessly.
  - On `stopStreaming()`: closes `writeFd`, calls `recognizer.stopRecognition()`, cancels jobs, and closes `AudioSource` in `finally`.
  - On `close()`: stops streaming and calls `recognizer.close()`.

### 5.5 Pure Gemini Nano 4 Movie Translator (`GeminiNanoTranslator.kt` + `GenAiPromptBuilder.kt`)
- Wraps `com.google.mlkit.genai.prompt.GenerativeModel` obtained via `Generation.getClient()`.
- **Preparation (`prepare`)**:
  - Calls `checkStatus()` -> downloads via `download().collect` if `DOWNLOADABLE` / `DOWNLOADING` -> calls `warmup()` to preload Gemini Nano 4 into RAM before the first movie line arrives -> reads `getBaseModelName()` (for internal debug logging only, no HUD) and checks whether system instructions are supported (Gemini Nano v3+, true on S25 Ultra's Nano 4).
- **Prompt Construction (`GenAiPromptBuilder.kt`, pure Kotlin & unit-tested)**:
  - Keeps system instructions concise (<120 words per official ML Kit Prompt API best practices) and incorporates:
    - `settings.movieGenre.promptGuidance` (Đời thường, Cổ trang, Anime, Công nghệ)
    - `settings.movieContextNote` (trimmed to 160 chars, if non-blank)
    - Strict output rules: translate ONLY the `CURRENT` English line into concise, natural Vietnamese movie subtitle (1–2 lines), consistent Vietnamese pronouns with `CONTEXT`, no quotes, no explanations, no English repetition.
  - User prompt contains up to the **last 4 finalized `(EN => VI)` pairs** as `CONTEXT:` followed by `CURRENT: "<englishLine>"`.
  - Inference parameters: `temperature = 0.2f`, `topK = 20`, `candidateCount = 1`, `maxOutputTokens = 128`.
  - Uses `generateContentStream(request)` so Vietnamese tokens stream onto the subtitle box incrementally for minimal perceived latency; if streaming throws a policy error (`RESPONSE_GENERATION_ERROR` / `RESPONSE_PROCESSING_ERROR`), discards the partial output per ML Kit docs.
- **Output Sanitization (`GenAiPromptBuilder.cleanOutput`)**:
  - Strips wrapping quotes, leading labels (`Vietnamese:`, `Dịch:`, `VI:`), and trims extra blank lines.
- **Error & Quota Handling**:
  - `GenAiException.ErrorCode.BUSY`: respects `e.retryDelay` (or 800ms / 1600ms backoff, max 2 retries), shows a brief non-intrusive status hint if retries exhaust.
  - `GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED`: enters cooldown for `e.retryDelay` (or 1 hour if `Duration.ZERO`), stops sending translation requests during cooldown, and displays a concise notice banner mentioning *Developer options → AICore Settings → Bypass quota limits* for testing long movies.
  - `GenAiException.ErrorCode.RESPONSE_GENERATION_ERROR` / `RESPONSE_PROCESSING_ERROR` / `REQUEST_PROCESSING_ERROR` (common with harsh movie dialogue): silently skips that utterance (leaving English text if enabled) and continues translating subsequent dialogue without breaking the session.
  - `GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED`: pauses until Activity resumes.

### 5.6 Subtitle Coordination & Backpressure (`GenAiSubtitleCoordinator.kt`)
- Pure coroutine coordinator testable with injected `SpeechEngine` and `NanoTranslator` interfaces (no Android framework dependency in core logic).
- **Partial utterances**:
  - Never sent to Gemini Nano (prevents AICore congestion and battery waste).
  - Updates `SubtitleState.originalText` live (when `settings.showOriginalText` is true) while preserving committed Vietnamese lines above it.
- **Final utterances & Backpressure (Latest-Wins Coalescing)**:
  - Stores incoming finalized English lines into a bounded pending slot protected by a `Mutex`.
  - While Gemini Nano is translating sentence $N$, if rapid dialogue produces sentences $N+1$ and $N+2$:
    - Merges up to 2 short consecutive queued sentences (separated by a space, max ~220 chars) into one translation unit, or drops older overflow if backlog exceeds 2 sentences, guaranteeing subtitles never fall behind the video.
  - Maintains a rolling display history of the last `maxSubtitleLines` (2–4) finalized `(original, translated)` entries plus a 4-entry context window for Gemini Nano prompts.
  - When `settings.movieMode == true`, schedules an 8-second silence auto-clear timer after each finalized subtitle (matching `TranslationPipeline`), cancelled immediately when new speech arrives.

### 5.7 WebView & Fullscreen Subtitle UI (`GenAiWebMovieActivity.kt` + `GenAiWebMovieScreen.kt`)
- **Minimal UI Layout**:
  - **Normal (non-fullscreen) mode**:
    - Compact top bar (`TopAppBar`-like single row): Back, Forward, Reload icon buttons; compact URL `OutlinedTextField` (IME `Go` loads URL); primary toggle pill/button **"Bật AI"** / **"Đang dịch"** (red when active).
    - Thin 2dp `LinearProgressIndicator` while WebView page loads.
    - Conditional compact status banner (shown **only** during model download, permission issue, `MODE_BASIC` fallback disclosure, or AICore error/quota warning; hidden during normal `MODE_ADVANCED` playback).
    - Main `Box(modifier = Modifier.weight(1f).fillMaxWidth())`:
      - `AndroidView` hosting the single retained `WebView`.
      - Subtitle overlay aligned `Alignment.BottomCenter` (padding bottom 16dp) rendering `OutlinedSubtitleText` with live `SettingsRepository.settings` (supports simple vertical drag offset inside the video box so the user can nudge subtitles out of the way of player controls).
  - **Fullscreen video mode** (`WebChromeClient.onShowCustomView` / `onHideCustomView`):
    - Hides the browser top bar and hides system status/navigation bars (`WindowInsetsControllerCompat` with `BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE`).
    - Mounts the WebView's custom fullscreen `View` inside a full-screen `FrameLayout` layer behind the Compose subtitle overlay.
    - Subtitle overlay remains visible on top of the fullscreen video (with a tiny semi-transparent stop/hide-subtitle tap handle only if desired, or completely clean text-only display with vertical drag).
- **WebView Configuration (HTTPS-only)**:
  - `javaScriptEnabled = true`, `domStorageEnabled = true`, `mediaPlaybackRequiresUserGesture = false`, `useWideViewPort = true`, `loadWithOverviewMode = true`, `mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW`.
  - URL normalization helper (`WebUrlNormalizer`): trims input; if no scheme is present, prepends `https://`; if the user explicitly types `http://`, rejects navigation with a clear Vietnamese status notice (`"Chỉ hỗ trợ trang web HTTPS để đảm bảo bảo mật."`) rather than attempting blocked cleartext traffic.
  - `WebViewClient.shouldOverrideUrlLoading`: allows `https://` inside the WebView; blocks plain `http://` redirects (surfacing a concise HTTPS-only notice) and ignores `intent://`, `market://`, and unknown ad-redirect schemes so streaming sites don't eject the user out of the app.
  - `setSupportMultipleWindows(false)` to block popup ad tabs.
  - Persists `lastWebMovieUrl` in `SettingsRepository` (`SharedPreferences`) when navigating to a valid `https://` URL.
- **Activity Lifecycle**:
  - `onStop()`: if GenAI session is active, pauses STT + Gemini Nano + `WebAudioCaptureService` audio streaming (keeping `WebView` intact) so AICore never gets background calls; marks `wasActiveBeforeBackground = true`.
  - `onStart()`: if `wasActiveBeforeBackground` and `WebAudioBridge.isCapturing.value` is still valid, automatically resumes STT + Gemini Nano; if `MediaProjection` was stopped while away, resets toggle cleanly to stopped state.
  - `onDestroy()`: stops `WebAudioCaptureService`, closes `GenAiSpeechManager` and `GeminiNanoTranslator`, cleans up `WebView` (`stopLoading()`, `destroy()`).
  - Back button precedence: (1) exit HTML5 fullscreen if active -> (2) `webView.goBack()` if `canGoBack()` -> (3) finish Activity.

### 5.8 ProGuard / R8 & Release Verification
- Verify `assembleRelease` with `isMinifyEnabled = true` and `isShrinkResources = true`.
- Inspect consumer rules bundled inside `genai-speech-recognition` and `genai-prompt` AARs; add minimal `-dontwarn` / `-keep` entries in `app/proguard-rules.pro` only if R8 reports missing classes or reflection issues.
- Keep `app/build.gradle.kts` release ABI splits and Gradle Configuration Cache intact.

## 6. Decisions Left to the Builder

- Exact Compose styling, icon drawables (small vector icons or simple text/symbols consistent with zero heavy dependencies—do not add `material-icons-extended`), and spacing inside `GenAiWebMovieScreen.kt`.
- Whether to use `generateContentStream` vs single-shot `generateContent` if streaming chunk behavior on Gemini Nano 4 produces awkward flickering for 1-line subtitles (builder may test/tune cleanly behind the `NanoTranslator` interface, preferring streaming with clean replacement on completion).
- Exact `WebView` user-agent adjustment (default Android Chrome WebView UA is preferred unless a movie site needs standard mobile UA; keep default unless required).
- Exact ProGuard rules needed for `com.google.mlkit:genai-*` discovered during `assembleRelease` verification.
- Exact unit test file layout under `app/src/test/java/com/example/aitranslator/genaiweb/`.
