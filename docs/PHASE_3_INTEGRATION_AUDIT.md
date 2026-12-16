# MacroX — Phase 3 Full Integration & Regression Audit

**Repository:** `Madesh1205/MacroX`  
**Application ID:** `com.aistudio.gamemacro.kqvnpx` (preserved, unchanged)  
**Baseline Version (`app/build.gradle.kts`):** `1.3.5` (`versionCode = 9`; CI auto-releases increment past existing GitHub tags)  
**Audit Date:** 2026-12-14  
**Audit Mode:** Independent code-level + automated execution audit (zero application code modified; no commits, tags, pushes, or GitHub Actions triggered)

---

## Executive Verdict: **PHASE 4 REMEDIATED — ALL 5 CONFIRMED DEFECTS RESOLVED & VERIFIED (READY FOR USER REVIEW BEFORE PUSH)**

> **Phase 4 Remediation Update (2026-12-15):** All five confirmed defects (#1–#5) — plus Low Defect #6 (`isHoldActive` visual reset on failed hold start) — have been fixed and verified across **3 consecutive full `:app:testDebugUnitTest --rerun` runs (`194/194` passed each run, `0` flakes)**, **16/16 Python CI tests**, **`:app:lintDebug` / `:app:lintRelease` (`0` errors)**, and **`:app:assembleDebug`**. See `docs/PHASE_4_REMEDIATION_REPORT.md` for complete evidence and remaining physical-device checks.

### Original Phase 3 Verdict (Historical Record — 2026-12-14): **DO NOT PUSH YET**

Independent re-execution of the full test suite and line-by-line source inspection originally uncovered **two real intermittent concurrency/protocol defects** that caused **both full `:app:testDebugUnitTest` runs to fail (`182/183`)** during Phase 3, plus **two medium functional/IPC defects** and **one Accessibility disclosure gap**:

1. **[HIGH — RESOLVED in Phase 4] `DirectHelperServer.stop()` threw `NoSuchElementException` on concurrent socket disconnect** (`DirectHelperServer.kt`).
2. **[HIGH — RESOLVED in Phase 4] Pre-`STLS` `BufferedInputStream` read-ahead could swallow TLS `ClientHello`/`ServerHello` bytes** (`AdbTlsClient.kt` and `WirelessPairingAndShizukuTest.kt`).
3. **[MEDIUM — RESOLVED in Phase 4] `FloatingOverlayService.stopHoldFromHardwareRelease()` called `stopAll()`** (`FloatingOverlayService.kt`), killing other independently running toggle macros when a Direct-Mode held button was released.
4. **[MEDIUM — RESOLVED in Phase 4] `DirectIpcProtocol` / `DirectTouchInjector` did not reject overlapping strokes sharing the same `fingerId`** (`DirectIpcProtocol.kt`, `DirectTouchInjector.kt`), risking invalid `ACTION_POINTER_DOWN` with `pointerCount == 1` on raw IPC input.
5. **[HIGH / Play Blocker — RESOLVED in Phase 4] No prominent in-app Accessibility disclosure & consent dialog** before launching `Settings.ACTION_ACCESSIBILITY_SETTINGS` (`MainActivity.kt` & all 4 UI entry points).

---

## 1. Multitouch Correctness Audit

### Code Inspected
- `app/src/main/java/com/example/recording/RecordingEngine.kt`
- `app/src/main/java/com/example/direct/capture/ProtocolBParser.kt`
- `app/src/main/java/com/example/playback/GestureScheduler.kt`
- `app/src/main/java/com/example/playback/GesturePointBudget.kt`
- `app/src/main/java/com/example/direct/protocol/DirectIpcProtocol.kt`
- `app/src/main/java/com/example/direct/helper/DirectTouchInjector.kt`
- `app/src/main/java/com/example/direct/helper/DirectHelperServer.kt`

### Findings
- **Simultaneous pointer recording, independent IDs & timing — PASS:**
  - `RecordingEngine` allocates independent logical tracks `0..9` (`MAX_CONCURRENT_POINTER_TRACKS = 10`) keyed by OS `pointerId` (`activePointers`), capturing co-active pointer coordinates during `ACTION_POINTER_DOWN` and `ACTION_POINTER_UP` frames as well as `ACTION_MOVE`, and preserving swipe-then-hold final hold anchors (`heldAfterSwipe`).
  - `ProtocolBParser` supports both Linux evdev Protocol B (`ABS_MT_SLOT`/`ABS_MT_TRACKING_ID`) and Protocol A (`SYN_MT_REPORT`), emits same-frame quick taps cleanly, and clears slots with `ACTION_CANCEL` on `SYN_DROPPED`.
- **No pointer ID reuse while another pointer remains active — PASS (App Pipeline) / PARTIAL (Raw IPC):**
  - `RecordingEngine` never assigns a track index already present in `activePointers.values`, and `GestureScheduler.planPlayback()` nudges overlapping strokes sharing the same `fingerId` by `SAME_FINGER_SAFE_GAP_MS = 1L`.
  - **Defect #4 (MEDIUM):** `DirectIpcProtocol.parseAndValidateRequest()` (`DirectIpcProtocol.kt:538-566`) enforces `computePeakSimultaneousPointers(strokes) <= 10`, but does **not** reject two overlapping strokes in the same `INJECT_GESTURE` payload that carry the same `fingerId`. If a raw IPC caller sends overlapping strokes both with `fingerId = 0`, `DirectTouchInjector.emitPointerDown()` (`DirectTouchInjector.kt:381-398`) checks `activePointers.isEmpty()` (which is `false`), overwrites `activePointers[0]`, and emits `MotionEvent.ACTION_POINTER_DOWN` with `pointerCount == 1`, while the earlier stroke's `UP` prematurely releases pointer `0`.
- **Maximum 10 concurrent pointers enforced consistently — PASS:**
  - Enforced across `RecordingEngine` (`MAX_CONCURRENT_POINTER_TRACKS = 10`), `GestureScheduler` (`maxSimultaneousStrokes <= 10`), `DirectIpcProtocol` (`MAX_SIMULTANEOUS_POINTERS = 10`, sweep-line `computePeakSimultaneousPointers`), `DirectTouchInjector` (`fingerId in 0..9`), and `MacroJsonSerializer` (`fingerId.coerceIn(0, 9)`).
- **64-stroke Direct Mode batches preserve timing & ordering — PASS:**
  - `DirectIpcProtocol.MAX_BATCH_STROKES = 64` and `PlaybackRouter.maxBatchStrokeCount()` exposes `64` in Direct Mode while keeping `computePeakSimultaneousPointers <= 10`.
  - `DirectTouchInjector` builds `timelineOffsets` from exact recorded waypoint inflection timestamps and processes each timestamp in `MOVE -> UP -> DOWN` phase order, preventing endpoint drift and same-finger sequential collisions.
- **Accessibility stroke limits respected — PASS:**
  - `PlaybackRouter.maxSimultaneousStrokeCount()` and `maxBatchStrokeCount()` both respect `GestureDescription.getMaxStrokeCount()` in Accessibility Mode; `AccessibilityGestureBatchDispatcher` serializes `dispatchGesture()` calls through a `Mutex`.
- **No stuck pointers after cancellation or errors — PASS (Pointers) / FAIL (Server Thread Cleanup):**
  - `DirectTouchInjector.injectBatch()` releases all active pointers in `finally` (`releaseAllActivePointersLocked`), and `cancelGesture(prefix)` emits `ACTION_CANCEL` only for matching batches without colliding (`"m1-s1-"` trailing hyphen prevents prefix collision with `"m1-s10-"`).
  - `DirectTouchInjector.cancelledPrefixes` is bounded to `MAX_CANCELLED_PREFIX_HISTORY = 64`.
  - **However**, in `DirectHelperServer.stop()` (`DirectHelperServer.kt:158-163`), `touchInjector.cancelAndReleaseAllPointers()` runs on line 158 (so pointers are released), **before** line 160 crashes with `NoSuchElementException`, skipping socket closure and `clientExecutor.shutdownNow()` (Defect #1).

---

## 2. Multi-Button Playback Audit

### Code Inspected
- `app/src/main/java/com/example/playback/PlaybackEngine.kt`
- `app/src/main/java/com/example/overlay/FloatingMacroButtonToggleController.kt`
- `app/src/main/java/com/example/overlay/HoldTriggerTouchController.kt`
- `app/src/main/java/com/example/overlay/FloatingOverlayService.kt` (lines 145–710, 850–1020, 1550–3527)
- `app/src/main/java/com/example/direct/PlaybackRouter.kt`
- `app/src/main/java/com/example/direct/DirectEngineClient.kt`

### Findings
- **Independent per-macro playback sessions — PASS:**
  - `PlaybackEngine` stores concurrent sessions in `runningSessions: LinkedHashMap<Long, RunningMacroSession>` protected by `playbackLock`, and publishes live snapshots via `activePlaybacks: StateFlow<Map<Long, ActiveMacroPlayback>>`.
  - Duplicate concurrent launches for the same `macroId` are structurally impossible because session insertion occurs synchronously inside `playbackLock` before coroutine launch.
- **Starting or stopping one macro must not accidentally stop another — FAIL (Hold + Toggle Interaction in Direct Mode):**
  - **Toggle buttons:** Stopping Button A calls `PlaybackEngine.stopMacro(macroId)` -> `PlaybackRouter.onCancelMacro(macroId, gestureIdPrefix)` -> `DirectEngineClient.cancelPlayback(prefix)` -> `DirectTouchInjector.cancelGesture(prefix)`. Button B continues playing uninterrupted.
  - **Defect #3 (MEDIUM — Breaks Multi-Button Independence):** In `FloatingOverlayService.kt:2962-2966`, when a Hold-to-Repeat floating button is held in Direct Mode and released via `/dev/input/eventX` hardware monitoring, `stopHoldFromHardwareRelease()` calls:
    ```kotlin
    container.playbackEngine.stopAll()
    ```
    If another floating toggle button (e.g., Button B) is running simultaneously, releasing the held button kills Button B too instead of stopping only the held button's macro.
  - **Architectural Serialization Note (Not a Bug, Document Honestly):** In Direct Mode, `DirectTouchInjector.batchLock` serializes batch execution between Macro A and Macro B. If Macro A executes a single long 5-second hold batch and the user starts Macro B, Macro B waits on `batchLock` until Macro A's current batch completes or Macro A is stopped. Stopping Macro B while waiting cancels only Macro B immediately via its socket & `cancelledPrefixes` entry without affecting Macro A.
- **Same-button toggle behavior under rapid taps — PASS:**
  - `FloatingMacroButtonToggleController` captures `wasPlayingOnDown` on `ACTION_DOWN`, guaranteeing a stop-tap stops the macro cleanly even if Accessibility cancels the in-flight gesture during the tap window, and a subsequent tap restarts playback cleanly.
  - Verified by 30-rapid-tap stress test (`5/5` repeated runs PASS).
- **Loop, hold-to-repeat, pause, resume, stop interactions — PASS (with minor visual edge case):**
  - Infinite loop, fixed repeat count, hold-to-repeat, and stop-during-loop-delay all cancel cleanly via `PlaybackEngine.stopMacro()` / `stopAll()`.
  - **Minor Visual Edge Case (LOW):** In `FloatingOverlayService.kt:2556-2562, 2604`, `isButtonPlaying` checks `managed.touchController.isHoldActive || isButtonPlaying(managed.config)`. If a user holds a Hold-to-Repeat button and `startMacro()` returns `false` (e.g., Accessibility disconnected or macro already playing on another button), `isHoldActive` remains `true` until finger release, briefly highlighting the button orange even though no new playback started.
- **Button visual states match actual playback states — PASS:**
  - `activePlaybacksObserverJob` observes `container.playbackEngine.activePlaybacks` and updates every floating button highlight independently; multiple buttons bound to the same `macroId` stay synchronized.
- **Overlay shutdown releases every active injected pointer — PASS:**
  - Both `stopAllOverlaysAndShutdown()` and `FloatingOverlayService.onDestroy()` call `container.playbackEngine.stopAll()` and `dispatchDirectCancelPlaybackDetached()` on process-scoped `applicationScope` (with 1.5s timeout), plus `DirectTouchInjector` releases active pointers on cancel.

---

## 3. Touch Interaction & Overlay Interception Audit

### Code Inspected
- `app/src/main/java/com/example/overlay/FloatingOverlayService.kt` (lines 1760–2510, 3230–3250)
- `app/src/main/java/com/example/overlay/TouchTrailOverlayView.kt`
- `app/src/main/java/com/example/accessibility/GameMacroAccessibilityService.kt`
- `app/src/main/java/com/example/accessibility/AccessibilityMotionCaptureController.kt`
- `app/src/main/java/com/example/direct/helper/DirectTouchInjector.kt`

### Channel-by-Channel Physical Touchscreen Reality (Verified Against Android OS APIs)

| Channel | Injection API | Physical Touchscreen During Playback | Hardware Verification Status |
|---|---|---|---|
| **Accessibility Service** | `AccessibilityService.dispatchGesture()` | **Android OS Hard Limitation:** Any physical finger touching the screen during an active `dispatchGesture()` causes Android's `AccessibilityInputFilter` to cancel the in-flight gesture (`onCancelled()`). MacroX cannot override this OS behavior; it handles it cleanly and prevents accidental restarts on stop-taps via `wasPlayingOnDown`. | **NOT VERIFIED** (requires physical Android 12–16 device) |
| **Shizuku (Direct Mode)** | `InputManager.injectInputEvent()` (`SOURCE_TOUCHSCREEN`, UID 2000/0) | Playback is **not** cancelled by Accessibility `onCancelled()`. Physical touches on floating buttons are tracked independently via `/dev/input/eventX` (`DirectHoldReleaseTracker`). **Android OS Caveat:** Injected `SOURCE_TOUCHSCREEN` events (`deviceId = 0`) still share Android `InputDispatcher` global touchscreen focus with physical touches (`deviceId > 0`), so simultaneous physical + injected `ACTION_DOWN` on the same window can still alter/cancel an active physical drag on Android 12–16. | **NOT VERIFIED** (requires physical device + Shizuku) |
| **Wireless ADB (Direct Mode)** | Same `DirectTouchInjector` via `app_process` (UID 2000) | Identical to Shizuku Direct Mode. | **NOT VERIFIED** (requires physical Android 11–16 device) |
| **USB ADB (Direct Mode)** | Same `DirectTouchInjector` via `app_process` (UID 2000) | Identical to Shizuku Direct Mode. | **NOT VERIFIED** (requires physical device + USB ADB) |

### Overlay Touch Interception Verification — PASS
- Floating dock and floating macro buttons use `WRAP_CONTENT x WRAP_CONTENT` with `FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN` (`FloatingOverlayService.kt:3231-3244`) — zero interception outside their small visible bounds.
- Full-screen `TouchTrailOverlayView` (`touchPadView`) is attached **only** when `recMode == RecordingMode.OVERLAY_CAPTURE && dockState == DOCK_RECORDING && !isSavingRecording && status == RECORDING && !isPassthrough` (`FloatingOverlayService.kt:1986-2176`). It is immediately removed during playback, idle, pause, passthrough (`GAME`), `DIRECT_CAPTURE`, and `ACCESSIBILITY_MOTION`.
- `GameMacroAccessibilityService` initializes with `motionEventSources = 0` (`onServiceConnected`), disables `FLAG_REQUEST_TOUCH_EXPLORATION_MODE`, and resets `motionEventSources = 0` on stop, pause, interrupt, unbind, and destroy.

---

## 4. Previous Security, Phase 1, Phase 2 & In-App Update Verification

### Phase 1 Security & Reliability Fixes (`HIGH-01` to `HIGH-08`)

| ID | Description | Code Audit Result | Evidence & Caveats |
|---|---|---|---|
| **HIGH-01** | Exclude ADB private keys from Android Auto Backup & device transfer | **PASS** | Active ADB RSA identity moved to `Context.noBackupFilesDir/adb` (`WirelessAdbActivationManager.kt:37`) with legacy migration & zero-overwrite scrub (`AdbKeyStore.kt:54-88, 177-186`). Both `backup_rules.xml` and `data_extraction_rules.xml` explicitly `<exclude domain="file" path="adb" />`. Update APKs/manifests live in `cacheDir/updates` (not backed up). |
| **HIGH-02** | Harden `StrictJsonParser` & replace unbounded `newCachedThreadPool` | **FAIL (Regression in `stop()`)** | `StrictJsonParser` bounds (`MAX_JSON_DEPTH=16`, `MAX_COLLECTION_ELEMENTS=1024`, `MAX_TOTAL_VALUES=12000`, `MAX_STRING_LENGTH=8192`, `64 KB` line cap) and bounded `ThreadPoolExecutor` (`maxConcurrentClients=8`, `maxQueuedClients=8`, `SERVER_BUSY`, auth rate limit) are all intact (`0` occurrences of `newCachedThreadPool`). **HOWEVER**, `DirectHelperServer.stop()` (`line 160`) introduced `activeSockets.toList()` on a `ConcurrentHashMap`-backed set, which crashed with `NoSuchElementException` during this audit (Defect #1). |
| **HIGH-03** | Replace `BroadcastReceiver.goAsync()` pairing with lifecycle-safe service | **PASS** | `WirelessPairingActionReceiver.kt` has zero `goAsync()` and delegates immediately to non-exported `WirelessPairingService` (`foregroundServiceType="shortService"`, `START_NOT_STICKY`, 90s timeout, `onTimeout()`, `STOP_FOREGROUND_DETACH`). Minor note: OS-restricted fallback launch on `applicationScope` (`WirelessPairingService.kt:284-291`) is not tracked by `cancelPairing()`, though bounded by 90s timeout. |
| **HIGH-04** | Room schema export, snapshots & explicit data-preserving migration | **PASS** | `AppDatabase.kt` has `version = 2`, `exportSchema = true`, explicit `MIGRATION_1_2` (adds `index_floating_buttons_macroId`, cleans orphaned `macroId` references without deleting rows), and zero `fallbackToDestructiveMigration`. Snapshots `app/schemas/com.example.database.AppDatabase/1.json` and `2.json` exist on disk. |
| **HIGH-05** | Bounded gesture point budgets & Direct Mode 64 KB IPC fitting | **PASS** | `GesturePointBudget` (`MAX_POINTS_PER_STROKE=512`, `SAFE_IPC_FRAME_BYTES=60000`) wired in `RecordingEngine` and `DirectEngineClient.injectGesture()`. |
| **HIGH-06** | Bounded macro JSON import (5 MB + macro/stroke/point caps) | **PASS** | `MacroJsonSerializer.readBoundedUtf8()` reads 8 KB chunks up to `5 MB`; enforces `MAX_MACROS_PER_IMPORT=200`, `MAX_STROKES_PER_MACRO=500`, `MAX_POINTS_PER_IMPORTED_STROKE=2000`, `MAX_TOTAL_POINTS_PER_IMPORT=50000`; catches `StackOverflowError` and Moshi parse exceptions cleanly. |
| **HIGH-07** | Secure `DirectBinderProvider` manifest permission & UID/PID/Bundle checks | **PASS** | `AndroidManifest.xml:98-104` protects `DirectBinderProvider` with `android:permission="android.permission.INTERACT_ACROSS_USERS_FULL"` (no `tools:ignore`). `DirectBinderProvider.kt` enforces `enforceAuthorizedCaller()` (UID 0 / 2000 / ownUid) on all 6 ContentProvider entry points plus PID, port, token, bootId, and channel validation. |
| **HIGH-08** | Detached Direct capture cleanup before `serviceScope.cancel()` | **PASS** | `FloatingOverlayService.onDestroy()` and `teardownAllOverlayViews()` dispatch `stopCapture()` and `cancelPlayback()` on process-scoped `AppContainer.applicationScope` before cancelling `serviceScope`. |

### Phase 2 Defect Fixes (Defects #1–#6) & In-App Update System

| Phase 2 Item | Code Audit Result | Evidence & Caveats |
|---|---|---|
| **A1 — TLS 1.3 auth-rejection classification (`AdbTlsClient.kt`)** | **PASS (with Pre-STLS Buffering Bug — Defect #2)** | `authHandshakeInProgress` tracks `STLS` through `CMD_CNXN` (`lines 222-262`); `SSLException` (`isTlsCertificateAuthAlert` / `isTransportClosureDuringAuth`) and `SocketException` during auth return `authRejected = true`, which clears `keyStore.clearPairedState()` (`WirelessAdbActivationManager.kt:335-338`). **HOWEVER**, `AdbTlsClient.kt:196` and `WirelessPairingAndShizukuTest.kt:1494` wrap `raw.inputStream` in `BufferedInputStream` BEFORE `CMD_STLS` upgrade, causing Defect #2 (`SSLHandshakeException: EOFException`). |
| **A2 — Best-effort `CMD_CLSE` teardown after `LAUNCH_OK_MARKER`** | **PASS** | All post-launch `CMD_OKAY` / `CMD_CLSE` writes use `sendBestEffortPacket()` (`runCatching { writeAdbPacket(...) }`, `AdbTlsClient.kt:390-415, 515-527, 697-699`). |
| **B3 — WorkManager 10 KB `Data` limit** | **PASS** | `ApkDownloadWorker.buildInputData()` atomically writes manifest JSON to `cacheDir/updates/macrox_update_v<N>.manifest.json` (`.tmp` + rename) and passes `< 250` bytes in WorkManager `Data` (never embeds `releaseNotes`), with DataStore fallback on cache eviction. |
| **B4 — Process-death download recovery & stale `FAILED` work** | **PASS** | `AppUpdateCoordinator.checkOnAppStart()` queries WorkManager active jobs BEFORE `cleanupObsoleteUpdateFiles()`, preserving active `.part` and `.manifest.json` files while deleting orphaned/interrupted `.part` files and obsolete versions. `pendingDownloadWorkId` + `lastAcknowledgedTerminalWorkId` prevent replaying historical `FAILED` work. |
| **B5 — Off-main-thread APK verification, active OkHttp cancellation, relative redirects** | **PASS** | `startDownload()` and `installVerifiedUpdate()` run inside `scope.launch` on `Dispatchers.IO`. `OkHttpUpdateHttpClient` sets `followRedirects(false)` + `followSslRedirects(false)`, resolves relative/absolute redirects via `HttpUrl.resolve()` + strict HTTPS/GitHub host allowlist (`UpdateUrlValidator.resolveAndValidateRedirectUrl`), and cancels in-flight `OkHttp Call` immediately via `suspendCancellableCoroutine` + `cancelWatcher` (`CoroutineStart.UNDISPATCHED`). |
| **C6 — Wireless pairing timeout vs cancellation handling** | **PASS** | `WirelessPairingService.executeBoundedPairing()` catches `TimeoutCancellationException` before `CancellationException` (`lines 220-245`), resets stale state to `FAILED` on timeout / `IDLE` on cancel, rethrows `CancellationException`, and implements API 34+ `onTimeout()`. |
| **In-App Update Manifest, Checksum, Package ID, Version & Signing Verification** | **PASS (Automated) / NOT VERIFIED (Real Production Keystore)** | `UpdateManifestParser` ignores drafts/prereleases/missing-APK releases and cross-verifies APK filename & size against the same GitHub Release. `ApkIntegrityVerifier` checks path confinement, exact byte size, constant-time SHA-256 (`MessageDigest.isEqual`), `expectedPackageId`, `versionCode > installedVersionCode`, and signing certificate SHA-256 match (`GET_SIGNING_CERTIFICATES`), deleting any rejected APK immediately. `ApkInstaller` uses confined `FileProvider` (`cache-path path="updates/"`) and standard Android `PackageInstaller` UI. |

---

## 5. Full Regression Testing, Build, Lint & Runtime Defect Inspection

### Exact Commands & Observed Results (Executed Independently During Phase 3)

| Verification Check | Exact Command | Observed Result |
|---|---|---|
| **Full Android Unit & Robolectric Suite (Run 1)** | `./gradlew :app:testDebugUnitTest --rerun --no-configuration-cache --max-workers=2` | **FAIL — 182/183 passed, 1 failed:** `DirectModeStabilizationTest.c3_binderRegistrationCoordinator_retriesAndExposesHonestRegistrationStatus` (`NoSuchElementException` at `DirectHelperServer.kt:160`) |
| **Full Android Unit & Robolectric Suite (Run 2)** | `./gradlew :app:testDebugUnitTest --rerun --no-configuration-cache --max-workers=2` | **FAIL — 182/183 passed, 1 failed:** `WirelessPairingAndShizukuTest.adbTlsClient_immediateServerCloseAfterLaunchOkMarkerStillReturnsLaunched` (`SSLHandshakeException: EOFException` at `WirelessPairingAndShizukuTest.kt:1509`) |
| **Repeated Multitouch & Playback Tests (5x)** | `for i in 1..5: ./gradlew :app:testDebugUnitTest --tests com.example.MultitouchAndPlaybackInteractionTest --rerun --no-configuration-cache --max-workers=2` | **PASS — 5/5 runs (13/13 tests each)** |
| **Repeated ADB TLS / Wireless Tests (5x isolated)** | `for i in 1..5: ./gradlew :app:testDebugUnitTest --tests com.example.WirelessPairingAndShizukuTest --rerun --no-configuration-cache --max-workers=2` | **PASS — 5/5 isolated runs (20/20 tests each)** *(failed 1/2 full-suite runs under concurrent load)* |
| **Repeated Direct Stabilization Tests (5x isolated)** | `for i in 1..5: ./gradlew :app:testDebugUnitTest --tests com.example.DirectModeStabilizationTest --rerun --no-configuration-cache --max-workers=2` | **PASS — 5/5 isolated runs (22/22 tests each)** *(failed 1/2 full-suite runs under concurrent load)* |
| **Python CI / Release Manifest / Compat Tests** | `PYTHONPATH=.github/scripts python3 -m unittest -v test_auto_release_version test_generate_update_manifest test_workflow_python_compat` | **PASS — 16/16 tests** (`0.825s`) |
| **Debug APK Build, Release Kotlin Compile & Debug/Release Lint** | `./gradlew :app:assembleDebug :app:compileReleaseKotlin :app:lintDebug :app:lintRelease --no-configuration-cache --max-workers=2` | **PASS** — `BUILD SUCCESSFUL`; `lint-results-debug.xml`: **0 errors, 126 warnings**; `lint-results-release.xml`: **0 errors, 126 warnings** |
| **Release APK Packaging** | `./gradlew :app:assembleRelease --no-configuration-cache --max-workers=2` | **NOT VERIFIED (Keystore Absent in Container)** — 47/48 tasks passed (including `dexBuilderRelease`, `mergeDexRelease`, `optimizeReleaseResources`, `lintVitalRelease`); failed solely at `:app:packageRelease` because `/app/applet/my-upload-key.jks` is not stored in this workspace (injected via GitHub Secrets in `.github/workflows/release.yml`). |

### Per-Suite Test Inventory (183 Total Tests Across 17 Suites)
- `AccessibilityMotionCaptureTest`: 12
- `AppDatabaseMigrationTest`: 2
- `AppUpdateSystemTest`: 19
- `DirectModeEngineTest`: 12
- `DirectModeStabilizationTest`: 22 *(failed 1/2 full runs — Defect #1)*
- `ExampleRobolectricTest`: 2
- `ExampleUnitTest`: 1
- `HoldToRepeatReliabilityTest`: 6
- `InteractiveRecordingAndHoldTest`: 13
- `LiveTouchEchoDeliveryTest`: 8
- `MacroJsonSerializerTest`: 8
- `MacroTimingAndSchedulerTest`: 13
- `MultitouchAndPlaybackInteractionTest`: 13
- `Phase1IpcAndGestureTest`: 7
- `Phase1MacroImportBoundsTest`: 6
- `Phase1SecurityAndLifecycleTest`: 13
- `PlaybackAndQuickSaveTest`: 6
- `WirelessPairingAndShizukuTest`: 20 *(failed 1/2 full runs — Defect #2)*

### Runtime Defect Inspection (Deadlocks, Races, Leaks, Unbounded Collections, Main-Thread Blocking)
- **Deadlocks:** None observed. `PlaybackEngine.playbackLock` never calls suspending functions inside `synchronized`; `DirectTouchInjector.batchLock` and `AccessibilityGestureBatchDispatcher.dispatchMutex` have no circular lock ordering.
- **Race Conditions Found:**
  1. `DirectHelperServer.kt:160` (`activeSockets.toList()` vs worker `activeSockets.remove(socket)`) — **CONFIRMED LIVE CRASH (Defect #1)**.
  2. `WirelessPairingAndShizukuTest.kt:1494` & `AdbTlsClient.kt:196` (`BufferedInputStream` before `CMD_STLS` upgrade) — **CONFIRMED LIVE FAILURE (Defect #2)**.
- **Memory & Coroutine Leaks:**
  - `DirectEngineClient.activeInjectCalls` uses `for (entry in activeInjectCalls.values)` (safe weakly consistent iterator, cleaned in `finally`).
  - `DirectTouchInjector.cancelledPrefixes` is bounded (`<= 64`).
  - `DirectEngineCoordinator.close()` (`DirectEngineCoordinator.kt:134-139`) does not cancel `DirectEngineCoordinator.scope` (process-scoped singleton; low impact, minor cleanup hygiene).
  - `AppUpdateSystemTest` emits Robolectric `CloseGuard` warnings for TestWorkManager's in-memory SQLite DB not closed in `@After` (test-harness only; no production leak).
- **Unbounded Collections / Thread Pools:** None found (`0` `newCachedThreadPool`; all IPC/JSON/import/frame channels bounded).
- **Main-Thread Blocking:** Zero `runBlocking` in `app/src/main/`; all `Thread.sleep` calls are strictly inside the standalone `app_process`/Shizuku helper JVM threads; all update hashing/APK inspection/HTTP/Room/DataStore I/O runs on `Dispatchers.IO`.

---

## 6. Final Quality Checks

- **User-Facing Errors & Update UI — PASS:**
  - `UpdateDialogs.kt` renders clear optional vs critical badges, version transition (`vCurrent -> vNext`), release date, APK size, scrollable release notes, live download/verification progress, cancel/retry buttons, and install-permission guidance without trapping the user.
  - `SettingsScreen.kt` integrates `SettingsAboutUpdatePanel` inside Settings -> About with manual "Check for updates".
- **Accessibility Disclosures & Consent — FAIL (Play Store) / GAP (GitHub Direct):**
  - `MainActivity.kt:288, 383, 436, 514` open `Settings.ACTION_ACCESSIBILITY_SETTINGS` directly without first showing a prominent in-app Accessibility disclosure and requiring explicit user consent. (`res/xml/accessibility_service_config.xml` properly sets `canRetrieveWindowContent="false"` and `GameMacroAccessibilityService.onAccessibilityEvent()` is intentionally empty, which is strong privacy engineering, but the in-app disclosure modal is still absent.)
- **Android 12–16 Compatibility — PASS (Static/Automated) / NOT VERIFIED (Hardware):**
  - `compileSdk = 36`, `targetSdk = 36`, `minSdk = 29`.
  - `FloatingOverlayService` declares `foregroundServiceType="specialUse"` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`; `WirelessPairingService` declares `foregroundServiceType="shortService"` + implements `onTimeout()`.
  - Uses API 33+ `PackageInfoFlags`, API 34+ `motionEventSources`, `POST_NOTIFICATIONS` runtime flow, and zero broad media/storage permissions.
- **Battery & Background Execution — PASS:**
  - No `WAKE_LOCK`, no background polling alarms, no persistent WorkManager periodic jobs; startup update checks are throttled to 6 hours (`DEFAULT_AUTO_CHECK_INTERVAL_MS`), respect GitHub rate limits, and never block startup.
- **Privacy & Data Handling — PASS:**
  - Zero analytics, ads, login, or telemetry; `INTERNET` used solely for local `127.0.0.1` IPC, local Wi-Fi ADB mDNS discovery, and anonymous GitHub Releases HTTPS requests (`User-Agent: MacroX-Updater`, zero device identifiers).
- **Release Workflow Integrity — PASS:**
  - `.github/workflows/ci.yml` and `.github/workflows/release.yml` remain intact and unmodified; automatic versioning (`auto_release_version.py`), production keystore verification (`keyAlias = "upload"`), mandatory `:app:testDebugUnitTest` + `:app:lintRelease` gates, `apksigner` + `aapt2` APK validation, `generate_update_manifest.py`, and atomic Git tag + GitHub Release creation (attaching both signed APK and `macrox-update-manifest.json`) are all preserved.
  - `applicationId = "com.aistudio.gamemacro.kqvnpx"` and `signingConfigs` in `app/build.gradle.kts` are preserved verbatim.
- **Documentation Accuracy — PARTIAL:**
  - `docs/MULTITOUCH_AND_PLAYBACK_REPORT.md` accurately documents OS limitations per channel, **but** overstates two details contradicted by this audit:
    1. Line 59 states floating-button hold-release is scoped to `stopMacro(macroId)`, overlooking `FloatingOverlayService.stopHoldFromHardwareRelease()` (`line 2965`) which still calls `stopAll()`.
    2. Line 82 reports `183/183` PASS without flagging the two intermittent concurrency/protocol races exposed in Phase 3.

---

## PASS / FAIL / NOT VERIFIED Matrix

| Audit Area | Automated / Code Verdict | Physical Hardware Verdict | Notes |
|---|---|---|---|
| **1. Multitouch correctness** | **PARTIAL (PASS app pipeline / MEDIUM IPC gap)** | **NOT VERIFIED** | App recording/scheduling/64-stroke batches/10-pointer cap PASS; raw IPC lacks same-`fingerId` overlap guard (Defect #4). |
| **2. Multi-button playback** | **FAIL (MEDIUM defect)** | **NOT VERIFIED** | Toggle independence, rapid taps, shutdown cleanup PASS; `stopHoldFromHardwareRelease()` calls `stopAll()` and stops unrelated active toggle buttons (Defect #3). |
| **3. Touch interaction & overlay interception** | **PASS (Code & OS limitations accurate)** | **NOT VERIFIED** | Zero unintended overlay interception during playback/idle; OS limitations honestly documented. |
| **4. Phase 1 (`HIGH-01`–`HIGH-08`), Phase 2 (#1–#6) & Updates** | **FAIL (2 HIGH concurrency/protocol bugs)** | **NOT VERIFIED** | `HIGH-01`, `HIGH-03`–`HIGH-08`, and Update System PASS; `DirectHelperServer.stop()` (`HIGH-02` code) crashes with `NoSuchElementException` (Defect #1) and pre-`STLS` `BufferedInputStream` races TLS handshake (Defect #2). |
| **5. Full regression tests, lint, build & runtime inspection** | **FAIL (`182/183` on 2 full runs)** | **NOT VERIFIED** | Lint (`0` errors) & Python CI (`16/16`) PASS; `:app:assembleRelease` packaging blocked only by absent container keystore; 2 real intermittent unit test failures caught. |
| **6. Final quality checks (UX, disclosures, A12–16, privacy, CI, docs)** | **PARTIAL** | **NOT VERIFIED** | Update UI, A12–16 manifest/FGS, battery, privacy, CI workflow PASS; Accessibility prominent disclosure modal missing (Defect #5); Phase 3 doc discrepancies noted. |

---

## Critical & Remaining Defects Summary (Updated After Phase 4 Remediation)

| # | Severity | Phase 4 Status | File & Component | Defect | Resolution / Remaining Notes |
|---|---|---|---|---|---|
| **1** | **HIGH** | **RESOLVED** | `app/src/main/java/com/example/direct/helper/DirectHelperServer.kt` | `activeSockets.toList()` on `ConcurrentHashMap`-backed set threw `NoSuchElementException` under concurrent disconnect, skipping `clientExecutor.shutdownNow()`. | Thread-safe, idempotent `stop()` with `stopLock`, weakly consistent `drainAndCloseActiveSockets()`, post-add `running` race guard, and `try/finally` guaranteed executor shutdown. Verified by 20-round concurrent churn regression test. |
| **2** | **HIGH** | **RESOLVED** | `app/src/main/java/com/example/direct/adb/AdbTlsClient.kt` & `WirelessPairingAndShizukuTest.kt` | Wrapping raw TCP `inputStream` in `BufferedInputStream` BEFORE `CMD_STLS` TLS upgrade could read ahead and swallow incoming TLS handshake bytes. | Pre-`STLS` packet reads now use raw unbuffered `rawSocket.inputStream`; `BufferedInputStream` is created only after `SSLSocket` upgrade (or legacy plaintext fallback). All 5 mock `adbd` servers updated. Verified by coalesced `STLS` + 15-iteration strict mTLS regression tests. |
| **3** | **MEDIUM** | **RESOLVED** | `app/src/main/java/com/example/overlay/HoldPlaybackSessionCoordinator.kt` & `FloatingOverlayService.kt` | `stopHoldFromHardwareRelease()` called `container.playbackEngine.stopAll()`, killing unrelated running toggle macros. | Introduced `HoldPlaybackSessionCoordinator` tracking exact `HardwareHoldOwner` (`FloatingButton` / `DockPlay`), per-button hold macro IDs, and Volume-Up hold macro ID. Hardware release stops **only** the owned macro via `stopMacro()` and ignores stale `sessionSeq`. Verified by simultaneous held + looping toggle macro tests. |
| **4** | **MEDIUM** | **RESOLVED** | `app/src/main/java/com/example/direct/protocol/DirectIpcProtocol.kt` & `DirectTouchInjector.kt` | Missing validation for overlapping strokes sharing the same `fingerId`, out-of-range `fingerId`, negative/non-monotonic timestamps, and silent clamping in `parseStrokes()`. | Added `DirectIpcProtocol.validateInjectStrokes()` rejecting overlapping same-`fingerId` strokes, invalid IDs, and malformed timing; removed silent clamping; added defense-in-depth guards in `DirectTouchInjector.injectBatch()`, `emitPointerDown()`, and `emitPointerUp()`. Verified by malformed + valid 4-finger multitouch + sequential same-finger reuse tests. |
| **5** | **HIGH (Play Blocker)** | **RESOLVED** | `AccessibilityDisclosurePolicy.kt`, `AccessibilityDisclosureDialog.kt`, `SettingsRepository.kt`, `GameMacroViewModel.kt`, `SettingsScreen.kt`, `MainActivity.kt`, `strings.xml` | Direct jump to `Settings.ACTION_ACCESSIBILITY_SETTINGS` without prominent in-app Accessibility disclosure & explicit user consent. | Added prominent non-outside-dismissible M3 disclosure dialog gating all 4 entry points (`HomeScreen`, `RecordingScreen`, `SettingsScreen`, `HelpScreen`), versioned local consent (`CURRENT_DISCLOSURE_VERSION = 1`) in DataStore, honest non-disability-tool wording, Decline flow, and Settings review row. Verified by policy, DataStore, resource, and Compose UI tests. |
| **6** | **LOW** | **RESOLVED** | `app/src/main/java/com/example/overlay/FloatingOverlayService.kt` | Hold-to-repeat button stayed visually highlighted via `isHoldActive` if `startMacro()` returned `false` or button was unassigned. | Resets `isHoldActive` via `onExternalCancel()` whenever hold start fails or button has no assigned macro. |
| **7** | **LOW** | **OPEN (Non-Blocking Hygiene)** | `DirectEngineCoordinator.kt:134-139` & `WirelessPairingService.kt:284-291` | `DirectEngineCoordinator.close()` does not cancel its process-scoped `scope`; OS-restricted FGS fallback pairing job is not cancelled by `cancelPairing()` (still bounded by 90s timeout). | Deferred — low impact, out of Phase 4 scope. |

---

## Physical-Device Testing Checklist (Must Run on Real Android 12–16 Hardware)

All items below are currently **`NOT VERIFIED`** in this container and must be verified on physical devices before shipping a production release:

1. **Multitouch Recording & Playback (All 4 Channels):**
   - Enable Developer Options -> **Pointer Location**.
   - Record a 3-finger mixed gesture (simultaneous hold + swipe + tap) and a 15-second long drag.
   - Replay independently via **Accessibility**, **Shizuku**, **Wireless ADB**, and **USB ADB**; verify accurate coordinates, simultaneous pointers, smooth motion, and **0 stuck touches** after completion, mid-gesture stop, and force-closing the overlay.
2. **Multi-Button Independence & Rapid Taps:**
   - Assign 2–3 floating macro buttons to different looping macros (including a toggle + hold-to-repeat combination).
   - Start Button A, start Button B (verify both highlight), stop Button A (verify Button B keeps running), restart Button A, and rapidly tap buttons 10+ times.
3. **Physical Touchscreen Coexistence:**
   - During Direct Mode playback (Shizuku / Wireless ADB / USB ADB), touch and drag physically elsewhere on screen; observe device/OEM `InputDispatcher` behavior and confirm playback does not abort via Accessibility.
   - During Accessibility playback, tap the active floating button once to confirm clean stop without restart.
4. **Wireless ADB Pairing & Reconnect (Android 11–16):**
   - Test inline 6-digit notification-shade pairing over Developer Options (`WirelessPairingService` `shortService`), pairing timeout, bad-code retry, revoked/stale client cert re-pair (`authRejected` clearing `PAIRED KEY READY`), and post-launch helper attach.
   - Verify ADB keys live in `noBackupFilesDir/adb` and are not restored via `adb backup` / Android Auto Backup.
5. **Room v1 -> v2 In-Place Upgrade & Signed In-App Update:**
   - Install a production-signed `v1.3.5 (9)` APK, create macros and floating buttons, then upgrade in place via the GitHub Releases in-app updater to the new production-signed release APK.
   - Verify: update detection, WorkManager download surviving app swipe-away/process death, SHA-256 + signing certificate verification with real `upload` keystore, Android 12–16 "Install unknown apps" permission flow + auto-resume, PackageInstaller completion, and **100% preservation of all existing macros and floating buttons**.
6. **OEM Compatibility (Xiaomi/HyperOS, Oppo/Realme/ColorOS, Samsung One UI, Pixel Android 14–16):**
   - Verify `DirectBinderProvider` (`INTERACT_ACROSS_USERS_FULL`) registration from UID 2000 `DirectHelperMain`, `InputManager.injectInputEvent` security toggles, and `FloatingOverlayService` / `WirelessPairingService` foreground service behavior across Android 12–16.

---

## Safe-to-Push Verdict (Updated After Phase 4 Remediation)

**Updated Verdict (2026-12-15): AUTOMATED GATES PASS — READY FOR USER REVIEW & MANUAL RELEASE/DEVICE VERIFICATION.**

- All 5 confirmed Phase 3 defects (Defects #1–#5) plus Low Defect #6 have been fixed with targeted regression tests (`Phase4RemediationTest`, 11 tests).
- Full automated verification passed cleanly across **3 consecutive full `:app:testDebugUnitTest --rerun` runs (`194/194` each, `582/582` total executions, `0` flakes)**, **16/16 Python CI tests**, **`:app:lintDebug` / `:app:lintRelease` (`0` errors)**, **`:app:assembleDebug`**, and **`:app:compileReleaseKotlin`**.
- Signed `:app:assembleRelease` packaging could not complete locally solely because `/app/applet/my-upload-key.jks` is intentionally absent from this workspace (injected by GitHub Secrets during CI).
- **Physical-device checks remain `NOT VERIFIED`** and must still be executed on real Android 12–16 hardware before public production rollout.
- See `docs/PHASE_4_REMEDIATION_REPORT.md` for full Phase 4 technical details. **No commit, push, tag, or GitHub release has been triggered — awaiting user approval.**
