# MacroX Automated Build & GitHub Releases Guide

MacroX uses two GitHub Actions workflows to validate changes and publish signed Android release APKs without ever committing signing keys or passwords to the repository:

- **Continuous Integration (`.github/workflows/ci.yml`):** Runs on pushes and pull requests. Compiles the app (`:app:assembleDebug` and test sources), runs unit tests (`:app:testDebugUnitTest`), and runs Android Lint (`:app:lintDebug`). It never creates or publishes GitHub Releases.
- **Fully Automatic Release (`.github/workflows/release.yml`):** Automatically starts whenever **MacroX Android CI** succeeds for a `push` to `main` (`workflow_run` trigger—no manual tags, no manual `workflow_dispatch`, and no releases on pull requests, other branches, or failed CI runs). It checks out the exact CI-verified commit SHA, automatically computes the next unique sequential `versionName` and strictly increasing `versionCode` without committing back to `main`, enforces mandatory unit tests (`:app:testDebugUnitTest`), release lint (`:app:lintRelease`), production JKS signing, and APK metadata/signature validation (`apksigner` and `aapt2`), then automatically creates an annotated Git tag (`vX.Y.Z`) and publishes a stable GitHub Release titled **`MacroX vX.Y.Z`** with **`MacroX-vX.Y.Z-release.apk`** and SHA-256 checksum.

---

## 1. Required GitHub Secrets

Configure these four repository secrets under **GitHub Repository -> Settings -> Secrets and variables -> Actions -> New repository secret**:

| Secret Name | Purpose | Notes |
| --- | --- | --- |
| `KEYSTORE_BASE64` | Base64-encoded production `.jks` or `.keystore` file | Decoded only in `${{ runner.temp }}` during release builds and wiped immediately afterwards |
| `KEYSTORE_PASSWORD` | Password protecting the keystore | Mapped internally to Gradle's `STORE_PASSWORD` env var expected by `app/build.gradle.kts` |
| `KEY_ALIAS` | Alias of the MacroX signing key inside the keystore | Must match `signingConfigs.release` in `app/build.gradle.kts` (`upload`) |
| `KEY_PASSWORD` | Password for the signing key entry | Mapped directly to `KEY_PASSWORD` env var expected by `app/build.gradle.kts` |

Optional repository variable (**Settings -> Secrets and variables -> Actions -> Variables**):

| Variable Name | Default | Purpose |
| --- | --- | --- |
| `FALLBACK_APK_FILENAME` | `MacroX-release.apk` | Explicit APK filename inside `apk/` used if the primary Gradle release build fails |

> **Security rule:** Never commit `my-upload-key.jks`, `.keystore`, `.p12`, `.env`, or plaintext passwords to Git. `.gitignore` already excludes `.env` and `debug.keystore`.

---

## 2. Keystore Configuration

`app/build.gradle.kts` defines MacroX's release signing configuration:

```kotlin
signingConfigs {
  create("release") {
    val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
    storeFile = file(keystorePath)
    storePassword = System.getenv("STORE_PASSWORD")
    keyAlias = "upload"
    keyPassword = System.getenv("KEY_PASSWORD")
  }
}
```

### Preparing an Existing MacroX Production Keystore

1. Verify your existing production keystore contains the `upload` alias (and inspect its SHA-256 certificate fingerprint so you can confirm it matches previously installed MacroX builds):
   ```bash
   keytool -list -v -keystore /path/to/my-upload-key.jks
   ```
   If your existing production key uses a different alias and you need to add/rename it to `upload` without changing the private key:
   ```bash
   keytool -changealias -keystore /path/to/my-upload-key.jks -alias CURRENT_ALIAS -destalias upload
   ```
2. Base64-encode the keystore without wrapping lines:
   - **Linux / macOS:**
     ```bash
     base64 -w 0 /path/to/my-upload-key.jks   # Linux
     base64 -i /path/to/my-upload-key.jks | tr -d '\n'   # macOS / portable
     ```
   - **Windows PowerShell:**
     ```powershell
     [Convert]::ToBase64String([IO.File]::ReadAllBytes("C:\secure\my-upload-key.jks")) | Set-Clipboard
     ```
3. Paste the single-line output into the `KEYSTORE_BASE64` GitHub Actions secret, along with `KEYSTORE_PASSWORD`, `KEY_ALIAS` (`upload`), and `KEY_PASSWORD`.

### Android Phone-Only Setup (No Laptop Needed)

You can generate your keystore, encode `KEYSTORE_BASE64`, and add all 4 GitHub Secrets directly from your Android phone:

1. **Generate & Base64-encode the keystore on your phone (Termux):**
   Install **Termux** (from F-Droid or GitHub Releases) and run:
   ```bash
   pkg update && pkg install -y openjdk-21
   termux-setup-storage
   keytool -genkeypair -v -keystore ~/macrox-upload-key.jks -alias upload -keyalg RSA -keysize 2048 -validity 10000
   base64 -w 0 ~/macrox-upload-key.jks > ~/storage/downloads/macrox-keystore-base64.txt
   cp ~/macrox-upload-key.jks ~/storage/downloads/macrox-upload-key.jks
   ```
   Back up `macrox-upload-key.jks` to an encrypted vault / private Drive so you never lose your signing identity.
2. **Add the 4 secrets in your phone's browser:**
   - Open Chrome on Android, visit `https://github.com/<YOUR_USER>/<YOUR_REPO>/settings/secrets/actions` (enable Chrome's **Desktop site** toggle if needed).
   - Tap **New repository secret** four times:
     - `KEYSTORE_BASE64`: paste the single line from `Downloads/macrox-keystore-base64.txt` (then delete `macrox-keystore-base64.txt` afterward).
     - `KEYSTORE_PASSWORD`: the keystore password you entered in `keytool`.
     - `KEY_ALIAS`: `upload`
     - `KEY_PASSWORD`: the key password you entered in `keytool` (same password if you pressed Enter).
3. **Trigger a release automatically:**
   - Push or merge your changes to `main`. Once **MacroX Android CI** succeeds on `main`, **MacroX Release Pipeline** triggers automatically, computes the next sequential `vX.Y.Z` tag and `versionCode`, builds and signs the APK, generates `macrox-update-manifest.json`, and publishes the GitHub Release without manual tagging.
   - Do **not** manually create a release or reuse an existing tag in GitHub UI, because `release.yml` aborts rather than overwriting an existing tag or release.

> **Important:** `release.yml` intentionally never generates a fallback keystore. If any signing secret is missing or invalid, or if the certificate matches `CN=Android Debug`, the workflow aborts before publishing.

---

## 3. Automatic Versioning & Build Verification

Whenever a `push` to `main` passes **MacroX Android CI**, `.github/workflows/release.yml` runs automatically:

1. **Duplicate-Commit & Race Protection:**
   - Serialized by `concurrency: group: macrox-auto-release-main` (`cancel-in-progress: false`).
   - Checks out the exact CI-verified commit SHA (`github.event.workflow_run.head_sha`).
   - `.github/scripts/auto_release_version.py` checks all existing Git tags and GitHub Releases; if the commit SHA is already published, the workflow skips cleanly without duplicating the release.
2. **Automatic Sequential Versioning (Zero Commits Back to `main`):**
   - Reads the baseline from `app/build.gradle.kts` (`versionCode = 9`, `versionName = "1.3.5"`), all existing `v*` Git tag annotations (`MacroX-Version-Code: <N>`), and all existing GitHub Releases.
   - First automatic release advances strictly past the baseline (`v1.3.6`, `versionCode = 10`) so it installs cleanly as an in-place upgrade over any existing `1.3.5 (9)` installation.
   - Each subsequent push to `main` increments automatically (`v1.3.7` / `11`, `v1.3.8` / `12`, …) via `-PmacroxVersionCode` / `-PmacroxVersionName` passed to Gradle—never committing back to `main` and never creating infinite CI loops.
   - Optional manual minor/major bumps in `app/build.gradle.kts` (for example setting `baseVersionName = "1.4.0"`) are honored automatically while still guaranteeing strictly increasing `versionCode`.
3. **Mandatory Quality Gates:**
   - All four signing secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS=upload`, `KEY_PASSWORD`) and private key unlock (`KeyStore.getKey`) must succeed.
   - `:app:testDebugUnitTest` and `:app:lintRelease` are mandatory—any test, lint, or signing failure aborts publication completely.
4. **Primary Build (`Fresh Build`) & Strict Fallback (`Fallback Build`):**
   - Compiles `:app:assembleRelease` with the resolved `versionCode`/`versionName` and verifies the APK with `apksigner verify` (production certificate SHA-256 match, non-debug) and `aapt2 dump badging` (exact package ID `com.aistudio.gamemacro.kqvnpx`, exact `versionName`, exact `versionCode`, non-debuggable).
   - Fallback (`apk/MacroX-release.apk` or `FALLBACK_APK_FILENAME`) is checked **only** if `:app:assembleRelease` itself fails (never after test, lint, or signing failure), and enforces the **exact** target `versionName`, `versionCode`, and production certificate—so debug, older, or mismatched APKs are always rejected.
5. **Automatic Stable Release Publication & Update Manifest:**
   - Runs `.github/scripts/generate_update_manifest.py` to create **`macrox-update-manifest.json`** containing `versionName`, `versionCode`, `packageId`, `apkFileName`, HTTPS `apkDownloadUrl`, `apkSizeBytes`, `sha256`, `releaseNotes`, `releaseDate`, `minSupportedVersionCode`, and `isCritical`.
   - Creates an annotated Git tag `vX.Y.Z` on the exact commit SHA, pushes the tag, and publishes a normal stable GitHub Release **`MacroX vX.Y.Z`** attaching both **`MacroX-vX.Y.Z-release.apk`** and **`macrox-update-manifest.json`** (see `docs/IN_APP_UPDATES.md` for the in-app updater specification).

---

## 4. First & Subsequent Automatic Releases

No manual tags, manual `workflow_dispatch`, or manual GitHub Release creation is required:

1. Configure the four required secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS=upload`, `KEY_PASSWORD`) once under **Repository Settings -> Secrets and variables -> Actions**.
2. Push (or merge) commits to `main`.
3. Wait for **MacroX Android CI** to succeed on `main`.
4. **MacroX Release Pipeline** triggers automatically for that exact commit, builds and validates **`MacroX-v1.3.6-release.apk`** (`versionCode = 10` on the first run), tags `v1.3.6`, and publishes the stable GitHub Release **`MacroX v1.3.6`**.
5. Every future push to `main` that passes CI repeats this automatically (`v1.3.7` / `11`, `v1.3.8` / `12`, …).

---

## 6. How to Download APKs

### Browser (GitHub UI)
1. Open the repository on GitHub and click **Releases** in the right sidebar.
2. Select the target release (e.g. **MacroX v1.4.0**).
3. Check the **Build Status** line (`Fresh Build` or `Fallback Build`) in the release notes.
4. Under **Assets**, download **`MacroX-vX.Y.Z-release.apk`** (and optionally inspect **`macrox-update-manifest.json`** or compare the `SHA-256` checksum printed in the release notes).

### GitHub CLI (`gh`)
```bash
# Download latest release APK
gh release download --pattern "MacroX-v*-release.apk"

# Download a specific version
gh release download v1.4.0 --pattern "MacroX-v1.4.0-release.apk"
```

---

## 7. `versionCode` Management

- MacroX maintains `versionCode` and `versionName` explicitly in `app/build.gradle.kts` (`defaultConfig`).
- Current baseline in this repository: `versionCode = 9`, `versionName = "1.3.5"`.
- **Never reuse or decrease `versionCode`.** Android refuses in-place upgrades (`INSTALL_FAILED_VERSION_DOWNGRADE`) when a newer release shares or lowers `versionCode`.
- `release.yml` validates monotonicity against the preceding ancestor `v*` tag in Git history and verifies the compiled APK (or fallback APK) via `aapt2 dump badging` before publishing.

---

## 8. Signing Key Backup & Recovery

- Store the original `.jks` keystore and its passwords (`KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) in at least two offline, encrypted backups (such as a password manager vault and an encrypted hardware backup drive) plus record the public SHA-256 certificate fingerprint (`keytool -list -v`).
- **Never store the raw `.jks` inside the repository or CI artifacts.**
- **If the release key is lost:**
  - Direct APK sideloading onto devices that already have MacroX installed will fail with `INSTALL_FAILED_UPDATE_INCOMPATIBLE` if signed with a different key — users would have to uninstall MacroX first (losing local Room macro data unless exported/backed up).
  - If distributed on Google Play with Play App Signing enabled, you can request an upload-key reset through Play Console support using your backup/PEM public certificate; direct GitHub APK installs still depend on keeping the same release certificate.

---

## 9. Troubleshooting Failed Workflows

| Failure Symptom | Likely Cause | Fix |
| --- | --- | --- |
| `Required GitHub Actions secret '...' is missing or empty` | One or more of the 4 secrets are unset or scoped to a different environment | Verify all 4 secrets under **Repository Settings -> Secrets and variables -> Actions** |
| `KEYSTORE_BASE64 is not valid Base64 data` or `Failed to open decoded keystore` | Wrong `KEYSTORE_PASSWORD` or corrupted/truncated `KEYSTORE_BASE64` | Re-encode `.jks` cleanly without spaces/newlines (`base64 -w 0`) and re-check `KEYSTORE_PASSWORD` |
| `Keystore opened successfully, but alias '...' was not found` | Alias in `.jks` doesn't match `KEY_ALIAS` | Run `keytool -list -v` on your keystore and rename/ensure alias `upload` exists |
| `KEY_PASSWORD failed to unlock private key alias` | Wrong `KEY_PASSWORD` secret | Update `KEY_PASSWORD` in GitHub Secrets to match the key password of alias `upload` |
| `KEY_ALIAS is '...', but app/build.gradle.kts signingConfigs.release requires keyAlias 'upload'` | `KEY_ALIAS` secret is not `upload` | Set `KEY_ALIAS=upload` and ensure the keystore contains alias `upload` |
| `Commit ... was already published as release '...'` | Same commit SHA already has a published GitHub Release | Normal duplicate-release protection — push a new commit to `main` for the next release |
| `Remote Git tag '...' already exists` or `GitHub Release '...' already exists` | Tag or release already exists on origin | Never overwrite published releases; ensure no manually created conflicting tag exists |
| `Multiple APKs exist in 'apk' ... Refusing to guess` | `apk/` has multiple `.apk` files and `apk/MacroX-release.apk` (or `FALLBACK_APK_FILENAME`) is missing | Commit the intended signed release APK at `apk/MacroX-release.apk` (or set `FALLBACK_APK_FILENAME`) in the tagged commit |
| `Only '...' exists in 'apk', which is a debug/unsigned APK` | Only a debug APK (e.g. `MacroX-v1.3.5-debug.apk`) exists in `apk/` when primary build failed | Commit a genuinely signed release APK at `apk/MacroX-release.apk` in the tagged commit, or resolve the primary build failure shown in `primary-build.log` |
| `signing certificate SHA-256 ... does not match` | Fallback APK in `apk/` was signed with a different/wrong key | Re-sign or rebuild the fallback APK with the exact production `KEYSTORE_BASE64` key |
| `Unit tests` or `Android Lint` failed | Regression or Lint error in code | Inspect `macrox-ci-reports` or `macrox-release-logs-<tag>` workflow artifacts |
| `Release APK is signed with the Android Debug certificate` | Debug keystore encoded into `KEYSTORE_BASE64` by mistake | Replace `KEYSTORE_BASE64` with your production release keystore |
