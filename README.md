# MacroX

**MacroX** is a local-first Android touch gesture recorder, macro timeline editor, and floating replay utility built with Kotlin, Jetpack Compose, and Room.

- **Application ID:** `com.aistudio.gamemacro.kqvnpx`
- **Minimum Android Version:** Android 10 (API 29) · **Target SDK:** Android 36 (Android 16)
- **Current Distribution Channel:** GitHub Releases (`GITHUB_DIRECT`)
- **Release Status:** Release Candidate — automated verification audited in `docs/PHASE_5_RELEASE_CANDIDATE_REPORT.md`. Physical Android 12–16 device validation is required before public rollout, and **MacroX does not claim Google Play Store approval or physical-device compatibility across OEMs without hardware verification.**

---

## Key Features

- **True Simultaneous Multitouch Recording & Playback:** Preserves independent pointer IDs (up to 10 concurrent touches), coordinates, and timing for simultaneous taps, holds, swipes, and mixed gestures (up to 64 overlapping strokes per Direct Mode batch).
- **Independent Floating Macro Controls:** Configure multiple floating macro buttons with independent playback states — tap once to start, tap again to stop immediately, tap again to restart, or use Hold-to-Repeat without interrupting other running toggle macros.
- **Two Touch Automation Engines:**
  - **Accessibility Mode (`AccessibilityService.dispatchGesture`):** Works without a PC or ADB after reviewing and accepting the in-app Accessibility Service Disclosure.
  - **Optional Direct Mode (`InputManager.injectInputEvent` via UID 2000/0):** Supports **Shizuku**, **Android 11+ Wireless ADB** (on-device mDNS + TLS 1.3 mTLS pairing), and **USB ADB** (`app_process` + kernel-UID Binder handoff).
- **Local Macro Storage & Bounded Import/Export:** Room SQLite database with explicit data-preserving migrations (`MIGRATION_1_2`) plus bounded JSON import/export (5 MB limit with strict structural caps).
- **Verified In-App Updates (GitHub Releases):** Non-blocking startup & manual update checks, HTTPS + GitHub host allowlist on every redirect hop, SHA-256 + package ID + `versionCode` + signing certificate verification before Android PackageInstaller handoff.

---

## Installation & Upgrade Instructions

### 1. Install from GitHub Releases (Recommended)
1. Open the repository's **Releases** page on GitHub and select the latest stable release (`MacroX vX.Y.Z`).
2. Download **`MacroX-vX.Y.Z-release.apk`** (and optionally verify its SHA-256 digest against the release notes or `macrox-update-manifest.json`).
3. Open the downloaded APK on your Android 10–16 device and approve **Install unknown apps** for your browser/file manager if prompted.
4. On subsequent stable releases, MacroX checks for updates automatically on startup (throttled to every 6 hours) or manually under **Settings → About MacroX → Check for updates**.
   - Updating in place preserves your saved Room macros, floating buttons, and settings as long as the APK is signed with the same MacroX release key.

### 2. Build from Source (Developers)
- **Debug APK:**
  ```bash
  ./gradlew :app:assembleDebug
  ```
- **Unit & Robolectric Tests:**
  ```bash
  ./gradlew :app:testDebugUnitTest --no-configuration-cache --max-workers=2
  ```
- **Android Lint:**
  ```bash
  ./gradlew :app:lintDebug :app:lintRelease
  ```
- **Signed Release Builds:** Automated release builds run via `.github/workflows/release.yml` using GitHub Actions Secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS=upload`, `KEY_PASSWORD`). See `docs/GITHUB_RELEASES.md`.

---

## Permissions Explained

MacroX requests only permissions directly required for its user-triggered features and **never** requests storage/media permissions, location, camera, microphone, contacts, SMS, or phone state.

| Permission / Capability | Why MacroX Uses It | When It Is Active & User Control |
|---|---|---|
| **Accessibility Service** (`BIND_ACCESSIBILITY_SERVICE`, optional) | Replays user-authored touch gestures via `dispatchGesture()`, supports optional Volume-key shortcuts (Volume Down emergency stop, Volume Up hold-to-repeat), and optionally captures touchscreen motion on Android 14+ only while recording. | **Not a disability accessibility tool.** `canRetrieveWindowContent="false"` — MacroX cannot read screen text, passwords, notifications, or app layouts. Protected by a prominent in-app disclosure modal requiring explicit consent before Android Accessibility Settings opens; revocable anytime. |
| **Display over other apps** (`SYSTEM_ALERT_WINDOW`) | Displays user-configured floating macro trigger buttons and the recording toolbar over games or apps. | Only visible when the user explicitly starts the overlay. Floating buttons use minimal `WRAP_CONTENT` bounds and never intercept touches outside their visible area during playback or idle states. |
| **Foreground Services** (`FOREGROUND_SERVICE`, `specialUse`, `shortService`) | Keeps the user-visible floating overlay dock alive (`FloatingOverlayService`, `specialUse`) and runs bounded 90-second Wireless ADB pairing off the main thread (`WirelessPairingService`, `shortService`). | Starts strictly on explicit user action, displays an ongoing notification with **Stop All / Close Overlay** controls, and stops immediately on dismissal or timeout. |
| **Notifications** (`POST_NOTIFICATIONS`, Android 13+) | Displays overlay stop/close controls and optional inline Wireless ADB 6-digit pairing notifications. | Requested at runtime on Android 13+; denying keeps core macro management usable. |
| **Vibration** (`VIBRATE`) | Optional haptic feedback on floating button presses. | Install-time permission; configurable in Settings. |
| **Network** (`INTERNET`, `ACCESS_NETWORK_STATE`) | Used exclusively for (1) local `127.0.0.1` authenticated loopback IPC with the Direct Helper, (2) local Wi-Fi mDNS discovery for Wireless ADB, and (3) anonymous HTTPS checks/downloads against official GitHub Releases. | Zero analytics, ads, crash uploaders, login, or tracking. |
| **Install Packages** (`REQUEST_INSTALL_PACKAGES`, GitHub Direct build only) | Hands verified, SHA-256 and signing-certificate checked MacroX release APKs to Android's standard PackageInstaller. | Used **only** in the `GITHUB_DIRECT` edition. Must be removed (and `UPDATE_DISTRIBUTION_CHANNEL` switched to `GOOGLE_PLAY`) before any future Google Play Store submission. |

---

## Touch Automation Channels & Android OS Limitations

- **Accessibility Mode:** Works out of the box on Android 10–16 without ADB or Shizuku. **Android OS limitation:** touching the physical screen during an active `AccessibilityService.dispatchGesture()` causes Android's `AccessibilityInputFilter` to cancel the in-flight gesture. MacroX handles this cleanly so tapping an active floating button stops playback without accidentally restarting it.
- **Direct Mode (Shizuku / Wireless ADB / USB ADB):** Injects multitouch `MotionEvent` sequences via `InputManager.injectInputEvent` (UID 2000/0) over an authenticated `127.0.0.1` loopback socket and avoids Accessibility gesture cancellation. **Android OS caveat:** injected touchscreen events still share Android's `InputDispatcher` global focus with physical touches on Android 12–16, and OEMs such as Xiaomi/HyperOS (**USB debugging (Security settings)**) or Oppo/Realme/ColorOS (**Disable permission monitoring**) may require an extra Developer Options toggle. Physical hardware behavior varies by OEM and must be validated on target devices.

---

## Privacy & Security

- **Local-First & Zero Telemetry:** All recorded macros, floating button layouts, settings, and Accessibility consent records stay strictly on-device. MacroX contains **no** analytics, ads, user accounts, or cloud tracking SDKs.
- **ADB Private Keys Excluded from Backup:** Wireless ADB RSA keys are stored in `Context.noBackupFilesDir/adb` with owner-only POSIX permissions and explicitly excluded in `backup_rules.xml` and `data_extraction_rules.xml`.
- **Zero-Trust Direct IPC:** Loopback-only `127.0.0.1`, constant-time 256-bit session token auth, bounded worker pool & 64 KB frame cap, strict command allowlist (zero shell execution endpoints), and `INTERACT_ACROSS_USERS_FULL` + UID/PID validation on `DirectBinderProvider`.
- See **`docs/PRIVACY_POLICY.md`** for full privacy documentation and future Play Store submission requirements.

---

## Documentation Index

- `docs/PRIVACY_POLICY.md` — Privacy policy, on-device data handling, and Google Play policy requirements
- `docs/IN_APP_UPDATES.md` — In-app update architecture, manifest contract, and APK integrity verification
- `docs/GITHUB_RELEASES.md` — Automated CI/CD and GitHub Releases signing pipeline
- `docs/MULTITOUCH_AND_PLAYBACK_REPORT.md` — Multitouch engine, multi-button playback, and channel capability matrix
- `docs/RELEASE_NOTES_DRAFT.md` — Release candidate notes and known limitations
- `docs/PHASE_5_RELEASE_CANDIDATE_REPORT.md` — Latest independent release candidate audit report
