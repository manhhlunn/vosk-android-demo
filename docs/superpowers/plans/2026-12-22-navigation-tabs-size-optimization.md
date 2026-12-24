# Remove Russian, Optimize APK Size, and 4-Tab Navigation Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Remove Russian language support, reduce Release APK size from `239.85 MB` to `~145–150 MB` per ABI while keeping EN/ZH/JA offline-ready, and refactor the single-screen UI into 4 Material 3 bottom navigation tabs.

**Architecture:** First remove `assets/model-ru` and `SourceLanguage.RUSSIAN` so all remaining languages (`ENGLISH`, `CHINESE`, `JAPANESE`) support both Vosk offline audio and ML Kit OCR. Next optimize `app/build.gradle.kts`, `app/proguard-rules.pro`, and `app_icon` for release-only ABI splits (`arm64-v8a`, `armeabi-v7a`), R8 minification + resource shrinking, locale filtering, and WebP icon compression. Finally extract mode-aware permission requirement logic and split `MainScreen.kt` into a `Scaffold` (`TopAppBar` + 4-tab `NavigationBar` with custom vector icons) backed by 4 dedicated tab screens (`TranslateTab`, `AiMovieTab`, `SubtitleStyleTab`, `PermissionsTab`).

**Tech Stack:** Kotlin `2.4.10` (`extraWarnings = true`), AGP `9.3.2`, Jetpack Compose BOM `2026.08.00` (Material 3), Vosk Android `0.3.75`, ML Kit Translate `17.0.3` & Text Recognition `16.0.1`, JUnit 4, Python Pillow (for one-time WebP icon conversion).

**Spec:** [2026-12-22-navigation-tabs-size-optimization-design.md](file:///d:/vosk-android-demo/docs/superpowers/specs/2026-12-22-navigation-tabs-size-optimization-design.md)

## Global Constraints

- Build stack: AGP `9.3.2`, Kotlin `2.4.10` with `extraWarnings = true` (zero unused parameters/variables/imports allowed), Compose BOM `2026.08.00`, `minSdk = 24`, `compileSdk = 37`, `targetSdk = 37`.
- Gradle Configuration Cache (`org.gradle.configuration-cache=true`) must remain working for both `assembleDebug` and `assembleRelease`.
- Do NOT add heavy dependencies (`navigation-compose`, `material-icons-extended`, etc.). Tab navigation uses `rememberSaveable` + `BackHandler`; tab icons use lightweight XML vector drawables.
- Keep `assets/model-en`, `assets/model-cn`, `assets/model-ja` and bundled ML Kit OCR (`com.google.mlkit:text-recognition*`) offline inside the APK.
- Preserve existing uncommitted workspace changes in git — do NOT run `git add -A` or commit unrelated dirty files automatically; verify with Gradle tests/builds and leave final git commits to the user.
- Keep defensive filters in `LiveCaptionAccessibilityService.SYSTEM_CONTROLS` and `GoogleHttpTranslator.NON_LATIN_SCRIPT_REGEX` untouched.
- Keep existing `MainActivity` permission request / `permissionNotice` flow and light `MaterialTheme` intact.

## Review Focus

1. **Upgrading user with saved `"ru"` / `"model-ru"` preferences:** `SourceLanguage.fromCode("ru")` and `SourceLanguage.fromVoskModel("model-ru")` must fall back to `SourceLanguage.ENGLISH` without throwing or producing invalid state — pinned in Task 1 (`SettingsRepositoryTest`).
2. **Running mode vs selected mode mismatch in `TopAppBar`:** If the service is actively running `LIVE_CAPTION` while the user selects `AUDIO` on the `Dịch` tab without restarting, the `TopAppBar` pill must display `SubtitleOverlayService.activeMode` (the running mode) and `"Dừng"` must stop the running service — enforced in Task 5 (`MainScreen.kt`).
3. **Mode switching updates permission badge & contextual banner accurately:** Partial permissions (e.g., `Overlay` granted, `Micro` & `Accessibility` missing, `Notification` granted on API < 33) must produce exact per-mode missing lists (`AUDIO` -> `[AUDIO]`, `OCR` -> `[]`, `LIVE_CAPTION` -> `[ACCESSIBILITY]`) — pinned in Task 3 (`PermissionStatusCheckerTest`).
4. **R8 minification & resource shrinking breaking JNI/reflection/resources in Release:** Release build must compile with `isMinifyEnabled = true` and `isShrinkResources = true` with zero missing-class errors and retain Vosk/JNA/ML Kit/OkHttp keeps plus `@drawable/app_icon` — verified in Task 2 and Task 5 via `assembleRelease` and APK inspection.
5. **Debug build `x86_64` emulator support & Gradle configuration cache with release-only ABI splits:** `assembleDebug` must keep `lib/x86_64/libvosk.so` and reuse configuration cache across consecutive runs, while `assembleRelease` produces separate `arm64-v8a` (~145 MB) and `armeabi-v7a` (~143 MB) APKs without `x86`/`x86_64`/`model-ru` — verified in Task 2.

---

### Task 1: Remove Russian Language Support & Obsolete OCR-Unsupported Checks

**Files:**
- Delete: `app/src/main/assets/model-ru/` (entire directory)
- Modify: `app/src/main/java/com/example/aitranslator/settings/SourceLanguage.kt`
- Modify: `app/src/main/java/com/example/aitranslator/ocr/OcrManager.kt:95-102`
- Modify: `app/src/main/java/com/example/aitranslator/overlay/SubtitleOverlayService.kt:421-432`
- Modify: `app/src/main/java/com/example/aitranslator/ui/MainScreen.kt:160-186`
- Test: `app/src/test/java/com/example/aitranslator/settings/SettingsRepositoryTest.kt`

**Interfaces:**
- Produces: `enum class SourceLanguage(val code: String, val displayName: String, val voskModelDir: String, val mlKitCode: String, val googleTranslateCode: String, val promptLanguageName: String, val usesSpaceSeparatedWords: Boolean)` with exactly 3 entries: `ENGLISH`, `CHINESE`, `JAPANESE`. `SourceLanguage.fromCode("ru")` and `SourceLanguage.fromVoskModel("model-ru")` return `SourceLanguage.ENGLISH`.

- [ ] **Step 1: Update `SettingsRepositoryTest.kt` with failing Russian-removal & fallback assertions**

Replace the `SourceLanguage` assertions in `SourceLanguage and TranslationMode map codes properly` so the test asserts:
```kotlin
assertEquals(
    listOf(SourceLanguage.ENGLISH, SourceLanguage.CHINESE, SourceLanguage.JAPANESE),
    SourceLanguage.entries
)
assertEquals(SourceLanguage.ENGLISH, SourceLanguage.fromCode("en"))
assertEquals(SourceLanguage.CHINESE, SourceLanguage.fromVoskModel("model-cn"))
assertEquals(SourceLanguage.JAPANESE, SourceLanguage.fromVoskModel("model-ja"))
assertEquals(SourceLanguage.ENGLISH, SourceLanguage.fromCode("ru"))
assertEquals(SourceLanguage.ENGLISH, SourceLanguage.fromVoskModel("model-ru"))
assertEquals(SourceLanguage.ENGLISH, SourceLanguage.fromCode("unknown"))
```
Remove all `isOcrSupported` assertions.

- [ ] **Step 2: Run unit test to verify it fails**

Run: `.\gradlew.bat testDebugUnitTest --tests "com.example.aitranslator.settings.SettingsRepositoryTest" --console=plain`
Expected: FAIL because `SourceLanguage.entries` still contains `RUSSIAN` and `fromCode("ru")` returns `RUSSIAN`.

- [ ] **Step 3: Delete `app/src/main/assets/model-ru` and remove `RUSSIAN` & `isOcrSupported` across code**

- Delete directory `app/src/main/assets/model-ru` recursively.
- In `SourceLanguage.kt`: remove `val isOcrSupported: Boolean`, remove `isOcrSupported = ...` from `ENGLISH`/`CHINESE`/`JAPANESE`, and remove the `RUSSIAN` enum entry. Keep `fromCode` and `fromVoskModel` fallback to `ENGLISH`.
- In `OcrManager.kt`: change `SourceLanguage.ENGLISH, SourceLanguage.RUSSIAN ->` in `createRecognizer` to `SourceLanguage.ENGLISH ->`.
- In `SubtitleOverlayService.kt`: remove lines 427–430 (`val lang = ...; if (!lang.isOcrSupported) { ... }`).
- In `MainScreen.kt`: remove `if (!lang.isOcrSupported) append(" · Chưa có OCR")` (simplify `suffix` to `if (hasVosk) " · Vosk ✓" else ""`) and remove the `if (currentMode == TranslationMode.OCR && !selectedLanguage.isOcrSupported)` warning block.

- [ ] **Step 4: Run full unit test suite to verify Task 1 passes with zero warnings**

Run: `.\gradlew.bat testDebugUnitTest --console=plain`
Expected: `BUILD SUCCESSFUL` with all unit tests passing, and `Test-Path app\src\main\assets\model-ru` returns `False`.

---

### Task 2: Optimize Release APK Size (ABI Splits, R8, Locale Filter, WebP Icon)

**Files:**
- Delete: `app/src/main/res/drawable/app_icon.jpg`
- Create: `app/src/main/res/drawable/app_icon.webp`
- Modify: `app/build.gradle.kts`
- Modify: `app/proguard-rules.pro`

**Interfaces:**
- Produces:
  - `@drawable/app_icon` backed by `app/src/main/res/drawable/app_icon.webp` (`512x512`, lossy WebP Q85, `< 40 KB`).
  - Release build outputs `app-arm64-v8a-release-unsigned.apk` (`~140–150 MB`) and `app-armeabi-v7a-release-unsigned.apk` (`~138–148 MB`) with R8 + resource shrinking enabled and `localeFilters = ["vi", "en"]`.
  - Debug build output `app-debug.apk` keeps `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64` (excludes dead `armeabi`, `mips`, `mips64`) so `x86_64` emulators keep working.

- [ ] **Step 1: Convert `app_icon.jpg` to `512x512` WebP and delete the original JPEG**

Run Python Pillow script to resize `app/src/main/res/drawable/app_icon.jpg` with `Image.Resampling.LANCZOS` to `(512, 512)` and save as `app/src/main/res/drawable/app_icon.webp` (`format="WEBP"`, `quality=85`, `method=6`), then remove `app/src/main/res/drawable/app_icon.jpg`.
Verify: `app_icon.webp` exists and size is `< 40 KB`.

- [ ] **Step 2: Configure release-only ABI splits, R8, locale filter, and legacy ABI excludes in `app/build.gradle.kts`**

In `app/build.gradle.kts`:
- Compute release-split flag cleanly (configuration-cache compatible):
  ```kotlin
  val isReleaseTaskRequested = gradle.startParameter.taskNames.any {
      it.contains("release", ignoreCase = true)
  }
  ```
- Inside `android { ... }`:
  - Add `androidResources { localeFilters += listOf("vi", "en") }`.
  - In `buildTypes.release`: set `isMinifyEnabled = true` and `isShrinkResources = true`.
  - Add `splits { abi { isEnable = isReleaseTaskRequested; reset(); include("arm64-v8a", "armeabi-v7a"); isUniversalApk = false } }`.
  - In `packaging.jniLibs`: keep `useLegacyPackaging = true` and add `excludes += setOf("**/armeabi/**", "**/mips/**", "**/mips64/**")`.

- [ ] **Step 3: Harden `app/proguard-rules.pro` for R8 release minification**

Inspect/update `app/proguard-rules.pro` keeping existing Vosk + JNA rules, and add any needed `-dontwarn` / `-keep` rules surfaced by R8 (e.g. `org.json.**`, `com.google.mlkit.**`, OkHttp/Conscrypt/BouncyCastle optional platform classes if R8 warns, keeping rules minimal and targeted).

- [ ] **Step 4: Build Release & Debug APKs, verify Configuration Cache, and inspect APK breakdown**

Run:
1. `.\gradlew.bat assembleRelease --console=plain` -> Expected: `BUILD SUCCESSFUL` with zero R8 errors; outputs `app-arm64-v8a-release-unsigned.apk` and `app-armeabi-v7a-release-unsigned.apk`.
2. `.\gradlew.bat assembleDebug --console=plain` twice -> Expected: `BUILD SUCCESSFUL`, second run reports `Configuration cache entry reused`.
3. Inspect zip entries of `app-arm64-v8a-release-unsigned.apk`, `app-armeabi-v7a-release-unsigned.apk`, and `app-debug.apk`:
   - `app-arm64-v8a-release-unsigned.apk`: size `~140–150 MB`, contains `lib/arm64-v8a/*` only, contains `assets/model-en`, `assets/model-cn`, `assets/model-ja`, does NOT contain `assets/model-ru` or `lib/x86*` or `lib/armeabi-v7a`.
   - `app-armeabi-v7a-release-unsigned.apk`: size `~138–148 MB`, contains `lib/armeabi-v7a/*` only.
   - `app-debug.apk`: contains `lib/x86_64/libvosk.so` and does NOT contain `assets/model-ru` or `lib/mips*`.

---

### Task 3: Mode-Aware Permission Requirement Helper & Unit Tests

**Files:**
- Modify: `app/src/main/java/com/example/aitranslator/ui/PermissionStatus.kt`
- Test: `app/src/test/java/com/example/aitranslator/ui/PermissionStatusCheckerTest.kt`

**Interfaces:**
- Consumes: `TranslationMode` from `com.example.aitranslator.settings.TranslationMode`.
- Produces:
  - `enum class AppPermissionType(val label: String, val modeUsageHint: String)` with entries:
    - `OVERLAY("Xuất hiện trên cùng", "Bắt buộc cho mọi chế độ để hiển thị phụ đề nổi")`
    - `ACCESSIBILITY("Accessibility", "Bắt buộc cho chế độ Live Caption để đọc phụ đề hệ thống")`
    - `AUDIO("Micro (Audio)", "Bắt buộc cho chế độ Audio để thu âm thanh nội bộ")`
    - `NOTIFICATION("Thông báo", "Hiển thị thông báo điều khiển nhanh (Android 13+)")`
  - `AppPermissionStatus.isGranted(type: AppPermissionType): Boolean`
  - `AppPermissionStatus.requiredFor(mode: TranslationMode): List<AppPermissionType>`
  - `AppPermissionStatus.missingRequiredFor(mode: TranslationMode): List<AppPermissionType>`

- [ ] **Step 1: Add failing unit tests in `PermissionStatusCheckerTest.kt`**

Add tests pinning all 3 modes across all-missing, partial-missing, and all-granted cases (including pre-Android-13 where `notificationGranted = true`):
```kotlin
@Test
fun `missingRequiredFor returns mode-specific missing permissions`() {
    val noneGranted = AppPermissionStatus(
        overlayGranted = false,
        accessibilityGranted = false,
        audioGranted = false,
        notificationGranted = false
    )
    assertEquals(
        listOf(AppPermissionType.OVERLAY, AppPermissionType.AUDIO, AppPermissionType.NOTIFICATION),
        noneGranted.missingRequiredFor(TranslationMode.AUDIO)
    )
    assertEquals(
        listOf(AppPermissionType.OVERLAY, AppPermissionType.NOTIFICATION),
        noneGranted.missingRequiredFor(TranslationMode.OCR)
    )
    assertEquals(
        listOf(AppPermissionType.OVERLAY, AppPermissionType.ACCESSIBILITY, AppPermissionType.NOTIFICATION),
        noneGranted.missingRequiredFor(TranslationMode.LIVE_CAPTION)
    )

    val overlayAndNotifOnly = AppPermissionStatus(
        overlayGranted = true,
        accessibilityGranted = false,
        audioGranted = false,
        notificationGranted = true
    )
    assertEquals(listOf(AppPermissionType.AUDIO), overlayAndNotifOnly.missingRequiredFor(TranslationMode.AUDIO))
    assertEquals(emptyList<AppPermissionType>(), overlayAndNotifOnly.missingRequiredFor(TranslationMode.OCR))
    assertEquals(
        listOf(AppPermissionType.ACCESSIBILITY),
        overlayAndNotifOnly.missingRequiredFor(TranslationMode.LIVE_CAPTION)
    )

    val allGranted = AppPermissionStatus(
        overlayGranted = true,
        accessibilityGranted = true,
        audioGranted = true,
        notificationGranted = true
    )
    assertTrue(allGranted.missingRequiredFor(TranslationMode.AUDIO).isEmpty())
    assertTrue(allGranted.missingRequiredFor(TranslationMode.OCR).isEmpty())
    assertTrue(allGranted.missingRequiredFor(TranslationMode.LIVE_CAPTION).isEmpty())
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat testDebugUnitTest --tests "com.example.aitranslator.ui.PermissionStatusCheckerTest" --console=plain`
Expected: FAIL (compile error: unresolved `AppPermissionType` / `missingRequiredFor`).

- [ ] **Step 3: Implement `AppPermissionType` and helper methods in `PermissionStatus.kt`**

Add `enum class AppPermissionType(val label: String, val modeUsageHint: String)` and member methods `isGranted`, `requiredFor`, and `missingRequiredFor` on `AppPermissionStatus` matching the exact mapping in the Interfaces block.

- [ ] **Step 4: Run tests to verify pass**

Run: `.\gradlew.bat testDebugUnitTest --tests "com.example.aitranslator.ui.PermissionStatusCheckerTest" --console=plain`
Expected: `BUILD SUCCESSFUL` (all tests pass).

---

### Task 4: Tab Vector Icons & Shared UI Components

**Files:**
- Create: `app/src/main/res/drawable/ic_tab_translate.xml`
- Create: `app/src/main/res/drawable/ic_tab_ai.xml`
- Create: `app/src/main/res/drawable/ic_tab_subtitle.xml`
- Create: `app/src/main/res/drawable/ic_tab_permissions.xml`
- Create: `app/src/main/java/com/example/aitranslator/ui/SharedUiComponents.kt`
- Modify: `app/src/main/java/com/example/aitranslator/ui/ColorPickerDialog.kt` (optional Vietnamese localization of `"Custom RGB"`, `"Apply"`, `"Cancel"`)

**Interfaces:**
- Produces in `com.example.aitranslator.ui`:
  - `internal enum class AppTab(val label: String, val topBarTitle: String, @DrawableRes val iconRes: Int)`:
    - `TRANSLATE("Dịch", "Dịch trực tiếp", R.drawable.ic_tab_translate)`
    - `AI_MOVIE("Phim & AI", "Phim & Ngữ cảnh AI", R.drawable.ic_tab_ai)`
    - `SUBTITLE("Phụ đề", "Hiển thị phụ đề", R.drawable.ic_tab_subtitle)`
    - `PERMISSIONS("Quyền", "Quyền & Hệ thống", R.drawable.ic_tab_permissions)`
  - `internal fun SectionTitle(text: String)`
  - `internal fun SettingSwitchRow(title: String, subtitle: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit)`
  - `internal fun ModeChoiceButton(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit)`

- [ ] **Step 1: Create 4 minimal `24dp x 24dp` XML vector drawables for the 4 bottom navigation tabs**

Create `ic_tab_translate.xml` (translate/play icon), `ic_tab_ai.xml` (sparkle/stars AI icon), `ic_tab_subtitle.xml` (closed-caption box icon), and `ic_tab_permissions.xml` (shield-check icon) using standard Android `vector` XML (`viewportWidth="24"`, `viewportHeight="24"`, `android:tint="?android:attr/textColorPrimary"` or white paths tinted by Material 3 `Icon`).

- [ ] **Step 2: Create `SharedUiComponents.kt` and localize `ColorPickerDialog.kt` strings**

- Define `AppTab`, `SectionTitle`, `SettingSwitchRow`, and `ModeChoiceButton` in `SharedUiComponents.kt`.
- In `ColorPickerDialog.kt`, update `"Custom RGB"` -> `"Tùy chỉnh màu RGB"`, `"Apply"` -> `"Áp dụng"`, `"Cancel"` -> `"Hủy"`, and `"Red"`/`"Green"`/`"Blue"` -> `"Đỏ"`/`"Xanh lá"`/`"Xanh dương"`.

- [ ] **Step 3: Verify compilation**

Run: `.\gradlew.bat compileDebugKotlin --console=plain`
Expected: `BUILD SUCCESSFUL` with zero Kotlin compiler errors or warnings.

---

### Task 5: Build the 4 Tab Screens & Refactor `MainScreen.kt` Shell

**Files:**
- Create: `app/src/main/java/com/example/aitranslator/ui/TranslateTab.kt`
- Create: `app/src/main/java/com/example/aitranslator/ui/AiMovieTab.kt`
- Create: `app/src/main/java/com/example/aitranslator/ui/SubtitleStyleTab.kt`
- Create: `app/src/main/java/com/example/aitranslator/ui/PermissionsTab.kt`
- Modify: `app/src/main/java/com/example/aitranslator/ui/MainScreen.kt`

**Interfaces:**
- Consumes:
  - `AppTab`, `SectionTitle`, `SettingSwitchRow`, `ModeChoiceButton` from `SharedUiComponents.kt`.
  - `AppPermissionStatus`, `AppPermissionType`, `missingRequiredFor`, `requiredFor`, `isGranted` from `PermissionStatus.kt`.
  - `ColorPicker` from `ColorPickerDialog.kt`.
  - `SubtitleOverlayService.isRunning` and `SubtitleOverlayService.activeMode`.
  - Existing `MainScreen(...)` signature called by `MainActivity.kt` (keep signature unchanged so `MainActivity.kt` needs zero breaking edits!).
- Produces:
  - `internal fun TranslateTab(settings: SubtitleSettings, availableVoskModels: Set<String>, isServiceRunning: Boolean, missingPermissions: List<AppPermissionType>, onStartTranslation: (TranslationMode) -> Unit, onStopTranslation: () -> Unit, onNavigateToTab: (AppTab) -> Unit)`
  - `internal fun AiMovieTab(settings: SubtitleSettings, isFetchingGeminiModels: Boolean, geminiModelStatus: String?, onFetchGeminiModels: () -> Unit)`
  - `internal fun SubtitleStyleTab(settings: SubtitleSettings)`
  - `internal fun PermissionsTab(currentMode: TranslationMode, permissionStatus: AppPermissionStatus, availableVoskModels: Set<String>, onOpenOverlayPermission: () -> Unit, onOpenAccessibilitySettings: () -> Unit, onRequestAudioPermission: () -> Unit, onRequestNotificationPermission: () -> Unit)`

- [ ] **Step 1: Implement `TranslateTab.kt`**

Scrollable screen containing:
1. Source language `ExposedDropdownMenuBox` (`"${lang.displayName} → Tiếng Việt"`, dropdown items showing `· Vosk ✓` when bundled).
2. Translation mode 3-button row (`Audio`, `OCR`, `Live Caption`).
3. Full-width CTA button: `"Dừng dịch"` (red `0xFFD32F2F`) when `isServiceRunning`, else `"Bật dịch (${currentMode.code})"`.
4. Contextual missing-permission warning card (rendered only when `missingPermissions.isNotEmpty()`): lists missing permission labels (`missingPermissions.joinToString(", ") { it.label }`) for the selected mode with a `"Mở tab Quyền"` button calling `onNavigateToTab(AppTab.PERMISSIONS)`.
5. Compact active-configuration summary card (`"Cấu hình đang áp dụng"`) with 2 clickable rows separated by a divider:
   - **Phim & AI** row: shows `movieMode` on/off, `movieGenre.displayName`, and Gemini status (`settings.geminiModel` if enabled else `"Tắt AI"`), tapping calls `onNavigateToTab(AppTab.AI_MOVIE)`.
   - **Phụ đề** row: shows `"${settings.textSize.toInt()}sp · Nền ${(settings.bgOpacity * 100).toInt()}% · ${settings.maxSubtitleLines} dòng · ${settings.liveCaptionDisplayStyle.displayName}"`, tapping calls `onNavigateToTab(AppTab.SUBTITLE)`.

- [ ] **Step 2: Implement `AiMovieTab.kt`**

Scrollable screen organizing movie context and Gemini AI settings into two clean cards:
1. Card 1 (`"Phim & Ngữ cảnh hội thoại"`): `Chế độ Phim / Hội thoại` switch, `Thể loại phim / Phong cách xưng hô` dropdown, `Ghi chú phim / xưng hô (tùy chọn)` text field.
2. Card 2 (`"AI Ngữ cảnh (Gemini)"`): `AI Ngữ cảnh (Gemini)` switch + daily quota subtitle; when enabled, shows `Tốc độ tinh chỉnh AI` selector, `Gemini API Key` field (show/hide toggle), `Model Gemini` dropdown with `NewModelBadge` & `ModelRecommendationBadge` + `"Tải mới"` button calling `onFetchGeminiModels()`, selected model hint, one-tap best-model suggestion, and `geminiModelStatus`.

- [ ] **Step 3: Implement `SubtitleStyleTab.kt`**

Two-zone `Column(modifier = Modifier.fillMaxSize())`:
1. Pinned top header (non-scrolling) containing `SubtitleLivePreview(settings = settings)` with horizontal/vertical padding and a bottom `HorizontalDivider`.
2. Scrollable lower zone (`Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp)`) containing `Số dòng tối đa` (`2/3/4`), `Vị trí hộp Live Caption`, switches (`Căn giữa phụ đề phim`, `Viền chữ & bóng đổ (Outline)`, `Hiện câu gốc (Audio / OCR)`), `Cỡ chữ` slider (`14f..40f`), `Độ mờ nền hộp` slider (`0f..1f`), and the 3 `ColorPicker` rows.

- [ ] **Step 4: Implement `PermissionsTab.kt`**

Scrollable screen with 2 sections:
1. `"Quyền hệ thống (${currentMode.displayName})"`: 4 detailed cards for `AppPermissionType.entries`, each showing:
   - `type.label`, status pill (`"Đã cấp"` green / `"Cần cho ${currentMode.displayName}"` orange-red if missing & required by `currentMode` / `"Chưa cấp"` neutral gray).
   - `type.modeUsageHint`.
   - Click action wired to the corresponding `MainActivity` callback (`onOpenOverlayPermission`, `onOpenAccessibilitySettings`, `onRequestAudioPermission`, `onRequestNotificationPermission`).
2. `"Model giọng nói offline (Vosk)"`: read-only status card listing `SourceLanguage.entries` (`Tiếng Anh (EN)`, `Tiếng Trung (ZH)`, `Tiếng Nhật (JA)`), each showing `"Sẵn sàng offline"` (green) when `availableVoskModels.contains(lang.voskModelDir)` else `"Thiếu asset"`.

- [ ] **Step 5: Refactor `MainScreen.kt` into the 4-tab `Scaffold` shell**

Update `MainScreen.kt` (preserving exact public/internal function signature called by `MainActivity.kt`):
- Collect `settings`, `isServiceRunning`, and `activeServiceMode` (`SubtitleOverlayService.activeMode.collectAsState()`).
- Hold `selectedTab` via `rememberSaveable { mutableStateOf(AppTab.TRANSLATE) }`.
- Add `BackHandler(enabled = selectedTab != AppTab.TRANSLATE) { selectedTab = AppTab.TRANSLATE }`.
- Hold `isFetchingGeminiModels` and `geminiModelStatus` (and `fetchGeminiModels` action) at shell level so switching tabs preserves fetch progress/status.
- Compute `missingRequired = permissionStatus.missingRequiredFor(settings.translationMode)`.
- Keep `permissionNotice` `AlertDialog`.
- Render `Scaffold`:
  - `topBar`: `TopAppBar` showing `selectedTab.topBarTitle`, and in `actions` when `isServiceRunning` is true: a compact active-mode status badge (`"● ${activeServiceMode.displayName}"`) + quick `"Dừng"` `TextButton` calling `onStopTranslation()`.
  - `bottomBar`: `NavigationBar` rendering `AppTab.entries`. For `AppTab.PERMISSIONS`, wrap `Icon(painterResource(tab.iconRes), contentDescription = tab.label)` in `BadgedBox` showing `Badge { Text("${missingRequired.size}") }` when `missingRequired.isNotEmpty()`.
  - Content area (`Box(Modifier.fillMaxSize().padding(innerPadding))`): switch on `selectedTab` to render `TranslateTab`, `AiMovieTab`, `SubtitleStyleTab`, or `PermissionsTab`.

- [ ] **Step 6: Full verification (Unit Tests, Lint, Debug APK, Release Split APKs & Size Check)**

Run:
1. `.\gradlew.bat testDebugUnitTest lintDebug assembleDebug --console=plain`
   Expected: `BUILD SUCCESSFUL`, all unit tests pass, zero Kotlin extra-warning regressions, zero lint errors, and `app/build/outputs/apk/debug/app-debug.apk` contains `lib/x86_64/libvosk.so` without `assets/model-ru`.
2. `.\gradlew.bat assembleRelease --console=plain`
   Expected: `BUILD SUCCESSFUL` with zero R8 errors.
3. Verify final Release APK files and sizes:
   - `app/build/outputs/apk/release/app-arm64-v8a-release-unsigned.apk` (`~140–150 MB`, no `model-ru`, no `x86`/`x86_64`/`armeabi-v7a`, `app_icon` WebP `< 40 KB`)
   - `app/build/outputs/apk/release/app-armeabi-v7a-release-unsigned.apk` (`~138–148 MB`, no `model-ru`, no `x86`/`x86_64`/`arm64-v8a`)
