# MacroX Automated Build & GitHub Releases Guide

MacroX uses two GitHub Actions workflows to validate changes and publish signed Android release APKs without ever committing signing keys or passwords to the repository:

- **Continuous Integration (`.github/workflows/ci.yml`):** Runs on pushes and pull requests. Compiles the app (`:app:assembleDebug` and test sources), runs unit tests (`:app:testDebugUnitTest`), and runs Android Lint (`:app:lintDebug`). It never creates or publishes GitHub Releases.
- **Automated Release (`.github/workflows/release.yml`):** Runs when a version tag matching `v*` (for example `v1.4.0`) is pushed. Runs mandatory unit tests (`:app:testDebugUnitTest`) and release lint (`:app:lintRelease`), builds and signs the release APK (`:app:assembleRelease`), verifies the APK signature and manifest metadata (`apksigner` and `aapt2`), generates release notes from Git history, and publishes **`MacroX-vX.Y.Z-release.apk`** to a GitHub Release titled **`MacroX vX.Y.Z`** (`Fresh Build`). If the primary Gradle build, test, lint, or primary validation step fails, it safely falls back to a strictly verified pre-built production release APK in `apk/` (`Fallback Build`).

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

> **Important:** `release.yml` intentionally never generates a fallback keystore. If any signing secret is missing or invalid, or if the certificate matches `CN=Android Debug`, the workflow aborts before publishing.

---

## 3. Automatic APK Fallback (`apk/`)

When a `vX.Y.Z` tag runs `.github/workflows/release.yml`:

1. **Primary Release (`Fresh Build`):**
   - Runs `:app:testDebugUnitTest`, `:app:lintRelease`, `:app:assembleRelease`, and `.github/scripts/release_apk_validator.py validate`.
   - If all pass, publishes the freshly compiled APK as **`MacroX-vX.Y.Z-release.apk`** with **`Fresh Build`** status.
2. **Fallback Release (`Fallback Build`):**
   - Triggers **only** if a build-related primary step fails (unit tests, release lint, `:app:assembleRelease`, or primary APK validation).
   - Inspects the `apk/` directory and looks for **`apk/MacroX-release.apk`** (or `apk/${FALLBACK_APK_FILENAME}` if configured).
   - If multiple APKs exist in `apk/` and the explicitly configured filename is missing, fallback **fails safely** rather than guessing an arbitrary APK.
   - Before publishing, `.github/scripts/release_apk_validator.py select-fallback` enforces ALL of these checks:
     - APK exists, is non-empty (`>= 1 MB`), and passes ZIP/APK integrity (`AndroidManifest.xml`, `resources.arsc`, `classes.dex`).
     - Filename is not a debug/unsigned APK and `aapt2 dump badging` confirms `application-debuggable` is absent.
     - `apksigner verify` passes, the certificate is not `CN=Android Debug`, and its **SHA-256 fingerprint strictly matches** your production `KEYSTORE_BASE64` certificate.
     - Package ID equals `com.aistudio.gamemacro.kqvnpx`, app label equals `MacroX`, and `MainActivity` is present.
     - `versionName` matches the release tag `X.Y.Z` and `versionCode` is valid (`>= app/build.gradle.kts versionCode` and strictly greater than the previous `v*` tag's `versionCode`).
   - Publishes **`MacroX-vX.Y.Z-release.apk`** with **`Fallback Build`** clearly stated in both the GitHub Release notes and the GitHub Actions job summary, together with the original primary failure reason.
   - Uploads both `primary-build.log` and `fallback.log` as workflow artifacts (`macrox-release-logs-<tag>`).

---

## 4. First Release Procedure

1. Ensure your local repository is initialized/connected to GitHub and your default branch (`main`) passes CI.
2. Add the four required secrets (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`) in **Settings -> Secrets and variables -> Actions**.
3. Check `app/build.gradle.kts` `defaultConfig`:
   - `applicationId = "com.aistudio.gamemacro.kqvnpx"`
   - `versionCode` (currently `9`)
   - `versionName` (currently `"1.3.5"`)
4. Update `versionCode` and `versionName` for your target release (for example `versionCode = 10`, `versionName = "1.4.0"`), commit, and push to `main`.
5. Wait for `.github/workflows/ci.yml` to succeed on `main`.
6. Create and push the annotated tag matching `versionName`:
   ```bash
   git tag -a v1.4.0 -m "MacroX v1.4.0"
   git push origin v1.4.0
   ```
7. Monitor the **Actions -> MacroX Release Pipeline** workflow until the GitHub Release **`MacroX v1.4.0`** appears with **`MacroX-v1.4.0-release.apk`**.

---

## 5. Subsequent Release Procedure

For every new release (`vX.Y.Z`):

1. Increment `versionCode` strictly by at least `+1` in `app/build.gradle.kts`, and set `versionName = "X.Y.Z"`.
2. Commit your release bump and verify CI passes:
   ```bash
   git add app/build.gradle.kts
   git commit -m "chore(release): prepare MacroX vX.Y.Z"
   git push origin main
   ```
3. Create and push the matching `vX.Y.Z` tag:
   ```bash
   git tag -a vX.Y.Z -m "MacroX vX.Y.Z"
   git push origin vX.Y.Z
   ```

The release pipeline automatically:
- Rejects tags whose `versionName` does not match `app/build.gradle.kts`.
- Rejects tags whose `versionCode` is not strictly higher than the previous `v*` release tag.
- Refuses to overwrite an existing GitHub Release.

---

## 6. How to Download APKs

### Browser (GitHub UI)
1. Open the repository on GitHub and click **Releases** in the right sidebar.
2. Select the target release (e.g. **MacroX v1.4.0**).
3. Check the **Build Status** line (`Fresh Build` or `Fallback Build`) in the release notes.
4. Under **Assets**, download **`MacroX-v1.4.0-release.apk`** and optionally compare its `SHA-256` checksum printed in the release notes.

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
| `Failed to verify keystore password or alias` | Wrong `KEYSTORE_PASSWORD`, wrong `KEY_ALIAS`, or corrupted `KEYSTORE_BASE64` | Re-encode `.jks` cleanly without spaces/newlines and verify locally with `keytool -list` |
| `KEY_ALIAS must match signingConfigs.release ('upload')` | `KEY_ALIAS` secret or keystore alias is not `upload` | Set `KEY_ALIAS=upload` and ensure the keystore contains alias `upload` |
| `Tag version '...' does not match app/build.gradle.kts versionName` | Pushed tag `vX.Y.Z` before updating `versionName` | Delete the local/remote tag, update `app/build.gradle.kts`, commit, and re-tag |
| `versionCode (...) must be strictly greater than previous release` | Forgot to increment `versionCode` | Bump `versionCode` in `app/build.gradle.kts`, commit, and re-tag |
| `GitHub Release '...' already exists` | Re-pushing an already released tag | Never overwrite published releases; bump version and tag a new release |
| `Multiple APKs exist in 'apk' ... Refusing to guess` | `apk/` has multiple `.apk` files and `apk/MacroX-release.apk` (or `FALLBACK_APK_FILENAME`) is missing | Place the intended signed release APK at `apk/MacroX-release.apk` or set `FALLBACK_APK_FILENAME` |
| `Only '...' exists in 'apk', which is a debug/unsigned APK` | Only a debug APK exists in `apk/` when primary build failed | Replace with a properly signed release APK or fix the primary build error shown in `primary-build.log` |
| `signing certificate SHA-256 ... does not match` | Fallback APK in `apk/` was signed with a different/wrong key | Re-sign or rebuild the fallback APK with the exact production `KEYSTORE_BASE64` key |
| `Unit tests` or `Android Lint` failed | Regression or Lint error in code | Inspect `macrox-ci-reports` or `macrox-release-logs-<tag>` workflow artifacts |
| `Release APK is signed with the Android Debug certificate` | Debug keystore encoded into `KEYSTORE_BASE64` by mistake | Replace `KEYSTORE_BASE64` with your production release keystore |
