package com.example.update

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt

/**
 * Distribution channel abstraction allowing MacroX to use GitHub Releases direct APK
 * updates today while switching cleanly to Google Play In-App Updates in a future Play edition.
 */
enum class UpdateDistributionChannel {
    GITHUB_DIRECT,
    GOOGLE_PLAY;

    companion object {
        fun fromBuildConfig(value: String): UpdateDistributionChannel {
            return entries.firstOrNull { it.name.equals(value.trim(), ignoreCase = true) }
                ?: GITHUB_DIRECT
        }
    }
}

/**
 * Validated in-app update manifest parsed from `macrox-update-manifest.json`.
 */
data class UpdateManifest(
    val schemaVersion: Int,
    val packageId: String,
    val versionName: String,
    val versionCode: Int,
    val apkFileName: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long,
    val sha256: String,
    val releaseNotes: String,
    val releaseDate: String,
    val minSupportedVersionCode: Int = 0,
    val isCritical: Boolean = false,
    val criticalReason: String = "",
) {
    /**
     * Returns true if this release is marked critical OR the user's installed version
     * falls below `minSupportedVersionCode`.
     */
    fun isCriticalFor(installedVersionCode: Int): Boolean {
        return isCritical || (minSupportedVersionCode > 0 && installedVersionCode < minSupportedVersionCode)
    }
}

enum class UpdateErrorKind {
    OFFLINE,
    RATE_LIMITED,
    NETWORK,
    INVALID_MANIFEST,
    INTEGRITY_MISMATCH,
    SIGNATURE_MISMATCH,
    INSTALL_PERMISSION_REQUIRED,
    INSTALL_LAUNCH_FAILED,
    DOWNLOAD_FAILED,
    CHANNEL_UNSUPPORTED,
}

sealed interface UpdateCheckResult {
    data class UpdateAvailable(
        val manifest: UpdateManifest,
        val fromCache: Boolean = false,
    ) : UpdateCheckResult

    data class UpToDate(
        val latestRemoteVersionName: String? = null,
        val latestRemoteVersionCode: Int? = null,
    ) : UpdateCheckResult

    data class Error(
        val kind: UpdateErrorKind,
        val message: String,
        val retryAfterEpochMs: Long? = null,
    ) : UpdateCheckResult
}

sealed interface UpdateDownloadState {
    data object Idle : UpdateDownloadState
    data object Enqueued : UpdateDownloadState
    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : UpdateDownloadState {
        val progressFraction: Float
            get() = if (totalBytes > 0L) {
                (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }

        val percent: Int
            get() = (progressFraction * 100f).roundToInt().coerceIn(0, 100)
    }

    data object Verifying : UpdateDownloadState

    data class ReadyToInstall(
        val apkFilePath: String,
        val manifest: UpdateManifest,
    ) : UpdateDownloadState

    data object Cancelled : UpdateDownloadState

    data class Failed(
        val kind: UpdateErrorKind,
        val message: String,
    ) : UpdateDownloadState
}

/**
 * UI state observed by MainActivity (update dialogs) and SettingsScreen (About section).
 */
data class UpdateUiState(
    val channel: UpdateDistributionChannel = UpdateDistributionChannel.GITHUB_DIRECT,
    val installedVersionName: String = "",
    val installedVersionCode: Int = 0,
    val isChecking: Boolean = false,
    val lastCheckedAtMs: Long = 0L,
    val availableUpdate: UpdateManifest? = null,
    val downloadState: UpdateDownloadState = UpdateDownloadState.Idle,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val showUpdateDialog: Boolean = false,
    val showInstallPermissionDialog: Boolean = false,
    val canRequestPackageInstalls: Boolean = false,
    val pendingInstallAfterPermission: Boolean = false,
) {
    val hasUpdateAvailable: Boolean
        get() = availableUpdate != null && availableUpdate.versionCode > installedVersionCode

    val isCriticalUpdate: Boolean
        get() = availableUpdate?.isCriticalFor(installedVersionCode) == true

    val isDownloadActive: Boolean
        get() = downloadState is UpdateDownloadState.Enqueued ||
            downloadState is UpdateDownloadState.Downloading ||
            downloadState is UpdateDownloadState.Verifying
}

object UpdateFormatters {
    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    fun formatIsoDate(isoDate: String): String {
        val trimmed = isoDate.trim()
        if (trimmed.isEmpty()) return "Unknown date"
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd",
        )
        for (pattern in patterns) {
            try {
                val parser = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                    isLenient = false
                }
                val parsed = parser.parse(trimmed)
                if (parsed != null) {
                    val out = SimpleDateFormat("MMM d, yyyy", Locale.getDefault())
                    return out.format(parsed)
                }
            } catch (_: Exception) {
                // Try next pattern
            }
        }
        return trimmed
    }

    fun formatTimestamp(epochMs: Long): String {
        if (epochMs <= 0L) return "Never"
        val fmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())
        return fmt.format(Date(epochMs))
    }
}
