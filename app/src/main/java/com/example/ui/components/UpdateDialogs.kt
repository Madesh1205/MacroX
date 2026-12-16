package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.ui.theme.BrightPurple
import com.example.ui.theme.ElectricPurple
import com.example.ui.theme.PurpleSubtle
import com.example.ui.theme.StatusError
import com.example.ui.theme.StatusSuccess
import com.example.ui.theme.StatusWarning
import com.example.ui.theme.SurfaceDivider
import com.example.ui.theme.SurfaceElevated
import com.example.ui.theme.SurfacePrimary
import com.example.ui.theme.SurfaceSecondary
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.update.UpdateDownloadState
import com.example.update.UpdateFormatters
import com.example.update.UpdateManifest
import com.example.update.UpdateUiState

/**
 * Polished Material 3 update dialog shown when a newer verified MacroX release is available.
 * Clearly distinguishes optional vs critical updates without trapping the user.
 */
@Composable
fun AppUpdateDialog(
    uiState: UpdateUiState,
    manifest: UpdateManifest,
    onUpdateNow: () -> Unit,
    onCancelDownload: () -> Unit,
    onInstallNow: () -> Unit,
    onDismissLater: () -> Unit,
) {
    val isCritical = manifest.isCriticalFor(uiState.installedVersionCode)
    val downloadState = uiState.downloadState
    val badgeColor = if (isCritical) StatusWarning else BrightPurple
    val badgeBg = if (isCritical) StatusWarning.copy(alpha = 0.16f) else PurpleSubtle

    Dialog(
        onDismissRequest = {
            if (!uiState.isDownloadActive) {
                onDismissLater()
            }
        },
        properties = DialogProperties(
            dismissOnBackPress = !uiState.isDownloadActive,
            dismissOnClickOutside = !uiState.isDownloadActive,
        )
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, SurfaceElevated, RoundedCornerShape(20.dp))
                .testTag("app_update_dialog"),
            shape = RoundedCornerShape(20.dp),
            color = SurfacePrimary,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Badge + Title
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(badgeBg)
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = if (isCritical) {
                                stringResource(R.string.update_critical_badge)
                            } else {
                                stringResource(R.string.update_optional_badge)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = badgeColor,
                            modifier = Modifier.testTag("update_dialog_severity_badge"),
                        )
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = if (isCritical) {
                            stringResource(R.string.update_critical_title)
                        } else {
                            stringResource(R.string.update_available_title)
                        },
                        style = MaterialTheme.typography.titleLarge,
                        color = TextPrimary,
                    )
                    Text(
                        text = "v${uiState.installedVersionName}  →  v${manifest.versionName} (Build ${manifest.versionCode})",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = BrightPurple,
                        modifier = Modifier.testTag("update_dialog_version_summary"),
                    )
                }

                // Release Metadata Pills (Date + Size)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(SurfaceSecondary)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column {
                        Text(
                            text = "Release Date",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextMuted,
                        )
                        Text(
                            text = UpdateFormatters.formatIsoDate(manifest.releaseDate),
                            style = MaterialTheme.typography.bodySmall,
                            color = TextPrimary,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = "Download Size",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextMuted,
                        )
                        Text(
                            text = UpdateFormatters.formatBytes(manifest.apkSizeBytes),
                            style = MaterialTheme.typography.bodySmall,
                            color = TextPrimary,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }

                if (isCritical && manifest.criticalReason.isNotBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(StatusWarning.copy(alpha = 0.12f))
                            .border(1.dp, StatusWarning.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Warning,
                            contentDescription = "Important update notice",
                            tint = StatusWarning,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = manifest.criticalReason,
                            style = MaterialTheme.typography.bodySmall,
                            color = TextPrimary,
                        )
                    }
                }

                // Scrollable Release Notes
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.update_release_notes_header),
                        style = MaterialTheme.typography.labelMedium,
                        color = TextSecondary,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 64.dp, max = 180.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(SurfaceSecondary)
                            .border(1.dp, SurfaceDivider, RoundedCornerShape(12.dp))
                            .padding(12.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            text = manifest.releaseNotes.ifBlank {
                                "Stability improvements, bug fixes, and performance optimizations."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary,
                        )
                    }
                }

                // Download / Verification / Error Progress Section
                when (downloadState) {
                    is UpdateDownloadState.Enqueued -> {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "Starting secure HTTPS download…",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextPrimary,
                            )
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(4.dp)),
                                color = ElectricPurple,
                                trackColor = SurfaceElevated,
                            )
                        }
                    }

                    is UpdateDownloadState.Downloading -> {
                        val total = if (downloadState.totalBytes > 0L) downloadState.totalBytes else manifest.apkSizeBytes
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "Downloading… ${downloadState.percent}%",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextPrimary,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = "${UpdateFormatters.formatBytes(downloadState.downloadedBytes)} / ${UpdateFormatters.formatBytes(total)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondary,
                                )
                            }
                            LinearProgressIndicator(
                                progress = { downloadState.progressFraction },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(4.dp)),
                                color = ElectricPurple,
                                trackColor = SurfaceElevated,
                            )
                        }
                    }

                    is UpdateDownloadState.Verifying -> {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = stringResource(R.string.update_verifying_status),
                                style = MaterialTheme.typography.bodySmall,
                                color = BrightPurple,
                            )
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(4.dp)),
                                color = BrightPurple,
                                trackColor = SurfaceElevated,
                            )
                        }
                    }

                    is UpdateDownloadState.ReadyToInstall -> {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(StatusSuccess.copy(alpha = 0.14f))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.CheckCircle,
                                contentDescription = "Verified update",
                                tint = StatusSuccess,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = stringResource(R.string.update_ready_to_install),
                                style = MaterialTheme.typography.bodySmall,
                                color = StatusSuccess,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }

                    is UpdateDownloadState.Failed -> {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(StatusError.copy(alpha = 0.14f))
                                .border(1.dp, StatusError.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.Top,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Warning,
                                contentDescription = "Update error",
                                tint = StatusError,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = downloadState.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = StatusError,
                                modifier = Modifier.testTag("update_dialog_error_text"),
                            )
                        }
                    }

                    is UpdateDownloadState.Cancelled -> {
                        Text(
                            text = "Download cancelled. Tap Update Now to download again.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextMuted,
                        )
                    }

                    UpdateDownloadState.Idle -> Unit
                }

                // Action Buttons (48dp min touch targets)
                when (downloadState) {
                    is UpdateDownloadState.Enqueued,
                    is UpdateDownloadState.Downloading -> {
                        OutlinedButton(
                            onClick = onCancelDownload,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("update_dialog_cancel_btn"),
                            border = ButtonDefaults.outlinedButtonBorder(enabled = true).copy(
                                brush = SolidColor(StatusError.copy(alpha = 0.6f))
                            ),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = StatusError),
                        ) {
                            Text(stringResource(R.string.update_cancel_button))
                        }
                    }

                    is UpdateDownloadState.Verifying -> {
                        Text(
                            text = "Please wait while MacroX verifies file integrity…",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextMuted,
                        )
                    }

                    is UpdateDownloadState.ReadyToInstall -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            TextButton(
                                onClick = onDismissLater,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("update_dialog_later_btn"),
                            ) {
                                Text(stringResource(R.string.update_later_button), color = TextSecondary)
                            }
                            Button(
                                onClick = onInstallNow,
                                modifier = Modifier
                                    .weight(1.4f)
                                    .heightIn(min = 48.dp)
                                    .testTag("update_dialog_install_now_btn"),
                                colors = ButtonDefaults.buttonColors(containerColor = ElectricPurple),
                            ) {
                                Text(stringResource(R.string.update_install_now_button), color = TextPrimary)
                            }
                        }
                    }

                    is UpdateDownloadState.Failed -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            TextButton(
                                onClick = onDismissLater,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("update_dialog_later_btn"),
                            ) {
                                Text(stringResource(R.string.update_later_button), color = TextSecondary)
                            }
                            Button(
                                onClick = onUpdateNow,
                                modifier = Modifier
                                    .weight(1.4f)
                                    .heightIn(min = 48.dp)
                                    .testTag("update_dialog_retry_btn"),
                                colors = ButtonDefaults.buttonColors(containerColor = ElectricPurple),
                            ) {
                                Text(stringResource(R.string.update_retry_button), color = TextPrimary)
                            }
                        }
                    }

                    UpdateDownloadState.Idle,
                    UpdateDownloadState.Cancelled -> {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            TextButton(
                                onClick = onDismissLater,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("update_dialog_later_btn"),
                            ) {
                                Text(stringResource(R.string.update_later_button), color = TextSecondary)
                            }
                            Button(
                                onClick = onUpdateNow,
                                modifier = Modifier
                                    .weight(1.4f)
                                    .heightIn(min = 48.dp)
                                    .testTag("update_dialog_update_now_btn"),
                                colors = ButtonDefaults.buttonColors(containerColor = ElectricPurple),
                            ) {
                                Text(stringResource(R.string.update_now_button), color = TextPrimary)
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Clear guidance dialog when Android's "Install unknown apps" permission is not yet enabled
 * for MacroX, deep-linking straight to `Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES`.
 */
@Composable
fun InstallPermissionRequiredDialog(
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, SurfaceElevated, RoundedCornerShape(20.dp))
                .testTag("install_permission_dialog"),
            shape = RoundedCornerShape(20.dp),
            color = SurfacePrimary,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Info,
                        contentDescription = "Install permission required",
                        tint = BrightPurple,
                        modifier = Modifier.size(22.dp),
                    )
                    Text(
                        text = stringResource(R.string.update_install_permission_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary,
                    )
                }

                Text(
                    text = stringResource(R.string.update_install_permission_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(SurfaceSecondary)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "1. Tap Open Install Settings below",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextPrimary,
                    )
                    Text(
                        text = "2. Enable \"Allow from this source\" for MacroX",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextPrimary,
                    )
                    Text(
                        text = "3. Return to MacroX — the verified installer will open automatically",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextPrimary,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("install_perm_cancel_btn"),
                    ) {
                        Text("Cancel", color = TextSecondary)
                    }
                    Button(
                        onClick = onOpenSettings,
                        modifier = Modifier
                            .weight(1.5f)
                            .heightIn(min = 48.dp)
                            .testTag("install_perm_open_settings_btn"),
                        colors = ButtonDefaults.buttonColors(containerColor = ElectricPurple),
                    ) {
                        Text(stringResource(R.string.update_open_settings_button), color = TextPrimary)
                    }
                }
            }
        }
    }
}

/**
 * Persistent update indicator and manual "Check for updates" panel rendered inside
 * Settings -> About MacroX. Remains visible even if the user dismissed the dialog with "Later".
 */
@Composable
fun SettingsAboutUpdatePanel(
    uiState: UpdateUiState,
    onCheckForUpdates: () -> Unit,
    onOpenUpdateDialog: () -> Unit,
    onInstallReadyUpdate: () -> Unit,
) {
    val available = uiState.availableUpdate
    val hasUpdate = uiState.hasUpdateAvailable && available != null

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (hasUpdate) PurpleSubtle else SurfaceSecondary)
            .border(
                width = 1.dp,
                color = if (hasUpdate) ElectricPurple.copy(alpha = 0.55f) else SurfaceDivider,
                shape = RoundedCornerShape(12.dp),
            )
            .padding(14.dp)
            .testTag("settings_about_update_panel"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.update_section_title),
                    style = MaterialTheme.typography.titleSmall,
                    color = TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = when {
                        uiState.isChecking -> stringResource(R.string.update_checking)
                        hasUpdate -> "New version v${available.versionName} available (${UpdateFormatters.formatBytes(available.apkSizeBytes)})"
                        uiState.errorMessage != null -> uiState.errorMessage
                        uiState.statusMessage != null -> uiState.statusMessage
                        else -> "Last checked: ${UpdateFormatters.formatTimestamp(uiState.lastCheckedAtMs)}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        uiState.errorMessage != null -> StatusError
                        hasUpdate -> BrightPurple
                        else -> TextSecondary
                    },
                    modifier = Modifier.testTag("settings_update_status_text"),
                )
            }

            if (hasUpdate) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (uiState.isCriticalUpdate) StatusWarning.copy(alpha = 0.2f)
                            else ElectricPurple.copy(alpha = 0.25f)
                        )
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                        .testTag("settings_persistent_update_badge")
                ) {
                    Text(
                        text = if (uiState.isCriticalUpdate) "CRITICAL" else "v${available.versionName}",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = if (uiState.isCriticalUpdate) StatusWarning else BrightPurple,
                    )
                }
            }
        }

        if (uiState.downloadState is UpdateDownloadState.Downloading) {
            val dl = uiState.downloadState
            LinearProgressIndicator(
                progress = { dl.progressFraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(RoundedCornerShape(4.dp)),
                color = ElectricPurple,
                trackColor = SurfaceElevated,
            )
        } else if (uiState.downloadState is UpdateDownloadState.Verifying) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(RoundedCornerShape(4.dp)),
                color = BrightPurple,
                trackColor = SurfaceElevated,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(
                onClick = onCheckForUpdates,
                enabled = !uiState.isChecking && !uiState.isDownloadActive,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("settings_check_updates_btn"),
            ) {
                if (uiState.isChecking) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = BrightPurple,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Checking…", color = TextPrimary)
                } else {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = "Check for updates",
                        tint = BrightPurple,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.update_check_button), color = TextPrimary)
                }
            }

            if (hasUpdate) {
                val isReady = uiState.downloadState is UpdateDownloadState.ReadyToInstall
                Button(
                    onClick = if (isReady) onInstallReadyUpdate else onOpenUpdateDialog,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("settings_view_update_btn"),
                    colors = ButtonDefaults.buttonColors(containerColor = ElectricPurple),
                ) {
                    Text(
                        text = if (isReady) {
                            stringResource(R.string.update_install_now_button)
                        } else {
                            stringResource(R.string.update_view_details_button)
                        },
                        color = TextPrimary,
                    )
                }
            }
        }

        if (uiState.lastCheckedAtMs > 0L && (hasUpdate || uiState.errorMessage != null || uiState.statusMessage != null)) {
            Text(
                text = "Last checked: ${UpdateFormatters.formatTimestamp(uiState.lastCheckedAtMs)} • Source: GitHub Releases (${com.example.BuildConfig.GITHUB_UPDATE_REPO})",
                style = MaterialTheme.typography.labelSmall,
                color = TextMuted,
            )
        }
    }
}
