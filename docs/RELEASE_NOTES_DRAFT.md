# MacroX — Release Candidate Notes Draft

**Target Release:** Next automatic sequential release on `main` (e.g., `v1.3.7`+, resolved automatically by `.github/scripts/auto_release_version.py`)  
**Application ID:** `com.aistudio.gamemacro.kqvnpx`  
**Distribution Channel:** GitHub Releases (`GITHUB_DIRECT`)  
**Hardware Verification Status:** Physical Android 12–16 validation pending (see `docs/PHASE_5_RELEASE_CANDIDATE_REPORT.md`).

---

## Highlights & New Features

- **True Simultaneous Multitouch Recording & Playback:** Preserves independent pointer IDs (up to 10 concurrent touches), coordinates, and exact waypoint timing for simultaneous taps, holds, swipes, and mixed gestures across Accessibility Mode and Direct Mode (up to 64 overlapping strokes per batch in Direct Mode).
- **Independent Floating Macro Buttons:** Multiple floating buttons now maintain fully independent playback states — tap once to start, tap again to stop immediately, tap again to restart, and release a Hold-to-Repeat button without stopping other running toggle macros.
- **In-App Automatic Update System (GitHub Releases):** Non-blocking startup checks (6-hour throttle) and manual **Settings → About MacroX → Check for updates**, live WorkManager download progress surviving process death, HTTPS + GitHub host allowlist on every redirect hop, and mandatory SHA-256, package ID, `versionCode`, and signing certificate verification before Android PackageInstaller handoff.
- **Prominent Accessibility Service Disclosure & Consent:** Clear in-app disclosure modal with versioned local consent and explicit Decline/Agree controls gating all Accessibility Settings entry points, plus a review option in Settings.

---

## Security, Stability & Reliability Fixes

- **ADB Private Key Protection (`HIGH-01`):** Active Wireless ADB RSA keys stored in `noBackupFilesDir/adb` with owner-only POSIX permissions and explicit exclusions in `backup_rules.xml` and `data_extraction_rules.xml` (with automatic migration and zero-overwrite scrubbing of legacy keys).
- **Hardened Direct IPC & Bounded Concurrency (`HIGH-02`, Phase 4 #1 & #4):** Strict JSON depth/size limits, bounded worker thread pool with `SERVER_BUSY` backpressure, thread-safe idempotent `DirectHelperServer.stop()`, and strict rejection of overlapping same-`fingerId` strokes, invalid finger IDs, and malformed timestamps.
- **Lifecycle-Safe Wireless ADB Pairing & TLS 1.3 Fixes (`HIGH-03`, Phase 2 A.1/A.2/C.6, Phase 4 #2):** Replaced `BroadcastReceiver.goAsync()` with bounded `shortService` `WirelessPairingService`, fixed TLS 1.3 auth-rejection detection, made post-launch `CMD_CLSE` teardown best-effort, and removed pre-`STLS` `BufferedInputStream` read-ahead before TLS upgrade.
- **Room Schema Export & Data-Preserving Migration (`HIGH-04`):** Exported Room v1/v2 schemas with explicit `MIGRATION_1_2` preserving all existing macros and floating buttons on upgrade.
- **Bounded Gesture & JSON Import Limits (`HIGH-05`, `HIGH-06`):** Enforced stroke point budgets, 64 KB Direct IPC fitting, and 5 MB / structural caps on macro JSON imports.
- **Kernel-UID Binder Authorization & Clean Overlay Shutdown (`HIGH-07`, `HIGH-08`):** Protected `DirectBinderProvider` with `INTERACT_ACROSS_USERS_FULL` + UID/PID/Bundle validation and ensured detached capture/playback cancellation on overlay shutdown so zero pointers remain stuck.

---

## Known Limitations & Important Notes

- **Accessibility Mode vs Physical Screen Touches:** Android's `AccessibilityInputFilter` cancels an active `AccessibilityService.dispatchGesture()` whenever a physical finger touches the screen. MacroX handles this gracefully so tapping a running floating button stops playback cleanly without restarting.
- **Direct Mode OEM Requirements:** Direct Mode requires Shizuku (`v11+`), Android 11+ Wireless Debugging, or USB ADB (`app_process` UID 2000). On Xiaomi/HyperOS enable **USB debugging (Security settings)** and on Oppo/Realme/ColorOS enable **Disable permission monitoring** if touch injection is blocked by the OEM.
- **Physical-Device Verification:** Automated JVM/Robolectric tests, Python release-script tests, Android Lint, and debug builds passed locally, while real production-keystore packaging (run in GitHub Actions) and physical Android 12–16 device testing must be completed before declaring broad device compatibility.
- **Google Play Store:** This release is configured strictly for `GITHUB_DIRECT` distribution and does not claim Google Play Store approval.
