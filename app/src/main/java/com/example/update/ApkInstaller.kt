package com.example.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

sealed interface ApkInstallLaunchResult {
    data object Launched : ApkInstallLaunchResult
    data object PermissionRequired : ApkInstallLaunchResult
    data class Failed(val kind: UpdateErrorKind, val message: String) : ApkInstallLaunchResult
}

/**
 * Handles Android-compliant APK installation via `FileProvider` and the standard Android
 * PackageInstaller UI (`Intent.ACTION_VIEW` with `FLAG_GRANT_READ_URI_PERMISSION`).
 * Never attempts silent installation or bypasses Android's user confirmation flow.
 */
interface ApkInstaller {
    fun canRequestPackageInstalls(): Boolean
    fun buildUnknownSourcesSettingsIntent(): Intent
    fun openUnknownSourcesSettings(): Boolean
    fun launchInstaller(apkFile: File): ApkInstallLaunchResult
}

class AndroidApkInstaller(
    private val context: Context,
) : ApkInstaller {

    override fun canRequestPackageInstalls(): Boolean {
        return try {
            context.packageManager.canRequestPackageInstalls()
        } catch (_: Exception) {
            false
        }
    }

    override fun buildUnknownSourcesSettingsIntent(): Intent {
        return Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    override fun openUnknownSourcesSettings(): Boolean {
        return try {
            context.startActivity(buildUnknownSourcesSettingsIntent())
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun launchInstaller(apkFile: File): ApkInstallLaunchResult {
        if (!canRequestPackageInstalls()) {
            return ApkInstallLaunchResult.PermissionRequired
        }
        if (!apkFile.exists() || !apkFile.isFile) {
            return ApkInstallLaunchResult.Failed(
                UpdateErrorKind.INSTALL_LAUNCH_FAILED,
                "Verified update file is no longer available. Please download again."
            )
        }
        if (!UpdateUrlValidator.isConfinedToUpdatesDir(context.cacheDir, apkFile)) {
            return ApkInstallLaunchResult.Failed(
                UpdateErrorKind.INTEGRITY_MISMATCH,
                "Blocked install request for file outside MacroX updates directory."
            )
        }

        val authority = "${context.packageName}.fileprovider"
        val contentUri = try {
            FileProvider.getUriForFile(context, authority, apkFile)
        } catch (e: Exception) {
            return ApkInstallLaunchResult.Failed(
                UpdateErrorKind.INSTALL_LAUNCH_FAILED,
                "Could not prepare secure FileProvider URI: ${e.message ?: "unknown error"}"
            )
        }

        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        }

        return try {
            context.startActivity(installIntent)
            ApkInstallLaunchResult.Launched
        } catch (_: ActivityNotFoundException) {
            ApkInstallLaunchResult.Failed(
                UpdateErrorKind.INSTALL_LAUNCH_FAILED,
                "No Android package installer activity was found on this device."
            )
        } catch (e: SecurityException) {
            ApkInstallLaunchResult.Failed(
                UpdateErrorKind.INSTALL_LAUNCH_FAILED,
                "Android denied launching the package installer: ${e.message ?: "permission error"}"
            )
        }
    }
}
