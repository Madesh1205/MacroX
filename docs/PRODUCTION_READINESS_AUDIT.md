# MacroX — Production Readiness Audit (Phase 0)

- **Repository:** `Madesh1205/MacroX`
- **Audited Release / Baseline:** `v1.3.6` (`app/build.gradle.kts` baseline `1.3.5` / `versionCode = 9`; automated release resolver targets `v1.3.6` / `versionCode = 10`)
- **Application ID:** `com.aistudio.gamemacro.kqvnpx`
- **Target / Compile / Min SDK:** `targetSdk = 36` (Android 16), `compileSdk = 36.1`, `minSdk = 29` (Android 10)
- **Audit Scope:** Read-only architectural, functional, security, privacy, Android 12–16 compatibility, CI/CD, Play Protect, and Google Play compliance audit (no application code, build files, manifest, or database modified).
- **Production Readiness Verdict:** **`NOT READY`**

---

## 1. Executive Summary

MacroX is an ambitious, feature-rich offline Android touch-macro recorder and replayer (63 Kotlin files / 26,335 LOC across Jetpack Compose UI, Room + DataStore persistence, an `AccessibilityService`, a unified `WindowManager` floating overlay service, and a dual-backend "Direct Mode" engine supporting Shizuku, Android 11+ Wireless ADB with pure-Kotlin SPAKE2+TLS 1.3, and USB ADB via a UID 2000 `app_process` helper).

The engineering foundation shows thoughtful unit-level design in several areas—such as pure-JVM scheduling (`GestureScheduler`), strict JSON IPC framing (`DirectIpcProtocol`), constant-time session token verification, atomic quick-save orchestration (`QuickSaveRecordingHandler`), and a guarded GitHub Actions release pipeline (`release_apk_validator.py`, `auto_release_version.py`).

However, **MacroX is `NOT READY` for Google Play production or general consumer release** due to six **Critical** blockers and eight **High**-severity engineering/security issues:

1. **Google Play Policy Blockers (Critical):**
   - **No AccessibilityService Prominent Disclosure or affirmative consent dialog** before redirecting users to Android Accessibility Settings (`HomeScreen.kt`, `SettingsScreen.kt`, `RecordingScreen.kt`, `HelpScreen.kt`, `PermissionsManager.kt`).
   - **Privileged shell / hidden-API Direct Mode architecture bundled in the default APK** (`app_process`, reflection on hidden `InputManager.injectInputEvent` / `ServiceManager` / `IActivityManager`, raw `/dev/input/eventX` reading, embedded ADB TLS client, and `ShizukuProvider` with `INTERACT_ACROSS_USERS_FULL`). This combination violates Google Play's restricted-API/device-abuse policies and is a primary trigger for **Google Play Protect** warnings/blocks on sideloaded APKs.
   - **Placeholder AI Studio `applicationId`** (`com.aistudio.gamemacro.kqvnpx`) hardcoded across code, scripts, and CI (cannot be changed after first Play Store publish).
   - **No Android App Bundle (`.aab`) build**, R8 minification disabled (`isMinifyEnabled = false`), and **no Privacy Policy** or Play Console declaration assets (`AccessibilityService`, `FOREGROUND_SERVICE_SPECIAL_USE`, Data Safety).
2. **Unverified Real-Device Behavior (Critical):**
   - Although 121 JVM/Robolectric unit tests exist, there is **zero physical-device instrumented or manual QA verification** across Android 12–16 and major OEM skins (ColorOS/Realme UI, MIUI/HyperOS, One UI, Pixel). Real-device screenshots from recent sessions already revealed live Wireless ADB TLS authentication failures, helper loopback startup timeouts, and Direct/Accessibility recording issues.
3. **Security, Reliability & Data-Integrity Risks (High):**
   - Plaintext ADB RSA private key (`filesDir/adb/adb_identity.pk8`) exposed to Android Auto Backup / D2D transfer (`allowBackup="true"` with commented-out backup rules).
   - Pre-authentication recursive JSON parser (`StrictJsonParser` with no nesting depth limit) + unbounded `Executors.newCachedThreadPool()` on loopback TCP port `47821` (local DoS against UID 2000 helper).
   - `BroadcastReceiver.goAsync()` ANR risk in `WirelessPairingActionReceiver` (up to ~40s async workflow inside a ~10s receiver budget).
   - Room `exportSchema = false` + `fallbackToDestructiveMigration` (silent loss of all user macros on future schema changes).
   - Unbounded stroke point capture (`RecordingEngine`) vs. hard `512`-point / `64 KB` rejection in `DirectIpcProtocol` (long drags >~10.2s fail in Direct Mode playback).
   - Unbounded `readText()` on JSON import (`OutOfMemoryError` risk).
   - `FloatingOverlayService.onDestroy()` cancels `serviceScope` immediately after launching `stopCapture()`, leaving the Direct Helper streaming.

---

## 2. Complete Feature Inventory & Implementation Status

Each feature is categorized using the strict audit status scale:
- **Verified working** — Confirmed end-to-end on real Android hardware or via full integration tests (currently applies only to isolated pure-JVM logic / CI scripts, noted explicitly).
- **Implemented but not verified on a physical device** — Code is complete and compiles, covered partially or fully by unit/mock tests, but lacks end-to-end physical device verification across Android 12–16.
- **Partially implemented** — Core code exists, but has material functional gaps, bugs, or missing edge-case handling.
- **Missing** — Required for production readiness or Play publishing but not present in the repository.
- **Non-compliant** — Implemented in a way that violates Google Play policies, Android platform best practices, or security baselines.
- **Not applicable** — Outside MacroX's offline architecture.

| # | Feature / Subsystem | Primary Files | Implementation Status | Evidence & Notes |
|---|---|---|---|---|
| 1 | Local Macro CRUD, Search & Sort | `AppDatabase.kt`, `MacroDaos.kt`, `MacroRepository.kt`, `LibraryScreen.kt`, `GameMacroViewModel.kt` | **Partially implemented** | CRUD/search/sort work in Room + Compose, but `exportSchema = false`, destructive migration fallback, missing FK/index on `floating_buttons.macroId`, and non-transactional delete+unassign (`HIGH-04`, `MED-03`). |
| 2 | JSON Macro Export / Import | `MacroJsonSerializer.kt`, `GameMacroViewModel.kt:436-475` | **Partially implemented** | Schema v1 export/import tested by 8 unit tests (`MacroJsonSerializerTest`), but `importMacrosFromUri` has no file-size cap (`HIGH-06`), batch import is non-transactional, and `strokesFromJson` silently swallows corruption (`MED-03`). |
| 3 | Macro Timeline Editor & Preview | `EditorScreen.kt`, `EditorDialogs.kt`, `TimelineTrack` | **Implemented but not verified on a physical device** | Supports tap/hold/swipe insertion, coordinate editing, timing offsets, repeat/speed config, and simulated timeline preview. Untested on tablets/foldables and small screens. |
| 4 | Recording Engine (Multi-Touch Capture) | `RecordingEngine.kt` | **Partially implemented** | Supports multi-touch pointer tracking, pause/resume, cluster detection, and tap/hold/swipe classification (unit-tested), but lacks a max-point-per-stroke cap causing >10.2s drags to fail Direct Mode playback (`HIGH-05`). |
| 5 | Overlay Touch Pad Recording + Trails | `FloatingOverlayService.kt:2138-2455`, `TouchTrailOverlayView.kt` | **Implemented but not verified on a physical device** | Draws full-screen translucent `TYPE_APPLICATION_OVERLAY` pad with neon trails and REC/GAME toggle. Requires physical verification on Android 12–16 untrusted-touch and cutout rules. |
| 6 | Live Touch Echo (Overlay -> Game) | `LiveTouchEchoCoordinator.kt`, `FloatingOverlayService.kt:2160-2390` | **Implemented but not verified on a physical device** | Serialized FIFO queue, sets `FLAG_NOT_TOUCHABLE` + `alpha=0f` + `INVISIBLE`, awaits 2 Choreographer frames, dispatches via Accessibility. Unit-tested with fakes (`LiveTouchEchoDeliveryTest`: 8 tests); zero physical-device game verification. |
| 7 | Android 14+ Accessibility Motion Capture | `GameMacroAccessibilityService.kt`, `AccessibilityMotionCaptureController.kt`, `FloatingOverlayService.kt:2112-2137` | **Implemented but not verified on a physical device** | Uses `setMotionEventSources(SOURCE_TOUCHSCREEN)` + `onMotionEvent()` on API 34+, with toolbar bounds interception and TalkBack warning. User previously reported capture issues; needs live API 34–36 device testing. |
| 8 | Accessibility Gesture Playback (`dispatchGesture`) | `PlaybackEngine.kt`, `GestureScheduler.kt`, `GameMacroAccessibilityService.kt` | **Partially implemented** | Batching, speed scaling (0.25x–20x), Turbo Zero-Gap, repeat modes (Once/Count/Infinite/Hold), and resolution scaling work in unit tests, but Accessibility `Path` playback ignores per-point `relativeTimeMs` velocity and hard-fails above 10 overlapping strokes (`MED-02`). |
| 9 | Hardware Volume Key Controls (Vol-Down Stop / Vol-Up Hold) | `VolumeKeyController.kt`, `GameMacroAccessibilityService.kt:252-330` | **Implemented but not verified on a physical device** | Intercepts `KEYCODE_VOLUME_DOWN` (emergency stop) and `KEYCODE_VOLUME_UP` (hold-to-repeat) via `flagRequestFilterKeyEvents`. Needs physical testing across OEMs. |
| 10 | Unified Floating Gaming Dock & Auto-Hide | `FloatingOverlayService.kt`, `DockAutoHideController.kt`, `HoldTriggerTouchController.kt` | **Partially implemented** | 4-state dock (`EDGE_TAB_HIDDEN`, `DOCK_IDLE`, `DOCK_DRAWER_OPEN`, `DOCK_RECORDING`), quick-save, speed/loop drawer, drag-to-edge. Has sub-48dp touch targets (`MED-07`), broken mipmap notification small icon (`MED-04`), and `onDestroy` `stopCapture` race (`HIGH-08`). |
| 11 | Custom Floating Trigger Buttons & Auto-Placement | `FloatingControlsScreen.kt`, `AutoButtonPlacementPlanner.kt`, `FloatingOverlayService.kt:2499-2741` | **Implemented but not verified on a physical device** | Draggable circular buttons with size/opacity/color/macro binding, auto-placement on quick-save, and hold-to-repeat support. Needs live multi-orientation and foldable testing. |
| 12 | Direct Mode — Loopback Helper & Binder Discovery | `DirectHelperMain.kt`, `DirectHelperServer.kt`, `DirectIpcProtocol.kt`, `DirectEngineClient.kt`, `DirectBinderProvider.kt` | **Non-compliant** (Play Store) / **Partially implemented** (sideload) | Uses `app_process`, hidden `ServiceManager`/`IActivityManager` reflection, and `127.0.0.1:47821` JSON IPC with 256-bit token. Vulnerable to pre-auth JSON depth DoS & unbounded thread pool (`HIGH-02`) and unprotected manifest provider (`HIGH-07`); violates Play Store policies (`CRIT-02`). |
| 13 | Direct Mode — Raw Evdev Capture (`getevent` / `/dev/input`) | `GetEventTouchStreamSource.kt`, `ProtocolBParser.kt`, `DirectDockTouchFilter.kt` | **Non-compliant** (Play Store) / **Implemented but not verified on a physical device** | Dual binary `/dev/input/eventX` + `getevent -lt` MT Protocol B/A parser with rotation mapping. Unit-tested (22 tests in `DirectModeStabilizationTest`), never verified end-to-end across real OEM touch drivers; violates Play Store policies (`CRIT-02`). |
| 14 | Direct Mode — Direct Touch Injection (`INJECT_EVENTS`) | `DirectTouchInjector.kt` | **Non-compliant** (Play Store) / **Implemented but not verified on a physical device** | Injects multi-touch `MotionEvent` streams via hidden `InputManagerGlobal`/`InputManager.injectInputEvent`. Honors `relativeTimeMs` velocity. Unverified on Android 12–16 physical devices; violates Play Store policies (`CRIT-02`). |
| 15 | Direct Mode — Shizuku Activation | `ShizukuActivationManager.kt`, `ShizukuDirectUserService.kt`, `AndroidManifest.xml:72-78` | **Non-compliant** (Play Store) / **Partially implemented** | Supports Shizuku v11+ `UserService` + `newProcess` fallback. Blocks Binder thread up to 2.5s in `onTransact` (`MED-06`), bundles `INTERACT_ACROSS_USERS_FULL` provider (`CRIT-02`), unverified on ColorOS/MIUI/Pixel hardware. |
| 16 | Direct Mode — Wireless ADB (mDNS + SPAKE2 + TLS 1.3) | `WirelessAdbDiscoveryManager.kt`, `WirelessAdbActivationManager.kt`, `AdbTlsClient.kt`, `Spake2Protocol.kt`, `AdbKeyStore.kt`, `WirelessPairingActionReceiver.kt` | **Non-compliant** (Play Store) / **Partially implemented** | Pure-Kotlin SPAKE2/Edwards25519 + TLS 1.3 client + inline `RemoteInput` notification. Has plaintext key backup leak (`HIGH-01`), `goAsync()` ANR risk (`HIGH-03`), `ServiceInfoCallback` accumulation (`MED-09`), and recent real-device TLS/IPC failures needing live verification (`CRIT-06`). |
| 17 | Direct Mode — USB ADB & Windows Toolkit | `UsbAdbActivationHelper.kt`, `toolkit/windows-adb/*.bat` | **Non-compliant** (Play Store) / **Implemented but not verified on a physical device** | Generates 1-line `adb shell` command and provides 4 Windows `.bat` scripts. Hardcodes `com.aistudio.gamemacro.kqvnpx` (`CRIT-03`). |
| 18 | Accessibility Prominent Disclosure & Consent | — | **Missing / Non-compliant** | Zero disclosure modal or affirmative consent flow before opening Android Accessibility Settings (`CRIT-01`). |
| 19 | Privacy Policy & Play Store Publishing Package | `SettingsScreen.kt:710-715`, `metadata.json` | **Missing / Non-compliant** | No Privacy Policy document/URL, no `.aab` release pipeline, no Play Console declarations/videos, no store listing graphics (`CRIT-04`, `CRIT-05`). |
| 20 | CI/CD & Automatic GitHub APK Releases | `.github/workflows/ci.yml`, `.github/workflows/release.yml`, `.github/scripts/*` | **Partially implemented** | Automated CI + release APK signing/validation/versioning works for GitHub APKs, but lacks `.aab` build (`CRIT-04`), Python test execution in CI (`LOW-05`), SHA-pinned Actions, and atomic tag+release recovery (`MED-10`). |
| 21 | Cloud Sync / Accounts / Analytics / Ads | — | **Not applicable** | Intentionally 100% offline; no analytics, crash SDKs, ad SDKs, or remote telemetry servers exist in active dependencies. |

---

## 3. Critical & High-Severity Findings Summary

| Finding ID | Severity | Audit Area | Title | Location |
|---|---|---|---|---|
| **CRIT-01** | **Critical** | Google Play Compliance (Area 15) | Missing AccessibilityService Prominent Disclosure & Affirmative Consent | `AndroidManifest.xml:42-53`, `PermissionsManager.kt:125-130`, `HomeScreen.kt:289-300`, `SettingsScreen.kt:579-592` |
| **CRIT-02** | **Critical** | Play Compliance & Play Protect (Areas 6, 15, 16) | Privileged Shell (`app_process` UID 2000), Hidden System API Reflection, Raw `/dev/input`, & Shizuku Bundled in Default APK | `DirectHelperMain.kt:349-476`, `DirectTouchInjector.kt:58-99`, `GetEventTouchStreamSource.kt:193,471`, `AdbTlsClient.kt:611-706`, `AndroidManifest.xml:72-78` |
| **CRIT-03** | **Critical** | Publishing & Architecture (Areas 1, 17, 19) | Placeholder AI Studio `applicationId` (`com.aistudio.gamemacro.kqvnpx`) Hardcoded Across App, Scripts & CI | `app/build.gradle.kts:16`, `DirectHelperMain.kt:73`, `UsbAdbActivationHelper.kt:15`, `WirelessPairingActionReceiver.kt:53-54`, `release_apk_validator.py:24`, `release.yml:442,563` |
| **CRIT-04** | **Critical** | Publishing & Build System (Areas 17, 19) | No Android App Bundle (`.aab`) Artifact, R8 Minification Disabled, No Mapping Files | `app/build.gradle.kts:61-65`, `.github/workflows/release.yml:305` |
| **CRIT-05** | **Critical** | Privacy & Store Listing (Areas 12, 15, 19) | Missing Privacy Policy URL, Play Console Declarations (`Accessibility`, `specialUse` FGS, Data Safety), & Gaming Automation Policy Risk | `SettingsScreen.kt:710-715`, `strings.xml:3,5`, `AndroidManifest.xml:5,7,42-70` |
| **CRIT-06** | **Critical** | QA & Device Compatibility (Areas 14, 18) | Zero Real-Device End-to-End Verification Across Android 12–16 & OEM Skins | `app/src/androidTest/java/com/example/ExampleInstrumentedTest.kt:1-23` |
| **HIGH-01** | **High** | Security & Privacy (Areas 8, 10, 12) | Plaintext ADB RSA Private Key Exposed to Android Auto Backup & Device-to-Device Transfer | `AndroidManifest.xml:20-22`, `backup_rules.xml:8-13`, `data_extraction_rules.xml:6-19`, `AdbKeyStore.kt:38-41` |
| **HIGH-02** | **High** | Security & Local IPC (Area 10) | Pre-Auth Recursive JSON Parsing (`StackOverflowError`) & Unbounded Thread Pool DoS on Loopback Direct Helper (`127.0.0.1:47821`) | `DirectHelperServer.kt:74,136-152`, `DirectIpcProtocol.kt:85-169` |
| **HIGH-03** | **High** | Crash / ANR Risk (Areas 6, 13) | BroadcastReceiver `goAsync()` ANR Risk During Wireless ADB Pairing Notification Reply | `WirelessPairingActionReceiver.kt:33-43`, `WirelessAdbActivationManager.kt:251,314-345,364-383` |
| **HIGH-04** | **High** | Database & Data Integrity (Area 9) | Room `exportSchema = false` and `fallbackToDestructiveMigration` Risk Total User Macro Loss | `AppDatabase.kt:11,28` |
| **HIGH-05** | **High** | Recording & Playback (Areas 3, 4) | Unbounded Stroke Point Recording Exceeds Direct Mode IPC 512-Point / 64 KB Hard Limit | `RecordingEngine.kt:570-585`, `DirectIpcProtocol.kt:250,253,423,468` |
| **HIGH-06** | **High** | Security & Crash Risk (Areas 10, 13) | Unbounded JSON Import `readText()` Causes `OutOfMemoryError` / Resource Exhaustion | `GameMacroViewModel.kt:463-465`, `MacroJsonSerializer.kt:47-125` |
| **HIGH-07** | **High** | Manifest & Play Protect (Areas 8, 10, 16) | `DirectBinderProvider` Exported Without Manifest Permission & `tools:ignore="ExportedContentProvider"` | `AndroidManifest.xml:87-93`, `DirectBinderProvider.kt:52-55` |
| **HIGH-08** | **High** | Overlay Lifecycle & Leaks (Areas 6, 7, 13) | `FloatingOverlayService.onDestroy()` Cancels `serviceScope` Before Direct Capture `stopCapture()` Executes | `FloatingOverlayService.kt:469-470,2269-2273` |

---

## 4. Detailed Audit Findings (All 19 Areas)

### Critical Findings

#### `CRIT-01` — Missing AccessibilityService Prominent Disclosure & Affirmative Consent
- **Severity:** Critical
- **Files & Lines:**
  - `app/src/main/AndroidManifest.xml:42-53`
  - `app/src/main/res/xml/accessibility_service_config.xml:1-12`
  - `app/src/main/java/com/example/permissions/PermissionsManager.kt:125-130`
  - `app/src/main/java/com/example/ui/screens/HomeScreen.kt:289-300`
  - `app/src/main/java/com/example/ui/screens/SettingsScreen.kt:579-592`
  - `app/src/main/java/com/example/ui/screens/RecordingScreen.kt:456-469`
  - `app/src/main/java/com/example/ui/screens/HelpScreen.kt:494-505`
- **Actual Observed Implementation:**
  `GameMacroAccessibilityService` requests `canPerformGesture="true"`, `canRequestFilterKeyEvents="true"`, and `canRetrieveWindowContent="false"` without `android:isAccessibilityTool="true"`. Every "Enable" / "Configure" button across Home, Settings, Record, and Help calls `PermissionsManager.openAccessibilitySettings(context)`, which fires `Settings.ACTION_ACCESSIBILITY_SETTINGS` immediately with no intermediate disclosure dialog.
- **Why It Is a Problem:**
  Under Google Play's **AccessibilityService API policy**, any app that uses `AccessibilityService` without qualifying as `isAccessibilityTool="true"` (disability-assistive tool) **must** present a clear in-app **Prominent Disclosure** explaining what data/capabilities are accessed through the Accessibility API and obtain **affirmative user consent** (e.g., an explicit "Agree / Continue" vs. "Decline" dialog) *before* sending the user to Android Settings.
- **User Impact:**
  Immediate Google Play Store review rejection; users also lack transparent consent before granting a powerful system-wide gesture/key-interception capability.
- **Recommended Fix:**
  Insert a dedicated, non-dismissible-by-mistake `AccessibilityDisclosureDialog` gate before every call to `PermissionsManager.openAccessibilitySettings()`. Clearly state: (1) MacroX uses the AccessibilityService API solely to replay user-created touch gestures, capture optional Android 14+ motion gestures when the user taps Record, and listen for Volume Up/Down macro controls; (2) MacroX does not read screen content (`canRetrieveWindowContent=false`), collect personal data, or transmit anything off-device; (3) provide explicit "Decline" and "Agree & Open Settings" buttons. Persist user acknowledgement timestamp in DataStore only as UX state, while still showing the disclosure before enabling.
- **Verification Test Required:**
  Compose UI test verifying that tapping "Enable Accessibility" on Home, Record, Settings, and Help opens the disclosure dialog first, "Decline" does not launch Settings, and "Agree & Open Settings" launches `ACTION_ACCESSIBILITY_SETTINGS`. Record the full flow for the mandatory Play Console declaration video.

---

#### `CRIT-02` — Privileged Shell (`app_process`), Hidden System API Reflection, Raw `/dev/input`, and Shizuku Bundled in Default Release APK
- **Severity:** Critical
- **Files & Lines:**
  - `app/build.gradle.kts:23` (`buildConfigField("boolean", "DIRECT_MODE_ENABLED", "true")`)
  - `app/src/main/java/com/example/direct/helper/DirectHelperMain.kt:349-476` (reflection on `android.os.ServiceManager`, `android.app.IActivityManager$Stub`, `getContentProviderExternal`, `android.ddm.DdmHandleAppName`, `android.os.Process.setArgV0`)
  - `app/src/main/java/com/example/direct/helper/DirectTouchInjector.kt:58-99, 158-169` (reflection on `android.hardware.input.InputManagerGlobal` / `InputManager.injectInputEvent` and `MotionEvent.setDisplayId`)
  - `app/src/main/java/com/example/direct/helper/GetEventTouchStreamSource.kt:193, 471` (`getevent -lt` and raw `/dev/input/eventX` binary reads)
  - `app/src/main/java/com/example/direct/adb/AdbTlsClient.kt:611-706` (embedded ADB-over-TLS client executing `shell:` commands to spawn detached `app_process /system/bin` daemons)
  - `app/src/main/java/com/example/direct/activation/ShizukuActivationManager.kt:175-254` (`IShizukuService.newProcess` shell execution)
  - `app/src/main/AndroidManifest.xml:72-78` (`rikka.shizuku.ShizukuProvider` with `android.permission.INTERACT_ACROSS_USERS_FULL`)
- **Actual Observed Implementation:**
  All Direct Mode classes, Shizuku provider declarations, ADB TLS shell launching, `/dev/input` readers, and hidden-API reflection code are compiled into the sole APK variant and enabled by default.
- **Why It Is a Problem:**
  1. **Google Play Policy Violation:** Shipping an embedded ADB client that spawns detached privileged `UID 2000` (`shell`) `app_process` daemons, invokes hidden/restricted Android framework APIs (`INJECT_EVENTS`, `ServiceManager`, `IActivityManager`) via reflection, and reads raw kernel touch input (`/dev/input/eventX`) violates Google Play's **Malicious Behavior**, **Device and Network Abuse**, and **Non-SDK Interface** expectations.
  2. **Google Play Protect Trigger:** Static and dynamic scanners combine `BIND_ACCESSIBILITY_SERVICE` + `SYSTEM_ALERT_WINDOW` + `INTERNET` + `app_process`/hidden-API reflection + `INTERACT_ACROSS_USERS_FULL` into a high-risk profile resembling remote-access / click-fraud / overlay-abuse malware—especially for unsigned-by-Play sideloaded APKs.
  3. **Android 14–16 Runtime Fragility:** Non-SDK interfaces (`InputManagerGlobal`, `ServiceManager`, `IActivityManager$Stub`) are unsupported and can break across minor Android updates or OEM security patches.
- **User Impact:**
  Google Play Store rejection or account enforcement risk; Google Play Protect installation blocks/warnings for users sideloading GitHub Releases.
- **Recommended Fix:**
  Decide on a clean distribution strategy before Play Store submission:
  - **For Google Play distribution:** Remove Direct Mode, Shizuku dependencies (`dev.rikka.shizuku:*`), `AdbTlsClient`, `DirectHelperMain`, `DirectTouchInjector`, `GetEventTouchStreamSource`, `DirectBinderProvider`, `WirelessPairingActionReceiver`, `INTERNET`, and `ACCESS_WIFI_STATE` completely from the Play release build (using clean modular separation—do not just toggle a boolean while leaving the classes and manifest providers compiled in). Note: per build rules, do not add Gradle product flavors unless explicitly planning a multi-artifact distribution repo; for a single Play-compliant app, remove the privileged shell subsystem entirely or maintain Direct Mode in a separate open-source power-user companion/branch clearly outside Play.
  - **For GitHub sideloaded power-user builds:** Clearly document why Direct Mode requires explicit user-initiated Developer Options / ADB / Shizuku setup and follow the legitimate Play Protect review process (see Section 6).
- **Verification Test Required:**
  Inspect the compiled Play release `.aab`/`.apk` via `aapt2 dump permissions` and `dexdump`/`apkanalyzer` to confirm zero references to `ShizukuProvider`, `DirectBinderProvider`, `InputManagerGlobal`, `ServiceManager`, `app_process`, `INTERNET`, or `INTERACT_ACROSS_USERS_FULL`.

---

#### `CRIT-03` — Placeholder AI Studio Application ID Hardcoded Across App, Scripts, and CI
- **Severity:** Critical
- **Files & Lines:**
  - `app/build.gradle.kts:16` (`applicationId = "com.aistudio.gamemacro.kqvnpx"`)
  - `app/src/main/java/com/example/direct/helper/DirectHelperMain.kt:73` (`PROVIDER_AUTHORITY = "com.aistudio.gamemacro.kqvnpx.directbinder"`)
  - `app/src/main/java/com/example/direct/activation/UsbAdbActivationHelper.kt:15` (`APP_PACKAGE = "com.aistudio.gamemacro.kqvnpx"`)
  - `app/src/main/java/com/example/direct/activation/WirelessPairingActionReceiver.kt:53-54` (`com.aistudio.gamemacro.kqvnpx.ACTION_*`)
  - `.github/scripts/release_apk_validator.py:24` (`EXPECTED_PACKAGE_ID = "com.aistudio.gamemacro.kqvnpx"`)
  - `.github/workflows/release.yml:442, 563`
  - `toolkit/windows-adb/README.txt:4, 114` (and `.bat` scripts)
- **Actual Observed Implementation:**
  The app uses the auto-generated AI Studio placeholder ID `com.aistudio.gamemacro.kqvnpx` and hardcodes it in 6+ places instead of reading `BuildConfig.APPLICATION_ID`.
- **Why It Is a Problem:**
  1. On Google Play, **`applicationId` can NEVER be changed** after the first production/testing upload. Publishing under a random `com.aistudio.*.kqvnpx` domain locks MADNA Labs out of a developer-owned reverse-DNS namespace (e.g., `com.madnalabs.macrox` or `dev.madnalabs.macrox`).
  2. Changing `applicationId` later without updating hardcoded constants silently breaks `DirectBinderProvider` registration, USB ADB commands, wireless notification actions, and CI APK validation. *(Note: Never change `applicationId` to evade Play Protect—only choose a legitimate developer-owned ID once BEFORE initial Play Store onboarding.)*
- **User Impact:**
  Permanent non-branded package ID on Google Play, or broken features/failed updates if changed inconsistently.
- **Recommended Fix:**
  Replace hardcoded package strings in Kotlin with `BuildConfig.APPLICATION_ID` (and pass `--expected-package` to `release_apk_validator.py`). Before creating the Google Play Console app entry, decide whether to keep existing GitHub user upgrade compatibility or adopt a permanent MADNA Labs reverse-DNS `applicationId` for the initial Play Store listing.
- **Verification Test Required:**
  Unit tests verifying `UsbAdbActivationHelper.APP_PACKAGE == BuildConfig.APPLICATION_ID` and `DirectHelperMain` provider authority matches `AndroidManifest.xml` `${applicationId}.directbinder`.

---

#### `CRIT-04` — No Android App Bundle (`.aab`), R8 Minification Disabled, and No Mapping Files
- **Severity:** Critical
- **Files & Lines:**
  - `app/build.gradle.kts:61-65` (`isMinifyEnabled = false`)
  - `app/proguard-rules.pro:1-43` (minimal rules, never exercised by a minified build)
  - `.github/workflows/release.yml:293-348` (only runs `:app:assembleRelease`; no `:app:bundleRelease`)
- **Actual Observed Implementation:**
  Release builds compile an unminified `.apk` only. `isMinifyEnabled` is `false`, `isShrinkResources` is not set, and no `.aab` or R8 `mapping.txt` is built or archived.
- **Why It Is a Problem:**
  - Google Play has **required Android App Bundles (`.aab`)** for all new apps since August 2021; `.apk` uploads are rejected by Play Console.
  - Shipping with `isMinifyEnabled = false` leaves unused library classes (Compose, Room, Coroutines, Shizuku, Material) in DEX files, increases download size, exposes internal symbols/logs, and leaves `proguard-rules.pro` untested against reflection (`DirectHelperMain`, Room DAOs, DataStore).
- **User Impact:**
  Cannot publish to Google Play; larger download size and slower cold start on low-end devices.
- **Recommended Fix:**
  1. Enable `isMinifyEnabled = true` and `isShrinkResources = true` in `buildTypes.release` after adding explicit ProGuard `-keep` rules for Room entities/DAOs, `MacroData` models, and any retained entry points.
  2. Add `:app:bundleRelease` to `.github/workflows/release.yml` (or a dedicated Play release job), verify `.aab` integrity with `bundletool` + `jarsigner`, and archive `app/build/outputs/mapping/release/mapping.txt` as a build artifact for Play Console crash deobfuscation.
- **Verification Test Required:**
  Build and install a minified release `.aab` via `bundletool build-apks` onto physical Android 12–16 devices and verify every screen, Room query, JSON import/export, overlay, and Accessibility Service works with zero `ClassNotFoundException` or `NoSuchMethodException`.

---

#### `CRIT-05` — Missing Privacy Policy, Play Console Declarations, and Gaming Automation Policy Risks
- **Severity:** Critical
- **Files & Lines:**
  - `app/src/main/java/com/example/ui/screens/SettingsScreen.kt:710-715` (static `"100% Local"` text only; no clickable Privacy Policy URL)
  - `app/src/main/res/values/strings.xml:3, 5` (`"Your gaming automation workspace"`, `"Replays saved touch macros..."`)
  - `app/src/main/AndroidManifest.xml:5, 7, 42-70` (`BIND_ACCESSIBILITY_SERVICE`, `SYSTEM_ALERT_WINDOW`, `FOREGROUND_SERVICE_SPECIAL_USE`, `INTERNET`)
  - Repository root & `/docs/` (no `PRIVACY_POLICY.md` or public hosted policy URL)
- **Actual Observed Implementation:**
  There is no Privacy Policy document in the repo or linked in-app, no Play Console Data Safety questionnaire draft, no AccessibilityService or `specialUse` Foreground Service declaration documentation/videos, and store/UI copy explicitly frames the app around `"gaming automation"` and `"replaying macros over games"`.
- **Why It Is a Problem:**
  1. **Mandatory Privacy Policy:** Google Play requires a valid, publicly accessible Privacy Policy URL in Play Console *and* accessible inside the app whenever an app requests sensitive/restricted permissions (`AccessibilityService`, `SYSTEM_ALERT_WINDOW`).
  2. **Mandatory Play Console Declarations + Videos:** Targeting API 34+ with `FOREGROUND_SERVICE_SPECIAL_USE` requires a Play Console Foreground Service declaration + walkthrough video. Using `AccessibilityService` requires a Play Console Accessibility declaration + video proving Prominent Disclosure and narrow, strictly user-initiated deterministic execution.
  3. **Gaming Automation Scrutiny:** Google Play prohibits apps that facilitate unauthorized game cheating, autonomous gameplay, or deceptive UI automation. Even deterministic user-triggered macro tools face heightened review scrutiny unless framed clearly as narrow, user-initiated deterministic gesture replay with explicit user control and zero autonomous decision-making.
- **User Impact:**
  Store submission blocked during Play Console pre-submission checks or rejected during policy review.
- **Recommended Fix:**
  1. Publish a clear, accurate **Privacy Policy** (e.g., on GitHub Pages or MADNA Labs website) detailing local-only storage, AccessibilityService usage, zero off-device data transmission, and local JSON export/backup behavior; add a clickable "Privacy Policy" row in `SettingsScreen.kt` (About section).
  2. Prepare the Play Console **Data Safety** form, **AccessibilityService** declaration + screencast video, and **Foreground Service `specialUse`** declaration + screencast video.
  3. Audit all app copy and store listing metadata so it accurately describes deterministic, user-triggered touch sequence recording/replay without implying automated game-cheating or bypassing game protections.
- **Verification Test Required:**
  Verify Privacy Policy URL loads over HTTPS (HTTP 200, no login wall) from `SettingsScreen` on a physical device and matches the exact permissions declared in `AndroidManifest.xml`.

---

#### `CRIT-06` — Zero Physical-Device End-to-End Verification Across Android 12–16 & OEM Skins
- **Severity:** Critical
- **Files & Lines:**
  - `app/src/androidTest/java/com/example/ExampleInstrumentedTest.kt:1-23` (default Android Studio template checking `packageName` only)
  - `app/src/test/java/com/example/*.kt` (12 files, 121 `@Test` methods — all pure-JVM or Robolectric with mocked dispatchers/sockets)
- **Actual Observed Implementation:**
  No real-device instrumented tests or recorded physical QA test runs exist. Every complex hardware/OS integration (`AccessibilityService.dispatchGesture`, API 34+ `onMotionEvent`, `WindowManager` `TYPE_APPLICATION_OVERLAY` + `FLAG_NOT_TOUCHABLE` + Choreographer sync, `NsdManager` mDNS, real Android `adbd` SPAKE2/TLS 1.3 handshake, Shizuku `UserService`, `/dev/input/eventX` binary parsing, OEM battery killers) has only been unit-tested against synthetic fakes.
- **Why It Is a Problem:**
  Android overlay occlusion rules (Android 12+), notification permissions (Android 13+), `specialUse` FGS & `onMotionEvent` (Android 14+), edge-to-edge / 16 KB page sizes (Android 15+), and large-screen resizability (Android 16) behave drastically differently across Pixel, Samsung One UI, Xiaomi HyperOS, and OPPO/Realme ColorOS. Indeed, recent real-device screenshots surfaced real bugs (`TLSV1_ALERT_CERTIFICATE_REQUIRED`, loopback IPC startup failure, Direct/Accessibility capture issues) that passed all 121 JVM unit tests!
- **User Impact:**
  High probability of broken recording, rejected touches, silent service kills, or crashes on users' actual phones.
- **Recommended Fix:**
  Execute the full Device Testing Matrix (Section 7) on physical Android 12, 13, 14, 15, and 16 devices (minimum 3 OEMs) and expand automated tests to cover Room migrations, Compose UI flows, and real-device smoke tests before closed testing.
- **Verification Test Required:**
  Signed-off QA execution report covering every row of Section 7 across at least 4 physical devices spanning API 31–36.

---

### High-Severity Findings

#### `HIGH-01` — Plaintext ADB RSA Private Key Exposed to Android Auto Backup & D2D Transfer
- **Severity:** High
- **Files & Lines:**
  - `app/src/main/AndroidManifest.xml:20-22` (`android:allowBackup="true"`, `dataExtractionRules`, `fullBackupContent`)
  - `app/src/main/res/xml/backup_rules.xml:8-13` (all `<include>`/`<exclude>` rules commented out)
  - `app/src/main/res/xml/data_extraction_rules.xml:6-19` (all `<cloud-backup>`/`<device-transfer>` rules commented out)
  - `app/src/main/java/com/example/direct/adb/AdbKeyStore.kt:38-41` (`adb_identity.pk8` written in plaintext under `appContext.filesDir/adb`)
- **Actual Observed Implementation:**
  `AdbKeyStore` saves a 2048-bit RSA private key (`adb_identity.pk8`) and certificate (`adb_identity.cert`) inside `filesDir/adb/`. Because `allowBackup="true"` and both XML rule files contain only template comments, Android Auto Backup (cloud) and Device-to-Device transfer back up `filesDir/adb/` automatically.
- **Why It Is a Problem:**
  The ADB RSA private key is a high-privilege credential that authenticates shell (`UID 2000`) access to the user's device over Wireless Debugging. Backing up plaintext private keys to cloud storage or transferring them across devices violates Android security best practices (OWASP MASVS-STORAGE).
- **User Impact:**
  Device-specific ADB trust credentials could be replicated off-device via Google Drive backups or migrated onto another device unintentionally.
- **Recommended Fix:**
  1. Explicitly exclude `adb/` from both `backup_rules.xml` (`<exclude domain="file" path="adb/"/>`) and `data_extraction_rules.xml` (both `<cloud-backup>` and `<device-transfer>`), or store the ADB identity in `noBackupFilesDir`.
  2. Protect the private key material at rest using Android Keystore-wrapped encryption (or Android Keystore `RSA` key generation where supported by TLS client auth) and set strict `0600` file permissions.
- **Verification Test Required:**
  Test with `adb shell bmgr backupnow` / backup inspection and unit tests verifying `AdbKeyStore` writes to `noBackupFilesDir` (and that `backup_rules.xml`/`data_extraction_rules.xml` explicitly exclude `adb/`).

---

#### `HIGH-02` — Pre-Auth Recursive JSON Parsing (`StackOverflowError`) & Unbounded Thread Pool DoS on Loopback Direct Helper IPC
- **Severity:** High
- **Files & Lines:**
  - `app/src/main/java/com/example/direct/helper/DirectHelperServer.kt:74` (`Executors.newCachedThreadPool()`)
  - `app/src/main/java/com/example/direct/helper/DirectHelperServer.kt:136-152` (parses JSON *before* verifying session token)
  - `app/src/main/java/com/example/direct/protocol/DirectIpcProtocol.kt:85-169` (`StrictJsonParser` recursive `parseValue` -> `parseArray`/`parseObject` with no nesting depth limit)
- **Actual Observed Implementation:**
  When any local app connects to `127.0.0.1:47821`, `DirectHelperServer` spawns a thread from an unbounded `newCachedThreadPool()` and invokes `DirectIpcProtocol.parseAndValidateRequest(rawLine)` **before** validating the 256-bit `token`. `StrictJsonParser` parses nested arrays/objects recursively with no maximum depth check (up to 65,536 bytes -> >30,000 nested `[` frames).
- **Why It Is a Problem:**
  Any unprivileged app installed on the device can connect to `127.0.0.1:47821` without knowing the token and:
  1. Send `[[[[...` (e.g., 20,000 bytes) to trigger `StackOverflowError` inside the privileged UID 2000 helper process.
  2. Open hundreds of idle connections to exhaust threads/memory via `newCachedThreadPool()` (no concurrent connection cap or auth failure backoff).
- **User Impact:**
  A malicious or buggy third-party app on the phone can crash or hang MacroX's privileged Direct Helper daemon.
- **Recommended Fix:**
  1. Add a strict `MAX_JSON_DEPTH = 16` guard inside `StrictJsonParser.parseValue()`.
  2. Replace `Executors.newCachedThreadPool()` with a bounded thread pool (e.g., max 4–8 worker threads + `Semaphore` cap on concurrent sockets) and add a short read timeout before auth (`2_000 ms`) plus rate-limiting on failed tokens.
  3. Consider switching from TCP loopback (`127.0.0.1`) to an Android **Unix domain socket (`LocalServerSocket`) with `SO_PEERCRED` UID verification** (so only MacroX's own UID can even complete a connection!).
- **Verification Test Required:**
  Unit test in `DirectModeEngineTest` feeding 10,000 nested `[` characters and verifying immediate `BAD_JSON` rejection without `StackOverflowError`, plus a concurrent connection stress test confirming connection limits hold.

---

#### `HIGH-03` — BroadcastReceiver `goAsync()` ANR Risk During Wireless ADB Pairing Notification Reply
- **Severity:** High
- **Files & Lines:**
  - `app/src/main/java/com/example/direct/activation/WirelessPairingActionReceiver.kt:33-43`
  - `app/src/main/java/com/example/direct/activation/WirelessAdbActivationManager.kt:251, 314-345, 364-383`
- **Actual Observed Implementation:**
  `WirelessPairingActionReceiver.onReceive()` calls `val pendingResult = goAsync()` and launches a detached `CoroutineScope(SupervisorJob() + Dispatchers.IO)` to run `coordinator.pairWirelessAndActivate(...)`, calling `pendingResult.finish()` only in `finally`. Inside `pairWirelessAndActivate`:
  - `resolvePairingEndpoint`: up to `4s` (`20 * 200ms`)
  - `adbClient.pair`: up to `10s` network/TLS timeout
  - `resolveConnectEndpoint`: up to `8s` (`32 * 250ms`)
  - `adbClient.launchDirectHelper`: up to `15s` (x2 on stale-port retry = `30s`)
  - Loopback IPC poll: up to `8s` (`32 * 250ms`)
  Total worst-case duration: **40–60+ seconds**.
- **Why It Is a Problem:**
  Android enforces a strict **~10-second foreground broadcast timeout** on `BroadcastReceiver.onReceive()` (even with `goAsync()`). Holding `PendingResult` beyond 10 seconds triggers a system **ANR** (`Broadcast of Intent ...`) or kills the background process mid-pairing.
- **User Impact:**
  "MacroX isn't responding" ANR dialogs or silent pairing abandonment when submitting the 6-digit Wireless Debugging code from the notification shade.
- **Recommended Fix:**
  Do not hold `goAsync()` for the entire pairing lifecycle. Instead, immediately delegate the pairing code to a short-lived Foreground Service (or `WorkManager` expedited work / `FloatingOverlayService` or dedicated `WirelessPairingService`) and return from `onReceive()` in <50ms.
- **Verification Test Required:**
  Simulate a 15-second pairing latency on a physical Android 12–16 device (with StrictMode / ANR trace monitoring) and confirm zero `BroadcastReceiver` ANRs occur.

---

#### `HIGH-04` — Room `exportSchema = false` and `fallbackToDestructiveMigration` Risk Total Data Loss
- **Severity:** High
- **Files & Lines:**
  - `app/src/main/java/com/example/database/AppDatabase.kt:11, 28`
- **Actual Observed Implementation:**
  ```kotlin
  @Database(entities = [MacroEntity::class, FloatingButtonEntity::class], version = 1, exportSchema = false)
  ...
  .fallbackToDestructiveMigration(dropAllTables = false)
  ```
- **Why It Is a Problem:**
  1. `exportSchema = false` prevents Room from generating versioned JSON schema files (`schemas/com.example.database.AppDatabase/1.json`), making automated migration testing (`MigrationTestHelper`) impossible.
  2. `.fallbackToDestructiveMigration(...)` silently wipes and recreates all tables if `version` is ever bumped to `2` without a registered `Migration(1, 2)`. Even `dropAllTables = false` still drops and recreates Room-managed tables (`macros` and `floating_buttons`).
- **User Impact:**
  Users could permanently lose their entire library of recorded gaming macros and floating button layouts after an app update.
- **Recommended Fix:**
  1. Set `exportSchema = true` and configure KSP `arg("room.schemaLocation", "$projectDir/schemas")` in `app/build.gradle.kts`, committing `schemas/` to Git.
  2. Remove `.fallbackToDestructiveMigration(...)` for production builds and write explicit `Migration(n, n+1)` objects verified with Room `MigrationTestHelper`.
- **Verification Test Required:**
  Add a Room schema/migration test validating v1 creation and v1 -> v2 upgrade preserving all existing rows.

---

#### `HIGH-05` — Unbounded Stroke Point Recording Exceeds Direct Mode IPC 512-Point / 64 KB Limit
- **Severity:** High
- **Files & Lines:**
  - `app/src/main/java/com/example/recording/RecordingEngine.kt:570-585` (`handlePointerMoveLocked`)
  - `app/src/main/java/com/example/direct/protocol/DirectIpcProtocol.kt:250, 253, 423, 468` (`MAX_POINTS_PER_STROKE = 512`, `MAX_FRAME_BYTES = 65_536`)
- **Actual Observed Implementation:**
  `RecordingEngine` samples move events whenever `dt >= 20ms` or distance `>= 8px` with **no upper bound** on points per stroke. A continuous 12-second joystick hold/drag records ~600 points. When that saved macro is later replayed in Direct Mode, `DirectIpcProtocol.validateInjectBatch()` rejects any stroke with `points.size > 512` (`INVALID_POINTS`), or fails `FRAME_TOO_LARGE` when serialized JSON exceeds 64 KB.
- **Why It Is a Problem:**
  Users can record valid multi-second swipes/drags (especially in Direct Mode or Overlay Pad), save them cleanly, and then experience hard playback failure (`INVALID_POINTS` / `FRAME_TOO_LARGE`) whenever Direct Mode tries to replay them.
- **User Impact:**
  Long recorded drag/aim/movement gestures mysteriously fail to play back in Direct Mode.
- **Recommended Fix:**
  1. Add deterministic path simplification (e.g., Ramer–Douglas–Peucker or time-preserving uniform decimation keeping first/last points and inflection points) in `DirectEngineClient` (or `RecordingEngine` on stroke completion) whenever a stroke exceeds `MAX_POINTS_PER_STROKE` (e.g., downsample to <= 480 points while preserving `relativeTimeMs` endpoints).
  2. Split oversized multi-stroke `INJECT_BATCH` payloads cleanly if serialized JSON approaches `60 KB`.
- **Verification Test Required:**
  Unit test recording a 15-second continuous drag (~750 points) and replaying it through `DirectEngineClient` -> `DirectIpcProtocol` -> `DirectTouchInjector` without `INVALID_POINTS` or `FRAME_TOO_LARGE`.

---

#### `HIGH-06` — Unbounded JSON Import `readText()` Causes `OutOfMemoryError` / Resource Exhaustion
- **Severity:** High
- **Files & Lines:**
  - `app/src/main/java/com/example/ui/viewmodel/GameMacroViewModel.kt:459-475` (`stream.bufferedReader(Charsets.UTF_8).readText()`)
  - `app/src/main/java/com/example/model/MacroJsonSerializer.kt:47-125`
- **Actual Observed Implementation:**
  `importMacrosFromUri` reads the entire user-selected URI into a single `String` in RAM with no maximum byte size. `MacroJsonSerializer.parseExportPayload()` then iterates over an unbounded number of macros, strokes, and touch points.
- **Why It Is a Problem:**
  Selecting an accidentally huge file (or a crafted malicious JSON file shared in a gaming community) can trigger `OutOfMemoryError`, crashing the app or freezing the UI/DB with hundreds of thousands of strokes.
- **User Impact:**
  App crash on importing large or malformed backup files.
- **Recommended Fix:**
  1. Enforce a strict byte-read cap (e.g., `MAX_IMPORT_BYTES = 5 * 1024 * 1024` / 5 MB) using a bounded `InputStream` reader before converting to `String`.
  2. Enforce reasonable upper limits in `MacroJsonSerializer` (e.g., max 200 macros per import, max 500 strokes per macro, max 2,000 points per stroke) with a clear user-facing error message.
- **Verification Test Required:**
  Unit tests passing an oversized payload (>5 MB) and a JSON with 10,000 strokes, asserting clean `Result.failure(...)` with an informative error message and zero OOM.

---

#### `HIGH-07` — `DirectBinderProvider` Exported Without Manifest Permission & Suppressed Lint Warning
- **Severity:** High
- **Files & Lines:**
  - `app/src/main/AndroidManifest.xml:87-93` (`android:exported="true"`, no `android:permission`, `tools:ignore="ExportedContentProvider"`)
  - `app/src/main/java/com/example/direct/DirectBinderProvider.kt:52-55` (runtime UID check allowing `UID 0`, `UID 2000`, or `Process.myUid()`)
- **Actual Observed Implementation:**
  `DirectBinderProvider` is exported to all apps with no manifest-level permission guard and explicitly suppresses Android Lint's `ExportedContentProvider` warning. Security relies solely on a runtime `Binder.getCallingUid()` check inside `call()`.
- **Why It Is a Problem:**
  While the runtime UID check stops unprivileged third-party apps from registering fake sessions, exporting a `ContentProvider` with zero manifest permission and `tools:ignore="ExportedContentProvider"` is flagged by static analyzers, Google Play pre-launch security checks, and Play Protect heuristics as an exposed IPC surface. Moreover, if Direct Mode is stripped for Google Play (`CRIT-02`), this provider must not exist in Play builds at all.
- **User Impact:**
  Increased Play Protect risk score and automated security review rejections.
- **Recommended Fix:**
  - In Play builds: remove `DirectBinderProvider` completely.
  - In Direct Mode builds: avoid suppressing security lint blindly; document the UID-2000 threat model, restrict `query/insert/update/delete` (already returning `null`/`0`), validate all `Bundle` extras strictly (length/charset of `token`, port range `1024..65535`), and ensure `IBinder` reference is bound to a verified UID 2000 peer.
- **Verification Test Required:**
  Unit/Robolectric test confirming non-shell/non-self UID calls are rejected with `SecurityException`, and Play-build manifest test verifying `DirectBinderProvider` is absent.

---

#### `HIGH-08` — `FloatingOverlayService.onDestroy()` Cancels `serviceScope` Before Direct Capture `stopCapture()` Executes
- **Severity:** High
- **Files & Lines:**
  - `app/src/main/java/com/example/overlay/FloatingOverlayService.kt:458-472` (`onDestroy`)
  - `app/src/main/java/com/example/overlay/FloatingOverlayService.kt:657-680` (`teardownAllOverlayViews`)
  - `app/src/main/java/com/example/overlay/FloatingOverlayService.kt:2257-2274` (`cleanupDirectCaptureStreams`)
- **Actual Observed Implementation:**
  In `onDestroy()`, line 469 calls `teardownAllOverlayViews()` -> `stopDirectPassiveCaptureAsync()` -> `cleanupDirectCaptureStreams(cancelControlJob = true, notifyHelper = true)`. Line 2270 schedules `serviceScope.launch(Dispatchers.IO) { container.directCoordinator.directEngine.stopCapture() }`. Immediately afterward, line 470 executes `serviceScope.cancel()`, cancelling that coroutine before it can send `STOP_CAPTURE` over loopback TCP!
- **Why It Is a Problem:**
  If the overlay service is stopped or destroyed while Direct Mode passive recording is streaming, the UID 2000 Direct Helper never receives `STOP_CAPTURE` and continues reading `/dev/input/eventX` (wasting CPU/battery and keeping the `getevent` stream open) until socket write failure or timeout.
- **User Impact:**
  Background battery drain, stale capture session state on next recording attempt, or helper contention when Hold-to-Repeat tries to start a capture monitor.
- **Recommended Fix:**
  Launch the fire-and-forget `STOP_CAPTURE` cleanup on the application-scoped coroutine scope (`container.applicationScope` with a short `withTimeout(1_500L)`), not `serviceScope` which is about to be cancelled.
- **Verification Test Required:**
  Unit test simulating service teardown during active Direct capture and verifying `directEngine.stopCapture()` is actually invoked and completes after `serviceScope` cancellation.

---

### Medium-Severity Findings

#### `MED-01` — Architectural God-Class (`FloatingOverlayService.kt`: 3,467 Lines) & Oversized Screen Files
- **Severity:** Medium
- **Files & Lines:**
  - `app/src/main/java/com/example/overlay/FloatingOverlayService.kt` (**3,467 lines / 148 KB**)
  - `app/src/main/java/com/example/ui/screens/ActivationCenterScreen.kt` (1,190 lines)
  - `app/src/main/java/com/example/ui/components/DesignComponents.kt` (1,037 lines)
  - `app/src/main/java/com/example/direct/capture/ProtocolBParser.kt` (986 lines)
  - `app/src/main/java/com/example/direct/adb/AdbTlsClient.kt` (945 lines)
  - `app/src/main/java/com/example/ui/screens/EditorScreen.kt` (896 lines)
- **Actual Observed Implementation:**
  `FloatingOverlayService.kt` combines Android Service lifecycle, Foreground notifications, 4-state programmatic View hierarchy construction, theme colors, drag/edge-snap math, floating trigger button management, Direct capture streaming, Live Touch Echo orchestration, API 34+ toolbar interception, hardware hold-release monitoring, and QuickSave UI coordination in one 3,467-line class.
- **Why It Is a Problem:**
  High coupling makes regressions likely (such as `HIGH-08` and `MED-04`), slows onboarding for a student developer, and prevents unit testing of overlay state transitions in isolation.
- **User Impact:**
  Slower bug fixes and higher regression risk across overlay/recording/playback changes.
- **Recommended Fix:**
  Decompose `FloatingOverlayService` into focused collaborators: `UnifiedDockViewController`, `FloatingButtonsManager`, `OverlayRecordingSessionController`, and `OverlayNotificationFactory` (keeping each file <400–500 lines).
- **Verification Test Required:**
  All 121 existing unit tests pass after refactoring, plus new unit tests for extracted controllers.

---

#### `MED-02` — Accessibility Mode Playback Ignores Recorded Per-Point Velocity & Hard-Fails Above 10 Overlapping Strokes
- **Severity:** Medium
- **Files & Lines:**
  - `app/src/main/java/com/example/playback/PlaybackEngine.kt:86-116` (`AccessibilityGestureBatchDispatcher.buildGestureDescription`)
  - `app/src/main/java/com/example/playback/GestureScheduler.kt:248-258` (`maxSimultaneousStrokes` overflow check)
- **Actual Observed Implementation:**
  1. `buildGestureDescription()` converts all `TouchPoint`s in a stroke into a single `Path` (`moveTo` + `lineTo`) and passes only total `durationMs` to `GestureDescription.StrokeDescription`. Android interpolates a `Path` at **constant speed by arc length**, ignoring `TouchPoint.relativeTimeMs` (so pausing mid-drag or slow-then-fast flicks replay at uniform speed—unlike `DirectTouchInjector.kt:452-494`, which interpolates by `relativeTimeMs`).
  2. `GestureScheduler.kt:248-258` groups all temporally overlapping strokes into one batch; if a player holds a virtual movement joystick for 5 seconds while tapping an attack button 11 times, all 12 strokes merge into one overlapping group exceeding Android's `maxStrokeCount = 10`, returning `PlaybackPlanResult.Invalid` and aborting playback completely!
- **Why It Is a Problem:**
  Complex real gaming combos (hold-joystick + rapid-tap, or variable-speed aim drags) fail or replay inaccurately in Standard Accessibility Mode.
- **User Impact:**
  "Playback failed: exceeds device limit of 10 simultaneous strokes" errors on valid 2-finger combos (1 hold + 10 taps), and inaccurate drag pacing.
- **Recommended Fix:**
  1. In `GestureScheduler`, use Android's **continued strokes** (`StrokeDescription(..., willContinue = true)` + `continueStroke(...)`, API 26+) to split long holds across batch boundaries when >10 sequential taps overlap a single long hold, keeping simultaneous strokes <= `maxStrokeCount`.
  2. For strokes with non-uniform velocity (e.g., pause-mid-drag), segment into continued sub-strokes on significant velocity changes when API >= 26.
- **Verification Test Required:**
  Unit test in `MacroTimingAndSchedulerTest`: 1 finger held for 3s + 15 sequential taps by finger 2 -> must produce a valid multi-batch plan with `<= 10` strokes per batch.

---

#### `MED-03` — Database Integrity Gaps: Missing Foreign Key / Index, Non-Transactional Writes, and Silent Corruption Swallowing
- **Severity:** Medium
- **Files & Lines:**
  - `app/src/main/java/com/example/database/MacroEntities.kt:61-72` (`FloatingButtonEntity` lacks `@ForeignKey` and `@Index("macroId")`)
  - `app/src/main/java/com/example/repository/MacroRepository.kt:74-77` (`deleteMacro` calls `deleteMacroById` and `clearMacroAssignment` in two separate statements without `@Transaction`)
  - `app/src/main/java/com/example/repository/MacroRepository.kt:97-107` (`importMacrosFromJson` inserts in a loop without a transaction)
  - `app/src/main/java/com/example/model/MacroJsonSerializer.kt:26-31` (`strokesFromJson` silently catches `Exception` and returns `emptyList()`)
- **Actual Observed Implementation:**
  `FloatingButtonEntity.macroId` has no SQLite foreign key constraint (`ON DELETE SET NULL`) and no index. Multi-step deletes/imports are not wrapped in `database.withTransaction {}`. Corrupt `strokesJson` silently returns an empty stroke list with zero logging.
- **Why It Is a Problem:**
  Process interruption between delete and unassign leaves dangling button references; partial import failure leaves half-imported duplicates; corrupted DB rows silently look like empty macros instead of reporting a recoverable warning.
- **User Impact:**
  Orphaned floating button bindings, partial imports on failure, and silent data corruption masking.
- **Recommended Fix:**
  Add `@ForeignKey(entity = MacroEntity::class, parentColumns = ["id"], childColumns = ["macroId"], onDelete = ForeignKey.SET_NULL)` and `@Index("macroId")` in a proper v1 -> v2 Room migration; wrap `deleteMacro` and `importMacrosFromJson` in `withTransaction`; log and surface a warning if `strokesFromJson` encounters malformed JSON.
- **Verification Test Required:**
  Room DAO tests verifying `ON DELETE SET NULL` cascading, rollback on mid-import exception, and corruption logging.

---

#### `MED-04` — Foreground Service Notification Uses Full-Color Adaptive Mipmap as `smallIcon`
- **Severity:** Medium
- **Files & Lines:**
  - `app/src/main/java/com/example/overlay/FloatingOverlayService.kt:3345` (`.setSmallIcon(R.mipmap.ic_launcher)`)
- **Actual Observed Implementation:**
  `FloatingOverlayService.buildNotification()` uses `R.mipmap.ic_launcher` as the status-bar small icon, whereas `WirelessPairingNotificationManager.kt:50` uses the monochrome drawable `R.drawable.ic_macrox_logo_small`.
- **Why It Is a Problem:**
  Android requires monochrome alpha-only icons for notification `smallIcon`; passing a full-color adaptive mipmap renders as a solid white/gray square blob in the Android status bar on API 29–36.
- **User Impact:**
  Unpolished, broken-looking status bar icon whenever the Floating Dock is running (also visible in Play Console `specialUse` FGS review video!).
- **Recommended Fix:**
  Replace `R.mipmap.ic_launcher` with a proper monochrome vector icon (`R.drawable.ic_macrox_logo_small` verified to be single-color transparent background).
- **Verification Test Required:**
  Visual inspection of the persistent notification icon in the status bar on physical Android 12–16 devices (light & dark themes).

---

#### `MED-05` — Dead Intent Extra `EXTRA_OPEN_SAVE_DIALOG` & Inaccurate Error Text When Direct Mode Is Preferred
- **Severity:** Medium
- **Files & Lines:**
  - `app/src/main/java/com/example/MainActivity.kt:123` (declared, never consumed)
  - `app/src/main/java/com/example/overlay/FloatingOverlayService.kt:3112` (puts extra `EXTRA_OPEN_SAVE_DIALOG`)
  - `app/src/main/java/com/example/playback/PlaybackEngine.kt:160-165` (always displays `"Accessibility Service is not active..."`)
- **Actual Observed Implementation:**
  `MainActivity.kt` handles `EXTRA_OPEN_ACTIVATION_CENTER` (`lines 105-118`) but completely ignores `EXTRA_OPEN_SAVE_DIALOG`. Meanwhile, `PlaybackEngine.playMacro()` checks `!dispatcher.isConnected()` and emits an Accessibility-only error message even if the user is using Direct Mode and Direct Helper disconnected.
- **Why It Is a Problem:**
  Confusing troubleshooting messages when Direct Mode drops; dead navigation plumbing.
- **User Impact:**
  Users in Direct Mode are told to enable Accessibility even when they intended to reconnect Direct Mode.
- **Recommended Fix:**
  Remove dead `EXTRA_OPEN_SAVE_DIALOG` (or wire it cleanly if needed) and make `PlaybackEngine`'s disconnected message backend-aware via `PlaybackRouter`.
- **Verification Test Required:**
  Unit test verifying `PlaybackEngine` emits a Direct-aware error when `preferDirectMode = true` and Direct Mode is disconnected.

---

#### `MED-06` — Blocking 2.5-Second `getevent` Subprocess Inside Shizuku Binder `onTransact()` Thread
- **Severity:** Medium
- **Files & Lines:**
  - `app/src/main/java/com/example/direct/activation/ShizukuDirectUserService.kt:112`
- **Actual Observed Implementation:**
  Inside `onTransact(TRANSACTION_START_HELPER)`, `ShizukuDirectUserService` calls `GetEventTouchStreamSource.probeTouchscreenDevice()` synchronously on the Binder thread (which can block up to ~2.5s probing `/dev/input` and running `getevent -pl`), unlike `DirectHelperMain.kt:177` which already moved probing to a background thread.
- **Why It Is a Problem:**
  Blocking synchronous Binder `onTransact` calls risks IPC timeouts or Binder pool starvation on slow OEM kernels.
- **User Impact:**
  Slower or timed-out Shizuku activation on affected devices.
- **Recommended Fix:**
  Align `ShizukuDirectUserService` with `DirectHelperMain`: start `DirectHelperServer` immediately with an asynchronous background probe and refresh capabilities when the probe finishes.
- **Verification Test Required:**
  Unit test verifying `TRANSACTION_START_HELPER` returns within <500ms even if touchscreen probing takes 2s.

---

#### `MED-07` — Sub-48dp Touch Targets & Missing Accessibility Semantics on Interactive Controls
- **Severity:** Medium
- **Files & Lines:**
  - `app/src/main/java/com/example/overlay/FloatingOverlayService.kt:989` (`26dp` Direct pill), `1218/1236/1275/1510` (`30–32dp` chips/buttons), `3065` (`34dp x 34dp` circle buttons), `3381` (`18dp` edge tab width)
  - `app/src/main/java/com/example/ui/screens/SettingsScreen.kt:488` (`24dp`/`30dp` clickable color swatches, no `contentDescription`)
  - `app/src/main/java/com/example/ui/screens/FloatingControlsScreen.kt:427` (`40dp` delete `IconButton`), `514` (`24dp`/`30dp` clickable color swatches, no `contentDescription`)
  - `app/src/main/java/com/example/ui/screens/HomeScreen.kt:144` (`44dp` Help `IconButton`)
- **Actual Observed Implementation:**
  Multiple Compose buttons and overlay dock controls fall below Android's `48dp x 48dp` minimum touch-target guideline, and color-picker circles lack TalkBack semantics/labels.
- **Why It Is a Problem:**
  Google Play Pre-Launch Report (Accessibility Scanner) flags sub-48dp touch targets and missing content descriptions; small dock buttons (`34dp`, `26dp`) are easy to mis-tap during fast mobile gameplay.
- **User Impact:**
  Mis-taps in games and Play Console Pre-Launch Accessibility warnings.
- **Recommended Fix:**
  Expand Compose touch targets to `48.dp` (via `Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)` or wrapping visual 28dp swatch inside a 48dp clickable `Box` with `semantics { contentDescription = colorName }`), and increase overlay dock primary controls to at least `40–44dp` (with hit-slop `TouchDelegate` to `48dp` where compact gaming bar space permits).
- **Verification Test Required:**
  Run Google Accessibility Scanner / Play Console Pre-Launch Report across all screens with zero touch-target or label warnings.

---

#### `MED-08` — Unused Build Plugins (`secrets`, `google-services`) and Committed Binary Bloat (`apk/MacroX-v1.3.5-debug.apk`, `debug.keystore.base64`)
- **Severity:** Medium
- **Files & Lines:**
  - `build.gradle.kts:6-7`, `app/build.gradle.kts:7-8, 103-109`
  - `apk/MacroX-v1.3.5-debug.apk` (13 MB debug APK committed in repo)
  - `debug.keystore.base64` (committed in repo root)
- **Actual Observed Implementation:**
  The `secrets` and `google-services` Gradle plugins remain applied even though Firebase dependencies are commented out and `.env.example` has no active keys. A 13 MB debug APK (`apk/MacroX-v1.3.5-debug.apk`) is tracked in Git even though `release_apk_validator.py` explicitly rejects debug APKs.
- **Why It Is a Problem:**
  Unnecessary Gradle plugins slow builds and introduce unneeded third-party build tasks. Keeping a 13 MB debug APK in `apk/` bloats repository clones and can confuse contributors looking for production releases. *(Note: Do not touch `debug.keystore.base64` or `metadata.json`'s `MAJOR_CAPABILITY_SERVER_SIDE_GEMINI_API` inside AI Studio if required by the AI Studio preview environment, but exclude committed APKs from Git.)*
- **User Impact:**
  Longer clone/CI times and confusion if users mistakenly download `apk/MacroX-v1.3.5-debug.apk` directly from the GitHub file tree.
- **Recommended Fix:**
  Remove `apk/MacroX-v1.3.5-debug.apk` from the repository (add `apk/*.apk` or `apk/*debug*.apk` to `.gitignore`) and document that releases are exclusively downloaded from GitHub Releases / Google Play. Audit unused Gradle plugins once outside AI Studio's template constraints.
- **Verification Test Required:**
  Verify `ci.yml` and `release.yml` succeed cleanly without any committed APK in `apk/`.

---

#### `MED-09` — Android 14–16 Compatibility Gaps (Large-Screen Resizability, `ServiceInfoCallback` Cleanup, 16 KB ELF Verification, Stale UI Labels)
- **Severity:** Medium
- **Files & Lines:**
  - `app/build.gradle.kts:11-18` (`targetSdk = 36`, `compileSdk = 36.1`)
  - `app/src/main/AndroidManifest.xml:25-39` (no explicit `enableOnBackInvokedCallback`; default resizability under Android 16)
  - `app/src/main/java/com/example/direct/activation/WirelessAdbDiscoveryManager.kt:250-253` (`activeInfoCallbacks` grows without removing failed/lost callbacks until `stopDiscovery()`)
  - `app/src/main/java/com/example/ui/screens/RecordingScreen.kt:400` (`badge = "Android 10–15"` despite `targetSdk = 36`)
- **Actual Observed Implementation:**
  1. `targetSdk = 36` opts MacroX into Android 16 behavior changes (mandatory edge-to-edge enforcement, predictive back, and adaptive resizability on screens `>= 600dp` width).
  2. On API 34+, `WirelessAdbDiscoveryManager.onServiceFound` appends a new `ServiceInfoCallback` to `activeInfoCallbacks` on every discovery event and never removes it on `onServiceInfoCallbackRegistrationFailed` or `onServiceLost`.
  3. No automated check verifies whether transitive native `.so` libraries (if any exist in the final packaged `.aab`, e.g., from `androidx.graphics` or `datastore`) satisfy Google Play's **16 KB memory page size** alignment mandate (required for Android 15+/16 devices).
  4. UI labels still state `"Android 10–15"` instead of `"Android 10–16"`.
- **User Impact:**
  Minor memory leak during prolonged Wi-Fi mDNS scans on Android 14–16; potential Play Console 16 KB alignment warning if any transitive `.so` is unaligned; inaccurate OS label on Android 16 devices.
- **Recommended Fix:**
  1. Unregister and remove failed/lost `ServiceInfoCallback` instances immediately in `WirelessAdbDiscoveryManager`.
  2. Run Android's `zipalign -c -P 16` / `readelf -l` alignment check in CI on the release `.aab`/`.apk` to verify 16 KB page-size compliance (or confirm zero `.so` files are bundled).
  3. Test predictive back gesture (`BackHandler` in `MainActivity.kt:211-214`) and foldable/tablet multi-window layout on Android 16.
  4. Update `"Android 10–15"` labels to `"Android 10+"` or `"Android 10–16"`.
- **Verification Test Required:**
  Verify 16 KB alignment via `apkanalyzer` / Play Console upload check and test predictive back + split-screen on Android 16 emulator/device.

---

#### `MED-10` — Release Pipeline Hardening Gaps (Mutable Action Tags, Partial Tag/Release Failure, Outdated Docs)
- **Severity:** Medium
- **Files & Lines:**
  - `.github/workflows/ci.yml:27, 30, 36, 39, 81` & `.github/workflows/release.yml:34, 131, 138, 142, 631` (actions pinned to mutable `@v4` tags instead of commit SHAs)
  - `.github/workflows/release.yml:621-627` (pushes Git tag before `gh release create`)
  - `.github/scripts/auto_release_version.py:107-128` (only checks GitHub Releases for `already_released`, not orphan tags)
  - `docs/GITHUB_RELEASES.md:90-92, 181-183` (stale instructions referencing manual tag push and `workflow_dispatch`)
- **Actual Observed Implementation:**
  1. Third-party GitHub Actions are referenced by mutable major tags (`@v4`).
  2. If `git push origin refs/tags/$TAG_NAME` succeeds (`release.yml:621`) and `gh release create` subsequently fails due to a transient GitHub API error, the tag remains orphaned on origin without a Release; re-running the workflow computes `v(N+1)` instead of recovering `vN`.
  3. `docs/GITHUB_RELEASES.md` contains leftover manual-tagging and `workflow_dispatch` troubleshooting rows from before the automatic `workflow_run` upgrade.
- **User Impact:**
  Supply-chain exposure if an upstream Action tag is compromised; version-number gaps on transient GitHub API failures; developer confusion from contradictory docs.
- **Recommended Fix:**
  1. Pin all GitHub Actions to full 40-char commit SHAs (with `# v4.x.y` comment).
  2. Handle partial tag/release recovery (or clean up the tag on `gh release create` failure, and add an explicit recovery guide).
  3. Update `docs/GITHUB_RELEASES.md` to remove outdated manual-tag / `workflow_dispatch` sections.
- **Verification Test Required:**
  Unit test in `test_auto_release_version.py` covering orphan-tag scenarios, plus dry-run verification of updated workflow YAML.

---

#### `MED-11` — Direct Mode Hardware Clock Offset Drift Across Screen Sleep & QuickSave Channel Drain Race
- **Severity:** Medium
- **Files & Lines:**
  - `app/src/main/java/com/example/overlay/FloatingOverlayService.kt:1989-2007` (one-shot `hardwareClockOffsetMs = SystemClock.uptimeMillis() - sanitized.eventTimeMs`)
  - `app/src/main/java/com/example/overlay/FloatingOverlayService.kt:1840-1857` (closes `directFrameChannel` immediately on QuickSave tap)
- **Actual Observed Implementation:**
  `FloatingOverlayService` computes `hardwareClockOffsetMs` once on the first Direct touch frame by subtracting the evdev timestamp (`CLOCK_REALTIME` in `EvdevBinaryDecoder.kt:86`) from `SystemClock.uptimeMillis()`. Because `uptimeMillis()` pauses during deep sleep while `CLOCK_REALTIME` advances (and can jump on NTP sync), any sleep or NTP adjustment during a paused session introduces timestamp drift. Additionally, `onRecQuickSaveClicked()` cancels `directFrameConsumerJob` and closes `directFrameChannel` immediately before draining buffered frames.
- **User Impact:**
  Potential timing offset if a user locks the screen mid-recording, or a dropped final tap if QuickSave is pressed milliseconds after the last gesture.
- **Recommended Fix:**
  Use `SystemClock.elapsedRealtime()` (or recompute offset on resume after pause) and avoid `CLOCK_REALTIME` jumps; in `onRecQuickSaveClicked()`, drain any already-buffered frames in `directFrameChannel` before invoking `quickSaveHandler.quickSave()`.
- **Verification Test Required:**
  Unit test verifying pause -> clock jump -> resume preserves accurate relative stroke start times, and QuickSave retains buffered final frames.

---

#### `MED-12` — No Uncaught Crash Diagnostics or Process-Death Recording Recovery
- **Severity:** Medium
- **Files & Lines:**
  - `app/src/main/java/com/example/GameMacroApplication.kt:1-86`
  - `app/src/main/java/com/example/recording/RecordingEngine.kt:45-120`
- **Actual Observed Implementation:**
  All in-progress recording state lives exclusively in memory (`RecordingEngine` inside `AppContainer`). There is no local crash log capture (privacy-safe, on-device only for user-initiated bug reports) and no temporary autosave/draft persistence if Android's low-memory killer terminates MacroX while a heavy 3D game is in the foreground.
- **User Impact:**
  Heavy games can cause Android LMK to terminate MacroX mid-recording, losing unsaved gestures without explanation.
- **Recommended Fix:**
  Add optional draft auto-checkpointing to a temporary local Room draft row (or DataStore/file) on recording pause, and provide an opt-in local diagnostics export ("Copy Diagnostics Report", excluding secrets/tokens) in Settings/Help.
- **Verification Test Required:**
  Simulate process death (`adb shell am kill` on test device) while recording is paused and verify draft recovery prompt on relaunch.

---

### Low-Severity Findings

#### `LOW-01` — Dead Unused Method `attachDragBehavior()`
- **Severity:** Low | **File:** `app/src/main/java/com/example/overlay/FloatingOverlayService.kt:3119-3171`
- **Observed:** `attachDragBehavior()` is never called anywhere; dock drag uses `createDockDragListener()` and floating buttons use `HoldTriggerTouchController`.
- **Fix:** Remove dead code during `FloatingOverlayService` refactoring (`MED-01`).

#### `LOW-02` — Unused Variable & Non-Constant-Time `BigInteger` Math in `Spake2Protocol.kt`
- **Severity:** Low | **File:** `app/src/main/java/com/example/direct/adb/Spake2Protocol.kt:53, 114-126`
- **Observed:** Line 53 allocates unused `val bytes = ByteArray(32)`. `EdwardsPoint.scalarMul` uses variable-time `BigInteger` double-and-add. Risk is low because pairing runs over an ephemeral local TLS 1.3 connection with a one-time 6-digit code, but cleaning up dead allocations and documenting the timing scope improves cryptographic hygiene.

#### `LOW-03` — Unclosed Daemon Executor in `WirelessAdbDiscoveryManager`
- **Severity:** Low | **File:** `app/src/main/java/com/example/direct/activation/WirelessAdbDiscoveryManager.kt:68-70`
- **Observed:** `resolveExecutor` is a single-thread daemon `ScheduledExecutorService` created for the app's lifetime with no explicit `shutdown()` hook. Low impact as a singleton daemon thread.

#### `LOW-04` — Hardcoded Inline UI Strings Prevent Localization
- **Severity:** Low | **Files:** `app/src/main/res/values/strings.xml` (only 27 lines) vs. inline English strings across all Compose screens and `FloatingOverlayService.kt`.
- **Fix:** Extract user-facing strings to `res/values/strings.xml` to enable localization and cleaner accessibility audits.

#### `LOW-05` — CI Workflows Do Not Run Python Script Unit Tests
- **Severity:** Low | **Files:** `.github/workflows/ci.yml`, `.github/scripts/test_auto_release_version.py`, `test_release_apk_validator.py`, `test_workflow_python_compat.py`
- **Observed:** Three Python unit-test suites exist in `.github/scripts/`, but `ci.yml` never executes `python3 -m unittest discover -s .github/scripts`.
- **Fix:** Add a fast (<5s) Python unit-test step in `.github/workflows/ci.yml`.

---

## 5. Google Play Developer Program Compliance Matrix

Official policy references verified against Google Play Developer Policy Center & Android Developer documentation:
- AccessibilityService API Policy: `https://support.google.com/googleplay/android-developer/answer/10964491`
- Target API Level Requirements: `https://support.google.com/googleplay/android-developer/answer/11926878`
- Foreground Service Permissions Policy: `https://support.google.com/googleplay/android-developer/answer/13392821`
- Device and Network Abuse / Malicious Behavior: `https://support.google.com/googleplay/android-developer/answer/9888379` & `/9888170`
- User Data & Privacy Policy / Data Safety: `https://support.google.com/googleplay/android-developer/answer/10144311`
- 16 KB Page Size Requirement (Android 15+): `https://developer.android.com/guide/practices/page-sizes`
- Google Play App Signing & Android App Bundle (`.aab`): `https://developer.android.com/guide/app-bundle`

| Policy Area | Official Requirement | MacroX Observed Status | Compliance Verdict | Required Remediation |
|---|---|---|---|---|
| **Target API Level (2025–2026)** | API 35 required from Aug 31, 2025; **API 36 (Android 16)** required for new apps & updates starting **Aug 31, 2026**. | `targetSdk = 36`, `compileSdk = 36.1` (`app/build.gradle.kts:11-18`). | **PASS (Technical)** — needs physical API 36 testing | Complete physical Android 16 testing (`CRIT-06`, `MED-09`). |
| **AccessibilityService API — `isAccessibilityTool`** | `isAccessibilityTool="true"` is strictly reserved for apps primarily designed to assist users with disabilities. | Correctly omitted (`accessibility_service_config.xml:1-12`). | **PASS** | Do **not** set `isAccessibilityTool="true"`. |
| **AccessibilityService API — Prominent Disclosure & Consent** | Non-accessibility tools MUST display an in-app Prominent Disclosure explaining accessed data/purpose and obtain affirmative consent *before* enabling. | **Missing** (`HomeScreen`, `SettingsScreen`, `RecordingScreen`, `HelpScreen` jump directly to Settings). | **FAIL (CRITICAL)** | Implement mandatory pre-Settings Prominent Disclosure modal with Agree/Decline (`CRIT-01`). |
| **AccessibilityService API — Automation Rules & Declaration** | Must serve a narrow, user-configured deterministic purpose (no autonomous planning/cheating). Requires Play Console declaration + demo video. | Deterministic user-recorded scripts only (no AI/autonomous loops), **but** missing Play Console declaration/video and UI copy emphasizes `"gaming automation"`. | **FAIL (CRITICAL)** | Refine copy to emphasize deterministic user-triggered gesture replay; submit Play Console declaration + video (`CRIT-05`). |
| **Foreground Service (`specialUse`)** | Requires `FOREGROUND_SERVICE_SPECIAL_USE`, `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` in manifest, AND Play Console justification + user-impact + demo video. | Manifest property present (`AndroidManifest.xml:63-70`), **but** Play Console declaration + video missing and notification smallIcon uses mipmap (`MED-04`). | **FAIL (HIGH)** | Fix smallIcon (`MED-04`); prepare Play Console `specialUse` declaration + video (`CRIT-05`). |
| **Malicious Behavior / Non-SDK APIs / Privileged Shell** | Apps must not bypass Android sandbox/security via `app_process`, hidden `INJECT_EVENTS` reflection, raw `/dev/input` reading, or embedded ADB self-launching. | **Direct Mode** (`DirectHelperMain`, `DirectTouchInjector`, `AdbTlsClient`, `GetEventTouchStreamSource`, `ShizukuProvider`) bundled in default APK. | **FAIL (CRITICAL)** | Strip Direct Mode, Shizuku, ADB TLS, and `INTERNET`/`ACCESS_WIFI_STATE` from Play Store builds (`CRIT-02`). |
| **Permissions & Storage (Photo Picker / Least Privilege)** | Avoid broad storage permissions (`READ_EXTERNAL_STORAGE`, `READ_MEDIA_*`); request only necessary permissions. | Uses SAF (`OpenDocument` / `CreateDocument`) for JSON import/export; no broad media/storage permissions. However, `INTERNET`, `ACCESS_WIFI_STATE`, and `INTERACT_ACROSS_USERS_FULL` (Shizuku) are declared solely for Direct Mode. | **PARTIAL** | Remove `INTERNET`, `ACCESS_WIFI_STATE`, and `ShizukuProvider` in Play builds once Direct Mode is separated (`CRIT-02`). |
| **App Bundle (`.aab`) & Play App Signing** | All new Play apps must upload `.aab` (not `.apk`) enrolled in Play App Signing. | Only `:app:assembleRelease` (`.apk`) exists; `isMinifyEnabled = false`. | **FAIL (CRITICAL)** | Add `:app:bundleRelease`, enable R8 minification, upload mapping file (`CRIT-04`). |
| **Privacy Policy & Data Safety** | Valid HTTPS Privacy Policy URL required in Play Console and in-app; Data Safety form must accurately reflect zero collection + any backup/export. | No Privacy Policy URL in-app or in repo; Data Safety form not prepared. | **FAIL (CRITICAL)** | Publish HTTPS Privacy Policy, link inside `SettingsScreen`, complete Data Safety form (`CRIT-05`). |
| **16 KB Memory Page Sizes** | Required for Android 15+ (API 35+) apps with native `.so` libraries (Nov 2025+ enforcement). | Pure Kotlin app code; transitive `.so` libraries in `.aab` have **not** been inspected/verified. | **UNVERIFIED (MEDIUM)** | Audit packaged `.aab` for `.so` files and verify 16 KB alignment (`MED-09`). |
| **App Metadata & Title Policy** | Title <= 30 chars, no emojis, no ALL CAPS, no promotional buzzwords ("Free", "Best", "#1"). | `app_name` = `"MacroX"` (6 chars, clean). | **PASS** | Maintain clean title and compliant store description. |
| **System Integrity (No Dynamic Code Loading)** | No downloading/executing external `.dex`/`.jar`/`.so` code. | No remote code download. *(Note: `DirectHelperMain` launches own installed APK via `app_process` — still triggers Play Protect/Malicious Behavior heuristics under `CRIT-02`.)* | **FAIL (via CRIT-02)** | Remove `app_process` self-launching from Play builds (`CRIT-02`). |

---

## 6. Play Protect Installation-Block Investigation Report

### 6.1 Why Google Play Protect Flags or Blocks MacroX

Based strictly on code and manifest evidence in this repository, MacroX triggers **multiple compounding Google Play Protect / Android security signals**, especially when sideloaded as an APK from GitHub Releases:

1. **High-Risk Permission Combination ("Banking Trojan / Click-Fraud" Heuristic Profile):**
   `AndroidManifest.xml` simultaneously declares:
   - `BIND_ACCESSIBILITY_SERVICE` (`canPerformGesture="true"`, `canRequestFilterKeyEvents="true"`)
   - `SYSTEM_ALERT_WINDOW` (full-screen touch-capturing overlays)
   - `FOREGROUND_SERVICE_SPECIAL_USE`
   - `INTERNET` + `ACCESS_WIFI_STATE`
   - `POST_NOTIFICATIONS`
   - `ShizukuProvider` requesting `android.permission.INTERACT_ACROSS_USERS_FULL`
   On Android 13–16, Play Protect's **Enhanced Fraud Protection** explicitly targets sideloaded APKs combining `AccessibilityService`, overlays, and network (`INTERNET`) access.
2. **Privileged Shell & Hidden-API Reflection Patterns:**
   - Spawning `app_process /system/bin` daemons via `Runtime`/`shell` (`AdbTlsClient.kt:611-706`, `ShizukuActivationManager.kt:175-254`).
   - Reflecting on hidden system classes (`android.os.ServiceManager`, `android.app.IActivityManager$Stub`, `android.hardware.input.InputManagerGlobal`, `injectInputEvent`).
   - Executing `getevent` / opening `/dev/input/eventX` directly (`GetEventTouchStreamSource.kt`).
   Static scanners classify these byte-code strings alongside privilege-escalation / input-injection toolkits.
3. **Unprotected Exported ContentProvider & Unminified Release Binary:**
   - `DirectBinderProvider` (`android:exported="true"` without `android:permission`, `HIGH-07`).
   - `isMinifyEnabled = false` (`CRIT-04`) ships all unused template/library classes and raw internal strings.
4. **Sideload Distribution Without Play Reputation / Developer Verification:**
   - Distributing APKs directly from GitHub Releases (outside Google Play) with a newly created self-signed keystore and a random `com.aistudio.*.kqvnpx` package name has **zero install reputation history** in Google's Play Protect verification database, causing Android to show "Unsafe app blocked" or "Unrecognized developer" prompts.

### 6.2 Legitimate Technical Fixes vs. Google Review / Appeal Actions

> **Compliance Principle:** Never attempt to hide permissions, misrepresent app behavior, obfuscate code to evade detection, instruct users to disable Play Protect, or churn package IDs to bypass warnings. All remediation must be transparent and policy-compliant.

| Category | Action | Expected Impact |
|---|---|---|
| **Technical Fix (Highest Impact — Play Build)** | Remove Direct Mode (`app_process`, `AdbTlsClient`, `Shizuku`, `/dev/input`, `InputManagerGlobal` reflection, `DirectBinderProvider`) AND remove `INTERNET` and `ACCESS_WIFI_STATE` from the Google Play build. An offline app with **zero `INTERNET` permission** dramatically lowers exfiltration/fraud risk signals. | Eliminates the strongest Play Protect & Play Store risk triggers. |
| **Technical Fix (Required for All Builds)** | Add an explicit in-app **AccessibilityService Prominent Disclosure** with affirmative user consent (`CRIT-01`) and link a real HTTPS **Privacy Policy** (`CRIT-05`). | Demonstrates transparent user-consented behavior required by Google's Unwanted Software (MUWS) & Accessibility policies. |
| **Technical Fix (Security Hygiene)** | Exclude `adb/` from Android Auto Backup (`HIGH-01`), secure loopback IPC (`HIGH-02`), enable R8 minification cleanly (`CRIT-04`), and remove committed debug APKs (`MED-08`). | Removes security defects flagged by automated APK analysis. |
| **Distribution & Reputation Fix** | Publish the compliant build through **Google Play** (Internal -> Closed -> Production) using **Play App Signing** under a verified Google Play Developer account with a permanent developer-owned `applicationId` (chosen once *before* first Play upload). | Apps verified and distributed via Google Play carry Play Protect verification trust and eliminate sideload fraud blocks. |
| **Official Google Review / Appeal (If Sideloaded Build Is Legitimately Flagged)** | For an open-source, transparent, policy-compliant sideloaded build falsely flagged by Play Protect: submit an official review request via the **Google Play Protect Appeals Form** (`https://support.google.com/googleplay/android-developer/contact/protectappeals`), providing the exact package name, signing certificate SHA-256 fingerprint, APK sample, source repository link, and clear explanation of the user-initiated functionality. | Legitimate, transparent path to clear false-positive Play Protect warnings without violating Google policies. |

---

## 7. Physical Device Testing Matrix (Required Before Closed Testing / Play Review)

Because **0 of these tests have been executed on physical hardware**, all rows below must be executed and signed off with screenshots/logcat traces before advancing past Internal Testing.

### Target Device Matrix

| Slot | Android Version / API | OEM / Skin | Form Factor | Key Platform Risks to Validate |
|---|---|---|---|---|
| **D1** | Android 12 (API 31/32) | Samsung One UI or Pixel | Phone | Untrusted-touch overlay occlusion (`FLAG_NOT_TOUCHABLE` + `alpha=0f` during Live Echo), `PendingIntent` mutability, background FGS start restrictions |
| **D2** | Android 13 (API 33) | Xiaomi MIUI / HyperOS | Phone | `POST_NOTIFICATIONS` runtime denial/grant, MIUI aggressive overlay/accessibility kill, `USB debugging (Security settings)` |
| **D3** | Android 14 (API 34) | OPPO / Realme ColorOS | Phone | `FOREGROUND_SERVICE_SPECIAL_USE`, `AccessibilityService.onMotionEvent()` API 34+ capture, `NsdManager.ServiceInfoCallback`, `Disable permission monitoring` |
| **D4** | Android 15 (API 35) | Pixel (or 16 KB image) | Phone / Tablet | 16 KB page-size compatibility, edge-to-edge system bar insets, FGS lifecycle stability |
| **D5** | Android 16 (API 36) | Pixel / Reference API 36 | Phone & Tablet / Foldable | Mandatory edge-to-edge, predictive back gesture, large-screen `>=600dp` resizability & rotation handling |

### Mandatory End-to-End Physical Test Cases

| Test ID | Area | Procedure | Pass Criteria |
|---|---|---|---|
| **QA-01** | Accessibility Disclosure & Setup | Fresh install -> tap Enable Accessibility from Home/Record/Settings/Help -> tap Decline -> tap Agree -> enable service in Settings -> return. | Disclosure appears every time before Settings; Decline does not open Settings; Agree opens Settings; status flips to Connected on return. |
| **QA-02** | Overlay Touch Pad + Live Echo | Launch Floating Dock over a real 3D/2D game -> enter Recording (Overlay Pad) -> tap/swipe menus with Live Echo ON -> toggle GAME mode -> tap ✓ QuickSave. | Game menus respond to echoed taps without echo-loop recursion; gestures saved accurately; auto-created floating button appears non-overlapping. |
| **QA-03** | API 34+ Accessibility Motion Capture | On D3/D4/D5 (API 34–36): select Accessibility Motion Capture -> record taps/swipes in a real game -> tap dock buttons -> save. | Strokes capture with TalkBack OFF; dock taps pause/save instead of recording garbage; TalkBack ON displays clear warning without crashing. |
| **QA-04** | Multi-Touch & Complex Combo Playback | Record 2-finger simultaneous gesture + hold-and-tap combo -> play at 1x, 5x, 20x, Turbo Zero-Gap, Infinite Loop, and Hold-to-Repeat (dock, floating button, Volume Up) -> hit Volume Down emergency stop. | Multi-touch replays accurately in portrait & landscape; Volume Down halts immediately; no stuck holds after `ACTION_CANCEL` or screen lock. |
| **QA-05** | Rotation & Foldable / Tablet Layout | Start dock + floating buttons in portrait -> launch landscape game -> rotate 180° -> test split-screen on tablet/foldable. | Dock and buttons clamp inside visible bounds; coordinates scale accurately across orientations; Compose UI adapts cleanly without clipping. |
| **QA-06** | Foreground Notification & Lifecycle | Start dock -> verify status bar icon -> tap STOP ALL / Show Dock / Close actions -> force-revoke Overlay permission while running -> toggle Accessibility OFF mid-playback. | Monochrome status bar icon renders cleanly; all 3 notification actions work; revoking permissions stops gracefully with zero crashes. |
| **QA-07** | Room Persistence, Import/Export & Upgrade | Save 10 macros + 4 floating buttons -> export JSON -> delete 1 macro (verify button unassigns) -> import JSON -> test oversized/corrupt JSON -> upgrade from `v1.3.5 (9)` to new signed release. | Zero data loss across upgrade; corrupt/oversized files fail gracefully without OOM; buttons unassign atomically. |
| **QA-08** | Direct Mode *(Sideload / Power-User Build Only)* | Pair via Wireless Debugging 6-digit notification reply (D2/D3/D4/D5) -> reconnect after Wireless toggle -> activate via Shizuku -> record 15s drag + multi-touch -> replay -> stop dock -> reboot phone. | Zero `BroadcastReceiver` ANRs; zero `TLSV1_ALERT_CERTIFICATE_REQUIRED` after pairing; long drags play cleanly; `STOP_CAPTURE` succeeds on dock close; clean auto-fallback after reboot. |

---

## 8. Release Pipeline Assessment

### What Works Well
- **CI Verification (`.github/workflows/ci.yml`):** Cleanly runs temporary debug keystore provisioning (`ensure-debug-keystore.sh` without logging passwords), bounded exponential-backoff retry (`gradle-retry.sh`, 3 attempts on HTTP 429/5xx only, never retrying compilation/assertion/lint failures), unit tests (`--no-configuration-cache`), debug lint, report upload on `if: always()`, and keystore cleanup.
- **Automatic Trigger & Concurrency (`.github/workflows/release.yml`):** Triggers strictly via `workflow_run` on successful `push` to `main` (ignoring PRs, forks, other branches, and failed CI), serialized via `concurrency: group: macrox-auto-release-main` (`cancel-in-progress: false`).
- **Signing & Secret Hygiene:** Keeps `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD` strictly separated, validates alias `upload` and private-key unlock via `KeyStore.getKey`, never generates a fallback release key, verifies certificate SHA-256 via `apksigner`, rejects debug/unsigned APKs, and `shred -u` wipes the temporary keystore in `if: always()`.
- **Automatic Sequential Versioning (`auto_release_version.py`):** Computes strictly increasing `versionCode` and unique `vX.Y.Z` tags without committing back to `main`, preventing infinite CI loops and duplicate releases for the same commit SHA.

### Gaps Blocking Production / Play Store Releases
1. **No `.aab` Build or Play Publishing Job (`CRIT-04`):** `release.yml` only builds `:app:assembleRelease` (`.apk`). Production Play releases require `:app:bundleRelease` (`.aab`), R8 minification (`isMinifyEnabled = true`), and archived `mapping.txt`.
2. **Release Recovery Edge Case (`MED-10`):** `git push origin refs/tags/$TAG_NAME` (`release.yml:621`) runs before `gh release create` (`line 623`). A transient GitHub API error leaves an orphan tag; re-running skips that version and jumps to `v(N+1)`.
3. **Supply-Chain Pinning (`MED-10`):** Actions use mutable `@v4` tags instead of pinned commit SHAs.
4. **Untested CI Scripts in CI (`LOW-05`):** `.github/scripts/test_*.py` are not executed by `ci.yml`.
5. **Committed Debug Binary (`MED-08`) & Stale Docs (`MED-10`):** `apk/MacroX-v1.3.5-debug.apk` (13 MB) is still tracked in Git, and `docs/GITHUB_RELEASES.md:90-92, 181-183` still contain superseded manual-tagging instructions.
6. **Secret Verification Reminder (Never Expose Values):** Confirm in GitHub Repository Settings -> Secrets and variables -> Actions that `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` (`upload`), and `KEY_PASSWORD` are backed up offline in two encrypted vaults, and enroll in **Google Play App Signing** before first Play upload.

---

## 9. Prioritized Remediation Roadmap

### Phase 1 — Compliance, Identity & Architecture Decisions (Blocks Play Store & Internal Testing)
1. **Finalize Distribution Split (`CRIT-02`, `CRIT-03`):**
   - Choose permanent developer-owned `applicationId` (e.g., `com.madnalabs.macrox`) before creating the Google Play Console app, and replace all hardcoded `com.aistudio.gamemacro.kqvnpx` strings with `BuildConfig.APPLICATION_ID`.
   - Separate the Google Play release from Direct Mode so the Play `.aab` contains **zero** `app_process`, hidden API reflection, `/dev/input`, `AdbTlsClient`, `ShizukuProvider`, `DirectBinderProvider`, `INTERNET`, or `ACCESS_WIFI_STATE`.
2. **Implement Accessibility Prominent Disclosure & Consent (`CRIT-01`):**
   - Gate every `openAccessibilitySettings()` call behind an explicit in-app disclosure modal with Agree/Decline actions.
3. **Publish Privacy Policy & Prepare Play Console Assets (`CRIT-05`):**
   - Host an HTTPS Privacy Policy and add an in-app link in `SettingsScreen.kt`.
   - Audit UI/store copy for deterministic user-triggered gesture replay clarity.
   - Draft Play Console Data Safety, AccessibilityService declaration + video, and `specialUse` FGS declaration + video.

### Phase 2 — Security, Data Integrity & Core Bug Fixes (Blocks Closed Testing)
4. **Fix Security & Backup Leaks (`HIGH-01`, `HIGH-02`, `HIGH-06`, `HIGH-07`):**
   - Exclude `adb/` from `backup_rules.xml` & `data_extraction_rules.xml` (or use `noBackupFilesDir` + Keystore encryption).
   - Add `MAX_JSON_DEPTH = 16`, bounded thread pool, and connection cap (or `LocalServerSocket` + `SO_PEERCRED`) to `DirectHelperServer` (for power-user builds).
   - Cap JSON import file size (5 MB) and max macros/strokes/points in `GameMacroViewModel` / `MacroJsonSerializer`.
5. **Fix ANR, Lifecycle, Database & Recording Bugs (`HIGH-03`, `HIGH-04`, `HIGH-05`, `HIGH-08`, `MED-02`, `MED-03`, `MED-04`):**
   - Move Wireless Pairing notification action out of `BroadcastReceiver.goAsync()` into a foreground service / worker (`HIGH-03`).
   - Enable Room `exportSchema = true`, remove `fallbackToDestructiveMigration`, add FK/index + `@Transaction` writes (`HIGH-04`, `MED-03`).
   - Add stroke point decimation / batch splitting so >10.2s drags work in Direct Mode (`HIGH-05`) and >10 overlapping taps over a hold work in Accessibility Mode (`MED-02`).
   - Fix `FloatingOverlayService.onDestroy()` `stopCapture()` cancellation (`HIGH-08`) and switch notification `smallIcon` from `R.mipmap.ic_launcher` to monochrome vector `R.drawable.ic_macrox_logo_small` (`MED-04`).

### Phase 3 — Production Build, Refactoring & Physical QA (Blocks Play Review & Production)
6. **Enable R8 Minification, `.aab` Pipeline & 16 KB Check (`CRIT-04`, `MED-08`, `MED-09`, `MED-10`, `LOW-05`):**
   - Enable `isMinifyEnabled = true` + `isShrinkResources = true` + verified `proguard-rules.pro`.
   - Add `:app:bundleRelease` (`.aab`) + `mapping.txt` archival to `.github/workflows/release.yml`, run `.github/scripts/test_*.py` in `ci.yml`, pin Actions to SHAs, remove `apk/MacroX-v1.3.5-debug.apk`, and verify 16 KB page-size alignment.
7. **Polish UX, Accessibility & Modularity (`MED-01`, `MED-05`, `MED-06`, `MED-07`, `MED-11`, `MED-12`, `LOW-01`–`LOW-04`):**
   - Split 3,467-line `FloatingOverlayService.kt` into modular controllers.
   - Fix sub-48dp touch targets & color-swatch TalkBack labels; update `"Android 10–15"` badges; clean up `WirelessAdbDiscoveryManager` API 34+ callbacks and `ShizukuDirectUserService` Binder blocking.
8. **Execute Physical Device Testing Matrix (`CRIT-06`):**
   - Complete `QA-01` through `QA-08` across Android 12–16 (Pixel, Samsung, Xiaomi, OPPO/Realme) and fix any device-specific regressions before Play Console Closed Testing (14-day / 12-tester requirement for personal Play accounts) and Play Review.

---

## 10. Production Readiness Verdict

# **`NOT READY`**

**Summary Justification:**
MacroX has a capable core architecture and strong pure-JVM unit-test discipline (121 unit tests + automated GitHub APK release validation), but it **cannot** be shipped to Google Play or general production in its current state (`v1.3.6`) due to:
1. **Six Critical blockers:** Missing Accessibility Prominent Disclosure (`CRIT-01`), privileged shell/hidden-API Direct Mode bundled in the default APK (`CRIT-02`), hardcoded placeholder AI Studio `applicationId` (`CRIT-03`), missing `.aab` / disabled R8 minification (`CRIT-04`), missing Privacy Policy and Play Console declarations (`CRIT-05`), and zero physical-device verification across Android 12–16 (`CRIT-06`).
2. **Eight High-severity engineering/security issues** affecting ADB key backup security (`HIGH-01`), loopback IPC DoS resilience (`HIGH-02`), BroadcastReceiver ANRs (`HIGH-03`), Room schema data loss risk (`HIGH-04`), long-drag playback failure (`HIGH-05`), OOM on large JSON imports (`HIGH-06`), exposed ContentProvider lint suppression (`HIGH-07`), and Direct capture teardown cleanup (`HIGH-08`).

Completing **Phase 1 + Phase 2** will bring MacroX to **`READY FOR INTERNAL TESTING`**; completing **Phase 3** (including the physical Device Testing Matrix across Android 12–16) is required to reach **`READY FOR CLOSED TESTING`** and **`READY FOR PLAY REVIEW`**.

---

## 11. Phase 1 Production Remediation Status (Security, Data Integrity, Lifecycle & Crash Prevention)

**Phase 1 Execution Scope:** Remediated all 8 High-severity engineering findings (`HIGH-01` through `HIGH-08`) without removing existing features or changing `applicationId` (`com.aistudio.gamemacro.kqvnpx`), signing configs, or GitHub release workflows. Critical Play Store compliance blockers (`CRIT-01`–`CRIT-06`), Medium findings (`MED-01`–`MED-12`), and Low findings (`LOW-01`–`LOW-05`) remain intentionally deferred to subsequent phases.

**Overall Automated Verification (Host JVM / Robolectric API 36 / Gradle / Lint):**
- `./gradlew :app:testDebugUnitTest --no-configuration-cache`: **PASSED — 146/146 tests** (121 pre-existing + 25 new Phase 1 regression & migration tests, 0 failures).
- Debug APK Build (`compile_applet`): **PASSED** (`app/build/outputs/apk/debug/app-debug.apk`, 14 MB, `com.aistudio.gamemacro.kqvnpx`, `minSdk=29`, `targetSdk=36`).
- `./gradlew :app:lintDebug --no-configuration-cache`: **PASSED — 0 errors** (0 warnings on `ExportedContentProvider`, `FullBackupContent`, `DataExtractionRules`, `ForegroundServiceType`, or Room schema export).
- **Physical Device Verification (Android 12–16):** **`NOT VERIFIED`** (no physical Android device or ADB available in this execution environment).

| Finding ID | Status (Code & Automated Tests) | Physical Device Status | Root Cause | Files Changed | Fix Implemented | Tests Executed & Results | Remaining Risks |
|---|---|---|---|---|---|---|---|
| **`HIGH-01`** | **REMEDIATED (Automated Verified)** | **`NOT VERIFIED`** | ADB RSA private keys were stored in backup-eligible `filesDir/adb` with empty `backup_rules.xml` and `data_extraction_rules.xml`. | `app/src/main/res/xml/backup_rules.xml`, `app/src/main/res/xml/data_extraction_rules.xml`, `app/src/main/java/com/example/direct/adb/AdbKeyStore.kt`, `app/src/main/java/com/example/direct/activation/WirelessAdbActivationManager.kt` | Moved ADB key storage to `noBackupFilesDir/adb`, added owner-only POSIX file permissions (`0600`/`0700`), implemented one-time legacy `filesDir/adb` migration with zero-overwrite secure deletion, and explicitly excluded `<exclude domain="file" path="adb" />` in both API 29–30 `backup_rules.xml` and API 31–36 `data_extraction_rules.xml` (`cloud-backup` + `device-transfer`). | `Phase1SecurityAndLifecycleTest`: `backupRules_andDataExtractionRules_excludeAdbDirectory`, `adbKeyStore_migratesLegacyFilesDirKeysToNoBackupDirAndDeletesLegacyCopy`, `wirelessAdbActivationManager_usesNoBackupFilesDirForKeys` — **PASSED**. | Physical `bmgr` cloud-backup and D2D transfer verification on Android 12–16 remains `NOT VERIFIED`. Keys remain app-private files protected by Android file-based encryption (not Hardware Keystore wrapped). |
| **`HIGH-02`** | **REMEDIATED (Automated Verified)** | **`NOT VERIFIED`** | `StrictJsonParser` had no recursion depth, string length, collection count, or total node caps; `DirectHelperServer` used unbounded `Executors.newCachedThreadPool()` and unbounded `BufferedReader.readLine()`. | `app/src/main/java/com/example/direct/protocol/DirectIpcProtocol.kt`, `app/src/main/java/com/example/direct/helper/DirectHelperServer.kt`, `app/src/main/java/com/example/direct/DirectEngineClient.kt` | Hardened `StrictJsonParser` (`MAX_JSON_DEPTH=16`, `MAX_COLLECTION_ELEMENTS=1024`, `MAX_TOTAL_VALUES=12000`, `MAX_STRING_LENGTH=8192`, `MAX_NUMBER_CHARS=64`, 64 KB cap); added `DirectIpcProtocol.readBoundedLine()` on both server and client; replaced `newCachedThreadPool()` with bounded `ThreadPoolExecutor` (`maxConcurrentClients=8`, `maxQueuedClients=8`, `SERVER_BUSY` rejection), active socket tracking, pre-auth timeout (`2000ms`), post-auth timeout (`10000ms`), and rolling-window auth-failure rate limiter (`RATE_LIMITED`). | `Phase1IpcAndGestureTest`: `strictJsonParser_rejectsDeeplyNestedObjectsAndArraysWithoutStackOverflow`, `strictJsonParser_rejectsOversizedStringsAndHugeCollections`, `directHelperServer_rejectsOversizedNewlineLessStreamWithoutOom`, `directHelperServer_rejectsExcessConcurrentClientsWithServerBusy`, `directHelperServer_rateLimitsAuthFailuresAndClosesIdlePreAuthSocket` — **PASSED**. | Loopback TCP (`127.0.0.1`) remains accessible to local processes on the same device (mitigated by 256-bit token + rate limit + bounded pool); Unix domain socket `SO_PEERCRED` remains an optional future hardening step. |
| **`HIGH-03`** | **REMEDIATED (Automated Verified)** | **`NOT VERIFIED`** | `WirelessPairingActionReceiver` executed multi-second mDNS/TLS/SPAKE2 pairing inside `BroadcastReceiver.goAsync()`, risking 10s Android Broadcast ANRs. | `app/src/main/java/com/example/direct/activation/WirelessPairingService.kt` (new), `app/src/main/java/com/example/direct/activation/WirelessPairingActionReceiver.kt`, `app/src/main/java/com/example/direct/activation/WirelessPairingNotificationManager.kt`, `app/src/main/AndroidManifest.xml` | Created non-exported `WirelessPairingService` (`foregroundServiceType="shortService"`, `START_NOT_STICKY`, 90s bounded timeout, API 34+ `onTimeout()`, `STOP_FOREGROUND_DETACH` to preserve final status notification). Refactored `WirelessPairingActionReceiver` to remove `goAsync()` completely and immediately delegate to `WirelessPairingService.enqueuePairing()`. | `Phase1SecurityAndLifecycleTest`: `wirelessPairingActionReceiver_delegatesToServiceImmediatelyWithoutGoAsync`, `wirelessPairingService_handlesStartNotStickyCancelAndTimeoutCleanly`, `manifest_protectsDirectBinderProviderAndMarksPairingServiceNonExported` — **PASSED**. | Live inline-reply pairing from Android 11–16 notification shade over Developer Options remains `NOT VERIFIED` on physical devices. |
| **`HIGH-04`** | **REMEDIATED (Automated Verified)** | **`NOT VERIFIED`** | Room had `exportSchema = false`, no committed schema snapshots, no explicit migrations, and `.fallbackToDestructiveMigration(dropAllTables = false)` which risked wiping user macros on future schema changes. | `app/build.gradle.kts`, `app/src/main/java/com/example/database/AppDatabase.kt`, `app/src/main/java/com/example/database/MacroEntities.kt`, `app/src/main/java/com/example/database/MacroDaos.kt`, `app/src/main/java/com/example/repository/MacroRepository.kt`, `app/src/main/java/com/example/GameMacroApplication.kt`, `app/schemas/com.example.database.AppDatabase/1.json`, `app/schemas/com.example.database.AppDatabase/2.json` | Configured KSP `room.schemaLocation`, set `exportSchema = true`, exported and committed canonical `1.json` and `2.json` snapshots, bumped DB to `v2` with indexed `floating_buttons(macroId)`, implemented data-preserving `MIGRATION_1_2` (adds index + cleans orphaned `macroId` refs without dropping rows), removed destructive fallback completely, and wrapped `deleteMacro` & batch `importMacrosFromJson` in Room transactions (`database.withTransaction`). | `AppDatabaseMigrationTest`: `exportedSchemaSnapshots_existForV1AndV2`, `migration1To2_preservesAllUserMacrosAndButtonsAddsIndexAndCleansOrphanedMacroRef` — **PASSED**. | Physical upgrade test from an installed `v1.3.5 (9)` APK to the new `v2` database build remains `NOT VERIFIED` on hardware. |
| **`HIGH-05`** | **REMEDIATED (Automated Verified)** | **`NOT VERIFIED`** | `RecordingEngine` sampled strokes unboundedly while `DirectIpcProtocol` rejected `>512` points per stroke and `>64 KB` frames, breaking long drags (>10.2s) and dense multi-touch batches in Direct Mode. | `app/src/main/java/com/example/playback/GesturePointBudget.kt` (new), `app/src/main/java/com/example/recording/RecordingEngine.kt`, `app/src/main/java/com/example/direct/DirectEngineClient.kt` | Added shared `GesturePointBudget` with time-preserving Ramer–Douglas–Peucker simplification (`MAX_POINTS_PER_STROKE=512`, `MAX_LIVE_STROKE_BUFFER_POINTS=1024`, `SAFE_IPC_FRAME_BYTES=60000`). Wired live compaction + finalization cap into `RecordingEngine` and pre-send UTF-8 frame-size fitting (`fitBatchToIpcBudget`) into `DirectEngineClient.injectGesture()`. | `Phase1IpcAndGestureTest`: `recordingEngine_long15SecondDragStaysWithinDirectModePointBudgetAndPlaysEndToEnd`, `directEngineClient_autoFits10SimultaneousDenseDragsAndLegacy1500PointStrokesUnder64Kb` — **PASSED**. | Physical touchscreen playback smoothness on 120 Hz/240 Hz displays for long drags remains `NOT VERIFIED`. |
| **`HIGH-06`** | **REMEDIATED (Automated Verified)** | **`NOT VERIFIED`** | `GameMacroViewModel.importMacrosFromUri()` called unbounded `readText()`, and `MacroJsonSerializer` imposed no file-size or macro/stroke/point caps, allowing OOM crashes on huge or crafted files. | `app/src/main/java/com/example/model/MacroJsonSerializer.kt`, `app/src/main/java/com/example/ui/viewmodel/GameMacroViewModel.kt` | Added `MacroJsonSerializer.readBoundedUtf8()` (chunked 8 KB reads failing fast past `5 MB`), `OpenableColumns.SIZE` pre-check in `GameMacroViewModel`, strict bounds (`MAX_IMPORT_BYTES=5 MB`, `MAX_MACROS_PER_IMPORT=200`, `MAX_STROKES_PER_MACRO=500`, `MAX_POINTS_PER_IMPORTED_STROKE=2000`, `MAX_TOTAL_POINTS_PER_IMPORT=50000`), and safe handling for Moshi syntax/data/EOF/nesting errors. | `Phase1MacroImportBoundsTest` (6 tests) + `MacroJsonSerializerTest` (8 tests) — **PASSED**. | Physical SAF document picker import testing with large files on low-RAM Android devices remains `NOT VERIFIED`. |
| **`HIGH-07`** | **REMEDIATED (Automated Verified)** | **`NOT VERIFIED`** | `DirectBinderProvider` was `android:exported="true"` with `tools:ignore="ExportedContentProvider"` and no manifest `android:permission`, and did not enforce caller UID on `query`/`insert`/`update`/`delete`/`getType` or cross-check calling PID / strict Bundle inputs. | `app/src/main/AndroidManifest.xml`, `app/src/main/java/com/example/direct/DirectBinderProvider.kt` | Added `android:permission="android.permission.INTERACT_ACROSS_USERS_FULL"` (matching `ShizukuProvider`, held by UID 0 root and UID 2000 shell, unreachable by 3rd-party apps), removed `tools:ignore`, enforced `enforceAuthorizedCaller()` across all 6 ContentProvider entrypoints, and added strict PID/port/token/bootId/channel Bundle validation. Audited all exported manifest components. | `Phase1SecurityAndLifecycleTest`: `manifest_protectsDirectBinderProviderAndMarksPairingServiceNonExported`, `directBinderProvider_blocksUnauthorizedUidOnAllEntrypoints`, `directBinderProvider_validatesBundleInputsAndAcceptsAuthorizedShellHelper` — **PASSED**. | Physical end-to-end Binder handoff from UID 2000 `DirectHelperMain` on Android 12–16 (verifying `INTERACT_ACROSS_USERS_FULL` grant on OEM ROMs) remains `NOT VERIFIED`. |
| **`HIGH-08`** | **REMEDIATED (Automated Verified)** | **`NOT VERIFIED`** | `FloatingOverlayService.onDestroy()` cancelled `serviceScope` immediately after dispatching `stopCapture()` on `serviceScope`, and `teardownAllOverlayViews()` also cancelled `directCaptureControlJob` 17 lines after launching it — stranding Direct Helper capture threads. | `app/src/main/java/com/example/GameMacroApplication.kt`, `app/src/main/java/com/example/overlay/FloatingOverlayService.kt` | Exposed process-scoped `AppContainer.applicationScope`; added `dispatchDirectStopCaptureDetached()` with 1.5s bounded timeout on `applicationScope`; reordered `teardownAllOverlayViews()` to cancel observer/start jobs BEFORE detached `stopCapture()`; updated `stopDirectHoldReleaseMonitor()` and `onDestroy()` to complete view teardown and detached capture cleanup before `serviceScope.cancel()`. | `Phase1SecurityAndLifecycleTest`: `floatingOverlayService_destroysCleanlyAndSurvivesRestartCycle`, `floatingOverlayService_onDestroyDispatchesStopCaptureBeforeCancellingServiceScope` (proves real loopback `DirectHelperServer.stopReading()` executes after `onDestroy()`) — **PASSED**. | Physical overlay service teardown and LMK process-death restart on Android 12–16 devices remains `NOT VERIFIED`. |

> **Current Overall Production Readiness Verdict After Phase 1:** Still **`NOT READY`** for Google Play Store publication because Phase 2/Phase 3 blockers (`CRIT-01`–`CRIT-06`, `MED-01`–`MED-12`, `LOW-01`–`LOW-05`) and physical-device QA (`QA-01`–`QA-08`) have not yet been executed. See `docs/PHASE_1_REMEDIATION_REPORT.md` for the full Phase 1 report.

