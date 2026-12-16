# MacroX — In-App Automatic Update System

**Repository:** `Madesh1205/MacroX`  
**Application ID:** `com.aistudio.gamemacro.kqvnpx`  
**Current Distribution Channel:** `GITHUB_DIRECT` (GitHub Releases)

---

## 1. Architecture Overview

The in-app update system lives under `app/src/main/java/com/example/update/` and is cleanly separated from macro recording, Direct Mode, Room storage, and user preferences:

| Component | File | Responsibility |
| --- | --- | --- |
| Models & States | `UpdateModels.kt` | `UpdateDistributionChannel`, `UpdateManifest`, `UpdateCheckResult`, `UpdateDownloadState`, `UpdateUiState`, formatters |
| Security Rules | `UpdateUrlValidator.kt` | HTTPS-only + GitHub host allowlist, SHA-256 regex, safe APK filename check, `cacheDir/updates/` confinement |
| Manifest Parser | `UpdateManifestParser.kt` | Filters out drafts, prereleases, and incomplete releases; parses & cross-verifies `macrox-update-manifest.json` |
| Providers & HTTP | `UpdateProvider.kt` | `UpdateProvider` abstraction (`GitHubReleaseUpdateProvider`, `PlayStoreUpdateProvider`) + `OkHttpUpdateHttpClient` with per-hop redirect allowlisting |
| Local Cache | `UpdatePreferencesStore.kt` | Dedicated `macrox_update_cache` DataStore (last checked time, cached manifest, dismissed version, rate-limit backoff) |
| Integrity Verifier | `ApkIntegrityVerifier.kt` | Verifies path confinement, exact byte size, constant-time SHA-256, `packageId`, `versionCode`, and signing certificate match via `GET_SIGNING_CERTIFICATES` |
| Download Worker | `ApkDownloadWorker.kt` | WorkManager `CoroutineWorker` (`ExistingWorkPolicy.KEEP`) with live byte progress, cancellation, partial-file cleanup, and mandatory verification before success |
| Installer Bridge | `ApkInstaller.kt` | `canRequestPackageInstalls()` check, `Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES` intent, `FileProvider` URI + standard `Intent.ACTION_VIEW` PackageInstaller handoff |
| Coordinator | `AppUpdateCoordinator.kt` | Non-blocking throttled startup check (6h interval), manual check, WorkManager observation across process death, auto-resume on `ON_RESUME`, stale APK cleanup |
| UI Components | `ui/components/UpdateDialogs.kt` | `AppUpdateDialog`, `InstallPermissionRequiredDialog`, and persistent `SettingsAboutUpdatePanel` inside **Settings → About MacroX** |

---

## 2. Update Manifest Contract (`macrox-update-manifest.json`)

Every new stable release published by `.github/workflows/release.yml` automatically generates and attaches `macrox-update-manifest.json` via `.github/scripts/generate_update_manifest.py` alongside the signed release APK.

```json
{
  "schemaVersion": 1,
  "packageId": "com.aistudio.gamemacro.kqvnpx",
  "versionName": "1.3.7",
  "versionCode": 11,
  "apkFileName": "MacroX-v1.3.7-release.apk",
  "apkDownloadUrl": "https://github.com/Madesh1205/MacroX/releases/download/v1.3.7/MacroX-v1.3.7-release.apk",
  "apkSizeBytes": 10197686,
  "sha256": "<64-lowercase-hex-sha256>",
  "releaseNotes": "...",
  "releaseDate": "2026-12-15T03:18:19Z",
  "minSupportedVersionCode": 0,
  "isCritical": false,
  "criticalReason": ""
}
```

### Release Selection Rules
1. Calls `https://api.github.com/repos/Madesh1205/MacroX/releases?per_page=15` with zero user/device telemetry.
2. Ignores `draft == true`, `prerelease == true`, releases without a valid `.apk` asset, and releases without `macrox-update-manifest.json`.
3. Cross-verifies the manifest's `apkFileName` and `apkSizeBytes` against the attached GitHub Release asset.
4. Treats releases with `versionCode <= BuildConfig.VERSION_CODE` as **Up to Date** (never offers downgrades).
5. Distinguishes **Optional** vs **Critical** updates (`isCritical == true` or `installedVersionCode < minSupportedVersionCode`) without trapping or forcing installation.

---

## 3. Security & Integrity Verification Chain

No downloaded APK can ever be handed to Android's PackageInstaller without passing **all six** checks in `ApkIntegrityVerifier`:

1. **HTTPS + Allowlisted Host on Every Hop:** `OkHttpUpdateHttpClient` disables automatic redirects and validates every initial URL and every HTTP `301/302/303/307/308` redirect `Location` target against:
   - `api.github.com`
   - `github.com`
   - `objects.githubusercontent.com`
   - `release-assets.githubusercontent.com`
   - `raw.githubusercontent.com`
2. **Private Storage Confinement:** Downloads write to `cacheDir/updates/macrox_update_v<code>.apk.part`, atomically rename to `.apk`, and are excluded from Android Auto Backup & Device-to-Device transfer. `FileProvider` (`res/xml/update_file_paths.xml`) exposes only `cacheDir/updates/`.
3. **Exact Size & Hard Ceiling:** Rejects files larger than `150 MB` or whose length does not exactly match `manifest.apkSizeBytes`.
4. **Constant-Time SHA-256 Verification:** Streams the downloaded APK through SHA-256 and compares with `MessageDigest.isEqual` against `manifest.sha256`.
5. **Package ID & Version Verification:** Inspects the APK archive via `PackageManager.getPackageArchiveInfo(..., GET_SIGNING_CERTIFICATES)` to ensure `packageName == com.aistudio.gamemacro.kqvnpx`, `longVersionCode == manifest.versionCode`, and `longVersionCode > installedVersionCode`.
6. **Signing Certificate Match:** Compares the SHA-256 certificate fingerprint(s) of the downloaded APK against the currently installed MacroX app's signing certificate (`PackageManager.getPackageInfo(..., GET_SIGNING_CERTIFICATES)`). Any mismatch immediately deletes the file and blocks installation.

---

## 4. Permissions & Google Play Compatibility

### Permissions Used in `GITHUB_DIRECT` Build
- `INTERNET` & `ACCESS_NETWORK_STATE`: Already declared for Direct Helper loopback IPC and Wireless ADB mDNS; now also used for anonymous GitHub Releases API checks and HTTPS APK downloads.
- `REQUEST_INSTALL_PACKAGES`: Declared **only** for the GitHub direct-distribution build so MacroX can open Android's standard PackageInstaller UI for verified MacroX updates.
- `WAKE_LOCK` & `RECEIVE_BOOT_COMPLETED`: Automatically merged by `androidx.work:work-runtime-ktx` to let WorkManager manage reliable background downloads.
- `FileProvider` (`${applicationId}.fileprovider`, `exported="false"`, `grantUriPermissions="true"`): Grants read-only URI access exclusively to the Android PackageInstaller.

### Switching to a Future Google Play Store Edition
Google Play restricts `REQUEST_INSTALL_PACKAGES` and forbids self-updating APKs outside Play. MacroX is already architected for this transition:
1. Set `BuildConfig.UPDATE_DISTRIBUTION_CHANNEL` to `"GOOGLE_PLAY"` (or use a dedicated Play build configuration).
2. `AppContainer` automatically switches to `PlayStoreUpdateProvider` (extensible hook for `com.google.android.play:app-update-ktx`).
3. Remove `<uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />` from the Play Store manifest.

---

## 5. Automated Verification Summary (Updated in Phase 5)

| Check | Result | Notes |
| --- | --- | --- |
| `AppUpdateSystemTest` (19 Robolectric scenarios on SDK 36) | **PASS (19/19)** | Covers newer/same/older versions, draft/prerelease/missing-APK/invalid-manifest rejection, SHA-256 & signing-cert mismatch deletion, interrupted download + retry, offline & HTTP 403/429 rate-limit backoff, install-permission guidance + resume, user cancel & Later badge persistence, Room/DataStore preservation, 16 KB release-notes WorkManager manifest ref + DataStore fallback, process-death `.part` preservation, stale `FAILED` isolation, off-main-thread hashing, active OkHttp cancellation, and RFC 9110 relative redirects. |
| Full `:app:testDebugUnitTest --rerun` (3 consecutive runs) | **PASS (194/194 × 3)** | All 194 Android unit/Robolectric tests passed across 3 consecutive clean full-suite runs (`0` failures, `0` errors). *(Note: Phase 5 focused stress testing uncovered 1 unrelated mock-server teardown race in `WirelessPairingAndShizukuTest.kt:474`; see `docs/PHASE_5_RELEASE_CANDIDATE_REPORT.md`.)* |
| `:app:lintDebug` & `:app:lintRelease` | **PASS** | `0` errors (`126` pre-existing warnings). |
| `:app:assembleDebug` & `:app:compileReleaseKotlin` | **PASS** | Debug APK and release Kotlin compilation pass; production-signed `:app:packageRelease` runs in GitHub Actions where `KEYSTORE_BASE64` is injected. |
| Python CI & Manifest Tests (`test_generate_update_manifest.py`, `test_auto_release_version.py`, `test_workflow_python_compat.py`) | **PASS (16/16)** | Verified Python 3.8–3.11 syntax compatibility across all `.github/scripts/*.py` and `.github/workflows/*.yml`, plus `macrox-update-manifest.json` generation & validation. |

---

## 6. Physical-Device Verification Checklist (Required Before First Live Rollout)

Because this container does not have a physical Android device or the production release keystore, verify the following on a real Android 10–16 device after publishing a release signed with the production keystore:

1. **Startup Check & Throttling:** Install an older production-signed MacroX build (e.g. `v1.3.6`), open the app while online, and confirm the update dialog appears without delaying startup. Tap **Later**, reopen the app within 6 hours, and confirm the update badge remains visible in **Settings → About MacroX**.
2. **Manual Check & Offline Handling:** Turn on Airplane Mode, tap **Check for updates** in **Settings → About**, and verify a clean offline message appears while existing macros work normally.
3. **Download, Cancel & Retry:** Start **Update Now**, confirm live MB/percentage progress, tap **Cancel Download**, then tap **Update Now** again to complete the download.
4. **Install Permission Flow:** With "Install unknown apps" initially disabled for MacroX, verify the guidance dialog opens Android's **Install unknown apps** screen for MacroX, toggle **Allow from this source**, press Back, and verify Android's PackageInstaller opens automatically.
5. **In-Place Upgrade & Data Preservation:** Confirm installation in Android's PackageInstaller, relaunch MacroX, and verify:
   - **Settings → About → App Version** shows the new version.
   - All saved Room macros, floating buttons, and settings survived intact.
   - Temporary APK files in `cacheDir/updates/` are automatically removed on launch.
