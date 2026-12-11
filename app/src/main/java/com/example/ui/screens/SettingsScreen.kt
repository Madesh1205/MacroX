package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.R
import com.example.model.AppSettings
import com.example.model.RecordingMode
import com.example.model.RepeatMode
import com.example.permissions.DeviceCompatibilityReport
import com.example.permissions.PermissionStatus
import com.example.ui.components.PermissionStatusRow
import com.example.ui.components.SettingsRow
import com.example.ui.components.SettingsSection
import com.example.ui.theme.BrightPurple
import com.example.ui.theme.ButtonColorPresets
import com.example.ui.theme.ElectricPurple
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.PurpleSubtle
import com.example.ui.theme.StatusError
import com.example.ui.theme.StatusSuccess
import com.example.ui.theme.StatusWarning
import com.example.ui.theme.SurfaceDivider
import com.example.ui.theme.SurfaceElevated
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import java.util.Locale
import kotlin.math.roundToInt

import com.example.playback.GestureScheduler
import kotlin.math.abs

@Composable
fun SettingsScreen(
    settings: AppSettings,
    permissionStatus: PermissionStatus,
    compatibilityReport: DeviceCompatibilityReport,
    isForegroundServiceActive: Boolean,
    onSetDefaultSpeed: (Float) -> Unit,
    onSetTurboZeroGap: (Boolean) -> Unit,
    onSetDefaultRepeatMode: (RepeatMode) -> Unit,
    onSetDefaultRepeatCount: (Int) -> Unit,
    onSetPreferredRecordingMode: (RecordingMode) -> Unit,
    onSetShowTouchTrails: (Boolean) -> Unit,
    onSetVolumeDownStop: (Boolean) -> Unit,
    onSetDefaultButtonAppearance: (Long, Int, Float) -> Unit,
    onSetPanelCollapsedByDefault: (Boolean) -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onRequestNotificationPermission: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 720.dp),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            item {
                Column {
                    Text(
                        text = "Settings",
                        style = MaterialTheme.typography.headlineMedium,
                        color = TextPrimary
                    )
                    Text(
                        text = "Preferences, permissions, and Android compatibility diagnostics.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
            }

            // 1. GENERAL
            item {
                SettingsSection(title = "General") {
                    SettingsRow(
                        title = "Theme",
                        subtitle = "Black & Electric Purple workspace",
                        valueText = "Modern Dark",
                        valueColor = BrightPurple
                    )
                    SectionDivider()
                    SettingsRow(
                        title = "Default Playback Speed",
                        subtitle = "Applied to newly recorded macros",
                        valueText = String.format(Locale.US, "%.2fx", settings.defaultPlaybackSpeed),
                        valueColor = BrightPurple
                    )
                    SectionDivider()
                    SettingsRow(
                        title = "Default Repeat Mode",
                        subtitle = "Initial loop setting for new macros",
                        valueText = when (settings.defaultRepeatMode) {
                            RepeatMode.ONCE -> "Once"
                            RepeatMode.COUNT -> "${settings.defaultRepeatCount}x Repeat"
                            RepeatMode.INFINITE -> "Infinite"
                        },
                        valueColor = TextPrimary
                    )
                }
            }

            // 2. RECORDING
            item {
                SettingsSection(title = "Recording") {
                    Text("Preferred Capture Engine", style = MaterialTheme.typography.titleSmall, color = TextPrimary)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = settings.preferredRecordingMode == RecordingMode.OVERLAY_CAPTURE,
                            onClick = { onSetPreferredRecordingMode(RecordingMode.OVERLAY_CAPTURE) },
                            label = { Text("Overlay Pad") },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = PurpleSubtle,
                                selectedLabelColor = BrightPurple
                            )
                        )
                        FilterChip(
                            selected = settings.preferredRecordingMode == RecordingMode.ACCESSIBILITY_MOTION,
                            enabled = compatibilityReport.supportsAccessibilityMotionCapture,
                            onClick = { onSetPreferredRecordingMode(RecordingMode.ACCESSIBILITY_MOTION) },
                            label = {
                                Text(
                                    if (compatibilityReport.supportsAccessibilityMotionCapture) "Android 14+ Motion"
                                    else "API 34+ Only"
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = PurpleSubtle,
                                selectedLabelColor = BrightPurple
                            )
                        )
                    }

                    SectionDivider()

                    SettingsRow(
                        title = "Show Live Touch Trails",
                        subtitle = "Render finger paths while capturing on the Overlay Pad",
                        trailing = {
                            Switch(
                                checked = settings.showTouchTrails,
                                onCheckedChange = onSetShowTouchTrails,
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = TextPrimary,
                                    checkedTrackColor = ElectricPurple,
                                    uncheckedTrackColor = SurfaceElevated
                                )
                            )
                        }
                    )

                    SectionDivider()

                    SettingsRow(
                        title = "Recording Compatibility",
                        subtitle = compatibilityReport.recordingCapabilitySummary,
                        valueText = if (compatibilityReport.supportsAccessibilityMotionCapture) "API 34+" else "Pad Only",
                        valueColor = if (compatibilityReport.supportsAccessibilityMotionCapture) StatusSuccess else StatusWarning
                    )
                }
            }

            // 3. PLAYBACK
            item {
                SettingsSection(title = "Playback") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Playback Speed", style = MaterialTheme.typography.titleSmall, color = TextPrimary)
                        Text(
                            text = String.format(Locale.US, "%.2fx", settings.defaultPlaybackSpeed),
                            style = MaterialTheme.typography.labelMedium,
                            color = BrightPurple
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        GestureScheduler.SPEED_PRESETS.forEach { preset ->
                            val selected = abs(settings.defaultPlaybackSpeed - preset) < 0.05f
                            FilterChip(
                                selected = selected,
                                onClick = { onSetDefaultSpeed(preset) },
                                label = { Text("${preset.roundToInt()}x", maxLines = 1) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = PurpleSubtle,
                                    selectedLabelColor = BrightPurple
                                ),
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    Slider(
                        value = settings.defaultPlaybackSpeed.coerceIn(
                            GestureScheduler.MIN_SPEED,
                            GestureScheduler.MAX_SPEED
                        ),
                        onValueChange = { raw ->
                            val stepped = if (raw < 2.0f) {
                                (raw * 4f).roundToInt() / 4f
                            } else {
                                (raw * 2f).roundToInt() / 2f
                            }
                            onSetDefaultSpeed(stepped)
                        },
                        valueRange = GestureScheduler.MIN_SPEED..GestureScheduler.MAX_SPEED,
                        colors = SliderDefaults.colors(
                            thumbColor = ElectricPurple,
                            activeTrackColor = ElectricPurple,
                            inactiveTrackColor = SurfaceDivider
                        )
                    )

                    SectionDivider()

                    SettingsRow(
                        title = "Turbo Zero-Gap Mode",
                        subtitle = "Combines compatible sequential taps into one Android gesture dispatch and removes the 120ms inter-loop pause. Real-world speed still depends on Android and game touch sampling.",
                        trailing = {
                            Switch(
                                checked = settings.turboZeroGapEnabled,
                                onCheckedChange = onSetTurboZeroGap,
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = TextPrimary,
                                    checkedTrackColor = ElectricPurple,
                                    uncheckedTrackColor = SurfaceElevated
                                ),
                                modifier = Modifier.testTag("settings_turbo_switch")
                            )
                        }
                    )

                    SectionDivider()

                    Text("Repeat Behaviour", style = MaterialTheme.typography.titleSmall, color = TextPrimary)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RepeatMode.entries.forEach { mode ->
                            FilterChip(
                                selected = settings.defaultRepeatMode == mode,
                                onClick = { onSetDefaultRepeatMode(mode) },
                                label = {
                                    Text(
                                        when (mode) {
                                            RepeatMode.ONCE -> "Once"
                                            RepeatMode.COUNT -> "Count (${settings.defaultRepeatCount}x)"
                                            RepeatMode.INFINITE -> "Infinite"
                                        }
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = PurpleSubtle,
                                    selectedLabelColor = BrightPurple
                                )
                            )
                        }
                    }

                    if (settings.defaultRepeatMode == RepeatMode.COUNT) {
                        Slider(
                            value = settings.defaultRepeatCount.toFloat(),
                            onValueChange = { onSetDefaultRepeatCount(it.roundToInt()) },
                            valueRange = 1f..50f,
                            colors = SliderDefaults.colors(
                                thumbColor = BrightPurple,
                                activeTrackColor = BrightPurple,
                                inactiveTrackColor = SurfaceDivider
                            )
                        )
                    }

                    SectionDivider()

                    SettingsRow(
                        title = "Volume Down Emergency Stop",
                        subtitle = "Immediately halts pending batches and loops via hardware key. Note: a single gesture already handed to Android may finish before touch control releases.",
                        trailing = {
                            Switch(
                                checked = settings.volumeDownEmergencyStop,
                                onCheckedChange = onSetVolumeDownStop,
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = TextPrimary,
                                    checkedTrackColor = ElectricPurple,
                                    uncheckedTrackColor = SurfaceElevated
                                )
                            )
                        }
                    )
                }
            }

            // 4. FLOATING CONTROLS
            item {
                SettingsSection(title = "Floating Controls") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Default Button Size", style = MaterialTheme.typography.titleSmall, color = TextPrimary)
                        Text("${settings.defaultButtonSizeDp} dp", style = MaterialTheme.typography.labelMedium, color = BrightPurple)
                    }
                    Slider(
                        value = settings.defaultButtonSizeDp.toFloat(),
                        onValueChange = {
                            onSetDefaultButtonAppearance(
                                settings.defaultButtonColorArgb,
                                it.roundToInt(),
                                settings.defaultButtonAlpha
                            )
                        },
                        valueRange = 48f..88f,
                        colors = SliderDefaults.colors(
                            thumbColor = ElectricPurple,
                            activeTrackColor = ElectricPurple,
                            inactiveTrackColor = SurfaceDivider
                        )
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Default Opacity", style = MaterialTheme.typography.titleSmall, color = TextPrimary)
                        Text("${(settings.defaultButtonAlpha * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium, color = BrightPurple)
                    }
                    Slider(
                        value = settings.defaultButtonAlpha,
                        onValueChange = {
                            onSetDefaultButtonAppearance(
                                settings.defaultButtonColorArgb,
                                settings.defaultButtonSizeDp,
                                it
                            )
                        },
                        valueRange = 0.30f..1.0f,
                        colors = SliderDefaults.colors(
                            thumbColor = BrightPurple,
                            activeTrackColor = BrightPurple,
                            inactiveTrackColor = SurfaceDivider
                        )
                    )

                    SectionDivider()

                    Text("Default Button Accent", style = MaterialTheme.typography.titleSmall, color = TextPrimary)
                    Spacer(Modifier.height(10.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ButtonColorPresets.forEach { (argb, _) ->
                            val selected = settings.defaultButtonColorArgb == argb
                            Box(
                                modifier = Modifier
                                    .size(if (selected) 30.dp else 24.dp)
                                    .clip(CircleShape)
                                    .background(Color(argb))
                                    .border(
                                        width = if (selected) 2.dp else 1.dp,
                                        color = if (selected) TextPrimary else SurfaceDivider,
                                        shape = CircleShape
                                    )
                                    .clickable {
                                        onSetDefaultButtonAppearance(
                                            argb,
                                            settings.defaultButtonSizeDp,
                                            settings.defaultButtonAlpha
                                        )
                                    }
                            )
                        }
                    }

                    SectionDivider()

                    SettingsRow(
                        title = "Start Dock Hidden as Edge Tab",
                        subtitle = "Launch the unified dock tucked flush to the screen edge at 35% opacity",
                        trailing = {
                            Switch(
                                checked = settings.floatingPanelCollapsedByDefault,
                                onCheckedChange = onSetPanelCollapsedByDefault,
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = TextPrimary,
                                    checkedTrackColor = ElectricPurple,
                                    uncheckedTrackColor = SurfaceElevated
                                )
                            )
                        }
                    )
                }
            }

            // 5. PERMISSIONS
            item {
                SettingsSection(title = "Permissions") {
                    PermissionStatusRow(
                        title = "Accessibility Service",
                        subtitle = if (permissionStatus.isPlaybackReady) {
                            "Connected · Gesture dispatch & emergency key stop ready"
                        } else if (permissionStatus.accessibilityEnabledInSettings) {
                            "Enabled in Android Settings, awaiting service bind"
                        } else {
                            "Required to replay macros with dispatchGesture()"
                        },
                        isGranted = permissionStatus.isPlaybackReady,
                        actionLabel = "Configure",
                        onActionClick = onOpenAccessibilitySettings,
                        testTag = "settings_accessibility_btn"
                    )
                    SectionDivider()
                    PermissionStatusRow(
                        title = "Overlay Permission",
                        subtitle = if (permissionStatus.overlayGranted) {
                            "Granted · Floating macro controls enabled"
                        } else {
                            "Required to draw floating buttons above games"
                        },
                        isGranted = permissionStatus.overlayGranted,
                        actionLabel = "Configure",
                        onActionClick = onOpenOverlaySettings,
                        testTag = "settings_overlay_btn"
                    )
                    SectionDivider()
                    PermissionStatusRow(
                        title = "Notification Permission",
                        subtitle = if (permissionStatus.notificationsGranted) {
                            "Granted · Persistent STOP ALL notification active"
                        } else {
                            "Recommended on Android 13+ for quick STOP ALL control"
                        },
                        isGranted = permissionStatus.notificationsGranted,
                        actionLabel = if (permissionStatus.notificationsGranted) "Settings" else "Allow",
                        onActionClick = onRequestNotificationPermission,
                        testTag = "settings_notifications_btn"
                    )
                    SectionDivider()
                    SettingsRow(
                        title = "Foreground Overlay Service",
                        subtitle = "Android specialUse foreground service for overlays",
                        valueText = if (isForegroundServiceActive) "Running" else "Idle",
                        valueColor = if (isForegroundServiceActive) StatusSuccess else TextSecondary
                    )
                }
            }

            // 6. DIAGNOSTICS
            item {
                SettingsSection(title = "Diagnostics") {
                    SettingsRow(
                        title = "Android Version",
                        subtitle = compatibilityReport.deviceModel,
                        valueText = compatibilityReport.androidVersionLabel,
                        valueColor = TextPrimary
                    )
                    SectionDivider()
                    SettingsRow(
                        title = "Playback Compatibility",
                        subtitle = "Max ${compatibilityReport.maxSimultaneousStrokes} simultaneous strokes · ${compatibilityReport.maxGestureDurationMs / 1000}s max duration",
                        valueText = if (compatibilityReport.supportsGestureDispatch) "Supported" else "Unsupported",
                        valueColor = if (compatibilityReport.supportsGestureDispatch) StatusSuccess else StatusError
                    )
                    SectionDivider()
                    SettingsRow(
                        title = "Recording Compatibility",
                        subtitle = if (compatibilityReport.supportsAccessibilityMotionCapture) {
                            "Overlay Touch Pad + API 34+ Accessibility Motion API"
                        } else {
                            "Overlay Touch Pad only (API 29–33 platform restriction)"
                        },
                        valueText = if (compatibilityReport.supportsAccessibilityMotionCapture) "Full" else "Overlay Pad",
                        valueColor = if (compatibilityReport.supportsAccessibilityMotionCapture) StatusSuccess else StatusWarning
                    )
                    SectionDivider()
                    SettingsRow(
                        title = "Service Status",
                        subtitle = "AccessibilityService live connection",
                        valueText = if (permissionStatus.accessibilityServiceConnected) "Connected" else "Disconnected",
                        valueColor = if (permissionStatus.accessibilityServiceConnected) StatusSuccess else StatusWarning
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = compatibilityReport.recordingLimitationDetails,
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
            }

            // 7. ABOUT MACROX
            item {
                SettingsSection(title = stringResource(R.string.about_macrox_title)) {
                    SettingsRow(
                        title = "App Name",
                        subtitle = "Offline touch gesture recorder & floating macro engine",
                        valueText = stringResource(R.string.app_name),
                        valueColor = BrightPurple
                    )
                    SectionDivider()
                    SettingsRow(
                        title = "App Version",
                        valueText = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                        valueColor = TextPrimary
                    )
                    SectionDivider()
                    SettingsRow(
                        title = "Developer",
                        subtitle = stringResource(R.string.brand_credit_crafted),
                        valueText = stringResource(R.string.developer_name),
                        valueColor = BrightPurple
                    )
                    SectionDivider()
                    SettingsRow(
                        title = "Privacy",
                        subtitle = "No analytics, no login, no network permissions, no background screen inspection",
                        valueText = "100% Local",
                        valueColor = StatusSuccess
                    )
                    SectionDivider()
                    SettingsRow(
                        title = "Offline Storage",
                        subtitle = "Macros and button layouts are stored on-device via Room SQLite and DataStore",
                        valueText = "Room DB",
                        valueColor = TextSecondary
                    )
                    SectionDivider()
                    Text(
                        text = stringResource(R.string.brand_tagline),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted,
                        modifier = Modifier.testTag("about_madna_tagline")
                    )
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@Composable
private fun SectionDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(vertical = 10.dp),
        color = SurfaceDivider
    )
}
