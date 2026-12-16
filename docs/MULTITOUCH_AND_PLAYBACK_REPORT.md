# MacroX — Multitouch & Playback Interaction Report

## 1. Scope & Requirements Implemented

This document covers the multitouch recording/playback engine upgrades, independent multi-button playback lifecycle, touch-injection channel verification, and automated regression coverage built on top of the verified Phase 2 MacroX codebase (`com.aistudio.gamemacro.kqvnpx`).

| # | Requirement | Implementation | Automated Verification |
|---|---|---|---|
| 1 | True simultaneous multitouch recording & playback preserving independent pointer IDs, coordinates, and timing | `RecordingEngine` tracks up to 10 independent concurrent pointer tracks (`0..9`) across Android `MotionEvent` and Direct Mode Linux evdev Protocol B, updating co-active pointers during `ACTION_POINTER_DOWN`/`ACTION_POINTER_UP` frames and preserving exact waypoint timing in `DirectTouchInjector` and `AccessibilityGestureBatchDispatcher`. | PASS (`MultitouchAndPlaybackInteractionTest`) |
| 2 | Multiple simultaneous taps, holds, swipes, and mixed gestures | `RecordingEngine` preserves swipe-then-hold anchors; `GestureScheduler` clusters overlapping strokes into simultaneous batches and supports Direct Mode's 64-stroke batch budget (with strict <=10 concurrent pointer enforcement); `DirectTouchInjector` uses `MOVE -> UP -> DOWN` frame ordering with exact recorded inflection timestamps. | PASS (`MultitouchAndPlaybackInteractionTest`) |
| 3 | Normal physical touchscreen interaction continues during playback wherever Android permits | Direct Mode (`InputManager.injectInputEvent`) does not abort playback on physical screen touches and supports `DirectHoldReleaseTracker` hardware monitoring; Accessibility Mode (`dispatchGesture`) follows Android OS rules with clear stop-tap handling. Full channel capabilities & Android OS limitations are documented in Section 3. | PASS (`MultitouchAndPlaybackInteractionTest`) |
| 4 | Tapping a macro's floating button starts playback | `FloatingMacroButtonToggleController` + `PlaybackEngine.toggleMacro()` starts playback atomically on tap. | PASS |
| 5 | Tapping the same button again while active stops it immediately | `FloatingMacroButtonToggleController` captures `wasPlayingOnDown` on `ACTION_DOWN` and immediately stops ONLY that macro via `PlaybackEngine.stopMacro(macroId)` on tap (even if Accessibility cancels the in-flight gesture during the press-to-release tap window). | PASS |
| 6 | Stop cancels loops, pending gestures, and active injected pointers safely | `PlaybackEngine.stopMacro()` cancels the macro's coroutine/loop/delays immediately and dispatches owner-scoped `CANCEL_INJECTION(gid)` via `PlaybackRouter` -> `DirectEngineClient` -> `DirectHelperServer` -> `DirectTouchInjector.cancelGesture()`, aborting in-flight sockets and emitting `ACTION_CANCEL` without disconnecting Direct Mode. | PASS |
| 7 | Same macro must not run in duplicate instances | `PlaybackEngine` guards `runningSessions` under `playbackLock` and registers sessions synchronously before launching coroutines; `startMacro()` / `toggleMacro()` structurally reject duplicate concurrent launches for the same `macroId`. | PASS (25 concurrent starts test) |
| 8 | After stopping, tapping the button again restarts playback | Stopped sessions are cleanly removed from `runningSessions`, `wasPlayingOnDown` resets to `false`, and the next tap starts a fresh session cleanly. | PASS |
| 9 | Multiple configured macro buttons maintain independent playback states | `PlaybackEngine` tracks per-macro state in `activePlaybacks: StateFlow<Map<Long, ActiveMacroPlayback>>`; `FloatingOverlayService` observes `activePlaybacks` for independent button highlights; stopping Button A leaves Button B playing uninterrupted; `DirectTouchInjector.cancelGesture(prefix)` cancels only the targeted macro's pointers. | PASS |
| 10 | Rapid button taps and service shutdown must not cause stuck touches or corrupted states | Synchronized `playbackLock`, cancellable `DirectEngineClient` injection sockets, `DirectTouchInjector` guaranteed `finally`/cancel pointer release, and `FloatingOverlayService.onDestroy()` / `stopAllOverlaysAndShutdown()` dispatching `stopAll()` + detached `CANCEL_INJECTION` on `applicationScope`. | PASS (30 rapid taps + mid-hold shutdown stress test) |

---

## 2. Summary of Code Changes

### Recording & Scheduling
- **`app/src/main/java/com/example/recording/RecordingEngine.kt`**
  - Captures coordinate updates for all co-active pointers during `ACTION_POINTER_DOWN` and `ACTION_POINTER_UP` frames (both real `MotionEvent` and pure-JVM/Direct `recordMotionFrame`).
  - Preserves final hold-anchor timestamps on swipe-then-hold strokes (`heldAfterSwipe`).
  - Enforces a strict 10-track concurrent pointer ceiling (`MAX_CONCURRENT_POINTER_TRACKS = 10`) so an 11th simultaneous pointer never overwrites track index `9`.
- **`app/src/main/java/com/example/playback/GestureScheduler.kt`**
  - Added optional `maxBatchStrokes` parameter (defaulting to `maxSimultaneousStrokes` for Accessibility compatibility) so Direct Mode can schedule overlapping mixed chains (e.g., 1 held finger + 12 sequential taps = 13 strokes, peak concurrency = 2) while strictly rejecting >10 simultaneous touches.

### Direct Mode Injection & IPC (Shizuku / Wireless ADB / USB ADB)
- **`app/src/main/java/com/example/direct/protocol/DirectIpcProtocol.kt`**
  - Added `MAX_BATCH_STROKES = 64` while computing and enforcing `computePeakSimultaneousPointers(strokes) <= MAX_SIMULTANEOUS_POINTERS` (10) on every `INJECT_GESTURE` request.
  - Added backward-compatible optional `gid` field to `CANCEL_INJECTION` (`encodeCancelInjectionRequest`, `DirectIpcRequest.cancelGestureId`).
- **`app/src/main/java/com/example/direct/helper/DirectTouchInjector.kt`**
  - Included exact recorded point inflection timestamps in `timelineOffsets` for accurate multi-point swipe timing.
  - Updated per-timestamp event phase order to `MOVE -> UP -> DOWN` so swipes hit their exact endpoints before lifting and same-finger sequential strokes never collide on pointer IDs.
  - Added gesture/session-scoped cancellation (`cancelGesture(gestureIdOrPrefix)`) alongside global `cancelAndReleaseAllPointers()` so stopping one macro cancels ONLY that macro's active or queued batches without corrupting another running macro.
- **`app/src/main/java/com/example/direct/helper/DirectHelperServer.kt`**
  - Forwards `payload.gestureId` to `DirectTouchInjector.injectBatch`, honors optional `cancelGestureId` on `CANCEL_INJECTION`, and scopes unexpected client-disconnect cleanup to that client's active gesture ID.
- **`app/src/main/java/com/example/direct/DirectModels.kt` & `app/src/main/java/com/example/direct/DirectEngineClient.kt`**
  - Added `cancelPlayback(gestureIdPrefix: String?)` overload.
  - Tracks active in-flight injection sockets and aborts matching sockets immediately on coroutine cancellation or `cancelPlayback(prefix)`.
  - Fixed cancellation handling so intentionally stopping a macro returns `GestureDispatchOutcome.Cancelled` / rethrows `CancellationException` **without** disconnecting the Direct Helper session.
- **`app/src/main/java/com/example/direct/PlaybackRouter.kt`**
  - Exposes `maxBatchStrokeCount()` (`64` in Direct Mode, `GestureDescription.getMaxStrokeCount()` in Accessibility Mode) and routes `onCancelMacro(macroId, gestureIdPrefix)` to `directEngine.cancelPlayback(gestureIdPrefix)`.

### Multi-Button Playback & Floating Overlay Interaction
- **`app/src/main/java/com/example/playback/PlaybackEngine.kt`**
  - Upgraded from a single-slot `activeJob` to synchronized per-macro `runningSessions` exposed via `activePlaybacks: StateFlow<Map<Long, ActiveMacroPlayback>>` while keeping `state: StateFlow<PlaybackState>` 100% backward compatible.
  - Added atomic `toggleMacro()`, `startMacro()`, `stopMacro(macroId)`, `isPlayingAny()`, and `activeMacroIds()` with synchronous session registration before coroutine launch to make duplicate macro instances impossible.
  - Added `Mutex` serialization in `AccessibilityGestureBatchDispatcher` so multiple active Accessibility macros take turns cleanly batch-by-batch without Android cancelling an in-flight `GestureDescription`.
- **`app/src/main/java/com/example/overlay/FloatingMacroButtonToggleController.kt`** *(new)*
  - Encapsulates independent floating button tap-to-start, tap-to-stop, tap-to-restart, and `wasPlayingOnDown` capture (preventing Accessibility `ACTION_DOWN` gesture cancellation from turning a stop-tap into an accidental restart).
- **`app/src/main/java/com/example/overlay/HoldTriggerTouchController.kt` & `FloatingOverlayService.kt` & `GameMacroViewModel.kt`**
  - Wired `onPressDown` + `FloatingMacroButtonToggleController` into floating macro buttons.
  - Updated button highlights to observe `activePlaybacks` so every active button reflects its independent state simultaneously.
  - Scoped floating-button hold-release (including Direct Mode hardware finger-lift via `HoldPlaybackSessionCoordinator`), dock hold-release, Volume-Up hold-release, and macro deletion strictly to `stopMacro(macroId)` so unrelated running toggle macros are never interrupted.
  - Added `dispatchDirectCancelPlaybackDetached()` on `applicationScope` during `onDestroy()` and `stopAllOverlaysAndShutdown()` to guarantee zero stuck pointers on shutdown.

---

## 3. Channel-by-Channel Capability & Android Limitation Matrix

All four touch-injection channels were verified independently in automated JVM/Robolectric tests. Because MacroX relies on official Android OS input APIs, each channel has distinct platform capabilities and hard Android OS limitations:

| Channel | Activation & Privilege | Simultaneous Multitouch | Physical Touchscreen During Playback | Concurrent Multiple Macros | Key Platform Limitations |
|---|---|---|---|---|---|
| **Accessibility Service** (`AccessibilityService.dispatchGesture`) | User enables MacroX Gesture Engine in Android Accessibility Settings (no PC/ADB required). | Up to `GestureDescription.getMaxStrokeCount()` simultaneous strokes (typically 10–20 depending on Android version); supports taps, holds, swipes, and mixed gestures. | **Android OS Limitation:** Touching the physical screen while a `dispatchGesture()` is in flight causes Android's `AccessibilityInputFilter` to cancel the active gesture (`onCancelled()`). MacroX detects this cleanly and protects floating-button stop-taps via `wasPlayingOnDown`. | Serialized cleanly batch-by-batch via `AccessibilityGestureBatchDispatcher` `Mutex` (Android only permits 1 active `GestureDescription` at a time). Independent button states & instant per-macro stop are preserved. | No mid-flight OS abort API for a single already-dispatched `GestureDescription` (pending loops/batches/delays stop immediately); physical touches cancel active Accessibility batches; Android 14+ motion capture cannot run while TalkBack/Touch Exploration is active. |
| **Shizuku (Direct Mode)** | On-device Shizuku UserService (UID 2000 shell / UID 0 root) starting `DirectHelperServer` over authenticated 127.0.0.1 loopback IPC. | Up to 10 simultaneous pointers (`ABS_MT` / `MotionEvent`) and up to 64 overlapping strokes per batch; exact recorded waypoint interpolation (`DirectTouchInjector`). | Playback is **not** aborted by Android Accessibility `onCancelled()` on physical screen touches. `DirectHoldReleaseTracker` distinguishes physical fingers on/off overlay buttons via `/dev/input/eventX`. **Android InputDispatcher Note:** Injected `SOURCE_TOUCHSCREEN` frames (`deviceId = 0`) share Android's global touchscreen focus with physical touches (`deviceId > 0`), so simultaneous physical + injected `ACTION_DOWN` on the same window can still cause Android's `InputDispatcher` to cancel an active physical drag on Android 12–16. | Independent per-macro states & owner-scoped `CANCEL_INJECTION(gid)`. Batches serialize cleanly on `DirectTouchInjector.batchLock` so emitted `MotionEvent` sequences never corrupt pointer indices or leave stuck pointers. | Requires Shizuku app running & permission granted; OEM toggles (e.g., MIUI/HyperOS "USB debugging (Security settings)") may still block `INJECT_EVENTS` until enabled. |
| **Wireless ADB (Direct Mode)** | On-device Android 11+ Wireless Debugging mDNS discovery + SPAKE2/mTLS pairing (`AdbTlsClient`) launching `DirectHelperMain` via `app_process` (UID 2000). | Identical to Shizuku Direct Mode (same `DirectHelperServer` & `DirectTouchInjector` pipeline). | Identical to Shizuku Direct Mode (same `InputManager.injectInputEvent` & `/dev/input/eventX` pipeline). | Identical to Shizuku Direct Mode. | Requires Android 11+ Developer Options & Wireless Debugging enabled on Wi-Fi; helper process stops on device reboot and requires one-tap reconnect. |
| **USB ADB (Direct Mode)** | PC/OTG `adb shell` command launching `DirectHelperMain` via `app_process` (UID 2000) and registering over UID-2000 Binder. | Identical to Shizuku Direct Mode (same `DirectHelperServer` & `DirectTouchInjector` pipeline). | Identical to Shizuku Direct Mode. | Identical to Shizuku Direct Mode. | Requires USB connection to a PC or OTG host once per boot to launch the helper; helper persists after unplugging until reboot or manual stop. |

---

## 4. Automated Verification Results (Updated After Phase 4 & Phase 5)

- **Full Android Unit & Robolectric Suite (`./gradlew :app:testDebugUnitTest --rerun --no-configuration-cache --max-workers=2`):**
  - **194 / 194 tests PASS** across **3 consecutive clean runs** (`0` failures, `0` errors, `0` skipped), including all **13 tests** in `MultitouchAndPlaybackInteractionTest`, **6 tests** in `HoldToRepeatReliabilityTest`, and **11 Phase 4 regression tests** in `Phase4RemediationTest`.
- **Focused Non-TLS Multitouch, Hold & IPC Stress Check (`5 × --rerun`):**
  - `DirectModeStabilizationTest`, `Phase1IpcAndGestureTest`, `MultitouchAndPlaybackInteractionTest`, `HoldToRepeatReliabilityTest`, and `Phase4RemediationTest` passed **5 / 5 consecutive runs** (`295 / 295` executions, `0` flakes). *(Note: Phase 5 combined stress testing caught 1 unrelated mock-server teardown race in `WirelessPairingAndShizukuTest.kt:474`; see `docs/PHASE_5_RELEASE_CANDIDATE_REPORT.md`.)*
- **Build & Lint Verification (`./gradlew :app:assembleDebug :app:compileReleaseKotlin :app:lintDebug :app:lintRelease --no-configuration-cache --max-workers=2`):**
  - **BUILD SUCCESSFUL**, `0` lint errors (`126` baseline warnings).
- **Python Release CI Scripts (`test_auto_release_version`, `test_generate_update_manifest`, `test_workflow_python_compat`):**
  - **16 / 16 tests PASS**.

---

## 5. Physical-Device Verification Required (Not Verified in Container)

Because this build environment has no physical Android touchscreen, ADB device, or Shizuku daemon, the following hardware checks **must** be executed on a physical Android 12–16 device before shipping:

1. **Multitouch Recording & Playback on Real Hardware (All 4 Channels):**
   - Record a 3-finger mixed gesture (simultaneous hold + swipe + tap) in a real game or multitouch visualizer app (`Pointer Location` enabled in Developer Options) and replay via **Accessibility**, **Shizuku**, **Wireless ADB**, and **USB ADB**.
   - Verify all 3 pointers appear simultaneously with accurate coordinates and timing.
2. **Physical Touchscreen Coexistence Check:**
   - During active macro playback in Direct Mode (Shizuku / Wireless ADB / USB ADB), physically tap and drag elsewhere on the screen; confirm playback continues without aborting and verify device-specific `InputDispatcher` behavior on your OEM ROM.
   - During active macro playback in Accessibility Mode, tap the active floating button to stop; confirm it stops cleanly on the first tap without restarting, and restarts cleanly on the next tap.
3. **Independent Multi-Button & Stress Check:**
   - Place 2–3 floating macro buttons assigned to different infinite/looping macros.
   - Start Button A, start Button B (verify both buttons highlight simultaneously), stop Button A (verify Button B stays highlighted and continues playing), restart Button A, then rapidly tap buttons 10+ times and force-close the overlay dock mid-hold.
   - Verify with Developer Options **Pointer Location** that **0 stuck touches** remain on screen after stop or service shutdown.
4. **OEM-Specific Security Checks:**
   - On Xiaomi/HyperOS, Oppo/Realme/ColorOS, or Vivo/OriginOS devices, verify "USB debugging (Security settings)" / "Disable permission monitoring" is enabled if `InputManager.injectInputEvent` returns `INJECT_FAILED_BEFORE_DOWN`.
