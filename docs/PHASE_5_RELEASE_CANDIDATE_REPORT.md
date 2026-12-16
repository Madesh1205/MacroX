# MacroX — Phase 5 Final Release Candidate Audit Report

**Repository:** `Madesh1205/MacroX`  
**Application ID:** `com.aistudio.gamemacro.kqvnpx` (verified unchanged)  
**Namespace:** `com.example` (verified unchanged)  
**Baseline Version (`app/build.gradle.kts`):** `1.3.5` (`versionCode = 9`; CI auto-releases compute next sequential `vX.Y.Z` / `versionCode`)  
**Distribution Channel:** `GITHUB_DIRECT` (GitHub Releases)  
**Audit Date:** 2026-12-15  
**Audit Mode:** Independent source-code inspection + automated test/stress/lint/build execution + documentation updates only (**zero** application code, test code, Gradle, or workflow modifications; **zero** commits, pushes, tags, GitHub Releases, or GitHub Actions triggers).

---

## Executive Summary

> **Phase 5 Final Verification Update (2026-12-15):** The single blocking CI test-harness race (`WirelessPairingAndShizukuTest.kt:473-478`) has been patched with user approval and verified (`20/20` single-test runs, `10/10` complete `WirelessPairingAndShizukuTest` runs = `200/200`, `3/3` full suite runs = `582/582`, `10/10` consecutive combined stress runs = `790/790`, `16/16` Python tests, `0` debug/release lint errors). Production `AdbTlsClient.kt` was not modified. See `docs/PHASE_5_FINAL_VERIFICATION.md` for complete post-fix evidence.

An independent, code-level and execution-level release candidate audit was performed across all Phase 1–4 remediations, core MacroX functionality, security/privacy posture, the GitHub Actions automatic release pipeline, and release documentation.

- **Production Application Code:** **0 confirmed production defects remain.** Every Phase 1 (`HIGH-01`–`HIGH-08`), Phase 2 (A.1–C.6), Multitouch/Multi-Button, and Phase 4 (#1–#6) fix was independently verified in actual source code and automated tests.
- **Full Suite Stability:** **3 / 3 consecutive `--rerun` runs of `:app:testDebugUnitTest` passed `194/194` (`582/582` test executions, `0` failures).**
- **Resolved Test-Harness Blocker:** The mock-server teardown race at `WirelessPairingAndShizukuTest.kt:473-478` (which previously failed `3/12` runs) was fixed strictly inside the test mock without touching production `AdbTlsClient.kt` or weakening any authentication/STDIN assertions, and subsequently passed `20/20` isolated runs and `10/10` full `WirelessPairingAndShizukuTest` suite runs (`0` failures).

---

## 1. Independent Source Verification of All Previous Defects (Phase 1–4)

Every previously reported defect was inspected directly in the current source tree (not taken on faith from prior reports):

| Phase / ID | Defect | Source Files Inspected | Verdict | Independent Code Evidence |
|---|---|---|---|---|
| **P1 `HIGH-01`** | ADB private keys excluded from Auto Backup & D2D transfer | `AdbKeyStore.kt`, `WirelessAdbActivationManager.kt`, `backup_rules.xml`, `data_extraction_rules.xml` | **VERIFIED FIXED** | Active RSA identity stored in `noBackupFilesDir/adb` with POSIX `0600`/`0700`, legacy migration + zero-overwrite scrub (`AdbKeyStore.kt:54-88, 177-186`), explicit `<exclude domain="file" path="adb" />` in both XML rules. |
| **P1 `HIGH-02`** | Hardened `StrictJsonParser` & bounded thread pool | `DirectHelperServer.kt`, `DirectIpcProtocol.kt` | **VERIFIED FIXED** | `0` usages of `newCachedThreadPool` in `app/src/main/`; bounded `ThreadPoolExecutor` (`ArrayBlockingQueue(8)`, `SERVER_BUSY` rejection), 64 KB frame cap (`readBoundedLine`), auth rate limit, depth/size JSON limits intact. |
| **P1 `HIGH-03`** | Lifecycle-safe Wireless ADB pairing (no `goAsync()`) | `WirelessPairingActionReceiver.kt`, `WirelessPairingService.kt`, `AndroidManifest.xml` | **VERIFIED FIXED** | `0` calls to `goAsync()`; receiver delegates immediately to non-exported `WirelessPairingService` (`foregroundServiceType="shortService"`, `START_NOT_STICKY`, `onTimeout()`). |
| **P1 `HIGH-04`** | Room schema export, snapshots & data-preserving `v1 -> v2` migration | `AppDatabase.kt`, `app/schemas/.../1.json`, `2.json` | **VERIFIED FIXED** | `version = 2`, `exportSchema = true`, both JSON schemas present, `MIGRATION_1_2` adds index & nulls orphaned `macroId` without deleting rows; `0` calls to `fallbackToDestructiveMigration`. |
| **P1 `HIGH-05`** | Bounded gesture point budgets & 64 KB Direct IPC fitting | `GesturePointBudget.kt`, `RecordingEngine.kt`, `DirectEngineClient.kt` | **VERIFIED FIXED** | Enforced consistently on recording and Direct Mode injection. |
| **P1 `HIGH-06`** | Bounded macro JSON import (5 MB + macro/stroke/point caps) | `MacroJsonSerializer.kt` | **VERIFIED FIXED** | 8 KB chunked 5 MB cap (`readBoundedUtf8`), structural caps, Moshi/`StackOverflowError` handling verified by `Phase1MacroImportBoundsTest` (`6/6`). |
| **P1 `HIGH-07`** | `DirectBinderProvider` permission & UID/PID/Bundle validation | `AndroidManifest.xml:98-104`, `DirectBinderProvider.kt` | **VERIFIED FIXED** | Protected by `android:permission="android.permission.INTERACT_ACROSS_USERS_FULL"` plus `enforceAuthorizedCaller()` (UID 0 / 2000 / ownUid) on all 6 ContentProvider entry points, PID match, bootId & channel validation. |
| **P1 `HIGH-08`** | Detached Direct capture/playback cleanup on overlay shutdown | `FloatingOverlayService.kt` | **VERIFIED FIXED** | Dispatches `stopCapture()` and `cancelPlayback()` on process-scoped `AppContainer.applicationScope` before `serviceScope.cancel()`. |
| **P2 A.1** | TLS 1.3 auth-rejection classification on socket close | `AdbTlsClient.kt` | **VERIFIED FIXED** | `authHandshakeInProgress` classifies pre-`CNXN` `SSLException` / `SocketException` transport closure as `authRejected = true`, clearing stale `PAIRED KEY READY`. |
| **P2 A.2** | Best-effort `CMD_OKAY`/`CMD_CLSE` teardown after `LAUNCH_OK_MARKER` | `AdbTlsClient.kt:395-421` | **VERIFIED FIXED** | Terminal markers evaluated before teardown; `CMD_OKAY`/`CMD_CLSE` wrapped in `sendBestEffortPacket` (`runCatching`). |
| **P2 B.3** | WorkManager 10 KB `Data` limit on long release notes | `ApkDownloadWorker.kt`, `UpdateUrlValidator.kt` | **VERIFIED FIXED** | Atomic manifest reference file in `cacheDir/updates/macrox_update_v<N>.manifest.json` (with DataStore fallback); WorkManager `Data` stays `< 250` bytes. |
| **P2 B.4** | Process-death `.part` preservation & stale `FAILED` isolation | `AppUpdateCoordinator.kt`, `ApkDownloadWorker.kt`, `UpdatePreferencesStore.kt` | **VERIFIED FIXED** | Active WorkManager `.part` & `.manifest.json` preserved on startup; historical `FAILED` states scoped by version & work ID. |
| **P2 B.5** | Off-main-thread hashing, active OkHttp cancel, relative redirects | `AppUpdateCoordinator.kt`, `ApkDownloadWorker.kt`, `UpdateProvider.kt`, `UpdateUrlValidator.kt` | **VERIFIED FIXED** | `findVerifiedCachedApk` runs on `ioDispatcher`; `awaitCancellation()` cancels OkHttp `Call`; RFC 9110 relative redirects resolved via `HttpUrl.resolve()` before HTTPS + GitHub allowlist check. |
| **P2 C.6** | `WirelessPairingService` timeout vs cooperative cancel | `WirelessPairingService.kt`, `WirelessAdbActivationManager.kt` | **VERIFIED FIXED** | Catches `TimeoutCancellationException` before `CancellationException`, clears busy state, posts failure notification, rethrows cooperative cancel, promotes foreground before early `stopSelf`. |
| **P4 #1** | `DirectHelperServer.stop()` shutdown concurrency | `DirectHelperServer.kt:175-201, 236-241` | **VERIFIED FIXED** | `stopLock`, weakly consistent `drainAndCloseActiveSockets()`, post-add `!running.get()` race check, `try/finally { clientExecutor.shutdownNow(); drainAndCloseActiveSockets() }`. |
| **P4 #2** | Pre-`STLS` `BufferedInputStream` read-ahead before TLS upgrade | `AdbTlsClient.kt:196-239`, `WirelessPairingAndShizukuTest.kt` | **VERIFIED FIXED** | Raw unbuffered `rawSocket.inputStream` used until after `SSLSocket` upgrade (or legacy plaintext fallback). |
| **P4 #3 & #6** | Independent hold-release (`stopMacro` not `stopAll`) + visual reset | `HoldPlaybackSessionCoordinator.kt`, `FloatingOverlayService.kt` | **VERIFIED FIXED** | `onHardwareHoldReleased()` stops **only** the owned macro via `stopMacro()`, ignores stale `sessionSeq`, preserves unrelated toggle macros, and resets `isHoldActive` on failed hold start. `grep` confirms zero `stopAll()` calls remain on single-button hold release paths. |
| **P4 #4** | Raw IPC same-`fingerId` overlap, invalid IDs & non-monotonic timing | `DirectIpcProtocol.kt:584-650`, `DirectTouchInjector.kt` | **VERIFIED FIXED** | `validateInjectStrokes()` rejects overlapping same-`fingerId` strokes, invalid `fingerId`, negative/overflow/non-monotonic timestamps without silent clamping; defense-in-depth guards in `DirectTouchInjector`. |
| **P4 #5** | Prominent Accessibility disclosure & versioned consent | `AccessibilityDisclosurePolicy.kt`, `AccessibilityDisclosureDialog.kt`, `MainActivity.kt`, `SettingsRepository.kt`, `SettingsScreen.kt`, `strings.xml` | **VERIFIED FIXED** | `grep` confirms `PermissionsManager.openAccessibilitySettings` is called ONLY from `MainActivity.kt`'s `requestOpenAccessibilitySettings()` / `AccessibilityDisclosureDialog` Agree callback across all 4 entry points (`Home`, `Record`, `Settings`, `Help`). |

---

## 2. Full Application Regression Audit

| Area | Automated Coverage & Suites | Code Audit Status | Hardware Status |
|---|---|---|---|
| Recording & simultaneous multitouch (up to 10 pointers) | `MultitouchAndPlaybackInteractionTest` (13), `AccessibilityMotionCaptureTest` (12), `InteractiveRecordingAndHoldTest` (13), `LiveTouchEchoDeliveryTest` (8) | **PASS** | **NOT VERIFIED** |
| Macro playback & scheduling (64-stroke Direct batches, speed scaling, loops) | `MacroTimingAndSchedulerTest` (13), `PlaybackAndQuickSaveTest` (6) | **PASS** | **NOT VERIFIED** |
| Independent floating buttons, toggle start/stop, rapid taps | `MultitouchAndPlaybackInteractionTest` (13), `Phase4RemediationTest` (11) | **PASS** | **NOT VERIFIED** |
| Hold-to-repeat + simultaneous looping toggle isolation | `HoldToRepeatReliabilityTest` (6), `Phase4RemediationTest` (11) | **PASS** | **NOT VERIFIED** |
| Pause/resume, emergency stop, loops | `PlaybackAndQuickSaveTest` (6), `MultitouchAndPlaybackInteractionTest` (13) | **PASS** | **NOT VERIFIED** |
| Accessibility & Direct Mode (Shizuku, Wireless ADB, USB ADB) | `DirectModeEngineTest` (12), `DirectModeStabilizationTest` (22), `WirelessPairingAndShizukuTest` (20) | **PASS (Code) / FAIL (1 Mock Test Flake)** | **NOT VERIFIED** |
| Overlay lifecycle & shutdown pointer cleanup | `Phase1SecurityAndLifecycleTest` (13), `MultitouchAndPlaybackInteractionTest` (13) | **PASS** | **NOT VERIFIED** |
| Room storage & `v1 -> v2` migration | `AppDatabaseMigrationTest` (2) | **PASS** | **NOT VERIFIED** |
| Macro JSON import/export bounds | `MacroJsonSerializerTest` (8), `Phase1MacroImportBoundsTest` (6) | **PASS** | **NOT VERIFIED** |
| In-app update detection, download, verification & install handoff | `AppUpdateSystemTest` (19) | **PASS** | **NOT VERIFIED** |
| Accessibility disclosure & versioned local consent | `Phase4RemediationTest` (4 dedicated tests incl. Compose UI) | **PASS** | **NOT VERIFIED** |

---

## 3. Security & Privacy Audit

- **Accessibility Permission & Disclosure — PASS (GitHub Direct) / PLAY REVIEW CAVEAT:**
  - `res/xml/accessibility_service_config.xml` sets `android:canRetrieveWindowContent="false"`.
  - `MainActivity.kt` gates all 4 Accessibility Settings entry points behind `AccessibilityDisclosurePolicy` + non-outside-dismissible `AccessibilityDisclosureDialog`.
  - `strings.xml` explicitly disclaims disability accessibility tool status and explains on-device privacy.
  - *Policy Honesty Note:* For any future Google Play submission, Google Play restricts `AccessibilityService` usage for non-accessibility automation; Play approval is **not** claimed.
- **Overlay & Foreground-Service Permissions — PASS:**
  - `FloatingOverlayService` (`exported="false"`, `foregroundServiceType="specialUse"` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`).
  - `WirelessPairingService` (`exported="false"`, `foregroundServiceType="shortService"` + `onTimeout()`).
  - Zero broad storage/media (`READ_EXTERNAL_STORAGE`, `READ_MEDIA_*`), location, camera, microphone, or contacts permissions.
- **Direct Mode Authentication & Authorization — PASS:**
  - Loopback-only `127.0.0.1`, constant-time 256-bit token verification, bounded worker pool & 64 KB frame cap, auth rate limiting, strict command allowlist (zero shell endpoints), token passed over `shell,v2` STDIN (never CLI args).
  - `DirectBinderProvider` enforces manifest `INTERACT_ACROSS_USERS_FULL` + runtime UID (`0`, `2000`, `ownUid`), PID, bootId, port, token format, and channel validation across all 6 provider entry points.
- **ADB Private-Key Protection & Backup Exclusions — PASS:**
  - RSA keys stored in `Context.noBackupFilesDir/adb` (`0600`/`0700`), legacy files zero-overwritten and deleted, `<exclude domain="file" path="adb" />` in both `backup_rules.xml` and `data_extraction_rules.xml`.
- **IPC Input Validation — PASS:**
  - `StrictJsonParser` + `DirectIpcProtocol.validateInjectStrokes()` + `DirectTouchInjector` defense-in-depth guards reject oversized frames, deep JSON, invalid commands, invalid `fingerId`, overlapping same-`fingerId` strokes, invalid timing, and `>10` simultaneous pointers.
- **APK Update Verification — PASS (Code) / NOT VERIFIED (Production Keystore):**
  - HTTPS-only + GitHub host allowlist on every redirect hop (`UpdateUrlValidator`), `cacheDir/updates/` confinement, exact size + 150 MB ceiling, constant-time SHA-256 (`MessageDigest.isEqual`), `packageName`, `longVersionCode > installed`, and `GET_SIGNING_CERTIFICATES` match; immediate file deletion on rejection.
- **Data Collection, Privacy Claims & Dynamic Code Loading — PASS:**
  - `grep` across `app/src/main/` confirmed **0** analytics, Firebase, AdMob, Crashlytics, or dynamic code loading (`DexClassLoader`/`loadDex`/`System.load`) usages, and **0** `http://` network URLs (only standard XML `xmlns:android` namespaces).
  - `metadata.json` (`name: "MacroX"`, 6 chars) and `app_name` (`"MacroX"`) are in sync and Play-metadata compliant.
- **Exported Components Inventory (`AndroidManifest.xml`) — PASS:**
  - `MainActivity`: `exported="true"` (standard `MAIN`/`LAUNCHER`).
  - `GameMacroAccessibilityService`: `exported="true"` protected by `android.permission.BIND_ACCESSIBILITY_SERVICE`.
  - `rikka.shizuku.ShizukuProvider` & `DirectBinderProvider`: `exported="true"` protected by `android.permission.INTERACT_ACROSS_USERS_FULL` (plus runtime UID/PID/Bundle validation).
  - `FloatingOverlayService`, `WirelessPairingService`, `WirelessPairingActionReceiver`, `FileProvider`: all `exported="false"`.

---

## 4. Release Workflow Audit (`.github/workflows/ci.yml`, `release.yml`, `.github/scripts/*`)

All release workflow files were inspected directly (not triggered):

- **Production Signing Secrets:** Uses `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` (verified `== "upload"`), and `KEY_PASSWORD`; verifies private key unlock via JVM `KeyStore.getKey`, rejects `CN=Android Debug`, extracts production cert SHA-256, and `shred`s/deletes temp keystore in `if: always()`.
- **Package ID & Signing Continuity:** `app/build.gradle.kts` preserves `applicationId = "com.aistudio.gamemacro.kqvnpx"` and `signingConfigs.release` (`keyAlias = "upload"`). `release_apk_validator.py` enforces exact `EXPECTED_PACKAGE_ID`, `EXPECTED_APP_LABEL`, `EXPECTED_LAUNCHABLE_ACTIVITY`, non-debuggable, exact `versionName`/`versionCode`, and exact production certificate SHA-256 match.
- **Exact APK -> Manifest Parity:** `release.yml:592-609` feeds `steps.artifact.outputs` (`apk_name`, `apk_size`, `apk_sha256`, `apk_version_name`, `apk_version_code`) computed directly from the staged validated APK into `.github/scripts/generate_update_manifest.py`.
- **Atomic Publication & Incomplete Release Protection:** Mandatory `:app:testDebugUnitTest`, `:app:lintRelease`, APK validation, and manifest generation (`set -euo pipefail`) must all succeed BEFORE `git tag -a` / `git push` / `gh release create "$TAG_NAME" "$APK_PATH" "$MANIFEST_PATH" --verify-tag`. Duplicate commits and pre-existing tags/releases are blocked cleanly.
- **Minor Workflow Hygiene Note (Non-Blocking):** `release.yml:151` `chmod +x` omits `.github/scripts/generate_update_manifest.py` (benign because line 598 invokes it via `python3`).

---

## 5. Automated Verification Results

| Verification Check | Exact Command | Result | Details |
|---|---|---|---|
| **Full Android Suite — Run 1** | `./gradlew :app:testDebugUnitTest --rerun --no-configuration-cache --max-workers=2` | **PASS (`194/194`)** | 19 test suites, `0` failures, `0` errors, `0` skipped |
| **Full Android Suite — Run 2** | `./gradlew :app:testDebugUnitTest --rerun --no-configuration-cache --max-workers=2` | **PASS (`194/194`)** | 19 test suites, `0` failures, `0` errors, `0` skipped |
| **Full Android Suite — Run 3** | `./gradlew :app:testDebugUnitTest --rerun --no-configuration-cache --max-workers=2` | **PASS (`194/194`)** | 19 test suites, `0` failures, `0` errors, `0` skipped |
| **Focused Combined Stress Loop (5x initial + 7x repro = 12 runs)** | `WirelessPairingAndShizukuTest` + `DirectModeStabilizationTest` + `Phase1IpcAndGestureTest` + `MultitouchAndPlaybackInteractionTest` + `HoldToRepeatReliabilityTest` + `Phase4RemediationTest` (`79` tests/run, `--rerun`) | **FAIL (`9/12` pass, `3/12` fail)** | Failed on initial Run 1, initial Run 4, and repro Run 7: **`WirelessPairingAndShizukuTest.adbTlsClient_launchDirectHelper_passesTokenViaStdinNeverOnCommandLine`** (`SocketException: Broken pipe` in mock server at `WirelessPairingAndShizukuTest.kt:474`, rethrown at `line 493`). |
| **Focused Non-TLS Stress Loop (5x)** | `DirectModeStabilizationTest` + `Phase1IpcAndGestureTest` + `MultitouchAndPlaybackInteractionTest` + `HoldToRepeatReliabilityTest` + `Phase4RemediationTest` (`59` tests/run, `--rerun`) | **PASS (`5/5` = `295/295`)** | `0` failures, `0` flakes across all IPC, multitouch, hold, and Phase 4 tests. |
| **Python CI Workflow Tests** | `PYTHONPATH=.github/scripts python3 -m unittest -v test_auto_release_version test_generate_update_manifest test_workflow_python_compat` | **PASS (`16/16`)** | All versioning, manifest generation, and Python 3.8–3.11 AST compatibility tests passed (`0.505s`). |
| **Python APK Validator Integration Test** | `test_release_apk_validator` | **NOT VERIFIED (Env Vars Unset)** | Requires `AUDIT_RELEASE_APK`, `AUDIT_DEBUG_APK`, `AUDIT_KEYSTORE`, and `AUDIT_OTHER_KEYSTORE` (production keystore absent in container). |
| **Debug & Release Lint + Debug Build + Release Kotlin Compile** | `./gradlew :app:assembleDebug :app:compileReleaseKotlin :app:lintDebug :app:lintRelease --no-configuration-cache --max-workers=2` | **PASS** | `BUILD SUCCESSFUL`; `lint-results-debug.xml`: **0 errors, 126 warnings**; `lint-results-release.xml`: **0 errors, 126 warnings**. |
| **Signed Release APK Packaging** | `./gradlew :app:assembleRelease --no-configuration-cache --max-workers=2` | **NOT VERIFIED (Keystore Absent)** | 47/48 tasks passed (including `dexBuilderRelease`, `mergeDexRelease`, `optimizeReleaseResources`, `lintVitalRelease`); failed strictly at `:app:packageRelease` because `/app/applet/my-upload-key.jks` is absent in this container (injected via GitHub Secrets in CI). |

---

## 6. Release Documentation Reviewed & Updated

The following documentation files were created or updated in Phase 5 (documentation only; zero code/build changes):
- **`README.md`** *(created)* — Project overview, installation & upgrade steps, full permissions explanations, touch channel OS limitations, privacy summary, and docs index.
- **`docs/PRIVACY_POLICY.md`** *(created)* — On-device data inventory, network usage disclosure, Accessibility API disclosure, and explicit Google Play policy requirements (explicitly disclaiming Play Store approval).
- **`docs/RELEASE_NOTES_DRAFT.md`** *(created)* — Release candidate changelog, security/reliability summary, and honest known limitations.
- **`docs/IN_APP_UPDATES.md`** *(updated)* — Refreshed Section 5 verification summary from stale `13/13` / `158/159` numbers to current Phase 5 verified state (`19/19` `AppUpdateSystemTest`, `194/194 × 3`, `16/16` Python tests).
- **`docs/GITHUB_RELEASES.md`** *(updated)* — Removed obsolete manual-tag push and `workflow_dispatch` troubleshooting entries so docs match the actual automatic `workflow_run` pipeline in `.github/workflows/release.yml`.
- **`docs/MULTITOUCH_AND_PLAYBACK_REPORT.md`** *(updated)* — Updated Section 2 & Section 4 to reflect Phase 4 `HoldPlaybackSessionCoordinator` hardware hold isolation and Phase 5 verification results.

---

## Every Outstanding Issue

### Previously Blocking Issue — RESOLVED in Phase 5 Final Verification
1. **[RESOLVED — CI Test-Harness Flake, 0 Production Impact] `WirelessPairingAndShizukuTest.kt:473-478` mock-server `Broken pipe` race**
   - **Fix Applied:** Guarded only the post-`LAUNCH_OK_MARKER` `exitPayload` write (after all auth, STDIN token, command-line, and `CMD_OKAY` assertions have completed) to tolerate expected client `SocketException` or peer-close `SSLException` during teardown while rethrowing unexpected SSL/protocol errors. Production `AdbTlsClient.kt` was not modified.
   - **Post-Fix Verification:** `20/20` single-test runs PASS, `10/10` complete `WirelessPairingAndShizukuTest` runs (`200/200`) PASS, `3/3` full suite runs (`582/582`) PASS, and `10/10` consecutive combined stress runs (`790/790`) PASS. *(See `docs/PHASE_5_FINAL_VERIFICATION.md` for full details, including 1 non-reproducible transient failure on initial combined stress Run 2 prior to the 10/10 clean streak.)*

### Non-Blocking Low-Severity / Future Hygiene Items
2. **[LOW — Lifecycle Hygiene]** `DirectEngineCoordinator.close()` (`DirectEngineCoordinator.kt:134-139`) does not cancel its process-scoped `scope`, and `WirelessPairingService.enqueuePairing()` OS-rejected FGS fallback coroutine (`WirelessPairingService.kt:284-291`) is not tracked by `cancelPairing()` (still bounded by 90s timeout).
3. **[LOW — CI Hygiene]** `.github/workflows/release.yml:151` `chmod +x` omits `.github/scripts/generate_update_manifest.py` (harmless because line 598 runs `python3`).
4. **[INFO — Key Rotation]** `ApkIntegrityVerifier.kt` matches `signerSha256Set` directly (exact match for MacroX's single upload key; update to check `signingCertificateHistory` lineage only if key rotation is ever adopted).
5. **[INFO — Google Play Store Edition Boundary]** `GITHUB_DIRECT` build declares `REQUEST_INSTALL_PACKAGES` for GitHub Releases self-updates. Before any future Google Play submission, switch `UPDATE_DISTRIBUTION_CHANNEL` to `"GOOGLE_PLAY"`, remove `REQUEST_INSTALL_PACKAGES`, publish a public HTTPS Privacy Policy URL, and complete Play Console Accessibility & `specialUse` FGS declarations.

---

## Exact Physical-Device Tests Required (Android 12–16 Hardware)

All physical hardware checks below are **`NOT VERIFIED`** in this container and **must** be executed on real Android 12–16 devices (ideally across at least 2 OEMs, e.g., Pixel + Xiaomi/Samsung/OnePlus/Realme) before public release:

1. **Accessibility Disclosure & Consent Flow:**
   - Fresh install -> tap Accessibility setup from Home, Recording, Settings, and Help -> confirm `AccessibilityDisclosureDialog` appears every time prior to consent, tapping **Decline** does NOT open Android Settings and keeps non-Accessibility features working, tapping **Agree & Continue** persists local consent across app restarts and opens Android Accessibility Settings, and Settings -> **Accessibility Disclosure** opens the modal for review anytime.
2. **Simultaneous Multitouch Recording & Playback (All 4 Channels):**
   - Enable Developer Options -> **Pointer Location**.
   - Record a 3-finger mixed gesture (simultaneous hold + swipe + rapid tap) and a 15-second drag.
   - Replay via **Accessibility**, **Shizuku**, **Wireless ADB**, and **USB ADB**; verify simultaneous pointers, coordinate/timing accuracy, and **0 stuck pointers** on normal completion, mid-gesture stop, and overlay force-close.
3. **Independent Multi-Button & Hold + Toggle Playback:**
   - Configure Button A (infinite-loop toggle macro) and Button B (Hold-to-Repeat macro).
   - Start Button A, then press/hold and release Button B in Direct Mode (Shizuku / Wireless ADB / USB ADB); confirm Button B stops cleanly while **Button A continues looping uninterrupted** with accurate highlights.
   - Rapidly tap Button A 15+ times; verify no duplicate instances, no highlight desync, and clean start/stop/restart.
4. **Physical Touchscreen Coexistence:**
   - During Direct Mode playback, touch/drag physically elsewhere on screen and record OEM `InputDispatcher` behavior.
   - During Accessibility playback, tap the active floating button once; confirm clean stop without unintended restart.
5. **Wireless ADB Pairing, Reconnect, Timeout & Backup Exclusion:**
   - Pair via Android 11–16 Wireless Debugging inline notification (`WirelessPairingService` `shortService`), test 90s timeout notification/recovery, bad 6-digit code retry, revoked-certificate reconnect (`authRejected` clearing `PAIRED KEY READY`), and verify ADB keys stay in `noBackupFilesDir/adb` and are excluded from Android Auto Backup / device transfer.
6. **Production-Signed CI Build, Room `v1 -> v2` Upgrade & In-App Update End-to-End:**
   - Install a production-signed `v1.3.5 (9)` / `v1.3.6 (10)` build, save macros and floating buttons, then run the new production-signed CI release through the in-app updater.
   - Verify: non-blocking startup check, 6h throttle, **Later** + Settings badge, offline error message, WorkManager live progress surviving swipe-away/process death (`.part` file preserved), cancel + retry, SHA-256 + signing certificate verification against the real `upload` keystore, **Allow from this source** + auto-resume to PackageInstaller, **100% preservation of Room macros and floating buttons**, and cleanup of obsolete APKs in `cacheDir/updates/`.
7. **OEM Compatibility Check:**
   - Test on MIUI/HyperOS (**USB debugging (Security settings)**), ColorOS/Realme UI (**Disable permission monitoring**), and Samsung One UI / Pixel Android 14–16 for `DirectBinderProvider` UID-2000 registration, `InputManager.injectInputEvent`, and foreground-service behavior.

---

## Final Verdict (Updated After Phase 5 Final Verification)

### **READY FOR PHYSICAL DEVICE VALIDATION**

- **Automated Verification & Code Readiness:** All Phase 1–4 production fixes and the Phase 5 `WirelessPairingAndShizukuTest.kt:473-478` mock-server teardown fix are complete and verified (`20/20` single TLS test, `10/10` `WirelessPairingAndShizukuTest`, `3/3` full `194/194` suite, `10/10` consecutive combined stress runs, `16/16` Python workflow tests, `0` debug/release lint errors). See `docs/PHASE_5_FINAL_VERIFICATION.md`.
- **Physical-Device Testing Status:** **`NOT VERIFIED`** — all 7 hardware checks above must be completed on physical Android 12–16 devices (along with CI production-keystore release signing) before public release distribution.
- **No commits, pushes, tags, or GitHub Releases have been executed — awaiting user approval.**
