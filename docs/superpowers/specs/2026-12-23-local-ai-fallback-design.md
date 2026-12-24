# Design: On-Device Local AI Subtitle Refiner & Gemini Auto-Fallback

**Date:** 2026-12-23
**Status:** Approved

## 1. Intent & Why

The app translates movie subtitles in real time across three capture modes (`AUDIO`, `OCR`, `LIVE_CAPTION`) using a 3-tier pipeline: instant offline `ML Kit` (10–30ms) → `Google HTTP` (200–500ms) → Tier 3 AI dialogue refinement (`GeminiRefiner`) for faithful meaning and consistent Vietnamese pronouns/roles based on `MovieGenre`, `movieContextNote`, and recent dialogue history.

Even with multi-key Gemini rotation, free-tier API keys can still hit daily limits (`aiDailyLimit` / RPD), burst rate limits (`429`), or lose internet connectivity mid-movie. On modern flagship Android phones such as **Samsung Galaxy S25 Ultra** (Snapdragon 8 Elite, 12GB RAM, `arm64-v8a`), running a compact instruction-tuned LLM locally on GPU/CPU is fast enough to refine subtitles in real time while preserving context and pronouns.

This feature adds an **on-device Local AI (LiteRT-LM)** option alongside Gemini with 3 selectable modes (`Chỉ Gemini`, `Tự động: Gemini → AI Local`, `Chỉ AI Local`) so users can either run 100% offline or automatically fail over to Local AI whenever Gemini runs out of quota/tokens or goes offline—without interrupting playback or losing dialogue pronoun history.

## 2. Goals, Non-Goals, and Anti-Goals

### Goals
- Add `AiProviderMode` (`GEMINI_ONLY`, `AUTO`, `LOCAL_ONLY`) in **Phim & AI** (`AiMovieTab`) while keeping `GEMINI_ONLY` as the default for existing users so current behavior never regresses.
- Integrate Google's official **LiteRT-LM** Android SDK (`com.google.ai.edge.litertlm:litertlm-android:0.21.0`) running in-process inside `SubtitleOverlayService` with `Backend.GPU()` (OpenCL + optional MTP speculative decoding) and automatic fallback to `Backend.CPU()`.
- Support curated **ungated** `.litertlm` models from HuggingFace `litert-community` (`gemma-4-E2B-it.litertlm`, `qwen3_4b_mixed_int4.litertlm`, `Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm`, `Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm`) via resumable in-app download into `noBackupFilesDir/local_models/`, plus manual `.litertlm` file import via SAF (`OpenDocument`).
- Achieve real-time OCR responsiveness (~0.4–1.2s on S25 Ultra) by switching `AiDialogueBatcher` to low-latency local batching (`cooldownMs = 0`, `minBatchWaitMs = 150ms`, `fastBatchWaitMs = 50ms`, `batchSize = 2`, `contextWindow = 4`) and skipping blocking `GoogleHttpTranslator` waits in `LOCAL_ONLY` OCR mode when the local engine is ready.
- Preserve faithful meaning and character roles across Gemini → Local AI handoffs by sharing `AiDialogueBatcher.dialogueHistory` and passing compact `MOVIE NOTE`, `MovieGenre`, and recent context pairs into a Local-tuned prompt with thinking disabled (`ThinkingConfig(enableThinking = false, thinkingTokenBudget = 0)`).
- Enforce strict memory and lifecycle safety: lazy load in `AUTO` mode (0 local RAM while Gemini is healthy), eager background warm-up in `LOCAL_ONLY`, single-thread executor ownership, single-close safety, `onTrimMemory` release, and graceful 32-bit (`armeabi-v7a`) unsupported-device handling.

### Non-Goals
- Bundling any `.litertlm` model weights inside APK `assets/`.
- Supporting NPU-specific compiled model variants (`.litertlm` SoC-specific NPU files) in v1—focus on universal GPU/CPU `.litertlm` files.
- Replacing ML Kit Tier 1 instant draft translation or Vosk STT.
- Supporting on-device LLM execution on 32-bit `armeabi-v7a` devices (`litertlm-android:0.21.0` ships `arm64-v8a` and `x86_64` native libraries only).

### Anti-Goals
- Using ML Kit GenAI Prompt API (Gemini Nano / AICore): Google's official documentation (`documents/developers.google.com/ml-kit/genai`) explicitly warns that AICore blocks calls from a Foreground Service while the app's UI is in the background (`ErrorCode.BACKGROUND_USE_BLOCKED`) and enforces per-app battery quotas (`PER_APP_BATTERY_USE_QUOTA_EXCEEDED`). Since `SubtitleOverlayService` runs over video players in the background, AICore is unsuitable.
- Breaking existing release APK size goals (must add only ~3.5–4 MB compressed to `arm64-v8a` APK and 0 bytes to `armeabi-v7a`).
- Breaking R8 release minification, Gradle configuration cache, or any existing unit test.
- Blocking the Android main thread during model download, file copy, `Engine.initialize()`, or inference.

## 3. Constraints

- **Build stack:** AGP `9.3.2`, Kotlin `2.4.10` (`extraWarnings = true`), Compose BOM `2026.08.00` (Material 3), `minSdk = 24`, `compileSdk = 37`, `targetSdk = 37`, `org.gradle.configuration-cache=true`.
- **Release build:** `isMinifyEnabled = true`, `isShrinkResources = true`, release-only ABI splits (`arm64-v8a`, `armeabi-v7a`), `useLegacyPackaging = true`.
- **LiteRT-LM runtime mandates** (per `documents/developer.android.com/agents/skills/device-ai/litert/litert-lm/skill`):
  - Dependency: `com.google.ai.edge.litertlm:litertlm-android:0.21.0` (`minSdk = 24`, Kotlin 2.4 metadata compatible with Kotlin `2.4.10`).
  - Manifest GPU libraries inside `<application>`: `libvndksupport.so` and `libOpenCL.so` (`android:required="false"`).
  - Single-thread executor owns `Engine` and `Conversation` (init, inference, cancel, close).
  - Never call `close()` twice or on an `Engine` whose `initialize()` threw.
  - Store `.litertlm` files outside APK in `File(context.noBackupFilesDir, "local_models")` (excluded from Android backup).
  - ProGuard keep rule required for `com.google.ai.edge.litertlm.**` because `litertlm-android:0.21.0` AAR ships no embedded consumer ProGuard rules.
- **Dirty git workspace:** Preserve all existing uncommitted workspace changes; do not revert or commit unrelated files automatically.

## 4. Approaches Considered & Selected

| Approach | APK Impact | Real-Time Speed & Quality (S25 Ultra) | Background Overlay Support | Maintenance | Decision |
|---|---|---|---|---|---|
| **LiteRT-LM (`litertlm-android:0.21.0`)** | ~3.5–4 MB (`arm64-v8a`) | Native `Backend.GPU()` (OpenCL) + MTP; ungated Gemma 4 E2B / Qwen 3 4B / Qwen 3 1.7B | 100% in-process, zero AICore/quota blocks | Pure Kotlin/Gradle, official Google SDK | **Selected** |
| **ML Kit GenAI (Gemini Nano / AICore)** | ~0.5 MB | Fast NPU on S25 Ultra | **Blocked** in Foreground Service (`BACKGROUND_USE_BLOCKED`) + battery quota | Pure Gradle | **Rejected** |
| **`llama.cpp` JNI (C++/CMake)** | ~4–6 MB | Fast CPU ARMv9; GPU OpenCL/Vulkan complex on Android | 100% in-process | High C++/NDK/submodule build maintenance | **Rejected** |

## 5. Architecture & Component Design

### 5.1 Provider Abstraction & Routing (`translation/`)
- **`DialogueRefiner` interface** (`translation/DialogueRefiner.kt`):
  - `fun cooldownRemainingMs(): Long`
  - `suspend fun refineDialogueBatch(context: List<AiContextPair>, targets: List<AiTargetItem>, sourceLanguage: SourceLanguage): AiRefineResult`
  - `fun close() {}`
- Extend `AiRefineResult.Success(val translations: Map<Int, String>, val engineTag: String = "GEMINI_AI")` with backward-compatible default `engineTag`.
- **`GeminiRefiner`** implements `DialogueRefiner` with no breaking API changes; tags results with `engineTag = "GEMINI_AI"`.
- **`LocalLlmEngineAdapter` + `LiteRtLmEngineAdapter`** (`translation/LocalLlmEngineAdapter.kt`):
  - Isolates `com.google.ai.edge.litertlm.*` behind a small suspendable interface so `LocalLlmRefiner` is 100% JVM unit-testable.
  - Uses a single-thread executor, `EngineConfig(modelPath, backend, cacheDir)`, `ExperimentalFlags.enableSpeculativeDecoding = true` on GPU, automatic fallback to `Backend.CPU()` if GPU initialization throws, and fresh `Conversation` per batch with `ThinkingConfig(enableThinking = false, thinkingTokenBudget = 0)`, `SamplerConfig(topK = 20, topP = 0.9, temperature = 0.2)`, and capped `maxOutputToken`.
  - Checks `Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()` and catches `UnsatisfiedLinkError` to fail safely on 32-bit devices.
- **`LocalLlmRefiner`** (`translation/LocalLlmRefiner.kt`) implements `DialogueRefiner`:
  - Uses `LocalLlmPromptBuilder` (compact, faithful, role-consistent prompt) and `LocalLlmOutputParser` (strips stray `<think>...</think>`, quotes, markdown fences; accepts `[id] text` or plain single-line output when `targets.size == 1`; validates via `GoogleHttpTranslator.isValidVietnamese` + `TechGlossary.postprocessTranslation`).
  - Exposes `StateFlow<LocalLlmRuntimeStatus>` (`NotDownloaded`, `Unloaded`, `Loading`, `Ready`, `Error`, `UnsupportedDevice`).
  - Supports `warmUp()`, `unload()`, `close()`, and `testTranslateSample(...)` for the Settings benchmark button.
  - Enforces per-batch timeout (`6_000L` ms) with `cancelProcess()` recovery on timeout.
- **`AiRefinerRouter`** (`translation/AiRefinerRouter.kt`) implements `DialogueRefiner`:
  - Routes between `GeminiRefiner` and `LocalLlmRefiner` based on `SettingsRepository.settings.value.aiProviderMode`:
    - `GEMINI_ONLY`: delegates strictly to `GeminiRefiner`.
    - `LOCAL_ONLY`: delegates strictly to `LocalLlmRefiner` (returns `Skipped` if model not ready/missing).
    - `AUTO`:
      - If Gemini has eligible keys with remaining quota and zero key cooldown (`geminiRefiner.canAttemptNow()`), tries Gemini first.
      - If Gemini returns `RateLimited`, `Skipped` (all keys exhausted/invalid/empty), or `TransientFailure` (offline/5xx), **immediately falls back to `LocalLlmRefiner` for the same batch** if a local model file exists.
      - While Gemini is in cooldown or daily quota is 0, `cooldownRemainingMs()` returns `0L` (Local AI pacing) and routes directly to Local AI until Gemini recovers.
  - Exposes `effectiveBatchConfig(): AiBatchConfig` so `AiDialogueBatcher` uses Gemini pacing (`batchSize = 4`, `contextWindow = 7`, `AiSpeedProfile` waits) when Gemini is active, and low-latency local pacing (`batchSize = 2`, `contextWindow = 4`, `minBatchWaitMs = 150ms`, `fastBatchWaitMs = 50ms`, `cooldownMs = 0ms`) when Local AI is active.
  - Exposes `activeAiBackend: StateFlow<ActiveAiBackend>` (`NONE`, `GEMINI`, `LOCAL_LOADING`, `LOCAL_READY`, `LOCAL_FALLBACK`) and `isRefineAvailable(): Boolean`.

### 5.2 Model Catalog & File Manager (`translation/LocalLlmModelCatalog.kt`, `translation/LocalModelManager.kt`)
- Curated presets (all verified `gated=False` on `huggingface.co/litert-community`):
  1. `gemma-4-e2b-it` — `gemma-4-E2B-it.litertlm` (~2,367 MB) · Recommended for S25 Ultra / 12GB+ RAM (CPU+GPU).
  2. `qwen3-4b-int4` — `qwen3_4b_mixed_int4.litertlm` (~2,168 MB) · Strong EN/ZH/JA → VI dialogue & historical dramas (12GB+ RAM).
  3. `qwen3-1.7b-int4` — `Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm` (~932 MB) · Lightweight (< 1 GB), safe for 8GB RAM.
  4. `qwen2.5-1.5b-q8` — `Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm` (~1,524 MB) · Stable non-thinking fallback.
- `LocalModelManager`:
  - Stores models in `File(context.noBackupFilesDir, "local_models")`.
  - Downloads via OkHttp with HTTP `Range` resume support into `<file>.part`, disk-space pre-check (`availableBytes >= expectedBytes + 512MB`), live progress `StateFlow`, cancellation, minimum file-size validation, and atomic rename.
  - Supports importing a user-provided `.litertlm` URI (`ContentResolver.openInputStream`) into `local_models/`, listing installed models, resolving active model path, and deleting models cleanly.

### 5.3 Pipeline & Overlay Service Integration
- **`AiDialogueBatcher`**:
  - Replace fixed `batchSize` / `contextWindow` / `speedProfileProvider` with `batchConfigProvider: () -> AiBatchConfig` so switching between Gemini and Local AI (including mid-movie `AUTO` fallback) dynamically adjusts wait time, batch size, and context window without restarting the service.
  - Update `isRefineEnabledProvider` to query `translationPipeline.isAiRefineAvailable()`.
- **`TranslationPipeline`**:
  - Inject `AiRefinerRouter` (backed by `GeminiRefiner` + `LocalLlmRefiner`), exposing `activeAiBackend`, `localRuntimeStatus`, `isAiRefineAvailable()`, `effectiveAiBatchConfig()`, `warmUpLocalAiIfNeeded()`, and `unloadLocalAi()`.
  - In `processFinalRequest` for OCR (`appendContext = false`): when `aiProviderMode == LOCAL_ONLY` and a local model is installed, enqueue Local AI immediately after ML Kit (`quickMl`) without blocking up to 3s on `GoogleHttpTranslator` (offline-first low latency!).
  - Call `aiRefinerRouter.close()` inside `TranslationPipeline.close()`.
- **`SubtitleOverlayService`**:
  - Construct `TranslationPipeline` with `applicationContext` (needed by `LocalModelManager` & `LiteRtLmEngineAdapter`).
  - Eagerly warm up Local AI on background coroutine when `aiProviderMode == LOCAL_ONLY`.
  - Override `onTrimMemory(level)` to unload the local model on `TRIM_MEMORY_RUNNING_CRITICAL` when in `AUTO` mode.
  - Observe `aiProviderMode` / `localModelId` changes while service is running to unload/switch cleanly.

### 5.4 Settings & UI (`settings/`, `ui/`, `overlay/`)
- **`SubtitleSettings` & `SettingsRepository`**:
  - Persist `aiProviderModeCode` (default `AiProviderMode.GEMINI_ONLY.code`), `localLlmModelId` (default `LocalLlmModelCatalog.DEFAULT_MODEL_ID`), `localLlmCustomModelPath` (default `""`), `localLlmBackendCode` (default `LocalLlmBackendPreference.GPU.code`).
- **`AiMovieTab.kt`**:
  - Replace hardcoded `"AI Ngữ cảnh (Gemini)"` section header with `"AI Ngữ cảnh"` + 3-button `AiProviderMode` selector (`Chỉ Gemini` | `Tự động` | `Chỉ AI Local`).
  - Show Gemini config block when mode is `GEMINI_ONLY` or `AUTO`.
  - Show Local AI config block when mode is `LOCAL_ONLY` or `AUTO`: device/ABI compatibility notice, GPU/CPU toggle, preset dropdown with RAM/size hints, Download / Cancel / Delete / Import `.litertlm` actions, live `LinearProgressIndicator`, and `"Thử dịch nhanh"` sample test showing output + latency + backend.
- **`MainActivity.kt` & `MainScreen.kt`**:
  - Register `ActivityResultContracts.OpenDocument()` launcher in `MainActivity` to import custom `.litertlm` files.
  - Hoist `LocalModelManager` download/import state and sample-test state in `MainScreen` so switching tabs preserves download progress.
- **`TranslateTab.kt`**:
  - Update `"Phim & AI"` summary row to display the active provider mode and local model status.
- **`OverlayUiComponents.kt`**:
  - Show `"⏳ Đang nạp AI Local..."` in the overlay header row when `activeAiBackend == ActiveAiBackend.LOCAL_LOADING` and a compact `"⚡ Local"` indicator while `LOCAL_FALLBACK` is active (optional subtle badge).
