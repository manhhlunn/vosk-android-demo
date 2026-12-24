# Design: Remove Russian, Optimize APK Size, and Refactor to 4-Tab Navigation

**Date:** 2026-12-22
**Status:** Approved

## 1. Intent & Why

The Android translator app currently bundles an unused Russian Vosk STT model (`44.1 MB`), packages all 7 native ABIs with R8 disabled (`239.85 MB` release APK), and packs every control—translation launcher, system permissions, movie/Gemini AI settings, and subtitle appearance controls—onto a single 862-line scrolling screen (`MainScreen.kt`).

This change removes Russian completely, cuts release APK size down to **~145–150 MB** while keeping English, Chinese, and Japanese 100% offline-ready out of the box, and splits the UI into **4 focused bottom navigation tabs** so users never have to scroll past unrelated settings.

## 2. Goals, Non-Goals, and Anti-Goals

### Goals
- Remove all Russian language support (`assets/model-ru`, `SourceLanguage.RUSSIAN`, and obsolete OCR-unsupported checks).
- Reduce release APK size from `239.85 MB` to **~145–150 MB** per ABI (`arm64-v8a` / `armeabi-v7a`) without sacrificing immediate offline capability for EN/ZH/JA.
- Split `MainScreen.kt` into 4 dedicated tabs behind a Material 3 `Scaffold` + `TopAppBar` + `NavigationBar`: **Dịch**, **Phim & AI**, **Phụ đề**, and **Quyền**.
- Improve daily usability: global running-status + Stop button in `TopAppBar`, pinned live subtitle preview in **Phụ đề**, contextual missing-permission warning and settings summary in **Dịch**, and mode-aware missing-permission badge on **Quyền**.

### Non-Goals
- Converting Vosk models (`en`, `cn`, `ja`) to on-demand downloads.
- Switching ML Kit OCR to unbundled Google Play Services (`play-services-mlkit-text-recognition*`).
- Changing the overlay window controller, Live Caption accessibility logic, or 3-tier translation pipeline behavior.
- Adding a full dark theme overhaul.

### Anti-Goals
- Breaking existing installations that previously saved `sourceLanguageCode = "ru"` in `SharedPreferences` (must seamlessly fall back to `ENGLISH`).
- Breaking `assembleDebug` on `x86_64` emulators.
- Stripping reflection/JNI classes needed by Vosk, JNA, ML Kit, OkHttp, or Compose under R8 release minification.
- Adding heavy dependencies such as `navigation-compose` or `material-icons-extended` that inflate APK size.

## 3. Constraints

- **Build stack:** AGP `9.3.2`, Kotlin `2.4.10` (`extraWarnings = true`), Compose BOM `2026.08.00`, Material 3, `minSdk = 24`, `compileSdk = 37`, `targetSdk = 37`.
- **Gradle Configuration Cache:** Enabled (`org.gradle.configuration-cache=true`). Any build-script logic for release ABI splits must remain configuration-cache compatible.
- **Zero new heavy dependencies:** Navigation state uses `rememberSaveable` + `BackHandler`; tab icons use tiny custom XML vector drawables.
- **Existing uncommitted changes:** The workspace already contains an uncommitted package refactor (`audio/`, `livecaption/`, `ocr/`, `overlay/`, `settings/`, `translation/`, `ui/`). Preserve all existing changes cleanly.

## 4. Approaches Considered & Selected

### A. Offline Models & Size Reduction
| Option | Estimated Release APK | Trade-off | Decision |
|---|---|---|---|
| On-demand Vosk download (EN/ZH/JA) | ~18–22 MB | Needs internet before first Audio use per language | Rejected |
| Hybrid (bundle EN, download ZH/JA) | ~60 MB | Needs internet for Chinese/Japanese Audio | Rejected |
| **Bundle EN/ZH/JA + cut RU + ABI splits + R8 + icon WebP** | **~145 MB (`arm64-v8a`) / ~143 MB (`armeabi-v7a`)** | Instant offline Audio & OCR for all 3 languages; cuts ~95 MB vs current APK | **Selected** |

### B. ML Kit OCR Packaging
| Option | Size Impact | Trade-off | Decision |
|---|---|---|---|
| **Keep bundled ML Kit OCR (`com.google.mlkit:text-recognition*`)** | Baseline (~5.4 MB) | 100% offline, works without Google Play Services | **Selected** |
| Switch to Play Services ML Kit OCR | -5.4 MB | Requires Google Play Services & initial download | Rejected |

### C. Native ABI Packaging
| Option | Size Impact | Trade-off | Decision |
|---|---|---|---|
| **Release ABI splits (`arm64-v8a`, `armeabi-v7a`); Debug keeps full ABIs** | -41 MB per release APK | Supports 64-bit & 32-bit devices in release; keeps `x86_64` emulator working in debug | **Selected** |
| `abiFilters("arm64-v8a")` for all variants | -41 MB, single APK | Cannot install on `x86_64` emulators or 32-bit phones | Rejected |
| Dual-ABI single APK (`arm64-v8a` + `armeabi-v7a`) | -29 MB (~157 MB) | 12 MB heavier than split APKs | Rejected |

### D. Navigation Structure
| Option | Tabs | Trade-off | Decision |
|---|---|---|---|
| 3 tabs (`Dịch`, `Phim & AI`, `Phụ đề`) | Permissions inline on `Dịch` | `Dịch` still scrolls and mixes controls with setup | Rejected |
| **4 tabs (`Dịch`, `Phim & AI`, `Phụ đề`, `Quyền`)** | Dedicated `Quyền` tab + badge | Uncluttered `Dịch` screen; clear separation of concerns | **Selected** |

## 5. Detailed Design

### 5.1 Russian Language Removal
1. Delete directory `app/src/main/assets/model-ru/` (`44.08 MB` compressed / `87.06 MB` raw).
2. In `settings/SourceLanguage.kt`:
   - Remove `SourceLanguage.RUSSIAN`.
   - Remove `isOcrSupported` property (all remaining entries—`ENGLISH`, `CHINESE`, `JAPANESE`—support OCR).
   - Retain `fromCode` / `fromVoskModel` fallback to `ENGLISH` so saved `"ru"` / `"model-ru"` preferences gracefully migrate to English.
3. In `ocr/OcrManager.kt`:
   - Remove `SourceLanguage.RUSSIAN` branch from `createRecognizer`.
4. In `overlay/SubtitleOverlayService.kt`:
   - Remove obsolete `if (!lang.isOcrSupported)` warning branch in `openOcrSelectorAndCapture`.
5. Keep defensive system-noise and script filters untouched (zero APK cost, protective behavior):
   - `LiveCaptionAccessibilityService.SYSTEM_CONTROLS` (filters Google Live Caption UI chrome).
   - `GoogleHttpTranslator.NON_LATIN_SCRIPT_REGEX` (rejects untranslated non-Latin script output).
6. Update `SettingsRepositoryTest.kt` to verify `SourceLanguage.entries` has 3 languages (`ENGLISH`, `CHINESE`, `JAPANESE`) and `SourceLanguage.fromCode("ru") == SourceLanguage.ENGLISH`.

### 5.2 APK Size Optimization (`app/build.gradle.kts`, ProGuard, Assets/Res)
1. **Release-only ABI splits**:
   - Configure `arm64-v8a` and `armeabi-v7a` split APKs for release builds while keeping debug builds unfiltered so `x86_64` emulators work seamlessly.
   - Exclude obsolete legacy JNA ABIs (`lib/armeabi/**`, `lib/mips/**`, `lib/mips64/**`) via `packaging.jniLibs.excludes`.
   - Keep `useLegacyPackaging = true` (already configured; compresses `.so` libraries inside the APK).
2. **R8 & Resource Shrinking**:
   - In `buildTypes.release`: enable `isMinifyEnabled = true` and `isShrinkResources = true`.
   - Update `app/proguard-rules.pro` to ensure Vosk, JNA, ML Kit (`com.google.mlkit.**` / `com.google.android.gms.**` consumer rules + any missing keeps), OkHttp, and Kotlin metadata/JSON parsing do not fail at runtime or produce R8 missing-class errors.
3. **Resource Locale Filtering**:
   - Add `androidResources { localeFilters += listOf("vi", "en") }` to strip unused Play Services/AndroidX strings in ~80 other locales.
4. **App Icon Compression**:
   - Convert `app/src/main/res/drawable/app_icon.jpg` (`1024x1024`, `523 KB`) to a resized `512x512` lossy WebP (`app/src/main/res/drawable/app_icon.webp`, ~15–25 KB) and delete `app_icon.jpg`. `AndroidManifest.xml` continues referencing `@drawable/app_icon`.

### 5.3 4-Tab Navigation Architecture (`ui/`)

#### Shell (`MainScreen.kt`)
- Enum `AppTab`:
  1. `TRANSLATE` — label `"Dịch"`, title `"Dịch trực tiếp"`
  2. `AI_MOVIE` — label `"Phim & AI"`, title `"Phim & Ngữ cảnh AI"`
  3. `SUBTITLE` — label `"Phụ đề"`, title `"Hiển thị phụ đề"`
  4. `PERMISSIONS` — label `"Quyền"`, title `"Quyền & Hệ thống"`
- Selected tab stored via `rememberSaveable { mutableStateOf(AppTab.TRANSLATE) }`.
- `BackHandler(enabled = selectedTab != AppTab.TRANSLATE) { selectedTab = AppTab.TRANSLATE }` so system Back from any secondary tab returns to `Dịch`.
- `Scaffold`:
  - **`topBar`**: Compact Material 3 `TopAppBar` displaying the active tab's title. When `isServiceRunning == true`, displays a compact running-status indicator (active mode, e.g. `"Đang chạy · AUDIO"`) and a quick `"Dừng"` action button on every tab.
  - **`bottomBar`**: Material 3 `NavigationBar` with 4 `NavigationBarItem`s using lightweight XML vector drawables (`ic_tab_translate`, `ic_tab_ai`, `ic_tab_subtitle`, `ic_tab_permissions`).
  - **Badge on `Quyền` tab**: Displays a red `Badge` with the count of missing required permissions for `settings.translationMode` (hidden when count is `0`).
- Hoisted ephemeral UI state: `isFetchingGeminiModels` and `geminiModelStatus` live in `MainScreen` so switching tabs while fetching or after fetching Gemini models does not lose status text.
- `AlertDialog` for `permissionNotice` remains at shell level.

#### Permission Requirement Model (`PermissionStatus.kt`)
Extract pure, unit-testable helper logic on `AppPermissionStatus`:
- `enum class AppPermissionType { OVERLAY, ACCESSIBILITY, AUDIO, NOTIFICATION }`
- `AppPermissionStatus.missingRequiredFor(mode: TranslationMode): List<AppPermissionType>`:
  - `AUDIO`: `OVERLAY`, `AUDIO`, `NOTIFICATION` (note: `notificationGranted` is already `true` on Android < 13)
  - `OCR`: `OVERLAY`, `NOTIFICATION`
  - `LIVE_CAPTION`: `OVERLAY`, `ACCESSIBILITY`, `NOTIFICATION`
- Used identically by:
  1. The `Quyền` tab badge count (`missingRequired.size`).
  2. The contextual warning banner on the `Dịch` tab.
  3. Highlighting required permissions for the active mode on the `Quyền` tab.

#### Tab 1: `Dịch` (`TranslateTab.kt`)
1. **Source Language Dropdown**: `EN`, `ZH`, `JA` (`"${lang.displayName} → Tiếng Việt"`), with `· Vosk ✓` suffix when bundled asset exists.
2. **Mode Selector**: 3 buttons (`Audio`, `OCR`, `Live Caption`).
3. **Primary CTA**: Full-width `Bật dịch (${currentMode.code})` or red `Dừng dịch` button.
4. **Contextual Missing-Permission Banner** (shown only when `missingRequiredFor(currentMode)` is non-empty): states which permissions are missing for the selected mode and provides a `"Cấp quyền"` button that navigates to `AppTab.PERMISSIONS`.
5. **Active Configuration Summary Card**:
   - Row for **Phim & AI**: summarizes Movie mode on/off, selected genre, Gemini AI on/off + model name. Tapping navigates to `AppTab.AI_MOVIE`.
   - Row for **Phụ đề**: summarizes font size (`sp`), background opacity (`%`), max lines, and Live Caption display style. Tapping navigates to `AppTab.SUBTITLE`.

#### Tab 2: `Phim & AI` (`AiMovieTab.kt`)
Scrollable layout with clear section cards:
1. **Phim & Hội thoại**: `Chế độ Phim / Hội thoại` switch, `Thể loại phim / Phong cách xưng hô` dropdown, `Ghi chú phim / xưng hô` text field.
2. **AI Ngữ cảnh (Gemini)**: `AI Ngữ cảnh (Gemini)` switch with daily quota subtitle (`Hôm nay: X/Y lượt · profile`). When enabled: `Tốc độ tinh chỉnh AI` selector, `Gemini API Key` field (show/hide toggle), `Model Gemini` dropdown (with `NEW` & recommendation badges) + `"Tải mới"` button, selected model recommendation hint, one-tap best-model suggestion, and fetch status message.

#### Tab 3: `Phụ đề` (`SubtitleStyleTab.kt`)
Two-zone vertical `Column`:
1. **Pinned top zone (non-scrolling)**: `SubtitleLivePreview(settings = settings)` with compact padding and bottom `HorizontalDivider`, so every slider/color/switch edit updates visibly in real time without scrolling.
2. **Scrollable bottom zone (`weight(1f).verticalScroll(...)`)**:
   - `Số dòng tối đa` (`2 / 3 / 4 dòng`)
   - `Vị trí hộp Live Caption` (`Đặt bên dưới / trên`, `Che đè`)
   - Switches: `Căn giữa phụ đề phim`, `Viền chữ & bóng đổ (Outline)`, `Hiện câu gốc (Audio / OCR)`
   - Sliders: `Cỡ chữ` (`14..40sp`), `Độ mờ nền hộp` (`0..100%`)
   - 3 `ColorPicker` controls: `Màu chữ gốc (Original)`, `Màu bản nháp (Draft)`, `Màu phụ đề chính (Final)`

#### Tab 4: `Quyền` (`PermissionsTab.kt`)
Scrollable layout with 2 sections:
1. **Quyền hệ thống**: 4 vertical cards for `Xuất hiện trên cùng`, `Accessibility`, `Micro (Audio)`, and `Thông báo`. Each card shows:
   - Permission title + status pill (`Đã cấp` green / `Chưa cấp` neutral or orange when required by current mode).
   - Short description explaining which mode(s) need it (e.g., `"Bắt buộc cho mọi chế độ"`, `"Cần cho chế độ Live Caption"`, `"Cần cho chế độ Audio"`, `"Hiển thị thông báo điều khiển (Android 13+)"`).
   - Tap to request runtime permission or open the corresponding Android settings screen (reusing existing `MainActivity` callbacks).
2. **Model giọng nói offline (Vosk)**: Compact info card listing `Tiếng Anh (EN)`, `Tiếng Trung (ZH)`, and `Tiếng Nhật (JA)` with bundled availability status (`Sẵn sàng offline` / `Không tìm thấy`), derived from `availableVoskModels`.

## 6. Decisions Left to the Builder

- Exact Gradle Kotlin DSL mechanism for activating ABI splits only on release builds while remaining compatible with AGP `9.3.2` and `org.gradle.configuration-cache=true` (verify with both `assembleDebug` and `assembleRelease`).
- Exact vector drawable SVG paths (`24x24dp`) for the 4 tab icons.
- Exact Material 3 card styling, spacing, and typography details within the existing light `MaterialTheme`.
- Whether to localize the 3 English strings in `ColorPickerDialog.kt` (`"Custom RGB"`, `"Apply"`, `"Cancel"`) to Vietnamese for UI consistency (builder's call; optional minor polish).
- Exact additional `-dontwarn` / `-keep` rules in `app/proguard-rules.pro` discovered during `assembleRelease` R8 verification.
