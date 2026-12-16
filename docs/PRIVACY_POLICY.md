# MacroX Privacy Policy & Platform Policy Requirements

**Application:** MacroX (`com.aistudio.gamemacro.kqvnpx`)  
**Developer:** MADNA Labs  
**Effective Date:** 2026-12-15  
**Applies To:** MacroX Android App (`GITHUB_DIRECT` release candidate)

---

## 1. Plain-Language Privacy Summary

MacroX is a **local-first, offline-capable touch macro utility**.

- **No accounts or login:** MacroX does not require registration, email addresses, or cloud accounts.
- **No analytics, ads, or tracking SDKs:** MacroX does not include Google Analytics, Firebase Analytics, Crashlytics, AdMob, or third-party advertising/tracking libraries.
- **No screen-content collection:** `res/xml/accessibility_service_config.xml` explicitly sets `android:canRetrieveWindowContent="false"`. MacroX cannot read screen text, passwords, messages, notifications, or UI hierarchies of other apps.
- **Local on-device storage only:** Recorded touch macros (coordinates, timing, finger tracks), floating button layouts, settings, and Accessibility disclosure consent timestamps are stored strictly on your device in local Room SQLite and Jetpack DataStore storage.

---

## 2. Data Processed On-Device

| Data Category | Stored Where | Leaves Device? | Excluded From Backup? |
|---|---|---|---|
| User-authored macros & floating button layouts | App-private Room DB (`game_macro_database.db`) | **No** (unless user explicitly exports a JSON file via Android's document picker) | Backed up via encrypted Android Auto Backup / device transfer (`backup_rules.xml`, `data_extraction_rules.xml`) |
| App settings & Accessibility disclosure consent version/timestamp | App-private DataStore (`files/datastore/`) | **No** | Included in encrypted app settings backup |
| Wireless ADB RSA identity & pairing state (optional Direct Mode) | `Context.noBackupFilesDir/adb` (POSIX `0600`/`0700`) | **No** (public key exchanged only with your own device's local `adbd` during Wireless Debugging pairing) | **Yes** — stored in `noBackupFilesDir` AND explicitly excluded in `backup_rules.xml` & `data_extraction_rules.xml` |
| Direct Helper session token | Process RAM only (`DirectSessionRegistry`) | **No** (never logged or written to disk) | **Yes** (never persisted) |
| Update check cache & downloaded update APKs (`GITHUB_DIRECT` build) | `cacheDir/updates/` & `macrox_update_cache` DataStore | **No** | `cacheDir/updates/` is excluded by Android OS from backup |

---

## 3. Network Access

MacroX uses `INTERNET` and `ACCESS_NETWORK_STATE` strictly for:

1. **Local Loopback IPC (`127.0.0.1`):** Authenticated communication between MacroX and its local Direct Helper process when optional Direct Mode is active.
2. **Local Wi-Fi ADB Discovery (`_adb-tls-pairing._tcp` / `_adb-tls-connect._tcp`):** On-device Android 11+ Wireless Debugging discovery and TLS 1.3 pairing on the local device/network.
3. **Optional Anonymous GitHub Releases Update Checks (`GITHUB_DIRECT` build only):** HTTPS requests to `api.github.com`, `github.com`, `objects.githubusercontent.com`, `release-assets.githubusercontent.com`, and `raw.githubusercontent.com` using only a generic `User-Agent: MacroX-Updater` header. MacroX sends **no** device IDs, IP telemetry, user IDs, or usage metrics. GitHub's standard server access logs apply when fetching public release files from GitHub.

---

## 4. AccessibilityService API Disclosure

- **Purpose:** MacroX uses Android's `AccessibilityService` API exclusively to (1) replay touch gestures explicitly recorded and triggered by the user via `dispatchGesture()`, (2) handle optional hardware Volume-key shortcuts (Volume Down emergency stop and Volume Up hold-to-repeat), and (3) optionally capture touchscreen coordinates on Android 14+ **only** while the user actively starts an Accessibility Motion recording.
- **Not a Disability Accessibility Tool:** MacroX is a general-purpose user-configured touch automation utility and does not claim to be a disability accessibility aid.
- **Explicit Consent Before System Settings:** MacroX presents a prominent in-app disclosure modal (`AccessibilityDisclosureDialog`, versioned via `AccessibilityDisclosurePolicy.CURRENT_DISCLOSURE_VERSION`) before opening Android Accessibility Settings from any entry point. Declining blocks opening Android Accessibility Settings while leaving macro management, Overlay Touch Pad recording, and optional Direct Mode available.
- **User Revocation:** Users can disable MacroX Gesture Engine at any time in Android Settings → Accessibility.

---

## 5. Google Play Store Submission Requirements (NOT YET SUBMITTED OR APPROVED)

> **Important:** MacroX is currently configured for **`GITHUB_DIRECT`** distribution (`BuildConfig.UPDATE_DISTRIBUTION_CHANNEL = "GITHUB_DIRECT"`). **MacroX does NOT claim Google Play Store approval.**

Before submitting any future edition of MacroX to Google Play, the following **mandatory** policy and build steps must be completed:

1. **Remove Self-Updating APK Permission:**
   - Switch `BuildConfig.UPDATE_DISTRIBUTION_CHANNEL` to `"GOOGLE_PLAY"` (integrating Google Play In-App Updates instead of downloading APKs from GitHub).
   - Remove `<uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />` from `AndroidManifest.xml`.
2. **Host a Public HTTPS Privacy Policy URL:**
   - Publish this privacy policy at a stable public HTTPS URL (e.g., GitHub Pages or repository docs URL) and enter it in Google Play Console → App Content → Privacy Policy.
3. **Complete Play Console Permissions Declarations:**
   - **Accessibility API Declaration:** Disclose non-accessibility automation usage honestly and verify Play Store review eligibility (note: Google Play strictly restricts `AccessibilityService` usage for non-accessibility/gaming automation apps and may reject Play distribution unless policy requirements are met or Accessibility is removed in a Play-specific variant).
   - **Foreground Service (`specialUse`) Declaration:** Provide the justification matching `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` and a short video demonstrating user-initiated overlay start/stop.
   - **Data Safety Form:** Declare zero user data collected/shared off-device and note local-only processing.
4. **Device Testing Evidence:** Complete physical Android 12–16 device validation prior to submission.
