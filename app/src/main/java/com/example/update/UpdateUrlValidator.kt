package com.example.update

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.net.URI
import java.util.Locale

/**
 * Security validation helpers for update URLs, hashes, and local update file confinement.
 */
object UpdateUrlValidator {

    const val MANIFEST_ASSET_NAME = "macrox-update-manifest.json"
    const val MAX_APK_SIZE_BYTES = 150L * 1024L * 1024L // 150 MB hard ceiling
    const val MAX_RELEASES_JSON_BYTES = 512 * 1024 // 512 KB cap
    const val MAX_MANIFEST_JSON_BYTES = 256 * 1024 // 256 KB cap
    const val MAX_REDIRECTS = 5

    private val ALLOWED_HOSTS = setOf(
        "api.github.com",
        "github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "raw.githubusercontent.com",
    )

    private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
    private val SAFE_APK_NAME_REGEX = Regex("^[A-Za-z0-9._-]+\\.apk$")
    private val SAFE_MANIFEST_REF_REGEX = Regex("^macrox_update_v(\\d+)\\.manifest\\.json$")

    /**
     * Strictly allows HTTPS URLs pointing exclusively to official GitHub release hosts.
     * Prevents SSRF, cleartext HTTP downgrades, and third-party redirect hijacking.
     */
    fun isAllowedGitHubHttpsUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.length > 2048) return false
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return false
        }
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        if (scheme != "https") return false
        if (uri.userInfo != null) return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        if (host !in ALLOWED_HOSTS) return false
        if (uri.port != -1 && uri.port != 443) return false
        return true
    }

    /**
     * Resolves an HTTP redirect `Location` header (relative or absolute per RFC 9110) against
     * `baseUrl`, then enforces strict HTTPS + GitHub host allowlist validation on the resolved URL.
     * Returns the validated absolute URL or `null` if malformed, downgraded, or untrusted.
     */
    fun resolveAndValidateRedirectUrl(baseUrl: String, location: String): String? {
        val trimmedLocation = location.trim()
        if (trimmedLocation.isEmpty() || trimmedLocation.length > 2048) return null
        val parsedBase = baseUrl.trim().toHttpUrlOrNull() ?: return null
        val resolved = parsedBase.resolve(trimmedLocation) ?: return null
        val resolvedString = resolved.toString()
        return if (isAllowedGitHubHttpsUrl(resolvedString)) resolvedString else null
    }

    fun isValidSha256(value: String): Boolean {
        return SHA256_REGEX.matches(value.trim().lowercase(Locale.US))
    }

    fun isSafeApkFileName(fileName: String): Boolean {
        val trimmed = fileName.trim()
        if (trimmed.isEmpty() || trimmed.contains("..") || trimmed.contains("/") || trimmed.contains("\\")) {
            return false
        }
        return SAFE_APK_NAME_REGEX.matches(trimmed)
    }

    fun isSafeManifestRefFileName(fileName: String): Boolean {
        val trimmed = fileName.trim()
        if (trimmed.isEmpty() || trimmed.contains("..") || trimmed.contains("/") || trimmed.contains("\\")) {
            return false
        }
        return SAFE_MANIFEST_REF_REGEX.matches(trimmed)
    }

    /**
     * Returns the app-private updates cache directory (`cacheDir/updates`), excluded from
     * Android Auto Backup and explicitly confined in `res/xml/update_file_paths.xml`.
     */
    fun updatesDirectory(cacheDir: File): File {
        val dir = File(cacheDir, "updates")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    /**
     * Derives a safe, deterministic local filename from the verified integer versionCode
     * rather than trusting remote filenames as filesystem paths.
     */
    fun targetApkFile(cacheDir: File, versionCode: Int): File {
        require(versionCode > 0) { "versionCode must be positive" }
        val dir = updatesDirectory(cacheDir)
        return File(dir, "macrox_update_v$versionCode.apk")
    }

    fun partialApkFile(cacheDir: File, versionCode: Int): File {
        require(versionCode > 0) { "versionCode must be positive" }
        val dir = updatesDirectory(cacheDir)
        return File(dir, "macrox_update_v$versionCode.apk.part")
    }

    /**
     * Confined local file storing the validated download manifest JSON referenced by WorkManager
     * input Data so WorkManager Data stays well below its 10,240-byte serialization ceiling.
     */
    fun manifestRefFile(cacheDir: File, versionCode: Int): File {
        require(versionCode > 0) { "versionCode must be positive" }
        val dir = updatesDirectory(cacheDir)
        return File(dir, "macrox_update_v$versionCode.manifest.json")
    }

    /**
     * Verifies `candidate` resolves strictly inside `updatesDirectory(cacheDir)`.
     */
    fun isConfinedToUpdatesDir(cacheDir: File, candidate: File): Boolean {
        return try {
            val baseCanonical = updatesDirectory(cacheDir).canonicalPath
            val fileCanonical = candidate.canonicalPath
            fileCanonical.startsWith("$baseCanonical${File.separator}")
        } catch (_: Exception) {
            false
        }
    }
}

