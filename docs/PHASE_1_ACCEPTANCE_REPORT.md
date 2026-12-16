# MacroX — Phase 1 Independent Acceptance Verification Report

- **Repository:** `Madesh1205/MacroX`
- **Application ID:** `com.aistudio.gamemacro.kqvnpx` (unchanged)
- **Namespace:** `com.example` (unchanged)
- **Verification Date:** 2026-12-13
- **Verification Mode:** Read-only independent audit (zero application code, manifest, Gradle, signing, or workflow files modified; zero Git/release actions taken)
- **Authoritative Baseline:** `docs/PRODUCTION_READINESS_AUDIT.md` & `docs/PHASE_1_REMEDIATION_REPORT.md`

---

## Final Verdict

### **NOT SAFE TO PUSH**

**Summary:** Seven of the eight Phase 1 remediations (`HIGH-01`, `HIGH-02`, `HIGH-04`, `HIGH-05`, `HIGH-06`, `HIGH-07`, `HIGH-08`), Room `v1 -> v2` migration, release packaging/lint (`0` errors), merged release manifest, and all `21/21` GitHub Actions Python workflow/validator tests **PASSED** automated verification. However, independent verification uncovered **two concrete defects** that should be fixed before pushing to `main`:

1. **Defect #1 — `HIGH-03` Timeout Handling Bug (`WirelessPairingService.kt:73-86`):** `withTimeout(PAIRING_TIMEOUT_MS)` throws `kotlinx.coroutines.TimeoutCancellationException`, which extends `CancellationException`. Because `catch (_: CancellationException)` runs before `catch (t: Throwable)`, a 90-second pairing timeout is silently swallowed, no error/retry notification is shown, `WirelessAdbDiscoveryManager` remains stuck in an active/busy phase, and `STOP_FOREGROUND_DETACH` leaves the stale `"Pairing with Wireless Debugging..."` progress notification stuck in the shade.
2. **Defect #2 — Intermittent Unit-Test Failure Observed on Full `--rerun` (`WirelessPairingAndShizukuTest.kt:1306-1317` & `AdbTlsClient.kt:389`):** During independent re-execution of `./gradlew :app:testDebugUnitTest --rerun --no-configuration-cache`, `145/146` tests passed and **1 test failed** (`adbTlsClient_launchDirectHelperOverStrictMtlsTls13_presentsClientCertificateEvenWithUnrelatedIssuers` with `Broken pipe`), then passed `18/18` on targeted re-run. Because `.github/scripts/gradle-retry.sh` intentionally does **not** retry JUnit assertion failures, pushing with this race risks sporadic CI/release failures on `main`.

> **Environment Transparency:**
> - **Git Diff (`NOT VERIFIED` locally):** No `.git` directory exists in the execution container (`/app/applet/.git` absent), so `git diff` / `git status` could not be inspected directly. Every Phase 1 source, schema, XML, manifest, Gradle, ProGuard, test, and workflow file was inspected directly on disk instead.
> - **Production Keystore (`NOT VERIFIED` locally):** `my-upload-key.jks` and production signing secrets exist only in GitHub Actions Secrets. Release build mechanics, `aapt2` metadata, `apksigner verify`, and all `release_apk_validator.py` tests were verified using ephemeral `/tmp` keystores that were deleted immediately afterward; final production-certificate SHA-256 verification occurs in GitHub Actions.
> - **Physical Android 12–16 Hardware (`NOT VERIFIED`):** No physical Android device, emulator, or ADB bridge exists in this container. Hardware behaviors remain `NOT VERIFIED` until tested on real devices.

---

## Executive Summary Matrix

| # | Verification Area | Status | Notes / Blocking Items |
|---|---|---|---|
| 0 | Git Diff & Working Tree Audit | **NOT VERIFIED** | `.git` absent in cloud container; full direct file-by-file inspection performed instead. |
| 1.1 | `HIGH-01` Backup Exclusions & ADB Key Migration | **PASS** *(automated)* / **NOT VERIFIED** *(hardware)* | `noBackupFilesDir/adb`, POSIX `0600`/`0700`, `backup_rules.xml`, `data_extraction_rules.xml` verified. |
| 1.2 | `HIGH-02` `StrictJsonParser` & Bounded Server Pool | **PASS** | Depth/string/collection/value caps, `readBoundedLine`, bounded `ThreadPoolExecutor`, `SERVER_BUSY`, pre-auth timeout, auth rate limit verified. |
| 1.3 | `HIGH-03` Wireless Pairing Service Lifecycle & Timeout | **FAIL** | Receiver no longer uses `goAsync()`, `shortService` + `onTimeout()` present, **but `withTimeout()` `TimeoutCancellationException` is swallowed by `catch (_: CancellationException)`** (`WirelessPairingService.kt:73-86`). |
| 1.4 | `HIGH-04` Room `v1 -> v2` Migration & Schema Snapshots | **PASS** *(Robolectric)* / **NOT VERIFIED** *(on-device upgrade)* | `exportSchema = true`, `1.json` & `2.json` present, `MIGRATION_1_2` preserves all macros & buttons, cleans orphan `macroId`, destructive fallback removed. |
| 1.5 | `HIGH-05` Gesture-Point & IPC Frame-Size Limits | **PASS** | `GesturePointBudget` enforces `512` pts/stroke and `<= 60,000` B UTF-8 frames across `RecordingEngine` and `DirectEngineClient`. |
| 1.6 | `HIGH-06` Bounded Macro JSON Import | **PASS** | `OpenableColumns.SIZE` pre-check + streaming `readBoundedUtf8` (`5 MB`) + macro/stroke/point caps verified. |
| 1.7 | `HIGH-07` `DirectBinderProvider` & Shizuku/ADB Compatibility | **PASS** *(static + Robolectric)* / **NOT VERIFIED** *(hardware)* | `INTERACT_ACROSS_USERS_FULL` + UID/PID/Bundle validation matches `ShizukuProvider` & `DirectHelperMain`. |
| 1.8 | `HIGH-08` `FloatingOverlayService` Shutdown Ordering | **PASS** | `teardownAllOverlayViews()` dispatches `STOP_CAPTURE` on `AppContainer.applicationScope` before `serviceScope.cancel()`. |
| 2 | Full Unit & Migration Test Suite (`:app:testDebugUnitTest`) | **FAIL** *(intermittent race)* | `145/146` on full `--rerun` (1 flaky `Broken pipe` in `WirelessPairingAndShizukuTest.kt:1306-1317`); `18/18` passed on immediate re-run. All Phase 1 & migration tests passed. |
| 3 | Release Build, Signing Mechanics, Manifest & Lint | **PASS** *(ephemeral key)* / **NOT VERIFIED** *(prod key)* | `:app:assembleRelease` (`9.2 MB`), `:app:lintDebug` (`0` errors), `:app:lintRelease` (`0` errors), `:app:lintVitalRelease` passed; merged release manifest verified non-debuggable. |
| 4 | ProGuard / R8 Configuration | **PASS** *(Phase 1 scope)* | `isMinifyEnabled = false` (`CRIT-04` deferred to Phase 2/3). Missing `-keep` rules for newer Direct Mode classes documented before future R8 enablement. |
| 5 | GitHub Actions Automatic Release Compatibility | **PASS** | `21/21` Python unit tests (`auto_release_version`, `release_apk_validator`, `workflow_python_compat`) passed against freshly assembled release & debug APKs. |

---

## Detailed Verification Results

### 0. Repository State & Git Diff Check
- **Status:** **NOT VERIFIED** (local Git metadata unavailable)
- **Evidence:**
  - `ls -la .git` returned `No such file or directory` in `/app/applet`.
  - No Git commits, tags, pushes, or workflow dispatches were executed.
  - All Phase 1 artifacts listed in `docs/PHASE_1_REMEDIATION_REPORT.md` were verified directly on disk.
- **Remaining Action:** Before pushing from your local Git clone or GitHub workspace, run `git status` and `git diff --stat` to confirm only intended Phase 1 files (including `app/schemas/com.example.database.AppDatabase/1.json` and `2.json`) are staged and no unintended temporary files exist.

---

### 1. Verification of All Eight HIGH-Priority Fixes (`HIGH-01` to `HIGH-08`)

#### `HIGH-01`: Exclude ADB Private Keys from Android Auto Backup & Device Transfer
- **Status:** **PASS** (automated verification) / **NOT VERIFIED** (physical Android Auto Backup / D2D transfer)
- **Evidence:**
  - `app/src/main/java/com/example/direct/activation/WirelessAdbActivationManager.kt:35-37`: Initializes `AdbKeyStore(File(appContext.noBackupFilesDir, "adb"))` and invokes `migrateFromLegacyDirIfNeeded(File(appContext.filesDir, "adb"))`.
  - `app/src/main/java/com/example/direct/adb/AdbKeyStore.kt:54-88, 145-186`: Copies legacy `adb_identity.pk8`, `adb_identity.pub`, `adb_identity.cer`, and `adb_paired.flag` into `noBackupFilesDir/adb`, applies owner-only POSIX permissions (`0700` dir, `0600` files), overwrites legacy bytes with zeros, and deletes legacy files + directory.
  - `app/src/main/res/xml/backup_rules.xml`: Explicitly contains `<exclude domain="file" path="adb" />` for Android 10–11.
  - `app/src/main/res/xml/data_extraction_rules.xml`: Sets `disableIfNoEncryptionCapabilities="true"` on `<cloud-backup>` and includes `<exclude domain="file" path="adb" />` in **both** `<cloud-backup>` and `<device-transfer>` for Android 12–16.
  - Merged release manifest (`app/build/intermediates/merged_manifest/release/processReleaseMainManifest/AndroidManifest.xml:33-37`): References both `android:fullBackupContent="@xml/backup_rules"` and `android:dataExtractionRules="@xml/data_extraction_rules"`.
  - Robolectric tests passed (`Phase1SecurityAndLifecycleTest`: `backupRules_andDataExtractionRules_excludeAdbDirectory`, `adbKeyStore_migratesLegacyFilesDirKeysToNoBackupDirAndDeletesLegacyCopy`, `wirelessAdbActivationManager_usesNoBackupFilesDirForKeys`).
- **Remaining Action:** On a physical Android 12–16 device upgraded from `v1.3.5`/`v1.3.6`, confirm existing paired Wireless ADB key migrates seamlessly without re-pairing and is absent from `bmgr backupnow` / D2D transfer output.

#### `HIGH-02`: Harden `StrictJsonParser` & Replace Unbounded Thread Pool in `DirectHelperServer`
- **Status:** **PASS**
- **Evidence:**
  - `app/src/main/java/com/example/direct/protocol/DirectIpcProtocol.kt:96-297`: `StrictJsonParser` enforces hard bounds: `MAX_FRAME_BYTES` (`65,536` chars), `MAX_JSON_DEPTH = 16`, `MAX_COLLECTION_ELEMENTS = 1,024`, `MAX_TOTAL_VALUES = 12,000`, `MAX_STRING_LENGTH = 8,192`, `MAX_NUMBER_CHARS = 64`, plus finite number validation.
  - `app/src/main/java/com/example/direct/protocol/DirectIpcProtocol.kt:425-446`: `readBoundedLine()` caps incoming line buffering at `65,536` bytes before string allocation and returns `BoundedLineResult.TooLarge` on overflow.
  - `app/src/main/java/com/example/direct/helper/DirectHelperServer.kt:96-110, 136-140, 166-192, 201-248`: Replaced `Executors.newCachedThreadPool()` with bounded `ThreadPoolExecutor(core<=4, max=8, keepAlive=30s, ArrayBlockingQueue(8), AbortPolicy)` with `allowCoreThreadTimeOut(true)`, returns `SERVER_BUSY` on `RejectedExecutionException`, enforces `DEFAULT_PRE_AUTH_TIMEOUT_MS = 2,000` (raising to `10,000` ms post-auth), and rate-limits auth failures (`30` failures per `10,000` ms window -> `RATE_LIMITED`).
  - `DirectEngineClient.kt:275, 294, 553`: Client reads all responses and touch frames via `readBoundedLine()`.
  - JVM tests passed (`Phase1IpcAndGestureTest`: `strictJsonParser_rejectsDeeplyNestedObjectsAndArraysWithoutStackOverflow`, `strictJsonParser_rejectsOversizedStringsAndHugeCollections`, `directHelperServer_rejectsOversizedNewlineLessStreamWithoutOom`, `directHelperServer_rejectsExcessConcurrentClientsWithServerBusy`, `directHelperServer_rateLimitsAuthFailuresAndClosesIdlePreAuthSocket`).
- **Remaining Action:** None for Phase 1.

#### `HIGH-03`: Redesign `WirelessPairingActionReceiver` & Lifecycle-Safe `WirelessPairingService`
- **Status:** **FAIL** (runtime timeout-handling defect found in `WirelessPairingService.kt`)
- **What Passed:**
  - `app/src/main/java/com/example/direct/activation/WirelessPairingActionReceiver.kt:19-43`: Completely removed `goAsync()` and blocking I/O; extracts `RemoteInput` 6-digit code and delegates immediately to `WirelessPairingService.enqueuePairing(context, code)` or `cancelPairing(context)`.
  - `app/src/main/AndroidManifest.xml:97-104` & merged release manifest lines `114-121`: `WirelessPairingService` is `android:exported="false"` with `android:foregroundServiceType="shortService"`; `WirelessPairingActionReceiver` is `android:exported="false"`.
  - `WirelessPairingService.kt:97-108`: Implements Android 14+ `onTimeout(startId, fgsType)` cleanly, cancels `activePairingJob`, posts timeout retry notification, and calls `detachForegroundAndStop(startId)`.
  - `WirelessPairingService.kt:153-178`: Falls back to `AppContainer.applicationScope` with `withTimeout(PAIRING_TIMEOUT_MS)` if background FGS launch is rejected.
  - Robolectric tests passed (`wirelessPairingActionReceiver_delegatesToServiceImmediatelyWithoutGoAsync`, `wirelessPairingService_handlesStartNotStickyCancelAndTimeoutCleanly`).
- **Defects Found:**
  1. **Blocking Defect — `TimeoutCancellationException` Swallowed (`app/src/main/java/com/example/direct/activation/WirelessPairingService.kt:73-86`):**
     - `withTimeout(PAIRING_TIMEOUT_MS)` (90 s) throws `kotlinx.coroutines.TimeoutCancellationException`, which is a **subclass of `CancellationException`**.
     - Line `79` catches `CancellationException` **before** line `81` (`catch (t: Throwable)`), silently swallowing the 90-second timeout!
     - As a result, when pairing hits the 90-second timeout:
       - `notificationManager.showResultNotification(success = false, message = "Wireless pairing timed out...", allowInlineCodeRetry = true)` is **never called**.
       - `detachForegroundAndStop(startId)` runs with `STOP_FOREGROUND_DETACH`, leaving the stale `"Pairing with Wireless Debugging..."` progress notification stuck in the shade.
       - `WirelessAdbDiscoveryManager`'s `WirelessPairingPhase` is never transitioned to `FAILED`, leaving the UI stuck in a busy state until the user manually dismisses/restarts.
     - Note: The same `withTimeout` fallback in `enqueuePairing()` (`WirelessPairingService.kt:167-176`) also swallows timeout errors inside `runCatching { ... }` without posting a failure notification.
  2. **Minor Edge Case — Early `stopSelf()` After `startForegroundService()` (`WirelessPairingService.kt:53-62`):**
     - If `startForegroundService()` invokes `onStartCommand()` when `!app.isContainerInitialized` (or unexpected action), lines `53-62` call `stopSelf(startId)` **without** calling `promoteToForeground(...)` first. On Android 12–14, stopping a service started via `startForegroundService()` without calling `startForeground()` can still raise `ForegroundServiceDidNotStartInTimeException`.
- **Required Fix Before Push:**
  - Catch `kotlinx.coroutines.TimeoutCancellationException` explicitly **before** `catch (_: CancellationException)` in `WirelessPairingService.kt` (and in the fallback coroutine in `enqueuePairing()`), transition discovery state to `FAILED`, and post the timeout/retry failure notification before `detachForegroundAndStop(startId)`.
  - Promote to foreground (or guard early exits safely) before calling `stopSelf(startId)` on `ACTION_PAIR_AND_ACTIVATE` when started via `startForegroundService()`.
  - Add a unit test verifying that exceeding `PAIRING_TIMEOUT_MS` posts a failure notification instead of swallowing the timeout.

#### `HIGH-04`: Room Schema Export & Explicit `v1 -> v2` Data-Preserving Migration
- **Status:** **PASS** (automated Robolectric migration verified) / **NOT VERIFIED** (in-place upgrade on physical device)
- **Evidence:**
  - `app/build.gradle.kts:109-111`: Configures `ksp { arg("room.schemaLocation", "$projectDir/schemas") }`.
  - Schema snapshots verified on disk:
    - `app/schemas/com.example.database.AppDatabase/1.json` (`version = 1`, `identityHash = "2030a6998cbdedf7d743577d8cb49df7"`).
    - `app/schemas/com.example.database.AppDatabase/2.json` (`version = 2`, `identityHash = "bca8a9343d21d46aace0bb44228b4781"`, adds `index_floating_buttons_macroId` on `floating_buttons(macroId)`).
  - `app/src/main/java/com/example/database/MacroEntities.kt:62-65`: `@Entity(tableName = "floating_buttons", indices = [Index(value = ["macroId"])])` matches `2.json` exactly.
  - `app/src/main/java/com/example/database/AppDatabase.kt:10-55`: `version = 2`, `exportSchema = true`, explicit `MIGRATION_1_2` creates `index_floating_buttons_macroId` and sets orphaned `floating_buttons.macroId = NULL` without altering valid macros or buttons; `fallbackToDestructiveMigration()` is completely removed.
  - `app/src/main/java/com/example/repository/MacroRepository.kt:77-87, 103-125`: Wraps `deleteMacro()` (clear button assignment + delete macro) and batch `importMacrosFromJson()` in `database.withTransaction { ... }`.
  - Robolectric migration test passed (`AppDatabaseMigrationTest`: `exportedSchemaSnapshots_existForV1AndV2`, `migration1To2_preservesAllUserMacrosAndButtonsAddsIndexAndCleansOrphanedMacroRef`): seeded genuine v1 SQLite DDL + `room_master_table` hash `2030a6998cbdedf7d743577d8cb49df7`, opened with Room v2 + `ALL_MIGRATIONS` (no destructive fallback), confirmed v1 macro & all 3 buttons preserved, orphan `macroId=999` cleaned to `NULL`, `index_floating_buttons_macroId` present in `sqlite_master`, and transactional delete/import intact.
- **Remaining Action:** Perform an in-place APK upgrade test on a physical device from released `v1.3.5`/`v1.3.6` (with existing macros & floating buttons) to the new build to confirm real-device SQLite upgrade preservation.

#### `HIGH-05`: Consistent Gesture-Point & IPC Frame-Size Limits
- **Status:** **PASS**
- **Evidence:**
  - `app/src/main/java/com/example/playback/GesturePointBudget.kt:17-184`: Shared `MAX_POINTS_PER_STROKE = DirectIpcProtocol.MAX_STROKE_POINTS` (`512`), `MAX_LIVE_STROKE_BUFFER_POINTS = 1024`, `SAFE_IPC_FRAME_BYTES = 60,000`. Uses deterministic Ramer–Douglas–Peucker priority subdivision preserving exact start/end points, high-curvature corners, and non-decreasing timestamps, plus iterative UTF-8 byte-size fitting (`fitBatchToIpcBudget`) under the `64 KB` IPC limit.
  - `app/src/main/java/com/example/recording/RecordingEngine.kt:588-610`: Compacts live drag buffers at `1,024` points down to `512` and bounds finalized strokes to `<= 512` points.
  - `app/src/main/java/com/example/direct/DirectEngineClient.kt:391-400`: Calls `GesturePointBudget.fitBatchToIpcBudget()` before `encodeInjectRequest()` so dense multi-touch batches and legacy/imported strokes never exceed `64 KB` or `512` points/stroke.
  - JVM tests passed (`Phase1IpcAndGestureTest`: `recordingEngine_long15SecondDragStaysWithinDirectModePointBudgetAndPlaysEndToEnd`, `directEngineClient_autoFits10SimultaneousDenseDragsAndLegacy1500PointStrokesUnder64Kb`).
- **Remaining Action:** None for Phase 1.

#### `HIGH-06`: Bounded File-Size & Input Validation for Macro JSON Import
- **Status:** **PASS**
- **Evidence:**
  - `app/src/main/java/com/example/model/MacroJsonSerializer.kt:20-25, 64-218`: Defines `MAX_IMPORT_BYTES = 5 * 1024 * 1024` (5 MB), `MAX_MACROS_PER_IMPORT = 200`, `MAX_STROKES_PER_MACRO = 500`, `MAX_POINTS_PER_IMPORTED_STROKE = 2,000`, `MAX_TOTAL_POINTS_PER_IMPORT = 50,000`. `readBoundedUtf8()` reads in 8 KB chunks and aborts immediately once `totalRead > maxBytes`. `importMacrosFromJson()` validates byte size, schema version, counts, finite coordinates, and catches `JsonDataException`, `JsonEncodingException`, `EOFException`, `IOException`, `IllegalArgumentException`, and `StackOverflowError`.
  - `app/src/main/java/com/example/ui/viewmodel/GameMacroViewModel.kt:461-504`: Performs `OpenableColumns.SIZE` pre-check before opening the `InputStream`, then reads strictly via `MacroJsonSerializer.readBoundedUtf8(stream)` (no unbounded `readText()` anywhere in macro import).
  - JVM tests passed (`Phase1MacroImportBoundsTest`: all 6 tests covering 20 MB virtual stream abort, valid UTF-8, `>200` macros, `>500` strokes, `>2000` points/stroke, and malformed/truncated/5000-nested/binary payloads).
- **Remaining Action:** None for Phase 1.

#### `HIGH-07`: `DirectBinderProvider` Permissions & Compatibility with Shizuku, Wireless ADB, and USB ADB
- **Status:** **PASS** (static + Robolectric verification) / **NOT VERIFIED** (physical Android 12–16 hardware)
- **Evidence:**
  - **Manifest Protection (`app/src/main/AndroidManifest.xml:89-95` & merged release manifest `106-112`):**
    - `DirectBinderProvider` has `android:exported="true"`, `android:multiprocess="false"`, `android:authorities="com.aistudio.gamemacro.kqvnpx.direct.provider"`, and `android:permission="android.permission.INTERACT_ACROSS_USERS_FULL"` — identical to `rikka.shizuku.ShizukuProvider` (`lines 88-94`).
    - All other internal services/receivers (`FloatingOverlayService`, `WirelessPairingService`, `WirelessPairingActionReceiver`) are `android:exported="false"`. Only `MainActivity` (launcher), `GameMacroAccessibilityService` (`BIND_ACCESSIBILITY_SERVICE`), `ShizukuProvider`, `DirectBinderProvider`, and AndroidX `ProfileInstallReceiver` (`android.permission.DUMP`) are exported.
  - **Runtime Authorization & Validation (`app/src/main/java/com/example/direct/DirectBinderProvider.kt:51-170`):**
    - `enforceAuthorizedCaller()` runs on **all six** entrypoints (`call`, `query`, `getType`, `insert`, `delete`, `update`), permitting only `Binder.getCallingUid()` in `{2000 (SHELL_UID), 0 (ROOT_UID), Process.myUid()}` and throwing `SecurityException` otherwise.
    - Validates `port in 1024..65535`, 64-char hex token format, kernel `Binder.getCallingPid()` match against claimed `pid`, safe `bootId` charset & length (`<= 128`), and allowed channel (`SHIZUKU`, `WIRELESS_ADB`, `USB_ADB`; rejects `NONE`). Records kernel-verified `callingUid` rather than trusting Bundle `uid`.
  - **Compatibility Audit Across All Three Direct Channels:**
    - **Shizuku (Paths 1 & 2 — `ShizukuDirectUserService`):** Does **not** call `DirectBinderProvider` at all; returns bound loopback port directly via Shizuku UserService Binder reply (`ShizukuDirectUserService.kt`, `ShizukuActivationManager.kt`). Unaffected by provider permission.
    - **Shizuku (Path 3 — `IShizukuService.newProcess` fallback):** Launches `DirectHelperMain` as UID `2000` (`com.android.shell`) or UID `0` (`root`), which holds `INTERACT_ACROSS_USERS_FULL` on Android 10–16, passes matching `pid = Process.myPid()`, `channel = "SHIZUKU"`, and also has stdout `MACROX_HELPER_BOUND:<port>` fallback.
    - **Wireless ADB (`WirelessAdbActivationManager` -> `AdbTlsClient` -> `DirectHelperMain`):** Launches `DirectHelperMain` under `adbd` UID `2000` (`com.android.shell`, holds `INTERACT_ACROSS_USERS_FULL`), passes matching `pid`, valid UUID `bootId`, `channel = "WIRELESS_ADB"`, and also falls back to `MACROX_HELPER_BOUND:<port>` / `47821` if Binder registration were ever blocked on an OEM ROM.
    - **USB ADB (`UsbAdbActivationHelper` -> `adb shell ... DirectHelperMain`):** Launches `DirectHelperMain` under UID `2000` (`com.android.shell`, holds `INTERACT_ACROSS_USERS_FULL`) and registers token+port via `DirectBinderProvider` (`DirectHelperMain.kt:365-395`) matching all Bundle validation rules (`port`, 64-char hex token, `Process.myPid()`, UUID `bootId`, `channel = "USB_ADB"`).
  - Robolectric tests passed (`Phase1SecurityAndLifecycleTest`: `manifest_protectsDirectBinderProviderAndMarksPairingServiceNonExported`, `directBinderProvider_blocksUnauthorizedUidOnAllEntrypoints`, `directBinderProvider_validatesBundleInputsAndAcceptsAuthorizedShellHelper`).
- **Remaining Action:** Verify all three activation channels (Shizuku, Wireless ADB, USB ADB) end-to-end on physical Android 12–16 devices (including OEM ROMs such as ColorOS/MIUI/One UI) to confirm `com.android.shell` -> `DirectBinderProvider` handoff succeeds on-device.

#### `HIGH-08`: `FloatingOverlayService` Shutdown Ordering
- **Status:** **PASS**
- **Evidence:**
  - `app/src/main/java/com/example/overlay/FloatingOverlayService.kt:459-479, 664-733, 2263-2295`:
    - `onDestroy()` cancels `autoHideController`, `liveEchoSessionJob`, clears recording callbacks, stops playback, clears Accessibility callbacks, then calls `teardownAllOverlayViews()` **before** `serviceScope.cancel()`.
    - `teardownAllOverlayViews()` cancels observer/control jobs and calls `stopDirectPassiveCaptureAsync()` -> `cleanupDirectCaptureStreams(...)` -> `dispatchDirectStopCaptureDetached()`.
    - `dispatchDirectStopCaptureDetached()` launches `container.directCoordinator.directEngine.stopCapture()` on `container.applicationScope` (process-scoped `SupervisorJob() + Dispatchers.IO`, `GameMacroApplication.kt:25`) with `withTimeoutOrNull(DIRECT_STOP_CAPTURE_TIMEOUT_MS)`, guaranteeing `STOP_CAPTURE` completes even after `serviceScope.cancel()`.
  - Robolectric test passed (`Phase1SecurityAndLifecycleTest`: `floatingOverlayService_destroysCleanlyAndSurvivesRestartCycle`, `floatingOverlayService_onDestroyDispatchesStopCaptureBeforeCancellingServiceScope` verified live loopback `DirectHelperServer` received `STOP_CAPTURE` and invoked `stopReading()` after `controller.destroy()`).
- **Remaining Action:** Confirm on a physical device that closing the overlay or force-stopping the service while Direct passive capture is active terminates `getevent` cleanly with no lingering helper capture state.

---

### 2. Automated Test Suite Verification

| Suite | Command | Result | Details |
|---|---|---|---|
| Full Android JVM + Robolectric Unit Tests (forced re-run) | `./gradlew :app:testDebugUnitTest --rerun --no-configuration-cache` | **FAIL (145/146 — 1 intermittent race)** | `WirelessPairingAndShizukuTest > adbTlsClient_launchDirectHelperOverStrictMtlsTls13_presentsClientCertificateEvenWithUnrelatedIssuers` failed at line `1335` with `Broken pipe`. All 145 other tests — including `AppDatabaseMigrationTest` (2/2), `Phase1IpcAndGestureTest` (7/7), `Phase1MacroImportBoundsTest` (6/6), and `Phase1SecurityAndLifecycleTest` (10/10) — passed. |
| Targeted Re-Run of Flaky Class | `./gradlew :app:testDebugUnitTest --tests "com.example.WirelessPairingAndShizukuTest" --rerun --no-configuration-cache` | **PASS (18/18)** | Confirms non-deterministic thread-scheduling race rather than deterministic logic regression. |
| Python CI & Release Validator Tests (against freshly assembled APKs) | `python3 -m unittest discover -s .github/scripts -v` | **PASS (21/21)** | `test_auto_release_version.py` (7/7), `test_release_apk_validator.py` (10/10), `test_workflow_python_compat.py` (4/4). |

#### Root Cause Analysis of Defect #2 (`WirelessPairingAndShizukuTest.kt:1306-1317` & `AdbTlsClient.kt:389`)
- In `WirelessPairingAndShizukuTest.kt:1306-1317`, the mock TLS 1.3 server sends `CMD_WRTE` (`MACROX_HELPER_BOUND:47821\n__MACROX_LAUNCH_OK__\n`) and immediately exits `tls.use { ... }`, closing the TLS socket before reading the client's `CMD_OKAY` (`AdbTlsClient.kt:372`) or `CMD_CLSE` (`AdbTlsClient.kt:389`).
- When the server thread closes the socket before `AdbTlsClient` writes `CMD_OKAY`/`CMD_CLSE`, `writeAdbPacket()` throws `IOException: Broken pipe`, which fails the test (and on a real device, an unguarded `CMD_CLSE` write at `AdbTlsClient.kt:389` after `LAUNCH_OK_MARKER` is already parsed could also misreport a successful launch if `adbd` closed the stream promptly).
- **CI Impact:** `.github/scripts/gradle-retry.sh:49-65` does **not** retry normal JUnit assertion failures. Leaving this race unfixed creates an ongoing risk of red CI/release runs on `main`.

---

### 3. Release Build, APK Signature, Manifest & ProGuard/R8 Configuration

| Check | Status | Evidence |
|---|---|---|
| Debug APK Assembly (`:app:assembleDebug`) | **PASS** | `BUILD SUCCESSFUL`; `app/build/outputs/apk/debug/app-debug.apk` built cleanly. |
| Release APK Assembly & Vital Lint (`:app:assembleRelease` with ephemeral `/tmp` keystore) | **PASS** *(build mechanics)* | `BUILD SUCCESSFUL in 2m 11s` including `:app:kspReleaseKotlin`, `:app:compileReleaseKotlin`, `:app:lintVitalRelease`, `:app:validateSigningRelease`, `:app:packageRelease`; produced `9.2 MB` `app-release.apk` (deleted cleanly after verification). |
| Production Keystore Signing & Cert SHA-256 Match | **NOT VERIFIED** *(locally)* | Production `my-upload-key.jks` and `STORE_PASSWORD`/`KEY_PASSWORD` are stored strictly in GitHub Actions Secrets (`app/build.gradle.kts:44-50` unchanged). Ephemeral keystore verification passed `apksigner verify` and `release_apk_validator.py`; production signature will be verified in `release.yml`. |
| Android Lint (`:app:lintDebug`, `:app:lintRelease`) | **PASS** | Both tasks exited `0` with **0 errors / 0 fatal issues** (`121` pre-existing warnings; `0` new errors or security/lifecycle warnings in Phase 1 files). |
| Merged Release Manifest (`app/build/intermediates/merged_manifest/release/processReleaseMainManifest/AndroidManifest.xml`) | **PASS** | `package="com.aistudio.gamemacro.kqvnpx"`, `versionCode="9"`, `versionName="1.3.5"`, `minSdkVersion="29"`, `targetSdkVersion="36"`, `android:debuggable` absent (`false`), `backup_rules` & `data_extraction_rules` linked, `DirectBinderProvider` gated by `INTERACT_ACROSS_USERS_FULL`, `WirelessPairingService` `exported="false"` + `shortService`, `WirelessPairingActionReceiver` `exported="false"`, `FloatingOverlayService` `exported="false"` + `specialUse`. |
| ProGuard / R8 Configuration (`app/build.gradle.kts:62`, `app/proguard-rules.pro`) | **PASS** *(Phase 1 scope)* | `isMinifyEnabled = false` on `release` (`CRIT-04`, scheduled for Phase 2/3). `proguard-rules.pro` keeps `DirectHelperMain`, `ShizukuDirectUserService`, `DirectBinderProvider`, `DirectHelperServer`, `DirectTouchInjector`, `DirectIpcProtocol`, and Shizuku classes. **Pre-R8 Gap Noted (Non-blocking for Phase 1):** Before enabling `isMinifyEnabled = true` in Phase 2/3, add `-keep` rules for `MultiDeviceTouchParser`, `EvdevBinaryDecoder`, `DirectTouchEventFrame`, `DirectPointerPoint`, `BoundedLineResult`, `GesturePointBudget`, and `DirectIpcResponse`, and verify Moshi codegen/reflection compatibility. |

---

### 4. GitHub Actions Automatic Release Workflow Compatibility

- **Status:** **PASS** (automated workflow & script compatibility verified) / **NOT VERIFIED** (live GitHub Actions runner execution not triggered per rules)
- **Evidence:**
  - `.github/workflows/ci.yml` and `.github/workflows/release.yml` were inspected in full (`lines 1-662`) and remain completely intact:
    - Automatic release triggers on `workflow_run` after successful `Android CI` on `main`.
    - Exact CI-verified `head_sha` checkout, automatic version resolver (`auto_release_version.py`), unique annotated tag & duplicate-release guard, `KEYSTORE_BASE64` / `STORE_PASSWORD` / `KEY_PASSWORD` decoding into `${RUNNER_TEMP}/macrox-release.jks`, `-PmacroxVersionCode` / `-PmacroxVersionName` Gradle overrides (`app/build.gradle.kts:22-35` verified intact), fallback guard (`primary_build != success || primary_validate != success`), SHA-256 checksum, Git-history release notes, and `shred`/cleanup step all preserved.
  - `test_auto_release_version.py` (`7/7` passed), `test_workflow_python_compat.py` (`4/4` passed — verifies Python 3.8–3.11 AST compatibility across all inline workflow scripts and `.github/scripts/*.py`), and `test_release_apk_validator.py` (`10/10` passed against the freshly assembled Phase 1 release & debug APKs — verifying package ID, versionCode/versionName, certificate SHA-256 matching, non-debuggable check, debug/unsigned/wrong-key rejection, and `--stage-apk` + `--github-output`).
  - Phase 1 Room schema files (`app/schemas/com.example.database.AppDatabase/1.json`, `2.json`) and KSP `room.schemaLocation` work cleanly with `--no-configuration-cache` used in both `ci.yml` and `release.yml`.
- **Remaining Action:** None for workflow files; resolve Defect #2 (`WirelessPairingAndShizukuTest` race) so `ci.yml` and `release.yml` unit-test steps run deterministically on `main`.

---

## Exact Remaining Actions Before Push

1. **Fix Defect #1 (`WirelessPairingService.kt`):**
   - Catch `kotlinx.coroutines.TimeoutCancellationException` **before** `CancellationException` in `WirelessPairingService.kt:79` (and handle timeout failure in `enqueuePairing()` fallback lines `167-176`), update `WirelessAdbDiscoveryManager` to `WirelessPairingPhase.FAILED`, and post the timeout/retry notification.
   - Ensure `promoteToForeground(...)` is called before any early `stopSelf(startId)` path if invoked via `startForegroundService()`.
   - Add a deterministic unit test covering timeout notification & state reset.
2. **Fix Defect #2 (`WirelessPairingAndShizukuTest.kt` & `AdbTlsClient.kt`):**
   - In `WirelessPairingAndShizukuTest.kt:1306-1317`, have the mock TLS server read the client's `CMD_OKAY` / `CMD_CLSE` (or wait cleanly for client EOF) before closing `tlsSock` so the test cannot race into `Broken pipe`.
   - In `AdbTlsClient.kt:389`, wrap the post-`LAUNCH_OK_MARKER` `CMD_CLSE` packet write in `runCatching { ... }` so a fast stream close by `adbd` never invalidates a confirmed helper launch.
3. **Re-run Verification After Fixing Defects #1 and #2:**
   - Re-run `./gradlew :app:testDebugUnitTest --rerun --no-configuration-cache` (verify `100%` pass across consecutive runs) and `:app:lintRelease`.
   - Inspect `git status` / `git diff` in your local Git repo to confirm `app/schemas/` snapshots and only intended files are committed before pushing to `main`.
4. **Post-Push / Hardware Validation (Before Public Release / Phase 2):**
   - Confirm GitHub Actions `Android CI` and `Automatic Release` workflows succeed with production signing certificate verification.
   - Execute physical Android 12–16 device tests for: in-place `v1 -> v2` Room upgrade preservation, ADB key migration to `noBackupFilesDir`, Shizuku / Wireless ADB / USB ADB activation via `DirectBinderProvider`, Wireless pairing notification & timeout flow, and `FloatingOverlayService` teardown during active Direct capture.

---

*Verification halted here as instructed. Awaiting user approval before applying the two targeted Phase 1 fixes or proceeding to Phase 2.*
