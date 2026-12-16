# MacroX — Phase 2 Production Defect Remediation Report

- **Repository:** `Madesh1205/MacroX`
- **Application ID:** `com.aistudio.gamemacro.kqvnpx` (preserved unchanged)
- **Namespace:** `com.example` (preserved unchanged)
- **Date:** 2026-12-14
- **Scope:** Full remediation and regression testing of all 6 confirmed Phase 2 production defects identified in `docs/FINAL_ACCEPTANCE_REPORT.md`, preserving Direct Mode, Shizuku, USB ADB, Wireless ADB, signing config, `.github/workflows/release.yml`, Room macros, and DataStore settings.

---

## Summary of Remediated Defects

| ID | Area | Defect Fixed | Status | Regression Tests |
| --- | --- | --- | --- | --- |
| **A.1** | ADB TLS Client | TLS 1.3 auth-rejection classification on socket close (`Broken pipe` / `Connection reset`) during handshake/auth | **PASS** | `WirelessPairingAndShizukuTest` (`20/20`, repeated `10/10` runs = `200/200`) |
| **A.2** | ADB TLS Client | Best-effort `CMD_OKAY` / `CMD_CLSE` teardown after `LAUNCH_OK_MARKER` could turn a succeeded launch into a failure | **PASS** | `WirelessPairingAndShizukuTest.adbTlsClient_immediateServerCloseAfterLaunchOkMarkerStillReturnsLaunched` |
| **B.3** | In-App Update System | WorkManager 10,240-byte `Data` limit crash risk on long release notes | **PASS** | `AppUpdateSystemTest.scenario14_largeReleaseNotesManifestStaysUnderWorkManagerDataLimitAndSupportsFallback` |
| **B.4** | In-App Update System | Process-death `.part` deletion race + stale `FAILED` `WorkInfo` replay across restarts / newer versions | **PASS** | `AppUpdateSystemTest.scenario15_...` & `scenario16_...` |
| **B.5** | In-App Update System | Main-thread APK hashing/inspection, active OkHttp cancellation on worker cancel, and relative HTTP redirect resolution | **PASS** | `AppUpdateSystemTest.scenario17_...`, `scenario18_...`, `scenario19_...` |
| **C.6** | Wireless Pairing Service | `HIGH-03` `TimeoutCancellationException` swallowed by generic `CancellationException`, missing cleanup & stale busy state | **PASS** | `Phase1SecurityAndLifecycleTest` (3 new `HIGH-03` tests, `13/13` suite PASS) |

---

## Detailed Root-Cause & Remediation Breakdown

### A. ADB TLS Client (2 Defects)

#### A.1 — TLS 1.3 Auth-Rejection Classification (`AdbTlsClient.kt`)
- **Root Cause:** Under TLS 1.3, `SSLSocket.startHandshake()` can flush the client's `Certificate` / `CertificateVerify` / `Finished` messages and return before the peer (`adbd`) rejects the certificate and resets the TCP socket. When the socket closed mid-handshake or while awaiting the post-TLS `CMD_CNXN` reply, Java/BoringSSL could surface `SocketException: Broken pipe` or `Connection reset` rather than an `SSLHandshakeException` alert. Because `AdbTlsClient` fell through to the generic `Throwable` catch block, it returned `authRejected = false`, leaving MacroX stuck showing stale `PAIRED KEY READY` state.
- **Fix Implemented (`app/src/main/java/com/example/direct/adb/AdbTlsClient.kt`):**
  - Tracked `authHandshakeInProgress` across `CMD_STLS`, TLS 1.3 handshake, `CMD_AUTH`, and `CMD_CNXN` until `CMD_CNXN` succeeds.
  - Added explicit `SocketException` handling and `isTransportClosureDuringAuth(...)` classification so transport resets/closures (`Broken pipe`, `Connection reset`, `Socket closed`, etc.) occurring during the authentication handshake are accurately classified as `authRejected = true` with a user-actionable re-pair message.
  - Transport failures after `CMD_CNXN` succeeds continue to report `authRejected = false` so ordinary post-auth shell errors never wipe valid pairing keys.
- **Verification:** Added `adbTlsClient_socketCloseDuringTls13AuthHandshakeMarksAuthRejected` and ran all 20 tests in `WirelessPairingAndShizukuTest` 10 consecutive times (`10/10` PASS, `0` failures).

#### A.2 — Best-Effort Teardown After `LAUNCH_OK_MARKER` (`AdbTlsClient.kt`)
- **Root Cause:** After receiving `LAUNCH_OK_MARKER` (or a complete shell failure/exit frame), `runShellV2Command()` and `runLegacyShellCommand()` wrote `CMD_OKAY` and `CMD_CLSE` packets directly without fault isolation. If `adbd` closed the shell stream immediately after emitting `LAUNCH_OK_MARKER`, the teardown `writeAdbPacket` threw `IOException: Broken pipe`, unwinding the coroutine and falsely reporting a succeeded launch as `AdbLaunchResult.Failed`.
- **Fix Implemented (`app/src/main/java/com/example/direct/adb/AdbTlsClient.kt`):**
  - Evaluated terminal stream markers (`LAUNCH_OK_MARKER`, `LAUNCH_MISSING_APK_MARKER`, complete failure lines, and `exitCode != null`) **before** performing best-effort teardown writes.
  - Wrapped `CMD_OKAY` and `CMD_CLSE` teardown packet writes in `sendBestEffortPacket(...)` (`runCatching`), preventing post-completion socket closure from ever converting a successful helper launch into a failure.
- **Verification:** Added `adbTlsClient_immediateServerCloseAfterLaunchOkMarkerStillReturnsLaunched` simulating an immediate server close after sending `LAUNCH_OK_MARKER`.

---

### B. In-App Update System (3 Defects)

#### B.3 — WorkManager 10 KB `Data` Limit (`ApkDownloadWorker.kt`, `UpdateUrlValidator.kt`)
- **Root Cause:** `UpdateManifestParser` and `.github/scripts/generate_update_manifest.py` permit release notes up to 16,000 characters, while `ApkDownloadWorker.buildInputData()` previously embedded the full serialized manifest JSON directly into WorkManager `Data`, which throws `IllegalStateException` above 10,240 bytes (`Data.MAX_DATA_BYTES`).
- **Fix Implemented:**
  - Added confined manifest reference helpers `manifestRefFile(...)` and `isSafeManifestRefFileName(...)` in `app/src/main/java/com/example/update/UpdateUrlValidator.kt` (strictly confined inside `cacheDir/updates/macrox_update_v<N>.manifest.json`).
  - Updated `ApkDownloadWorker.buildInputData(cacheDir, manifest, installedVersionCode, expectedPackageId)` to atomically persist the full manifest JSON to `cacheDir/updates/` (`.tmp` + `renameTo`) and pass only a compact WorkManager `Data` payload (`< 250` bytes: `target_version_code`, `manifest_ref_name`, `installed_version_code`, `expected_package_id`).
  - Updated `ApkDownloadWorker.loadValidatedManifest(...)` to validate filename confinement, bound file reads (`MAX_MANIFEST_JSON_BYTES`), verify `versionCode` parity, and fall back safely to `UpdatePreferencesStore` (`macrox_update_cache` DataStore) if the OS evicted `cacheDir` before the worker ran.
- **Verification:** Added `scenario14_largeReleaseNotesManifestStaysUnderWorkManagerDataLimitAndSupportsFallback` verifying a 16,000-character release-notes manifest produces WorkManager `Data` well under 10,240 bytes, succeeds via the persisted manifest reference file, and also succeeds via DataStore fallback when the cache reference file is deleted before execution.

#### B.4 — Process-Death Download Recovery & Stale `FAILED` State Prevention (`AppUpdateCoordinator.kt`, `ApkDownloadWorker.kt`, `UpdatePreferencesStore.kt`)
- **Root Cause:**
  1. On startup, `cleanupObsoleteUpdateFiles()` unconditionally deleted all `.part` files even when a WorkManager `ApkDownloadWorker` was still `ENQUEUED` or `RUNNING` across process death, unlinking the active download file out from under the worker.
  2. `observeDownloadWork()` observed WorkManager's persisted unique-work record without scoping `FAILED` / `CANCELLED` states by `versionCode` or session/pending work ID, allowing historical failures from older releases or prior sessions to replay on fresh startups.
- **Fix Implemented:**
  - Added `versionTag(versionCode)`, `extractVersionCode(WorkInfo)`, `KEY_PROGRESS_VERSION_CODE`, and `KEY_OUT_VERSION_CODE` on both success and failure outputs in `ApkDownloadWorker.kt`.
  - Added `pendingDownloadWorkId` and `lastAcknowledgedTerminalWorkId` persistence to `UpdatePreferencesStore.kt`.
  - Updated `AppUpdateCoordinator.cleanupObsoleteUpdateFiles()` to inspect active WorkManager unique-work jobs (`ENQUEUED` / `RUNNING` / `BLOCKED`) first: active download `.part` and `.manifest.json` files for the active version are preserved, while orphaned/interrupted `.part` files and stale APKs (`<= installedVersionCode`) are cleaned safely.
  - Updated `observeDownloadWork()` to combine `getWorkInfosForUniqueWorkFlow(...)` with `_uiState.map { it.availableUpdate }` and gate `FAILED` / `CANCELLED` transitions by matching `manifest.versionCode`, `inSessionWorkId`, `pendingDownloadWorkId`, and `lastAcknowledgedTerminalWorkId` so historical failures never replay across restarts or newer releases while retries work cleanly.
- **Verification:** Added `scenario15_processDeathPreservesActivePartFileAndCleansInterruptedOrStaleFiles` and `scenario16_staleFailedWorkInfoDoesNotReplayAcrossRestartsAndAllowsSafeRetry`.

#### B.5 — Off-Main-Thread Verification, Active OkHttp Cancellation & Relative Redirects (`AppUpdateCoordinator.kt`, `ApkDownloadWorker.kt`, `UpdateProvider.kt`, `UpdateUrlValidator.kt`)
- **Root Cause:**
  1. `AppUpdateCoordinator.startDownload()` previously invoked `findVerifiedCachedApk(manifest)` synchronously before launching a coroutine, running full-file SHA-256 hashing and `PackageManager.getPackageArchiveInfo()` on the Main thread.
  2. `ApkDownloadWorker` and `OkHttpUpdateHttpClient` did not actively cancel blocking in-flight OkHttp calls when the coroutine / WorkManager job cancelled, causing cancellation to stall up to the 30-second socket read timeout.
  3. Redirect handling assumed absolute `Location` URLs rather than resolving relative RFC 9110 redirect headers before applying HTTPS + GitHub host allowlist validation.
- **Fix Implemented:**
  - Moved `findVerifiedCachedApk(manifest)` inside `scope.launch` on `ioDispatcher` in `AppUpdateCoordinator.startDownload()`, guarded by an atomic `downloadStartInProgress` flag to prevent duplicate enqueues on rapid taps.
  - Switched `OkHttpUpdateHttpClient` request execution to async cancellable `executeCallCancellable(...)` (`suspendCancellableCoroutine` with `invokeOnCancellation { call.cancel() }`), added `cancelAction` to `UpdateHttpClient.StreamResponse`, and wrapped blocking stream reads in both `ApkDownloadWorker.doWork()` and `OkHttpUpdateHttpClient.getText()` with a structured `coroutineScope` + `awaitCancellation()` watcher on `Dispatchers.Default` (`CoroutineStart.UNDISPATCHED`) so coroutine/WorkManager cancellation immediately invokes `call.cancel()` + `response.close()`, unblocking `InputStream.read()` without delay.
  - Added `UpdateUrlValidator.resolveAndValidateRedirectUrl(baseUrl, location)` using OkHttp's `HttpUrl.resolve(location)` followed by strict `isAllowedGitHubHttpsUrl(...)` validation, and wired it into `OkHttpUpdateHttpClient.executeWithValidatedRedirects(...)`.
- **Verification:** Added `scenario17_startDownloadOffloadsApkHashingAndArchiveInspectionOffMainThread`, `scenario18_workerCancellationActivelyCancelsInFlightHttpStream`, and `scenario19_relativeRedirectsResolvedAndValidatedAgainstHttpsGitHubAllowlist`.

---

### C. Wireless Pairing Service (1 Defect)

#### C.6 — `HIGH-03` Timeout Handling, Cleanup & Cooperative Cancellation (`WirelessPairingService.kt`, `WirelessAdbActivationManager.kt`)
- **Root Cause:** `WirelessPairingService` caught generic `CancellationException` before `Throwable`, silently swallowing `TimeoutCancellationException` thrown by `withTimeout(PAIRING_TIMEOUT_MS)`. As a result, a 90-second pairing timeout never updated `WirelessAdbDiscoveryManager` to `FAILED`, never posted a retryable failure notification, and left stale busy state (`isBusy = true`) and a dangling foreground notification. In addition, the `enqueuePairing()` fallback swallowed timeouts, and early `stopSelf()` ran before `promoteToForeground()`.
- **Fix Implemented:**
  - Added `WirelessAdbActivationManager.resetStalePairingState(...)` and explicit `catch (tce: TimeoutCancellationException)` / `catch (ce: CancellationException)` handling in `pairAndActivate(...)` and `reconnectAndActivate(...)` so timeouts transition to `FAILED` and cancellations clear busy state and always rethrow `CancellationException`.
  - Refactored `WirelessPairingService` around `executeBoundedPairing(...)`, catching `TimeoutCancellationException` **before** `CancellationException`:
    - On `TimeoutCancellationException`: transitions pairing state to `FAILED` (clearing busy state) and updates the pairing notification to a retryable failure state.
    - On external `CancellationException`: cleans up stale busy pairing state and **rethrows** `CancellationException` (never swallowing cooperative cancellation).
    - On `Throwable`: transitions pairing state to `FAILED` and updates the pairing notification.
    - Always cancels the foreground notification / stops the service cleanly in `finally`, `onTimeout(...)`, and `onDestroy()`.
  - Ensured `promoteToForeground(...)` executes before early `stopSelf(startId)` on `startForegroundService()` paths, and routed `enqueuePairing()` fallback through the exact same `executeBoundedPairing(...)` logic.
- **Verification:** Added 3 tests in `Phase1SecurityAndLifecycleTest`:
  - `wirelessPairingService_handlesTimeoutCancellationBeforeGenericCancelAndResetsBusyState`
  - `wirelessPairingService_cooperativeCancellationCleansUpBusyStateAndRethrows`
  - `wirelessPairingService_onStartCommandTimeoutStopsServiceAndClearsBusyState`

---

## Affected Files

### Production Code (8 files)
1. `app/src/main/java/com/example/direct/adb/AdbTlsClient.kt`
2. `app/src/main/java/com/example/direct/activation/WirelessAdbActivationManager.kt`
3. `app/src/main/java/com/example/direct/activation/WirelessPairingService.kt`
4. `app/src/main/java/com/example/update/UpdateUrlValidator.kt`
5. `app/src/main/java/com/example/update/UpdatePreferencesStore.kt`
6. `app/src/main/java/com/example/update/UpdateProvider.kt`
7. `app/src/main/java/com/example/update/ApkDownloadWorker.kt`
8. `app/src/main/java/com/example/update/AppUpdateCoordinator.kt`

### Automated Test Suites (3 files)
1. `app/src/test/java/com/example/WirelessPairingAndShizukuTest.kt`
2. `app/src/test/java/com/example/Phase1SecurityAndLifecycleTest.kt`
3. `app/src/test/java/com/example/AppUpdateSystemTest.kt`

### Documentation (2 files)
1. `docs/FINAL_ACCEPTANCE_REPORT.md`
2. `docs/PHASE_2_REMEDIATION_REPORT.md`

### Intentionally Unchanged
- `.github/workflows/release.yml` and `.github/scripts/*` (no confirmed defects required changes; automatic release workflow preserved intact).
- `app/build.gradle.kts` (`applicationId = com.aistudio.gamemacro.kqvnpx`, `namespace = com.example`, `signingConfigs`, and dependencies unchanged).
- Room entities, DAOs, migrations (`MIGRATION_1_2`), and schemas (`1.json`, `2.json`) unchanged.

---

## Verification Matrix & Exact Command Results

| Check | Command | Result | Evidence |
| --- | --- | --- | --- |
| Full Android Unit & Robolectric Tests | `./gradlew :app:testDebugUnitTest --rerun --no-configuration-cache` | **PASS** | **170 / 170 tests passed** (`0` failures, `0` errors, `0` skipped) across all 17 test suites (`AppUpdateSystemTest`: `19/19`, `Phase1SecurityAndLifecycleTest`: `13/13`, `WirelessPairingAndShizukuTest`: `20/20`, `AppDatabaseMigrationTest`: `2/2`, etc.). Zero Kotlin compiler warnings on `:app:compileDebugKotlin` and `:app:compileDebugUnitTestKotlin`. |
| Repeated mTLS / ADB TLS Stability Loop | `for i in $(seq 1 10); do ./gradlew :app:testDebugUnitTest --tests "com.example.WirelessPairingAndShizukuTest.*" --rerun --no-configuration-cache -q; done` | **PASS** | **10 / 10 runs passed** (`200 / 200` repeated test executions, `0` failures). |
| Python CI / Release Script Tests | `PYTHONPATH=.github/scripts python3 -m unittest -v test_auto_release_version test_generate_update_manifest test_workflow_python_compat` | **PASS** | **16 / 16 tests passed** (`0.434s`), including Python 3.8–3.11 AST compatibility across all `.github/scripts/*.py` and `.github/workflows/*.yml`. |
| Android Lint (Debug & Release) + Debug APK | `./gradlew :app:lintDebug :app:lintRelease :app:assembleDebug :app:compileReleaseKotlin --no-configuration-cache` | **PASS** | `lint-results-debug.xml`: **0 errors** (`126` pre-existing warnings); `lint-results-release.xml`: **0 errors** (`126` pre-existing warnings); **0 lint warnings/errors in any of the 8 Phase 2 modified files**; `:app:assembleDebug` and `:app:compileReleaseKotlin` succeeded. |
| Release Compile / Dex / LintVital / Packaging | `./gradlew :app:assembleRelease --no-configuration-cache` | **PARTIAL / NOT VERIFIED (Signing)** | `:app:compileReleaseKotlin`, `:app:dexBuilderRelease`, `:app:optimizeReleaseResources`, `:app:mergeDexRelease`, `:app:compileReleaseArtProfile`, and `:app:lintVitalRelease` all **PASSED**. `:app:packageRelease` stopped solely because production upload keystore `/app/applet/my-upload-key.jks` is not present in this local container (stored in GitHub Actions Secrets). |
| Physical Android 12–16 Hardware Validation | *(Requires physical device + production-signed APK)* | **NOT VERIFIED** | No physical Android device, emulator, or ADB bridge exists in this container. |

---

## Remaining Unverified Items & Manual Validation Steps

1. **Production-Keystore Signed Release Packaging (CI / Local Upload Key):**
   - Because `my-upload-key.jks` and signing secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_PASSWORD`) are stored securely outside this container, `:app:packageRelease` and `test_release_apk_validator.py` with the real upload key must be verified when the release pipeline runs (or locally with the production keystore).
2. **Physical Android 12–16 Device Validation Checklist:**
   - Install a production-signed older MacroX build (e.g., `v1.3.6`) with saved Room macros, floating buttons, and an active Wireless ADB pairing key.
   - Verify non-blocking startup update check, 6-hour throttle, **Later** dismissal + persistent indicator in **Settings → About**, and offline **Check for updates** error handling.
   - Verify live APK download progress, immediate cancellation on slow/stalled mobile network, process-death survival of an active WorkManager download without deleting its `.part` file, and clean retry after toggling Wi-Fi off mid-download.
   - Verify **Allow from this source** settings flow, automatic return-to-installer handoff, in-place PackageInstaller upgrade using the production signing key, preservation of Room macros / floating buttons / `noBackupFilesDir/adb` keys, and automatic cleanup of obsolete APKs in `cacheDir/updates/`.
   - Verify Wireless ADB 90-second pairing timeout recovery notification, expired/revoked pairing certificate reset (`authRejected = true` clearing `PAIRED KEY READY`), immediate-close shell launch over TLS 1.3, Shizuku / USB ADB Direct Mode Binder handoff, and `FloatingOverlayService` shutdown.

## Remaining Low-Severity Risks / Notes

- **Key-Rotation Lineage (`ApkIntegrityVerifier.kt`):** MacroX currently uses a single non-rotated RSA-2048 upload key (`alias = upload`), which matches `installedSig.signerSha256Set == archiveSig.signerSha256Set`. If key rotation (`apksigner --lineage`) is ever adopted in the future, `ApkIntegrityVerifier` should be updated to inspect `signingInfo.signingCertificateHistory` lineage.
- **Pre-Existing Release Warning (`RecordingScreen.kt:368`):** Unrelated to Phase 2 (`Elvis operator (?:) always returns the left operand of non-nullable type 'String'`). Left untouched to keep Phase 2 changes strictly scoped.
- **CI Hygiene (`release.yml:151`):** `chmod +x` omits `.github/scripts/generate_update_manifest.py` (benign because `release.yml:598` executes it via `python3`; left untouched per instructions not to modify `release.yml` unless a confirmed defect requires it).
