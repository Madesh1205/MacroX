package com.example.update

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class GitHubReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
)

data class GitHubReleaseCandidate(
    val tagName: String,
    val releaseName: String,
    val publishedAt: String,
    val body: String,
    val apkAssets: List<GitHubReleaseAsset>,
    val manifestAsset: GitHubReleaseAsset,
)

/**
 * Strictly parses and validates GitHub Releases API payloads and MacroX update manifests.
 * Rejects drafts, prereleases, releases missing a valid APK or manifest, malformed JSON,
 * untrusted download URLs, invalid SHA-256 hashes, and mismatched package IDs.
 */
object UpdateManifestParser {

    const val SUPPORTED_SCHEMA_VERSION = 1

    /**
     * Selects the latest eligible stable release from GitHub's `GET /repos/{owner}/{repo}/releases`
     * JSON array.
     *
     * Rules:
     * - Ignores `draft == true`
     * - Ignores `prerelease == true`
     * - Ignores releases without at least one valid `.apk` asset hosted on an allowlisted HTTPS URL
     * - Ignores releases without a valid `macrox-update-manifest.json` asset hosted on an allowlisted HTTPS URL
     */
    fun selectLatestStableRelease(releasesJson: String): GitHubReleaseCandidate? {
        if (releasesJson.length > UpdateUrlValidator.MAX_RELEASES_JSON_BYTES) {
            throw IllegalArgumentException("GitHub releases response exceeds size limit.")
        }
        val array = JSONArray(releasesJson)
        for (i in 0 until array.length()) {
            val releaseObj = array.optJSONObject(i) ?: continue
            if (releaseObj.optBoolean("draft", false)) continue
            if (releaseObj.optBoolean("prerelease", false)) continue

            val assetsArray = releaseObj.optJSONArray("assets") ?: continue
            val apkAssets = mutableListOf<GitHubReleaseAsset>()
            var manifestAsset: GitHubReleaseAsset? = null

            for (j in 0 until assetsArray.length()) {
                val assetObj = assetsArray.optJSONObject(j) ?: continue
                val name = assetObj.optString("name", "").trim()
                val url = assetObj.optString("browser_download_url", "").trim()
                val size = assetObj.optLong("size", -1L)

                if (name.isEmpty() || size <= 0L || !UpdateUrlValidator.isAllowedGitHubHttpsUrl(url)) {
                    continue
                }

                when {
                    name.equals(UpdateUrlValidator.MANIFEST_ASSET_NAME, ignoreCase = false) -> {
                        if (size <= UpdateUrlValidator.MAX_MANIFEST_JSON_BYTES) {
                            manifestAsset = GitHubReleaseAsset(name, url, size)
                        }
                    }

                    UpdateUrlValidator.isSafeApkFileName(name) -> {
                        if (size <= UpdateUrlValidator.MAX_APK_SIZE_BYTES) {
                            apkAssets += GitHubReleaseAsset(name, url, size)
                        }
                    }
                }
            }

            if (apkAssets.isNotEmpty() && manifestAsset != null) {
                return GitHubReleaseCandidate(
                    tagName = releaseObj.optString("tag_name", "").trim(),
                    releaseName = releaseObj.optString("name", "").trim(),
                    publishedAt = releaseObj.optString("published_at", "").trim(),
                    body = releaseObj.optString("body", "").trim(),
                    apkAssets = apkAssets,
                    manifestAsset = manifestAsset,
                )
            }
        }
        return null
    }

    /**
     * Parses and strictly validates `macrox-update-manifest.json`.
     */
    fun parseManifestJson(
        manifestJson: String,
        expectedPackageId: String,
    ): UpdateManifest {
        if (manifestJson.isBlank()) {
            throw IllegalArgumentException("Update manifest is empty.")
        }
        if (manifestJson.length > UpdateUrlValidator.MAX_MANIFEST_JSON_BYTES) {
            throw IllegalArgumentException("Update manifest exceeds size limit.")
        }

        val obj = JSONObject(manifestJson)

        val schemaVersion = obj.optInt("schemaVersion", -1)
        if (schemaVersion != SUPPORTED_SCHEMA_VERSION) {
            throw IllegalArgumentException("Unsupported manifest schemaVersion: $schemaVersion")
        }

        val packageId = obj.optString("packageId", "").trim()
        if (packageId != expectedPackageId) {
            throw IllegalArgumentException("Manifest packageId '$packageId' does not match '$expectedPackageId'.")
        }

        val versionName = obj.optString("versionName", "").trim()
        if (versionName.isEmpty() || versionName.length > 64) {
            throw IllegalArgumentException("Manifest versionName is missing or invalid.")
        }

        val versionCode = obj.optInt("versionCode", -1)
        if (versionCode <= 0) {
            throw IllegalArgumentException("Manifest versionCode must be positive.")
        }

        val apkFileName = obj.optString("apkFileName", "").trim()
        if (!UpdateUrlValidator.isSafeApkFileName(apkFileName)) {
            throw IllegalArgumentException("Manifest apkFileName '$apkFileName' is invalid.")
        }

        val apkDownloadUrl = obj.optString("apkDownloadUrl", "").trim()
        if (!UpdateUrlValidator.isAllowedGitHubHttpsUrl(apkDownloadUrl)) {
            throw IllegalArgumentException("Manifest apkDownloadUrl is not an allowlisted HTTPS GitHub URL.")
        }

        val apkSizeBytes = obj.optLong("apkSizeBytes", -1L)
        if (apkSizeBytes <= 0L || apkSizeBytes > UpdateUrlValidator.MAX_APK_SIZE_BYTES) {
            throw IllegalArgumentException("Manifest apkSizeBytes ($apkSizeBytes) is out of safe bounds.")
        }

        val sha256 = obj.optString("sha256", "").trim().lowercase(Locale.US)
        if (!UpdateUrlValidator.isValidSha256(sha256)) {
            throw IllegalArgumentException("Manifest sha256 is missing or malformed.")
        }

        val releaseDate = obj.optString("releaseDate", "").trim()
        if (releaseDate.isEmpty() || releaseDate.length > 64) {
            throw IllegalArgumentException("Manifest releaseDate is missing.")
        }

        val minSupported = obj.optInt("minSupportedVersionCode", 0)
        if (minSupported < 0 || minSupported > versionCode) {
            throw IllegalArgumentException("Manifest minSupportedVersionCode ($minSupported) is invalid.")
        }

        val isCritical = obj.optBoolean("isCritical", false)
        val criticalReason = obj.optString("criticalReason", "").trim().take(500)
        val releaseNotes = obj.optString("releaseNotes", "").trim().take(16_000)

        return UpdateManifest(
            schemaVersion = schemaVersion,
            packageId = packageId,
            versionName = versionName,
            versionCode = versionCode,
            apkFileName = apkFileName,
            apkDownloadUrl = apkDownloadUrl,
            apkSizeBytes = apkSizeBytes,
            sha256 = sha256,
            releaseNotes = releaseNotes,
            releaseDate = releaseDate,
            minSupportedVersionCode = minSupported,
            isCritical = isCritical,
            criticalReason = criticalReason,
        )
    }

    /**
     * Serializes a validated [UpdateManifest] back to JSON for local DataStore caching.
     */
    fun toJson(manifest: UpdateManifest): String {
        return JSONObject().apply {
            put("schemaVersion", manifest.schemaVersion)
            put("packageId", manifest.packageId)
            put("versionName", manifest.versionName)
            put("versionCode", manifest.versionCode)
            put("apkFileName", manifest.apkFileName)
            put("apkDownloadUrl", manifest.apkDownloadUrl)
            put("apkSizeBytes", manifest.apkSizeBytes)
            put("sha256", manifest.sha256)
            put("releaseNotes", manifest.releaseNotes)
            put("releaseDate", manifest.releaseDate)
            put("minSupportedVersionCode", manifest.minSupportedVersionCode)
            put("isCritical", manifest.isCritical)
            put("criticalReason", manifest.criticalReason)
        }.toString()
    }

    /**
     * Cross-checks that the APK referenced in the manifest actually belongs to the same
     * GitHub Release and matches its reported size.
     */
    fun crossVerifyWithRelease(
        manifest: UpdateManifest,
        candidate: GitHubReleaseCandidate,
    ): UpdateManifest {
        val matchingAsset = candidate.apkAssets.firstOrNull { it.name == manifest.apkFileName }
            ?: throw IllegalArgumentException(
                "Manifest APK '${manifest.apkFileName}' is not attached to release '${candidate.tagName}'."
            )
        if (matchingAsset.sizeBytes != manifest.apkSizeBytes) {
            throw IllegalArgumentException(
                "Manifest apkSizeBytes (${manifest.apkSizeBytes}) does not match GitHub asset size (${matchingAsset.sizeBytes})."
            )
        }
        val effectiveNotes = manifest.releaseNotes.ifBlank { candidate.body }
        val effectiveDate = manifest.releaseDate.ifBlank { candidate.publishedAt }
        return manifest.copy(
            apkDownloadUrl = matchingAsset.downloadUrl,
            releaseNotes = effectiveNotes,
            releaseDate = effectiveDate,
        )
    }
}
