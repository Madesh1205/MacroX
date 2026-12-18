package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.direct.DirectConnectionState
import com.example.model.AppSettings
import com.example.ui.components.MacroStatusCard
import com.example.ui.components.MacroXIcons
import com.example.ui.components.PermissionStatusRow
import com.example.ui.components.SecondaryButton
import com.example.ui.theme.BrightPurple
import com.example.ui.theme.ElectricPurple
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.PurpleSubtle
import com.example.ui.theme.StatusError
import com.example.ui.theme.StatusSuccess
import com.example.ui.theme.StatusWarning
import com.example.ui.theme.SurfaceDivider
import com.example.ui.theme.SurfacePrimary
import com.example.ui.theme.SurfaceSecondary
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.ui.viewmodel.DiagnosticsSnapshot
import com.example.util.MacroFormatters

/**
 * Dedicated on-device System & Engine Diagnostics screen.
 * Displays strictly privacy-safe, scrubbed runtime telemetry with zero secrets,
 * session tokens, ADB endpoints/serials, or private storage paths.
 */
@Composable
fun DiagnosticsScreen(
    diagnostics: DiagnosticsSnapshot,
    settings: AppSettings,
    onBack: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onOpenActivationCenter: () -> Unit
) {
    BackHandler(onBack = onBack)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
            .testTag("diagnostics_screen"),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Top Header
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("diagnostics_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back",
                                tint = TextPrimary
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "System & Engine Diagnostics",
                                style = MaterialTheme.typography.titleLarge,
                                color = TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "Local runtime health check · Zero external telemetry",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Spacer(Modifier.width(8.dp))
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = PurpleSubtle,
                        border = BorderStroke(1.dp, ElectricPurple.copy(alpha = 0.45f))
                    ) {
                        Text(
                            text = "ON-DEVICE",
                            style = MaterialTheme.typography.labelSmall,
                            color = BrightPurple,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }
            }

            // 1. App & Device Environment
            item {
                MacroStatusCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("diagnostics_device_card"),
                    containerColor = SurfacePrimary,
                    borderColor = SurfaceDivider
                ) {
                    Text(
                        text = "APP & DEVICE ENVIRONMENT",
                        style = MaterialTheme.typography.labelMedium,
                        color = TextMuted
                    )
                    Spacer(Modifier.height(10.dp))
                    DiagnosticRow(label = "App Build", value = diagnostics.appVersionLabel)
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = SurfaceDivider)
                    DiagnosticRow(
                        label = "Android OS",
                        value = "${diagnostics.androidVersionLabel} (API ${diagnostics.apiLevel})"
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = SurfaceDivider)
                    DiagnosticRow(label = "Device Model", value = diagnostics.deviceModel)
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = SurfaceDivider)
                    DiagnosticRow(
                        label = "Active Game Profile",
                        value = diagnostics.activeProfileName ?: "Default Workspace"
                    )
                }
            }

            // 2. Permissions & Overlay Health
            item {
                val accessibilityHealthValue = when {
                    diagnostics.accessibilityConnected -> "Connected & Ready"
                    diagnostics.accessibilityEnabledInSettings -> "Enabled (Awaiting Bind)"
                    else -> "Disabled"
                }
                MacroStatusCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("diagnostics_permissions_card"),
                    containerColor = SurfacePrimary,
                    borderColor = SurfaceDivider
                ) {
                    Text(
                        text = "PERMISSIONS & OVERLAY HEALTH",
                        style = MaterialTheme.typography.labelMedium,
                        color = TextMuted
                    )
                    Spacer(Modifier.height(10.dp))

                    PermissionStatusRow(
                        title = "Display Over Other Apps",
                        subtitle = if (diagnostics.overlayGranted) "Overlay permission granted" else "Required for floating dock & buttons",
                        isGranted = diagnostics.overlayGranted,
                        actionLabel = if (diagnostics.overlayGranted) "Settings" else "Enable",
                        onActionClick = onOpenOverlaySettings,
                        testTag = "diag_overlay_permission_btn"
                    )

                    Spacer(Modifier.height(10.dp))

                    PermissionStatusRow(
                        title = "Accessibility Service",
                        subtitle = accessibilityHealthValue,
                        isGranted = diagnostics.accessibilityConnected,
                        statusLabel = if (diagnostics.accessibilityConnected) "Connected" else if (diagnostics.accessibilityEnabledInSettings) "Rebinding" else "Off",
                        actionLabel = if (diagnostics.accessibilityConnected) "Settings" else "Enable",
                        onActionClick = onOpenAccessibilitySettings,
                        testTag = "diag_accessibility_permission_btn"
                    )

                    Spacer(Modifier.height(10.dp))

                    PermissionStatusRow(
                        title = "Notifications",
                        subtitle = if (diagnostics.notificationsGranted) "Active for overlay & emergency controls" else "Needed for pairing & foreground notifications",
                        isGranted = diagnostics.notificationsGranted,
                        actionLabel = if (diagnostics.notificationsGranted) "Settings" else "Enable",
                        onActionClick = onRequestNotificationPermission,
                        testTag = "diag_notifications_permission_btn"
                    )

                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = SurfaceDivider)

                    DiagnosticRow(
                        label = "Floating Dock Overlay",
                        value = if (diagnostics.isMacroOverlayActive) "Running" else "Idle",
                        valueColor = if (diagnostics.isMacroOverlayActive) StatusSuccess else TextSecondary
                    )
                    Spacer(Modifier.height(6.dp))
                    DiagnosticRow(
                        label = "Recording Engine",
                        value = if (diagnostics.isRecordingOverlayActive) {
                            "${diagnostics.recordingStatusLabel} (Overlay Active)"
                        } else {
                            diagnostics.recordingStatusLabel
                        }
                    )
                }
            }

            // 3. Execution Engines & Dispatch Limits
            item {
                val directColor = when {
                    diagnostics.directStatus.isActive -> StatusSuccess
                    diagnostics.directStatus.state == DirectConnectionState.DEGRADED ||
                        diagnostics.directStatus.state == DirectConnectionState.FALLBACK_DISCONNECTED -> StatusWarning
                    else -> TextSecondary
                }
                val directSummary = if (BuildConfig.DIRECT_MODE_ENABLED) {
                    if (diagnostics.directStatus.isActive) {
                        "ACTIVE (${diagnostics.directStatus.channel.label})"
                    } else {
                        "${diagnostics.directStatus.state.name} (${diagnostics.directStatus.channel.label})"
                    }
                } else {
                    "Standard Mode Build"
                }

                MacroStatusCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("diagnostics_engine_card"),
                    containerColor = SurfacePrimary,
                    borderColor = SurfaceDivider
                ) {
                    Text(
                        text = "EXECUTION ENGINES & LIMITS",
                        style = MaterialTheme.typography.labelMedium,
                        color = TextMuted
                    )
                    Spacer(Modifier.height(10.dp))
                    DiagnosticRow(label = "Active Playback Engine", value = diagnostics.activePlaybackEngineLabel, valueColor = BrightPurple)
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = SurfaceDivider)
                    DiagnosticRow(label = "Direct Mode State", value = directSummary, valueColor = directColor)
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = SurfaceDivider)
                    DiagnosticRow(
                        label = "Running / Paused Macros",
                        value = "${diagnostics.activeMacroCount} active · ${diagnostics.pausedMacroCount} paused"
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = SurfaceDivider)
                    DiagnosticRow(
                        label = "Dispatch Limits",
                        value = "Up to ${diagnostics.maxSimultaneousStrokes} pointers · ${diagnostics.maxGestureDurationMs / 1000}s max stroke"
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = SurfaceDivider)
                    DiagnosticRow(
                        label = "Safety Controls",
                        value = buildString {
                            append(if (settings.volumeDownEmergencyStop) "Vol- Stop On" else "Vol- Stop Off")
                            append(" · ")
                            append(if (settings.volumeUpHoldToRepeat) "Vol+ Hold On" else "Vol+ Hold Off")
                        }
                    )

                    if (BuildConfig.DIRECT_MODE_ENABLED) {
                        Spacer(Modifier.height(12.dp))
                        SecondaryButton(
                            text = if (diagnostics.directStatus.isActive) "Direct Mode Settings" else "Open Activation Center",
                            icon = MacroXIcons.Memory,
                            accentColor = BrightPurple,
                            borderColor = ElectricPurple.copy(alpha = 0.5f),
                            onClick = onOpenActivationCenter,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("diag_open_direct_btn")
                        )
                    }
                }
            }

            // 4. Scrubbed Error Telemetry (No PII / Tokens / Private Paths)
            item {
                val scrubbedPlayback = MacroFormatters.scrubDiagnosticsText(diagnostics.lastPlaybackError)
                val scrubbedUpdate = MacroFormatters.scrubDiagnosticsText(diagnostics.lastUpdateError)
                MacroStatusCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("diagnostics_errors_card"),
                    containerColor = SurfacePrimary,
                    borderColor = SurfaceDivider
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = MacroXIcons.ErrorOutline,
                            contentDescription = null,
                            tint = if (scrubbedPlayback != null || scrubbedUpdate != null) StatusWarning else TextMuted,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "RECENT ENGINE TELEMETRY (SCRUBBED)",
                            style = MaterialTheme.typography.labelMedium,
                            color = TextMuted
                        )
                    }
                    Spacer(Modifier.height(10.dp))

                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = SurfaceSecondary,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Last Playback Notice: ${scrubbedPlayback ?: "None recorded"}",
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                color = if (scrubbedPlayback != null) StatusError else TextSecondary,
                                modifier = Modifier.testTag("diagnostics_last_playback_error")
                            )
                            Text(
                                text = "Last Update Notice: ${scrubbedUpdate ?: "None recorded"}",
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                color = if (scrubbedUpdate != null) StatusWarning else TextSecondary,
                                modifier = Modifier.testTag("diagnostics_last_update_error")
                            )
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@Composable
private fun DiagnosticRow(
    label: String,
    value: String,
    valueColor: Color = TextPrimary
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary,
            modifier = Modifier.weight(0.45f)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = valueColor,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(0.55f)
        )
    }
}
