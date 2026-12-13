# MacroX Automated Build & GitHub Releases Guide

MacroX uses two GitHub Actions workflows to validate changes and publish signed Android release APKs without ever committing signing keys or passwords to the repository:

- **Continuous Integration (`.github/workflows/ci.yml`):** Runs on pushes and pull requests. Compiles the app (`:app:assembleDebug` and test sources), runs unit tests (`:app:testDebugUnitTest`), and runs Android Lint (`:app:lintDebug`). It never creates or publishes GitHub Releases.
- **Automated Release (`.github/workflows/release.yml`):** Runs when a version tag matching `v*` (for example `v1.4.0`) is pushed, or when triggered manually via **Actions -> MacroX Release Pipeline -> Run workflow** (`workflow_dispatch`) with an existing tag. It checks out the exact tagged commit, runs mandatory unit tests (`:app:testDebugUnitTest`) and release lint (`:app:lintRelease`), builds and signs the release APK (`:app:assembleRelease`), verifies the APK signature and manifest metadata (`apksigner` and `aapt2`), generates release notes from Git history, and publishes **`MacroX-vX.Y.Z-release.apk`** to a GitHub Release titled **`MacroX vX.Y.Z`** (`Fresh Build`). If the primary Gradle build, test, lint, or primary validation step fails, it safely falls back to a strictly verified pre-built production release APK committed inside `apk/` of that tagged commit (`Fallback Build`).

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
3. **Trigger a release from your phone (Termux or GitHub tag):**
   - Push a tag (`git tag -a v1.4.0 -m "MacroX v1.4.0" && git push origin v1.4.0`) after updating `app/build.gradle.kts` (`versionCode` + `versionName`).
   - Do **not** use "Draft a new release" in GitHub UI to create the tag, because creating an empty release manually first causes `release.yml` to abort to protect against overwriting an existing release.

> **Important:** `release.yml` intentionally never generates a fallback keystore. If any signing secret is missing or invalid, or if the certificate matches `CN=Android Debug`, the workflow aborts before publishing.

---

## 3. Automatic APK Fallback (`apk/`)

When a `vX.Y.Z` tag runs `.github/workflows/release.yml`:

1. **Primary Release (`Fresh Build`):**
   - Checks out the exact tagged commit (`refs/tags/<tag>^{commit}`), verifies the signing keystore (`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS=upload`, and `KEY_PASSWORD`), and runs `:app:testDebugUnitTest`, `:app:lintRelease`, `:app:assembleRelease`, and `.github/scripts/release_apk_validator.py validate`.
   - If all pass, publishes the freshly compiled APK as **`MacroX-vX.Y.Z-release.apk`** with **`Fresh Build`** status.
2. **Fallback Release (`Fallback Build`):**
   - Triggers **only** if a build-related primary step fails (unit tests, release lint, `:app:assembleRelease`, or primary APK validation) **after** signing secrets/keystore validation has succeeded.
   - Inspects the `apk/` directory **inside the checked-out tagged commit** and looks for **`apk/MacroX-release.apk`** (or the `fallback_apk_filename` workflow input / `FALLBACK_APK_FILENAME` repository variable). Because `release.yml` checks out the exact tagged commit, any fallback APK must already be committed inside `apk/` of that tag before running the workflow—files added later on `main` are not included unless tagged.
   - Never commits, renames, or disguises a debug APK as a release APK. For example, `apk/MacroX-v1.3.5-debug.apk` is intentionally rejected both by filename and by `application-debuggable` / `CN=Android Debug` certificate verification.
   - If multiple APKs exist in `apk/` and the explicitly configured filename is missing, fallback **fails safely** rather than guessing an arbitrary APK.
   - Before publishing, `.github/scripts/release_apk_validator.py select-fallback` enforces ALL of these checks:
     - APK exists, is non-empty (`>= 1 MB`), and passes ZIP/APK integrity (`AndroidManifest.xml`, `resources.arsc`, `classes.dex`).
     - Filename is not a debug/unsigned APK and `aapt2 dump badging` confirms `application-debuggable` is absent.
     - `apksigner verify` passes, the certificate is not `CN=Android Debug`, and its **SHA-256 fingerprint strictly matches** your production `KEYSTORE_BASE64` certificate.
     - Package ID equals `com.aistudio.gamemacro.kqvnpx`, app label equals `MacroX`, and `MainActivity` is present.
     - `versionName` matches the release tag `X.Y.Z` and `versionCode` is valid (`>= app/build.gradle.kts versionCode` and strictly greater than the previous `v*` tag's `versionCode`).
   - Publishes **`MacroX-vX.Y.Z-release.apk`** with **`Fallback Build`** clearly stated in both the GitHub Release notes and the GitHub Actions job summary, together with the original primary failure reason and selected fallback source path.
   - Uploads both `primary-build.log` and `fallback.log` (plus unit test and release lint reports) as workflow artifacts (`macrox-release-logs-<tag>`).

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

### Manual Release Testing (`workflow_dispatch`)

You can manually run or re-run `.github/workflows/release.yml` for an existing unreleased tag from the GitHub web UI (useful on mobile or when retrying after fixing secrets):

1. Ensure the target tag (for example `v1.3.5` or `v1.4.0`) already exists in the repository and points to a commit whose `app/build.gradle.kts` `versionName` matches the tag.
2. Open **Actions -> MacroX Release Pipeline -> Run workflow**.
3. Enter `release_tag` (for example `v1.3.5`) and optionally override `fallback_apk_filename` (for example `MacroX-release.apk`).
4. Click **Run workflow**.

The workflow checks out that exact tag commit, runs all tag/version/signing/release-existence checks, and will still refuse to overwrite if a GitHub Release for that tag already exists.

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
| `KEYSTORE_BASE64 is not valid Base64 data` or `Failed to open decoded keystore` | Wrong `KEYSTORE_PASSWORD` or corrupted/truncated `KEYSTORE_BASE64` | Re-encode `.jks` cleanly without spaces/newlines (`base64 -w 0`) and re-check `KEYSTORE_PASSWORD` |
| `Keystore opened successfully, but alias '...' was not found` | Alias in `.jks` doesn't match `KEY_ALIAS` | Run `keytool -list -v` on your keystore and rename/ensure alias `upload` exists |
| `KEY_PASSWORD failed to unlock private key alias` | Wrong `KEY_PASSWORD` secret | Update `KEY_PASSWORD` in GitHub Secrets to match the key password of alias `upload` |
| `KEY_ALIAS is '...', but app/build.gradle.kts signingConfigs.release requires keyAlias 'upload'` | `KEY_ALIAS` secret is not `upload` | Set `KEY_ALIAS=upload` and ensure the keystore contains alias `upload` |
| `Git tag '...' does not exist in the repository` | Entered an untagged version in `workflow_dispatch` | Create and push the `vX.Y.Z` tag pointing to the target release commit first |
| `Tag version '...' does not match tagged app/build.gradle.kts versionName` | Pushed tag `vX.Y.Z` before updating `versionName` | Delete the local/remote tag, update `app/build.gradle.kts`, commit, and re-tag |
| `versionCode (...) must be strictly greater than previous release` | Forgot to increment `versionCode` | Bump `versionCode` in `app/build.gradle.kts`, commit, and re-tag |
| `GitHub Release '...' already exists` | Re-pushing or manually dispatching an already released tag | Never overwrite published releases; bump version and tag a new release |
| `Multiple APKs exist in 'apk' ... Refusing to guess` | `apk/` has multiple `.apk` files and `apk/MacroX-release.apk` (or `FALLBACK_APK_FILENAME`) is missing | Commit the intended signed release APK at `apk/MacroX-release.apk` (or set `FALLBACK_APK_FILENAME`) in the tagged commit |
| `Only '...' exists in 'apk', which is a debug/unsigned APK` | Only a debug APK (e.g. `MacroX-v1.3.5-debug.apk`) exists in `apk/` when primary build failed | Commit a genuinely signed release APK at `apk/MacroX-release.apk` in the tagged commit, or resolve the primary build failure shown in `primary-build.log` |
| `signing certificate SHA-256 ... does not match` | Fallback APK in `apk/` was signed with a different/wrong key | Re-sign or rebuild the fallback APK with the exact production `KEYSTORE_BASE64` key |
| `Unit tests` or `Android Lint` failed | Regression or Lint error in code | Inspect `macrox-ci-reports` or `macrox-release-logs-<tag>` workflow artifacts |
| `Release APK is signed with the Android Debug certificate` | Debug keystore encoded into `KEYSTORE_BASE64` by mistake | Replace `KEYSTORE_BASE64` with your production release keystore |
