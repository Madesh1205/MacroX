package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.BuildConfig
import com.example.direct.DirectEngineStatus
import com.example.model.GestureType
import com.example.model.RecordingMode
import com.example.permissions.DeviceCompatibilityReport
import com.example.permissions.PermissionStatus
import com.example.recording.RecordingSessionState
import com.example.recording.RecordingStatus
import com.example.ui.components.MacroStatusCard
import com.example.ui.components.MacroXIcons
import com.example.ui.components.PermissionStatusRow
import com.example.ui.components.PrimaryPurpleButton
import com.example.ui.components.RecordingIndicator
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
import com.example.util.MacroFormatters
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RecordingScreen(
    preferredMode: RecordingMode,
    recordingState: RecordingSessionState,
    directStatus: DirectEngineStatus = DirectEngineStatus(),
    preferDirectMode: Boolean = true,
    liveTouchEchoEnabled: Boolean = true,
    isRecordingOverlayActive: Boolean,
    permissionStatus: PermissionStatus,
    compatibilityReport: DeviceCompatibilityReport,
    onSelectPreferredMode: (RecordingMode) -> Unit,
    onLaunchRecordingOverlay: (RecordingMode) -> Unit,
    onResumeOrStartRecording: () -> Unit,
    onPauseRecording: () -> Unit,
    onStopAndSaveRecording: () -> Unit,
    onCancelRecording: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenActivationCenter: () -> Unit = {}
) {
    var selectedMode by remember(preferredMode, compatibilityReport.supportsAccessibilityMotionCapture) {
        mutableStateOf(
            when (preferredMode) {
                RecordingMode.DIRECT_CAPTURE -> if (BuildConfig.DIRECT_MODE_ENABLED) {
                    RecordingMode.DIRECT_CAPTURE
                } else {
                    RecordingMode.OVERLAY_CAPTURE
                }
                RecordingMode.ACCESSIBILITY_MOTION -> if (compatibilityReport.supportsAccessibilityMotionCapture) {
                    RecordingMode.ACCESSIBILITY_MOTION
                } else {
                    RecordingMode.OVERLAY_CAPTURE
                }
                RecordingMode.OVERLAY_CAPTURE -> RecordingMode.OVERLAY_CAPTURE
            }
        )
    }
    val isDirectCaptureReady = BuildConfig.DIRECT_MODE_ENABLED &&
        directStatus.isActive &&
        directStatus.capabilities.canCaptureRawTouch

    val isSessionActive = isRecordingOverlayActive || recordingState.status != RecordingStatus.IDLE
    val distinctFingers = remember(recordingState.recordedStrokes, recordingState.activeFingerTrails) {
        val fromCompleted = recordingState.recordedStrokes.map { it.fingerId }.toSet()
        val fromActive = recordingState.activeFingerTrails.keys
        (fromCompleted + fromActive).size
    }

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
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Header (responsive on narrow 360dp screens)
            item {
                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                    val isNarrow = maxWidth < 360.dp
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Record",
                                    style = MaterialTheme.typography.headlineMedium,
                                    color = TextPrimary
                                )
                                Text(
                                    text = "Capture multi-touch gestures over games.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondary
                                )
                            }
                            if (!isNarrow) {
                                Spacer(Modifier.width(8.dp))
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (BuildConfig.DIRECT_MODE_ENABLED) {
                                        Box(
                                            modifier = Modifier
                                                .clickable(onClick = onOpenActivationCenter)
                                                .testTag("record_direct_status_badge")
                                        ) {
                                            DirectStatePill(directStatus = directStatus)
                                        }
                                    }
                                    RecordingIndicator(
                                        status = recordingState.status,
                                        isOverlayRunning = isRecordingOverlayActive
                                    )
                                }
                            }
                        }
                        if (isNarrow) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (BuildConfig.DIRECT_MODE_ENABLED) {
                                    Box(
                                        modifier = Modifier
                                            .clickable(onClick = onOpenActivationCenter)
                                            .testTag("record_direct_status_badge")
                                    ) {
                                        DirectStatePill(directStatus = directStatus)
                                    }
                                }
                                RecordingIndicator(
                                    status = recordingState.status,
                                    isOverlayRunning = isRecordingOverlayActive
                                )
                            }
                        }
                    }
                }
            }

            if (isSessionActive) {
                // ACTIVE RECORDING SESSION VIEW (Real RecordingEngine Telemetry)
                item {
                    MacroStatusCard(
                        modifier = Modifier.fillMaxWidth(),
                        containerColor = SurfacePrimary,
                        borderColor = if (recordingState.status == RecordingStatus.RECORDING) {
                            ElectricPurple
                        } else {
                            SurfaceDivider
                        }
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = formatTimerClock(recordingState.elapsedMs),
                                style = MaterialTheme.typography.displaySmall.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                    fontSize = 42.sp,
                                    fontWeight = FontWeight.Bold
                                ),
                                color = TextPrimary,
                                modifier = Modifier.testTag("recording_elapsed_timer")
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = when (recordingState.mode) {
                                    RecordingMode.DIRECT_CAPTURE -> "Direct Mode · Passive Hardware Capture (${directStatus.channel.label})"
                                    RecordingMode.ACCESSIBILITY_MOTION -> "Android 14+ Accessibility Motion Capture"
                                    RecordingMode.OVERLAY_CAPTURE -> "Overlay Touch Pad (${if (recordingState.isPassthrough) "Game Passthrough" else "Capturing Touches"})"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )

                            Spacer(Modifier.height(20.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                TelemetryMetricBox(
                                    label = "Gestures",
                                    value = recordingState.strokeCount.toString(),
                                    modifier = Modifier.weight(1f)
                                )
                                TelemetryMetricBox(
                                    label = "Fingers",
                                    value = maxOf(recordingState.activePointerCount, distinctFingers).toString(),
                                    modifier = Modifier.weight(1f)
                                )
                                TelemetryMetricBox(
                                    label = "Engine",
                                    value = recordingState.status.name.lowercase().replaceFirstChar { it.uppercase() },
                                    modifier = Modifier.weight(1f)
                                )
                            }

                            Spacer(Modifier.height(20.dp))

                            // Pause / Resume & Stop+Save Controls
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                if (recordingState.status == RecordingStatus.RECORDING) {
                                    SecondaryButton(
                                        text = "Pause",
                                        icon = MacroXIcons.Pause,
                                        accentColor = StatusWarning,
                                        borderColor = StatusWarning.copy(alpha = 0.5f),
                                        onClick = onPauseRecording,
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(50.dp)
                                            .testTag("recording_pause_button")
                                    )
                                } else {
                                    PrimaryPurpleButton(
                                        text = if (recordingState.status == RecordingStatus.PAUSED) "Resume" else "Start Capture",
                                        icon = Icons.Default.PlayArrow,
                                        onClick = onResumeOrStartRecording,
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("recording_resume_button")
                                    )
                                }

                                PrimaryPurpleButton(
                                    text = "Stop & Save",
                                    icon = MacroXIcons.Save,
                                    containerColor = StatusSuccess.copy(alpha = 0.18f),
                                    enabled = recordingState.strokeCount > 0,
                                    onClick = onStopAndSaveRecording,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("recording_save_button")
                                )
                            }

                            Spacer(Modifier.height(10.dp))

                            SecondaryButton(
                                text = "Cancel & Close Toolbar",
                                icon = Icons.Default.Close,
                                accentColor = StatusError,
                                borderColor = StatusError.copy(alpha = 0.45f),
                                onClick = onCancelRecording,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("recording_cancel_button")
                            )
                        }
                    }
                }

                // Live captured actions summary
                if (recordingState.recordedStrokes.isNotEmpty()) {
                    item {
                        MacroStatusCard(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = "Captured Gestures (${recordingState.recordedStrokes.size})",
                                style = MaterialTheme.typography.titleSmall,
                                color = TextPrimary
                            )
                            Spacer(Modifier.height(10.dp))
                            recordingState.recordedStrokes.takeLast(6).reversed().forEachIndexed { idx, stroke ->
                                if (idx > 0) {
                                    HorizontalDivider(
                                        modifier = Modifier.padding(vertical = 8.dp),
                                        color = SurfaceDivider
                                    )
                                }
                                val typeLabel = when (stroke.gestureType) {
                                    GestureType.TAP -> "Tap"
                                    GestureType.LONG_PRESS -> "Hold"
                                    GestureType.SWIPE -> "Swipe"
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = "Finger ${stroke.fingerId + 1} · $typeLabel",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = TextPrimary
                                    )
                                    Text(
                                        text = "@${MacroFormatters.formatDuration(stroke.startTimeMs)} · ${stroke.durationMs}ms",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = TextSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                // BEFORE RECORDING VIEW: Compatibility + Permissions + Capture Mode + Start + Guide

                // 1. Capture Mode & Compatibility Status
                item {
                    MacroStatusCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "Capture Mode",
                            style = MaterialTheme.typography.titleMedium,
                            color = TextPrimary
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Choose exactly which recording engine to run. Selecting one mode never overrides another.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                        Spacer(Modifier.height(12.dp))

                        if (BuildConfig.DIRECT_MODE_ENABLED) {
                            CaptureModeTile(
                                title = "Direct Mode (Passive Hardware)",
                                badge = when {
                                    isDirectCaptureReady -> "Ready · ${directStatus.channel.label}"
                                    directStatus.isActive -> "No Touch Access"
                                    else -> "Activation Needed"
                                },
                                badgeColor = when {
                                    isDirectCaptureReady -> StatusSuccess
                                    directStatus.isActive -> StatusWarning
                                    else -> TextSecondary
                                },
                                description = when {
                                    isDirectCaptureReady ->
                                        "Reads raw hardware touch events directly without blocking game touches or using Live Echo."
                                    directStatus.isActive ->
                                        directStatus.capabilities.captureDiagnostic
                                            ?: "Direct Helper is connected, but raw /dev/input touch access is unavailable on this device."
                                    else ->
                                        "Zero-interception hardware touch recording via Direct Helper (Shizuku, Wireless ADB, or USB ADB)."
                                },
                                selected = selectedMode == RecordingMode.DIRECT_CAPTURE,
                                enabled = true,
                                warningWhenSelected = !isDirectCaptureReady,
                                testTag = "capture_mode_direct",
                                onClick = {
                                    selectedMode = RecordingMode.DIRECT_CAPTURE
                                    onSelectPreferredMode(RecordingMode.DIRECT_CAPTURE)
                                }
                            )

                            if (selectedMode == RecordingMode.DIRECT_CAPTURE && !isDirectCaptureReady) {
                                Spacer(Modifier.height(8.dp))
                                SecondaryButton(
                                    text = if (directStatus.isActive) "Inspect Direct Mode Diagnostics" else "Activate Direct Mode",
                                    accentColor = BrightPurple,
                                    borderColor = ElectricPurple.copy(alpha = 0.55f),
                                    onClick = onOpenActivationCenter,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("record_open_direct_activation_btn")
                                )
                            }

                            Spacer(Modifier.height(10.dp))
                        }

                        CaptureModeTile(
                            title = "Overlay Touch Pad (Live Echo)",
                            badge = "Android 10–15",
                            description = "Translucent capture layer with Live Touch Echo (~30–80ms echo delay into games) plus a 1-tap GAME/ECHO passthrough toggle.",
                            selected = selectedMode == RecordingMode.OVERLAY_CAPTURE,
                            enabled = true,
                            testTag = "capture_mode_overlay",
                            onClick = {
                                selectedMode = RecordingMode.OVERLAY_CAPTURE
                                onSelectPreferredMode(RecordingMode.OVERLAY_CAPTURE)
                            }
                        )

                        if (selectedMode == RecordingMode.OVERLAY_CAPTURE &&
                            liveTouchEchoEnabled &&
                            !permissionStatus.isPlaybackReady
                        ) {
                            Spacer(Modifier.height(8.dp))
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = SurfaceSecondary,
                                border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.65f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("record_live_echo_a11y_warning")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = "Live Touch Echo needs Accessibility Service enabled to pass taps into games while recording.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = StatusWarning,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    TextButton(
                                        onClick = onOpenAccessibilitySettings,
                                        modifier = Modifier
                                            .height(48.dp)
                                            .testTag("record_live_echo_enable_btn")
                                    ) {
                                        Text("Enable", color = BrightPurple)
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(10.dp))

                        CaptureModeTile(
                            title = "Accessibility Motion Capture",
                            badge = if (compatibilityReport.supportsAccessibilityMotionCapture) "Android 14+" else "Unavailable",
                            description = if (compatibilityReport.supportsAccessibilityMotionCapture) {
                                "Uses AccessibilityService.onMotionEvent() independently (no Direct Helper, no Live Echo). Tap A11Y on dock or Volume Down to pause."
                            } else {
                                "Not supported on ${compatibilityReport.androidVersionLabel}. Android 10–13 does not expose system motion-event APIs to apps."
                            },
                            selected = selectedMode == RecordingMode.ACCESSIBILITY_MOTION,
                            enabled = compatibilityReport.supportsAccessibilityMotionCapture,
                            testTag = "capture_mode_accessibility",
                            onClick = {
                                if (compatibilityReport.supportsAccessibilityMotionCapture) {
                                    selectedMode = RecordingMode.ACCESSIBILITY_MOTION
                                    onSelectPreferredMode(RecordingMode.ACCESSIBILITY_MOTION)
                                }
                            }
                        )
                    }
                }

                // 2. Permissions Check Card
                item {
                    MacroStatusCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "Permissions",
                            style = MaterialTheme.typography.titleMedium,
                            color = TextPrimary
                        )
                        Spacer(Modifier.height(12.dp))
                        PermissionStatusRow(
                            title = "Display Over Other Apps",
                            subtitle = if (permissionStatus.overlayGranted) {
                                "Granted for floating recording toolbar"
                            } else {
                                "Required to launch recording controls over games"
                            },
                            isGranted = permissionStatus.overlayGranted,
                            actionLabel = if (permissionStatus.overlayGranted) null else "Enable",
                            onActionClick = onOpenOverlaySettings,
                            testTag = "record_grant_overlay_btn"
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp), color = SurfaceDivider)
                        PermissionStatusRow(
                            title = "Accessibility Service",
                            subtitle = if (permissionStatus.isPlaybackReady) {
                                "Connected for replay, Live Echo & API 34+ capture"
                            } else if (selectedMode == RecordingMode.ACCESSIBILITY_MOTION) {
                                "Required for Android 14+ motion capture"
                            } else {
                                "Required when replaying your recorded macro (or using Live Echo)"
                            },
                            isGranted = permissionStatus.isPlaybackReady,
                            actionLabel = if (permissionStatus.isPlaybackReady) null else "Enable",
                            onActionClick = onOpenAccessibilitySettings,
                            testTag = "record_grant_a11y_btn"
                        )
                    }
                }

                // 3. Primary Start Recording Button
                item {
                    val canStart = permissionStatus.overlayGranted && when (selectedMode) {
                        RecordingMode.DIRECT_CAPTURE -> isDirectCaptureReady
                        RecordingMode.ACCESSIBILITY_MOTION -> permissionStatus.isPlaybackReady
                        RecordingMode.OVERLAY_CAPTURE -> true
                    }
                    val startLabel = when (selectedMode) {
                        RecordingMode.DIRECT_CAPTURE -> "Start Direct Recording"
                        RecordingMode.ACCESSIBILITY_MOTION -> "Start Accessibility Recording"
                        RecordingMode.OVERLAY_CAPTURE -> "Start Overlay Pad Recording"
                    }
                    PrimaryPurpleButton(
                        text = startLabel,
                        icon = MacroXIcons.FiberManualRecordFilled,
                        enabled = canStart,
                        onClick = { onLaunchRecordingOverlay(selectedMode) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("launch_recording_toolbar_button")
                    )
                }

                // 4. Concise Recording Guide
                item {
                    MacroStatusCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "How Recording Works",
                            style = MaterialTheme.typography.titleSmall,
                            color = TextPrimary
                        )
                        Spacer(Modifier.height(10.dp))
                        InstructionStep("1", "Tap Start Recording to launch the floating toolbar.")
                        Spacer(Modifier.height(8.dp))
                        InstructionStep("2", "Switch to your game and position your screen.")
                        Spacer(Modifier.height(8.dp))
                        InstructionStep("3", "Press REC on the toolbar, perform taps, holds, or multi-touch swipes, then tap SAVE.")
                    }
                }
            }

            item { Spacer(Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun TelemetryMetricBox(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = SurfaceSecondary,
        border = BorderStroke(1.dp, SurfaceDivider),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(vertical = 12.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge.copy(fontFamily = JetBrainsMonoFontFamily),
                color = BrightPurple
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = TextSecondary
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CaptureModeTile(
    title: String,
    badge: String,
    description: String,
    selected: Boolean,
    enabled: Boolean,
    warningWhenSelected: Boolean = false,
    badgeColor: androidx.compose.ui.graphics.Color? = null,
    testTag: String? = null,
    onClick: () -> Unit
) {
    val activeBorder = when {
        selected && warningWhenSelected -> StatusWarning
        selected -> ElectricPurple
        else -> SurfaceDivider
    }
    val activeFill = when {
        selected && warningWhenSelected -> SurfaceSecondary
        selected -> PurpleSubtle.copy(alpha = 0.65f)
        !enabled -> SurfaceSecondary.copy(alpha = 0.45f)
        else -> SurfaceSecondary
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = activeFill,
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = activeBorder
        ),
        modifier = Modifier
            .fillMaxWidth()
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
            .clickable(enabled = enabled, onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = if (enabled) TextPrimary else TextMuted
                )
                val resolvedBadgeColor = when {
                    !enabled -> TextMuted
                    badgeColor != null -> badgeColor
                    selected -> BrightPurple
                    else -> TextSecondary
                }
                Surface(
                    shape = RoundedCornerShape(50),
                    color = resolvedBadgeColor.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, resolvedBadgeColor.copy(alpha = 0.35f))
                ) {
                    Text(
                        text = badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = resolvedBadgeColor,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) TextSecondary else TextMuted
            )
        }
    }
}

@Composable
private fun InstructionStep(number: String, text: String) {
    Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .clip(CircleShape)
                .background(PurpleSubtle),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = number,
                style = MaterialTheme.typography.labelMedium,
                color = BrightPurple
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary,
            modifier = Modifier.weight(1f)
        )
    }
}

private fun formatTimerClock(elapsedMs: Long): String {
    val totalTenths = (elapsedMs / 100L).coerceAtLeast(0L)
    val tenths = totalTenths % 10L
    val totalSeconds = totalTenths / 10L
    val seconds = totalSeconds % 60L
    val minutes = totalSeconds / 60L
    return String.format(Locale.US, "%02d:%02d.%d", minutes, seconds, tenths)
}
