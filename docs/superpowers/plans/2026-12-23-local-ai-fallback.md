# On-Device Local AI Subtitle Refiner & Gemini Auto-Fallback Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Add an on-device Local AI subtitle refiner powered by Google LiteRT-LM (`litertlm-android:0.21.0`) as a selectable option alongside Gemini (`Chỉ Gemini`, `Tự động: Gemini → AI Local`, `Chỉ AI Local`), delivering faithful, role-consistent Vietnamese movie subtitles in real time on Galaxy S25 Ultra (and compatible 64-bit devices) when Gemini tokens/quota run out or offline.

**Architecture:** Extract a `DialogueRefiner` interface from `GeminiRefiner` and add `LocalLlmRefiner` backed by a testable `LocalLlmEngineAdapter` (`LiteRtLmEngineAdapter` using `Backend.GPU()` with `Backend.CPU()` fallback and thinking disabled). Route between Gemini and Local AI via `AiRefinerRouter` with seamless mid-movie failover sharing `AiDialogueBatcher.dialogueHistory`, dynamic low-latency batching when Local AI is active, and resumable in-app `.litertlm` download/import managed by `LocalModelManager` inside `noBackupFilesDir`.

**Tech Stack:** Kotlin `2.4.10` (`extraWarnings = true`), AGP `9.3.2`, Jetpack Compose BOM `2026.08.00` (Material 3), `com.google.ai.edge.litertlm:litertlm-android:0.21.0`, OkHttp `5.5.0`, Kotlin Coroutines `1.11.0`, JUnit 4, `kotlinx-coroutines-test`.

**Spec:** [2026-12-23-local-ai-fallback-design.md](file:///d:/vosk-android-demo/docs/superpowers/specs/2026-12-23-local-ai-fallback-design.md)

## Global Constraints

- Build stack: AGP `9.3.2`, Kotlin `2.4.10` (`extraWarnings = true` — zero unused parameters, variables, or imports), Compose BOM `2026.08.00`, `minSdk = 24`, `compileSdk = 37`, `targetSdk = 37`, `org.gradle.configuration-cache=true`.
- Dependency: `com.google.ai.edge.litertlm:litertlm-android:0.21.0` from Google Maven (`google()`). Never use deprecated `com.google.mediapipe:tasks-genai` or AICore (`com.google.mlkit:genai-prompt`).
- Release packaging: keep `isMinifyEnabled = true`, `isShrinkResources = true`, release-only ABI splits (`arm64-v8a`, `armeabi-v7a`), and add R8 keep rules for `com.google.ai.edge.litertlm.**` in `app/proguard-rules.pro`.
- GPU native libraries: declare `libvndksupport.so` and `libOpenCL.so` with `android:required="false"` inside `<application>` in `app/src/main/AndroidManifest.xml`.
- Model files: NEVER place `.litertlm` files inside `assets/` or APK. Store exclusively under `File(context.noBackupFilesDir, "local_models")`.
- LiteRT-LM lifecycle mandates: single-thread background executor owns `Engine` and `Conversation`; never call `Engine.initialize()` on main thread; never call `close()` twice or on an engine whose `initialize()` threw.
- Default compatibility: default `aiProviderModeCode` is `AiProviderMode.GEMINI_ONLY.code` so existing users and all existing tests preserve exact behavior with zero local RAM overhead.
- Git hygiene: preserve existing uncommitted workspace changes; do NOT run `git add -A` or commit unrelated files automatically.

## Review Focus

1. **32-bit `armeabi-v7a` device / missing `liblitertlm_jni.so`:** On 32-bit devices where `litertlm-android` has no `.so`, calling Local AI or opening **Phim & AI** must never throw an uncaught `UnsatisfiedLinkError` — must report `LocalLlmRuntimeStatus.UnsupportedDevice` cleanly and keep Gemini working (pinned in Task 4).
2. **Gemini exhausted/429 mid-movie with `AUTO` mode and no downloaded local model:** If the user selects `AUTO` without downloading a local model yet, failing over from Gemini must cleanly return `AiRefineResult.RateLimited` / `Skipped` without crashing or infinite retry loops (pinned in Task 5).
3. **Small local model emitting `<think>...</think>`, commentary, quotes, or omitting `[0]` prefix:** `LocalLlmOutputParser` must strip think blocks/quotes/markdown and still recover valid single-line Vietnamese when `targets.size == 1`, while rejecting non-Vietnamese or echoed English (pinned in Task 3).
4. **Offline `LOCAL_ONLY` OCR latency trap:** In `TranslationPipeline.processFinalRequest` (`appendContext = false`), `LOCAL_ONLY` mode with a ready local model must enqueue Local AI immediately after ML Kit without waiting up to 3s for `GoogleHttpTranslator` to time out offline (pinned in Task 6).
5. **Double-close / failed-init close / mid-generation shutdown on `LiteRtLmEngineAdapter`:** Closing or switching models while a generation is in flight must cancel generation first, close `Conversation` before `Engine`, never call `close()` on an uninitialized engine, and be idempotent on repeated `close()` calls (pinned in Task 4).

## File Structure

### New Files
- `app/src/main/java/com/example/aitranslator/translation/DialogueRefiner.kt` — `DialogueRefiner` interface, `AiBatchConfig`, `ActiveAiBackend`, `LocalLlmRuntimeStatus`.
- `app/src/main/java/com/example/aitranslator/translation/LocalLlmModelCatalog.kt` — Curated ungated `.litertlm` presets from `litert-community` + helpers.
- `app/src/main/java/com/example/aitranslator/translation/LocalLlmPrompting.kt` — `LocalLlmPromptBuilder` & `LocalLlmOutputParser` (pure Kotlin, JVM-testable).
- `app/src/main/java/com/example/aitranslator/translation/LocalModelManager.kt` — Resumable OkHttp downloader, disk-space check, SAF `.litertlm` importer, file listing/deletion in `noBackupFilesDir/local_models`.
- `app/src/main/java/com/example/aitranslator/translation/LocalLlmEngineAdapter.kt` — `LocalLlmEngineAdapter` interface + `LiteRtLmEngineAdapter` Android implementation.
- `app/src/main/java/com/example/aitranslator/translation/LocalLlmRefiner.kt` — `DialogueRefiner` implementation wrapping `LocalLlmEngineAdapter`, prompt/parser, timeout, warm-up, and sample test.
- `app/src/main/java/com/example/aitranslator/translation/AiRefinerRouter.kt` — 3-mode router (`GEMINI_ONLY`, `AUTO`, `LOCAL_ONLY`), fallback state, dynamic `AiBatchConfig`.
- `app/src/main/java/com/example/aitranslator/ui/LocalAiSection.kt` — Focused Compose UI card/section for Local AI model selection, download/import progress, GPU/CPU toggle, and quick sample test (keeps `AiMovieTab.kt` modular).
- `app/src/test/java/com/example/aitranslator/translation/LocalLlmPromptingAndCatalogTest.kt` — Unit tests for prompt building, output parsing, think-tag stripping, and catalog metadata.
- `app/src/test/java/com/example/aitranslator/translation/LocalLlmRefinerAndRouterTest.kt` — Unit tests for `LocalLlmRefiner` lifecycle/timeout/32-bit guard and `AiRefinerRouter` 3-mode failover & dynamic batching.

### Modified Files
- `gradle/libs.versions.toml` — Add `litertlm = "0.21.0"` and `litertlm-android`.
- `app/build.gradle.kts` — Add `implementation(libs.litertlm.android)`.
- `app/src/main/AndroidManifest.xml` — Add `<uses-native-library>` entries for `libvndksupport.so` and `libOpenCL.so`.
- `app/proguard-rules.pro` — Add R8 keep rules for `com.google.ai.edge.litertlm.**`.
- `app/src/main/java/com/example/aitranslator/settings/MovieOptions.kt` — Add `AiProviderMode` and `LocalLlmBackendPreference`.
- `app/src/main/java/com/example/aitranslator/settings/SettingsRepository.kt` — Persist new Local AI fields in `SubtitleSettings` & `SharedPreferences`.
- `app/src/main/java/com/example/aitranslator/translation/GeminiRefiner.kt` — Implement `DialogueRefiner`, add `canAttemptNow()`, add default `engineTag` to `AiRefineResult.Success`.
- `app/src/main/java/com/example/aitranslator/translation/AiDialogueBatcher.kt` — Accept dynamic `batchConfigProvider` and updated `isRefineEnabledProvider`.
- `app/src/main/java/com/example/aitranslator/translation/TranslationPipeline.kt` — Wire `AiRefinerRouter`, expose `activeAiBackend` / `localRuntimeStatus`, fast-path `LOCAL_ONLY` OCR, close router in `close()`.
- `app/src/main/java/com/example/aitranslator/livecaption/LiveCaptionCoordinator.kt` — Use dynamic `batchConfigProvider` & `isAiRefineAvailable()`, log actual `engineTag`.
- `app/src/main/java/com/example/aitranslator/overlay/SubtitleOverlayService.kt` — Pass `applicationContext` to `TranslationPipeline`, eager warm-up for `LOCAL_ONLY`, `onTrimMemory`, observe provider/model setting changes.
- `app/src/main/java/com/example/aitranslator/overlay/OverlayWindowController.kt` & `OverlayUiComponents.kt` — Show `"⏳ Đang nạp AI Local..."` / `"⚡ AI Local"` status indicator when applicable.
- `app/src/main/java/com/example/aitranslator/ui/MainActivity.kt`, `MainScreen.kt`, `AiMovieTab.kt`, `TranslateTab.kt` — Add provider mode selector, wire `LocalAiSection`, SAF `.litertlm` picker, and summary updates.

---

### Task 1: Add LiteRT-LM Dependency, GPU Manifest Declarations, and ProGuard Rules

**Files:**
- Modify: `gradle/libs.versions.toml:1-42`
- Modify: `app/build.gradle.kts:85-115`
- Modify: `app/src/main/AndroidManifest.xml:12-25`
- Modify: `app/proguard-rules.pro:1-12`

**Interfaces:**
- Produces: Gradle classpath with `com.google.ai.edge.litertlm:litertlm-android:0.21.0`, manifest GPU OpenCL/VNDK declarations, and R8 keep rules for `com.google.ai.edge.litertlm.**`.

- [ ] **Step 1: Add `litertlm` version and library alias to `gradle/libs.versions.toml`**

In `[versions]` add `litertlm = "0.21.0"`. In `[libraries]` under `# AI & Dịch thuật` add:
```toml
litertlm-android = { group = "com.google.ai.edge.litertlm", name = "litertlm-android", version.ref = "litertlm" }
```

- [ ] **Step 2: Add `implementation(libs.litertlm.android)` to `app/build.gradle.kts`**

Add `implementation(libs.litertlm.android)` right beside `implementation(libs.mlkit.translate)`.

- [ ] **Step 3: Declare GPU native libraries in `app/src/main/AndroidManifest.xml`**

Inside `<application>`, add:
```xml
<uses-native-library
    android:name="libvndksupport.so"
    android:required="false" />
<uses-native-library
    android:name="libOpenCL.so"
    android:required="false" />
```

- [ ] **Step 4: Add LiteRT-LM R8 keep rules to `app/proguard-rules.pro`**

Append:
```proguard
# LiteRT-LM JNI rules
-keep class com.google.ai.edge.litertlm.** { *; }
-dontwarn com.google.ai.edge.litertlm.**
```

- [ ] **Step 5: Verify dependency resolution, tests, and debug build**

Run: `.\gradlew.bat testDebugUnitTest assembleDebug`
Expected: `BUILD SUCCESSFUL` with all existing unit tests passing and zero Kotlin warnings.

---

### Task 2: Add Local AI Settings, Provider Modes, and Curated Model Catalog

**Files:**
- Modify: `app/src/main/java/com/example/aitranslator/settings/MovieOptions.kt`
- Modify: `app/src/main/java/com/example/aitranslator/settings/SettingsRepository.kt`
- Create: `app/src/main/java/com/example/aitranslator/translation/LocalLlmModelCatalog.kt`
- Test: `app/src/test/java/com/example/aitranslator/settings/SettingsRepositoryTest.kt`
- Create Test: `app/src/test/java/com/example/aitranslator/translation/LocalLlmPromptingAndCatalogTest.kt`

**Interfaces:**
- Produces:
  - `enum class AiProviderMode(val code: String, val displayName: String, val buttonLabel: String)` with entries `GEMINI_ONLY("gemini", ...)`, `AUTO("auto", ...)`, `LOCAL_ONLY("local", ...)`, and `fromCode(code: String?): AiProviderMode` (default `GEMINI_ONLY`).
  - `enum class LocalLlmBackendPreference(val code: String, val displayName: String)` with entries `GPU("gpu", "GPU (Nhanh nhất)")`, `CPU("cpu", "CPU (Tương thích rộng)")`, and `fromCode(code: String?): LocalLlmBackendPreference` (default `GPU`).
  - `SubtitleSettings` fields: `aiProviderModeCode: String = AiProviderMode.GEMINI_ONLY.code`, `localLlmModelId: String = LocalLlmModelCatalog.DEFAULT_MODEL_ID`, `localLlmCustomModelPath: String = ""`, `localLlmBackendCode: String = LocalLlmBackendPreference.GPU.code`, plus computed properties `aiProviderMode`, `localLlmBackend`.
  - `data class LocalLlmModelPreset(val id: String, val displayName: String, val fileName: String, val downloadUrl: String, val expectedSizeBytes: Long, val minRecommendedRamGb: Int, val description: String, val isRecommendedForFlagship: Boolean = false)` and `object LocalLlmModelCatalog` with `DEFAULT_MODEL_ID = "gemma-4-e2b-it"`, `CUSTOM_MODEL_ID = "custom"`, `presets: List<LocalLlmModelPreset>`, `findById(id: String): LocalLlmModelPreset?`, `recommendedForDeviceRamGb(totalRamGb: Int): LocalLlmModelPreset`.

- [ ] **Step 1: Write failing tests in `SettingsRepositoryTest.kt` and `LocalLlmPromptingAndCatalogTest.kt`**

Add test to `SettingsRepositoryTest.kt`:
```kotlin
@Test
fun `AiProviderMode and LocalLlmBackendPreference map codes and default safely`() {
    assertEquals(AiProviderMode.GEMINI_ONLY, AiProviderMode.fromCode(null))
    assertEquals(AiProviderMode.GEMINI_ONLY, AiProviderMode.fromCode("unknown"))
    assertEquals(AiProviderMode.AUTO, AiProviderMode.fromCode("auto"))
    assertEquals(AiProviderMode.LOCAL_ONLY, AiProviderMode.fromCode("LOCAL"))

    assertEquals(LocalLlmBackendPreference.GPU, LocalLlmBackendPreference.fromCode(null))
    assertEquals(LocalLlmBackendPreference.CPU, LocalLlmBackendPreference.fromCode("cpu"))
    assertEquals(LocalLlmBackendPreference.GPU, LocalLlmBackendPreference.fromCode("invalid"))

    val defaults = SubtitleSettings()
    assertEquals(AiProviderMode.GEMINI_ONLY, defaults.aiProviderMode)
    assertEquals(LocalLlmBackendPreference.GPU, defaults.localLlmBackend)
}
```
Create `LocalLlmPromptingAndCatalogTest.kt` testing that `LocalLlmModelCatalog.presets` contains 4 unique ungated `.litertlm` presets (`gemma-4-e2b-it`, `qwen3-4b-int4`, `qwen3-1.7b-int4`, `qwen2.5-1.5b-q8`), all URLs start with `https://huggingface.co/litert-community/` and end with `.litertlm`, and `recommendedForDeviceRamGb(12).id == "gemma-4-e2b-it"` while `recommendedForDeviceRamGb(8).id == "qwen3-1.7b-int4"`.

- [ ] **Step 2: Run tests to verify they fail**

Run: `.\gradlew.bat testDebugUnitTest --tests "com.example.aitranslator.settings.SettingsRepositoryTest" --tests "com.example.aitranslator.translation.LocalLlmPromptingAndCatalogTest"`
Expected: FAIL with unresolved symbols (`AiProviderMode`, `LocalLlmBackendPreference`, `LocalLlmModelCatalog`).

- [ ] **Step 3: Implement `AiProviderMode`, `LocalLlmBackendPreference`, `LocalLlmModelCatalog`, and `SettingsRepository` persistence**

- Add `AiProviderMode` and `LocalLlmBackendPreference` to `MovieOptions.kt`.
- Create `LocalLlmModelCatalog.kt` with exact verified HuggingFace URLs (`https://huggingface.co/litert-community/<repo>/resolve/main/<fileName>`):
  - `gemma-4-e2b-it`: `litert-community/gemma-4-E2B-it-litert-lm` / `gemma-4-E2B-it.litertlm` (`2_481_871_258L` ~2,367 MB, `minRecommendedRamGb = 10`, flagship recommended).
  - `qwen3-4b-int4`: `litert-community/Qwen3-4B` / `qwen3_4b_mixed_int4.litertlm` (`2_272_890_000L` ~2,168 MB, `minRecommendedRamGb = 10`).
  - `qwen3-1.7b-int4`: `litert-community/Qwen3-1.7B` / `Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm` (`977_170_000L` ~932 MB, `minRecommendedRamGb = 6`).
  - `qwen2.5-1.5b-q8`: `litert-community/Qwen2.5-1.5B-Instruct` / `Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm` (`1_597_930_000L` ~1,524 MB, `minRecommendedRamGb = 8`).
- Add the 4 fields to `SubtitleSettings` and load/persist them in `SettingsRepository.init` and `persistSettingsLocked`.

- [ ] **Step 4: Run tests to verify they pass**

Run: `.\gradlew.bat testDebugUnitTest --tests "com.example.aitranslator.settings.SettingsRepositoryTest" --tests "com.example.aitranslator.translation.LocalLlmPromptingAndCatalogTest"`
Expected: PASS.

---

### Task 3: Build Local LLM Prompting, Output Parser, and Model File Manager

**Files:**
- Create: `app/src/main/java/com/example/aitranslator/translation/LocalLlmPrompting.kt`
- Create: `app/src/main/java/com/example/aitranslator/translation/LocalModelManager.kt`
- Modify Test: `app/src/test/java/com/example/aitranslator/translation/LocalLlmPromptingAndCatalogTest.kt`

**Interfaces:**
- Consumes: `AiContextPair`, `AiTargetItem`, `SourceLanguage`, `MovieGenre`, `GoogleHttpTranslator.isValidVietnamese`, `TechGlossary.postprocessTranslation`, `LocalLlmModelCatalog`, `SharedHttpClient.base`.
- Produces:
  - `data class LocalLlmPrompt(val systemInstruction: String, val userPrompt: String, val maxOutputTokens: Int)`
  - `object LocalLlmPromptBuilder { fun build(context: List<AiContextPair>, targets: List<AiTargetItem>, sourceLanguage: SourceLanguage, movieGenre: MovieGenre, customNote: String): LocalLlmPrompt }`
  - `object LocalLlmOutputParser { fun parse(rawOutput: String, targets: List<AiTargetItem>, sourceLanguage: SourceLanguage, includeTechRules: Boolean): Map<Int, String> }`
  - `sealed class LocalModelDownloadState { data object Idle; data class Downloading(val modelId: String, val downloadedBytes: Long, val totalBytes: Long); data class Importing(val fileName: String); data class Error(val modelId: String, val message: String) }`
  - `class LocalModelManager(context: Context)`:
    - `val downloadState: StateFlow<LocalModelDownloadState>`
    - `fun resolveActiveModelFile(settings: SubtitleSettings): File?`
    - `fun isPresetDownloaded(preset: LocalLlmModelPreset): Boolean`
    - `fun installedSizeBytes(preset: LocalLlmModelPreset): Long`
    - `fun listCustomModelFiles(): List<File>`
    - `suspend fun downloadPreset(preset: LocalLlmModelPreset): Result<File>` (with `Range` resume into `.part`, disk-space pre-check, cancel support, atomic rename)
    - `fun cancelActiveDownload()`
    - `suspend fun importCustomModel(uri: Uri): Result<File>` (validates `.litertlm` extension & non-empty size, streams into `noBackupFilesDir/local_models/custom_<name>.litertlm`)
    - `fun deletePreset(preset: LocalLlmModelPreset): Boolean`
    - `fun deleteCustomModel(path: String): Boolean`

- [ ] **Step 1: Write failing tests for `LocalLlmPromptBuilder` and `LocalLlmOutputParser` in `LocalLlmPromptingAndCatalogTest.kt`**

Add unit tests covering:
1. `build` trims `context` to at most 4 recent items, injects `MOVIE NOTE`, `movieGenre.promptGuidance`, and `sourceLanguage.promptLanguageName`, sets `maxOutputTokens = 72` for 1 target and `144` for 2+ targets.
2. `parse` extracts `[0]` / `[1]` indexed lines, strips wrapping quotes and markdown code fences, and applies `TechGlossary.postprocessTranslation` when `sourceLanguage == ENGLISH && includeTechRules`.
3. **(Review Focus #3)** `parse` strips `<think>...</think>` blocks (including multi-line think blocks and unclosed `<think>` prefix), recovers plain single-line Vietnamese when `targets.size == 1` without `[0]` prefix (stripping labels like `"Bản dịch:"` / `"Vietnamese:"`), and rejects echoed English or empty output.

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat testDebugUnitTest --tests "com.example.aitranslator.translation.LocalLlmPromptingAndCatalogTest"`
Expected: FAIL with unresolved `LocalLlmPromptBuilder` / `LocalLlmOutputParser`.

- [ ] **Step 3: Implement `LocalLlmPrompting.kt` and `LocalModelManager.kt`**

- In `LocalLlmPrompting.kt`:
  - Keep `systemInstruction` concise and strict: faithful translation (sát nghĩa — no invented or dropped meaning), strict Vietnamese pronoun consistency from `MOVIE NOTE` + `CONTEXT` + `movieGenre.promptGuidance`, preserve leading `- ` on two-speaker lines, output ONLY `[id] vietnamese_line` per line with no explanations.
  - In `LocalLlmOutputParser.parse`: strip `<think>[\s\S]*?</think>`, trim fenced code blocks, try indexed `^\s*\[(\d+)]\s*(.+)$` matching first; if `targets.size == 1` and indexed match is empty, take first non-blank cleaned line (stripping optional leading `"Bản dịch:"` / `"Translation:"` / `"Vietnamese:"` and surrounding quotes) and validate with `GoogleHttpTranslator.isValidVietnamese`.
- In `LocalModelManager.kt`:
  - Use `File(appContext.noBackupFilesDir, "local_models")` with `OkHttpClient` derived from `SharedHttpClient.base` (`readTimeout(60, SECONDS)`), `StatFs` free-space check (`expectedSizeBytes + 512L * 1024 * 1024`), HTTP `Range: bytes=<existing>-` when `.part` exists and server returns `206`, verify final file size matches server `Content-Length` (when present) or is at least `90%` of `preset.expectedSizeBytes`, throttle progress updates (~150ms) to avoid excessive recomposition, and rethrow `CancellationException` after closing streams.

- [ ] **Step 4: Run tests to verify they pass**

Run: `.\gradlew.bat testDebugUnitTest --tests "com.example.aitranslator.translation.LocalLlmPromptingAndCatalogTest"`
Expected: PASS.

---

### Task 4: Implement `DialogueRefiner`, `LocalLlmEngineAdapter`, `LiteRtLmEngineAdapter`, and `LocalLlmRefiner`

**Files:**
- Create: `app/src/main/java/com/example/aitranslator/translation/DialogueRefiner.kt`
- Create: `app/src/main/java/com/example/aitranslator/translation/LocalLlmEngineAdapter.kt`
- Create: `app/src/main/java/com/example/aitranslator/translation/LocalLlmRefiner.kt`
- Modify: `app/src/main/java/com/example/aitranslator/translation/GeminiRefiner.kt:20-36, 200-399`
- Create Test: `app/src/test/java/com/example/aitranslator/translation/LocalLlmRefinerAndRouterTest.kt`

**Interfaces:**
- Consumes: `LocalLlmPromptBuilder`, `LocalLlmOutputParser`, `LocalModelManager`, `SettingsRepository`, `com.google.ai.edge.litertlm.*`.
- Produces:
  - `data class AiBatchConfig(val minBatchWaitMs: Long, val fastBatchWaitMs: Long, val batchSize: Int, val contextWindow: Int)`
  - `enum class ActiveAiBackend { NONE, GEMINI, LOCAL_LOADING, LOCAL_READY, LOCAL_FALLBACK }`
  - `sealed class LocalLlmRuntimeStatus { data object NotDownloaded; data object Unloaded; data class Loading(val modelName: String); data class Ready(val modelName: String, val backendName: String); data class Error(val message: String); data object UnsupportedDevice }`
  - `interface DialogueRefiner { fun cooldownRemainingMs(): Long; suspend fun refineDialogueBatch(context: List<AiContextPair>, targets: List<AiTargetItem>, sourceLanguage: SourceLanguage): AiRefineResult; fun close() {} }`
  - `AiRefineResult.Success(val translations: Map<Int, String>, val engineTag: String = "GEMINI_AI")`
  - `GeminiRefiner : DialogueRefiner` with `fun canAttemptNow(): Boolean` (checks `aiRefineEnabled`, non-empty keys with remaining daily quota, and at least one key not in 429/auth cooldown).
  - `interface LocalLlmEngineAdapter` (`isDeviceSupported(): Boolean`, `suspend fun ensureLoaded(modelPath: String, preferredBackend: LocalLlmBackendPreference): LoadedBackendInfo`, `suspend fun generate(systemInstruction: String, userPrompt: String, maxOutputTokens: Int, timeoutMs: Long): String`, `suspend fun unload()`, `fun close()`) and `class LiteRtLmEngineAdapter(context: Context) : LocalLlmEngineAdapter`.
  - `class LocalLlmRefiner(...) : DialogueRefiner` with `val runtimeStatus: StateFlow<LocalLlmRuntimeStatus>`, `fun hasReadyModelFile(): Boolean`, `suspend fun warmUp(): Boolean`, `suspend fun unload()`, `suspend fun testTranslateSample(sourceText: String, sourceLanguage: SourceLanguage): Result<LocalSampleTestResult>`.

- [ ] **Step 1: Write failing unit tests for `LocalLlmRefiner` in `LocalLlmRefinerAndRouterTest.kt`**

Write tests using a fake `LocalLlmEngineAdapter`:
1. `LocalLlmRefiner loads lazily on first refineDialogueBatch, returns Success with engineTag LOCAL_AI, and updates runtimeStatus to Ready`.
2. **(Review Focus #1)** `LocalLlmRefiner returns Skipped and sets UnsupportedDevice without invoking native load when isDeviceSupported is false or UnsatisfiedLinkError is thrown`.
3. **(Review Focus #5)** `LocalLlmRefiner returns TransientFailure on generation timeout or exception, and unload/close are idempotent without throwing`.
4. `LocalLlmRefiner returns Skipped and sets NotDownloaded when active model file does not exist`.

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat testDebugUnitTest --tests "com.example.aitranslator.translation.LocalLlmRefinerAndRouterTest"`
Expected: FAIL with unresolved symbols.

- [ ] **Step 3: Implement `DialogueRefiner.kt`, `LocalLlmEngineAdapter.kt`, `LocalLlmRefiner.kt`, and update `GeminiRefiner.kt`**

- In `LiteRtLmEngineAdapter`:
  - Check `Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()` in `isDeviceSupported()`.
  - Own a dedicated `Executors.newSingleThreadExecutor { Thread(it, "LiteRtLmThread") }` converted via `asCoroutineDispatcher()` and guarded by a `Mutex`.
  - In `ensureLoaded`: if same `modelPath` & `preferredBackend` already loaded, return immediately; otherwise `unloadLocked()` first. Try `Backend.GPU()` (with `@OptIn(ExperimentalApi::class) ExperimentalFlags.enableSpeculativeDecoding = true`) when `preferredBackend == GPU`, catching `Exception`/`UnsatisfiedLinkError` and falling back once to `Backend.CPU()` (rethrow `UnsatisfiedLinkError` only if CPU also cannot load JNI). Store `engine` ONLY after `initialize()` returns so failed engines are never closed.
  - In `generate`: create a fresh `Conversation` with `ConversationConfig(systemInstruction = Contents.of(systemInstruction), samplerConfig = SamplerConfig(topK = 20, topP = 0.9, temperature = 0.2), thinkingConfig = ThinkingConfig(enableThinking = false, thinkingTokenBudget = 0), maxOutputToken = maxOutputTokens)`. Collect `sendMessageAsync(userPrompt)` inside `withTimeout(timeoutMs)`, calling `conversation.cancelProcess()` on timeout/cancellation, and always close `conversation` once in `finally` before returning.
  - In `unload` / `close`: cancel active conversation first, close `conversation` once, close `engine` once, null references, and in `close()` shut down the executor cleanly.
- In `GeminiRefiner.kt`: implement `DialogueRefiner`, add `engineTag = "GEMINI_AI"` default parameter on `AiRefineResult.Success`, and expose `canAttemptNow(): Boolean`.

- [ ] **Step 4: Run tests to verify they pass**

Run: `.\gradlew.bat testDebugUnitTest --tests "com.example.aitranslator.translation.LocalLlmRefinerAndRouterTest" --tests "com.example.aitranslator.translation.GeminiMultiKeyAndQuotaTest"`
Expected: PASS.

---

### Task 5: Implement `AiRefinerRouter` for 3-Mode Routing & Seamless Gemini → Local Fallback

**Files:**
- Create: `app/src/main/java/com/example/aitranslator/translation/AiRefinerRouter.kt`
- Modify Test: `app/src/test/java/com/example/aitranslator/translation/LocalLlmRefinerAndRouterTest.kt`

**Interfaces:**
- Consumes: `DialogueRefiner`, `GeminiRefiner`, `LocalLlmRefiner`, `SettingsRepository`, `AiProviderMode`, `AiBatchConfig`, `ActiveAiBackend`.
- Produces:
  - `class AiRefinerRouter(private val geminiRefiner: GeminiRefiner, private val localRefiner: LocalLlmRefiner, ...)` implementing `DialogueRefiner`:
    - `val activeBackend: StateFlow<ActiveAiBackend>`
    - `fun isRefineAvailable(): Boolean`
    - `fun effectiveBatchConfig(): AiBatchConfig`
    - `suspend fun warmUpLocalIfNeeded()`
    - `suspend fun unloadLocal()`
    - `override fun cooldownRemainingMs(): Long`
    - `override suspend fun refineDialogueBatch(...): AiRefineResult`
    - `override fun close()`

- [ ] **Step 1: Add failing unit tests for `AiRefinerRouter` in `LocalLlmRefinerAndRouterTest.kt`**

Add tests covering:
1. `GEMINI_ONLY` calls Gemini only, never triggers Local AI even on `RateLimited`/`Skipped`, uses Gemini `AiSpeedProfile` batch config (`batchSize = 4`, `contextWindow = 7`).
2. `LOCAL_ONLY` calls Local AI directly without touching Gemini, reports `isRefineAvailable() == true` even with empty Gemini API keys when local model file exists, returns `cooldownRemainingMs() == 0L`, and uses local fast batch config (`minBatchWaitMs = 150L`, `fastBatchWaitMs = 50L`, `batchSize = 2`, `contextWindow = 4`).
3. `AUTO` uses Gemini while healthy (never loads Local AI) and **immediately falls back on the same batch** to Local AI when Gemini returns `RateLimited`, `Skipped` (quota exhausted / empty keys), or `TransientFailure` (offline), setting `activeBackend` to `LOCAL_FALLBACK` and `cooldownRemainingMs()` to `0L` while Gemini stays blocked.
4. **(Review Focus #2)** `AUTO` with no local model downloaded gracefully returns Gemini's `RateLimited` / `Skipped` result without crashing or switching to `LOCAL_FALLBACK`.

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat testDebugUnitTest --tests "com.example.aitranslator.translation.LocalLlmRefinerAndRouterTest"`
Expected: FAIL with unresolved `AiRefinerRouter`.

- [ ] **Step 3: Implement `AiRefinerRouter.kt`**

Implement exact routing rules from Spec §5.1, ensuring `AUTO` updates `activeBackend` to `LOCAL_LOADING` right before lazy local load and to `LOCAL_FALLBACK` on success, and automatically returns to `GEMINI` once `geminiRefiner.canAttemptNow()` becomes `true` again.

- [ ] **Step 4: Run tests to verify they pass**

Run: `.\gradlew.bat testDebugUnitTest --tests "com.example.aitranslator.translation.LocalLlmRefinerAndRouterTest"`
Expected: PASS.

---

### Task 6: Wire Dynamic Batching, `AiRefinerRouter`, OCR Local Fast-Path, and Service Lifecycle

**Files:**
- Modify: `app/src/main/java/com/example/aitranslator/translation/AiDialogueBatcher.kt:22-192`
- Modify: `app/src/main/java/com/example/aitranslator/translation/TranslationPipeline.kt:54-547`
- Modify: `app/src/main/java/com/example/aitranslator/livecaption/LiveCaptionCoordinator.kt:210-238`
- Modify: `app/src/main/java/com/example/aitranslator/overlay/SubtitleOverlayService.kt:140-215, 505-520`
- Modify Test: `app/src/test/java/com/example/aitranslator/translation/TranslationPipelineAndBatcherTest.kt`

**Interfaces:**
- Consumes: `AiRefinerRouter`, `LocalModelManager`, `LiteRtLmEngineAdapter`, `AiBatchConfig`, `ActiveAiBackend`.
- Produces:
  - `AiDialogueBatcher` accepts optional `batchConfigProvider: () -> AiBatchConfig` (defaulting to current `speedProfileProvider` + `batchSize` + `contextWindow` so all existing tests keep compiling untouched!).
  - `TranslationPipeline` adds overload/optional `appContext: Context? = null` constructor so `SubtitleOverlayService` wires real `LocalModelManager` + `LiteRtLmEngineAdapter`, while existing JVM unit tests continue working without Android `Context`.
  - `TranslationPipeline` exposes `val activeAiBackend: StateFlow<ActiveAiBackend>`, `fun isAiRefineAvailable(): Boolean`, `fun effectiveAiBatchConfig(): AiBatchConfig`, `suspend fun warmUpLocalAiIfNeeded()`, `suspend fun unloadLocalAi()`.

- [ ] **Step 1: Add failing tests in `TranslationPipelineAndBatcherTest.kt`**

Add 2 unit tests:
1. **(Review Focus #4)** `OCR mode in LOCAL_ONLY enqueues Local AI immediately after ML Kit without waiting for slow Google HTTP`: configure `aiProviderModeCode = LOCAL_ONLY`, `accurateTranslateOverride` with a `3_000L` ms delay, `fastTranslateOverride` returning ML Kit draft immediately, and verify `refineBatchOverride` is invoked within `250L` ms (not after `3_000L` ms) and updates `pipeline.subtitle`.
2. `AiDialogueBatcher adapts dynamically to local fast batchConfigProvider (batchSize=2, contextWindow=4, minBatchWaitMs=150L)`: verify a single enqueued line flushes after `150L` ms (instead of `1_600L` ms) and receives at most 4 context items.

- [ ] **Step 2: Run tests to verify they fail**

Run: `.\gradlew.bat testDebugUnitTest --tests "com.example.aitranslator.translation.TranslationPipelineAndBatcherTest"`
Expected: FAIL.

- [ ] **Step 3: Update `AiDialogueBatcher.kt`, `TranslationPipeline.kt`, `LiveCaptionCoordinator.kt`, and `SubtitleOverlayService.kt`**

- `AiDialogueBatcher`: read `val cfg = batchConfigProvider()` in `scheduleLocked()` and `flush()` for `minBatchWaitMs`, `fastBatchWaitMs`, `batchSize`, and `contextWindow`; add `val engineTag: String = "GEMINI_AI"` to `AiDialogueBatcher.RefinedItem` (keeping `onBatchRefined`'s 2-parameter signature 100% backward compatible) and copy `result.engineTag` into each emitted `RefinedItem`.
- `TranslationPipeline`:
  - Route `aiCooldownRemainingMs()` and `refineDialogueBatchWithAi()` through `aiRefinerRouter`.
  - Pass `isRefineEnabledProvider = { isAiRefineAvailable() }` and `batchConfigProvider = { effectiveAiBatchConfig() }` to `directAiBatcher`.
  - In `processFinalRequest`: when `!appendContext && committed && shouldSkipBlockingHttpForLocalOnly()`, skip awaiting `translateAccurate(text)` and call `enqueueDirectAiRefine(text, committedVi, appendContext = false)` immediately.
  - Close `aiRefinerRouter` inside `close()`.
- `LiveCaptionCoordinator`: pass `isRefineEnabledProvider = { translationPipeline.isAiRefineAvailable() }` and `batchConfigProvider = { translationPipeline.effectiveAiBatchConfig() }`; pass `item.engineTag` to `LiveCaptionLogger.logTranslateResult(...)`.
- `SubtitleOverlayService`:
  - Construct `TranslationPipeline(serviceScope, initialLang, applicationContext)`.
  - Launch background warm-up when `aiProviderMode == LOCAL_ONLY`, and observe `aiProviderMode` / `localLlmModelId` / `localLlmBackend` changes via `SettingsRepository.settings` to unload/re-warm cleanly.
  - Override `onTrimMemory(level)` to unload local AI if `level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL && SettingsRepository.settings.value.aiProviderMode == AiProviderMode.AUTO`.

- [ ] **Step 4: Run all unit tests to verify zero regressions**

Run: `.\gradlew.bat testDebugUnitTest`
Expected: ALL unit tests PASS.

---

### Task 7: Build Local AI Settings UI, SAF `.litertlm` Importer, and Overlay Status Indicator

**Files:**
- Create: `app/src/main/java/com/example/aitranslator/ui/LocalAiSection.kt`
- Modify: `app/src/main/java/com/example/aitranslator/ui/AiMovieTab.kt:150-600`
- Modify: `app/src/main/java/com/example/aitranslator/ui/MainScreen.kt:50-290`
- Modify: `app/src/main/java/com/example/aitranslator/ui/MainActivity.kt:20-115`
- Modify: `app/src/main/java/com/example/aitranslator/ui/TranslateTab.kt:215-245`
- Modify: `app/src/main/java/com/example/aitranslator/overlay/OverlayWindowController.kt:140-185`
- Modify: `app/src/main/java/com/example/aitranslator/overlay/OverlayUiComponents.kt:95-225`

**Interfaces:**
- Consumes: `AiProviderMode`, `LocalLlmBackendPreference`, `LocalLlmModelCatalog`, `LocalModelManager`, `LocalModelDownloadState`, `LocalLlmRefiner.testTranslateSample`, `TranslationPipeline.activeAiBackend`.
- Produces: Complete Material 3 UI inside **Phim & AI** tab (`LocalAiSection`), SAF `.litertlm` file import flow from `MainActivity`, updated **Dịch** summary card, and subtle `"⏳ Đang nạp AI Local..."` / `"⚡ AI Local"` indicator in `SubtitleOverlayContent`.

- [ ] **Step 1: Create `LocalAiSection.kt`**

Render cleanly inside `AiMovieTab`'s `"AI Ngữ cảnh"` card when `aiProviderMode` is `LOCAL_ONLY` or `AUTO`:
- Device compatibility line (shows `"✓ Thiết bị 64-bit · RAM ${totalRamGb}GB"` or warning banner if 32-bit unsupported).
- Backend choice buttons (`GPU (Nhanh nhất)` / `CPU`).
- Model preset dropdown with size + RAM recommendation badges (highlighting `⭐ S25 Ultra` for `Gemma 4 E2B` / `Qwen 3 4B`, and `Nhẹ · 8GB RAM` for `Qwen 3 1.7B`), plus any imported custom `.litertlm` files.
- Action row: `"Tải model"` (or `"Hủy tải"` + `LinearProgressIndicator` with `MB / MB` & `%` while downloading), `"Nhập file .litertlm"`, and `"Xóa"` when downloaded.
- `"Thử dịch nhanh"` button that runs a 1-sentence movie sample (using current `movieGenre` + `movieContextNote`) via `LocalLlmRefiner` off the main thread and displays translated result + latency (`ms`) + active backend (`GPU`/`CPU`), releasing the test engine afterwards so Settings doesn't hold RAM idle.

- [ ] **Step 2: Integrate provider mode selector & `LocalAiSection` into `AiMovieTab.kt`, `MainScreen.kt`, `MainActivity.kt`, and `TranslateTab.kt`**

- In `MainActivity.kt`: register `ActivityResultContracts.OpenDocument()` launching `arrayOf("*/*")` and passing the selected `Uri` callback into `MainScreen`.
- In `MainScreen.kt`: hoist `LocalModelManager(context)`, `downloadState`, and sample-test state so switching tabs keeps active downloads running and visible.
- In `AiMovieTab.kt`: rename card header to `"AI Ngữ cảnh (Gemini / Local)"`, add 3-button `AiProviderMode` row (`Chỉ Gemini` | `Tự động` | `Chỉ AI Local`), show Gemini controls for `GEMINI_ONLY` & `AUTO`, show `LocalAiSection` for `LOCAL_ONLY` & `AUTO`, and update the switch subtitle to reflect provider mode.
- In `TranslateTab.kt`: update `"Phim & AI"` summary row to show active provider mode + local model readiness.

- [ ] **Step 3: Wire `activeAiBackend` indicator into `OverlayWindowController.kt` and `OverlayUiComponents.kt`**

- Collect `translationPipeline.activeAiBackend` in `OverlayWindowController.initMainOverlay()` and pass it to `SubtitleOverlayContent`.
- In `SubtitleOverlayContent`, show `"⏳ Đang nạp AI Local..."` in the header row when `activeAiBackend == ActiveAiBackend.LOCAL_LOADING` and a compact `"⚡ AI Local"` chip when `activeAiBackend == ActiveAiBackend.LOCAL_FALLBACK` (and `hasVisibleText`).

- [ ] **Step 4: Verify compilation and tests**

Run: `.\gradlew.bat testDebugUnitTest assembleDebug`
Expected: `BUILD SUCCESSFUL` with zero Kotlin warnings (`extraWarnings = true`).

---

### Task 8: Full Verification (Unit Tests, Release R8 + ABI Split Build, APK Inspection, Config Cache)

**Files:**
- Verify only (no new source files unless fixing a build/R8 warning discovered during verification).

- [ ] **Step 1: Run complete JVM unit test suite**

Run: `.\gradlew.bat testDebugUnitTest`
Expected: 100% PASS across all test classes (existing + new Local AI tests).

- [ ] **Step 2: Run Debug & Release builds and verify Gradle configuration cache reuse**

Run: `.\gradlew.bat assembleDebug` then `.\gradlew.bat assembleRelease` (twice or verify configuration cache message).
Expected: Both `assembleDebug` and `assembleRelease` succeed with zero R8 missing-class errors and zero Kotlin warnings.

- [ ] **Step 3: Inspect generated Release APKs (`arm64-v8a` & `armeabi-v7a`)**

Verify via PowerShell `ZipFile`:
- `app-arm64-v8a-release*.apk` contains `lib/arm64-v8a/liblitertlm_jni.so`, does NOT contain any `.litertlm` file in `assets/`, and size stays around `~149–152 MB` (+~4 MB over previous ~145 MB).
- `app-armeabi-v7a-release*.apk` builds cleanly without `liblitertlm_jni.so` or errors.
- `app-debug.apk` keeps `lib/x86_64/liblitertlm_jni.so` and `lib/arm64-v8a/liblitertlm_jni.so`.
