package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.direct.DirectActivationChannel
import com.example.direct.DirectConnectionState
import com.example.direct.DirectEngineStatus
import com.example.direct.activation.ShizukuStatusSnapshot
import com.example.direct.activation.UsbAdbActivationHelper
import com.example.direct.activation.WirelessAdbDiscoveryState
import com.example.direct.activation.WirelessPairingPhase
import com.example.model.AppSettings
import com.example.ui.components.MacroStatusCard
import com.example.ui.components.MacroXIcons
import com.example.ui.components.PrimaryPurpleButton
import com.example.ui.components.SecondaryButton
import com.example.ui.components.SettingsRow
import com.example.ui.theme.BrightPurple
import com.example.ui.theme.ElectricPurple
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.ObsidianBg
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

private enum class ActivationChannelTab(val label: String) {
    SHIZUKU("Shizuku"),
    WIRELESS_ADB("Wireless"),
    USB_ADB("USB ADB")
}

@Composable
fun ActivationCenterScreen(
    directStatus: DirectEngineStatus,
    shizukuStatus: ShizukuStatusSnapshot,
    wirelessState: WirelessAdbDiscoveryState,
    notificationsGranted: Boolean = true,
    settings: AppSettings,
    onBack: () -> Unit,
    onOpenHelp: () -> Unit = {},
    onActivateShizuku: () -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onOpenShizukuApp: () -> Unit,
    onStartWirelessDiscovery: () -> Unit,
    onStopWirelessDiscovery: () -> Unit,
    onOpenDeveloperOptions: () -> Unit,
    onStartPairingNotification: () -> Unit = {},
    onPairWirelessCode: (code: String, manualPairingEndpoint: String?, manualConnectEndpoint: String?) -> Unit = { _, _, _ -> },
    onReconnectWireless: (manualConnectEndpoint: String?) -> Unit = {},
    onTestConnection: () -> Unit,
    onStopHelper: () -> Unit,
    onSetPreferDirectMode: (Boolean) -> Unit,
    onSetAutoFallback: (Boolean) -> Unit,
    onCopiedMessage: (String) -> Unit
) {
    val clipboard = LocalClipboardManager.current
    var selectedTab by rememberSaveable(directStatus.channel, settings.lastDirectActivationChannel) {
        mutableStateOf(
            when (
                if (directStatus.isActive) directStatus.channel else settings.lastDirectActivationChannel
            ) {
                DirectActivationChannel.WIRELESS_ADB -> ActivationChannelTab.WIRELESS_ADB
                DirectActivationChannel.USB_ADB -> ActivationChannelTab.USB_ADB
                else -> ActivationChannelTab.SHIZUKU
            }
        )
    }

    LaunchedEffect(selectedTab) {
        if (selectedTab == ActivationChannelTab.WIRELESS_ADB &&
            wirelessState.isSupportedOnDevice &&
            !wirelessState.isScanning &&
            !wirelessState.isBusy
        ) {
            onStartWirelessDiscovery()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (!wirelessState.isBusy) {
                onStopWirelessDiscovery()
            }
        }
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
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Top bar
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("activate_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back",
                                tint = TextPrimary
                            )
                        }
                        Column {
                            Text(
                                text = "Direct Mode",
                                style = MaterialTheme.typography.titleLarge,
                                color = TextPrimary
                            )
                            Text(
                                text = "Activation Center · Shizuku, Wireless & USB ADB",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = onOpenHelp,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("activate_help_button")
                        ) {
                            Icon(
                                imageVector = MacroXIcons.HelpOutline,
                                contentDescription = "Direct Mode Tutorial and Help",
                                tint = BrightPurple
                            )
                        }
                        DirectStatePill(directStatus = directStatus)
                    }
                }
            }

            // Live Direct Helper Status Hero Card
            item {
                MacroStatusCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("activate_status_hero_card"),
                    containerColor = if (directStatus.isActive) PurpleSubtle.copy(alpha = 0.45f) else SurfacePrimary,
                    borderColor = when {
                        directStatus.isActive -> StatusSuccess.copy(alpha = 0.7f)
                        directStatus.state == DirectConnectionState.FALLBACK_DISCONNECTED -> StatusWarning.copy(alpha = 0.65f)
                        else -> SurfaceDivider
                    }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (directStatus.isActive) {
                                    "Direct Helper Active (${directStatus.channel.label})"
                                } else if (directStatus.state == DirectConnectionState.FALLBACK_DISCONNECTED) {
                                    "Fallback Mode Active"
                                } else {
                                    "Standard Mode (Not Activated)"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = directStatus.statusSummary,
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    // Capability chips
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CapabilityBadge(
                            label = "Passive Touch",
                            active = directStatus.isActive && directStatus.capabilities.canCaptureRawTouch,
                            modifier = Modifier.weight(1f)
                        )
                        CapabilityBadge(
                            label = "Direct Playback",
                            active = directStatus.isActive && directStatus.capabilities.canInjectDirectTouch,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    if (directStatus.isActive) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = "UID ${directStatus.capabilities.helperUid} · PID ${directStatus.capabilities.helperPid} · 127.0.0.1:${directStatus.port}" +
                                (directStatus.capabilities.touchDevicePath?.let { " · $it" } ?: ""),
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                            color = BrightPurple
                        )
                    }

                    Spacer(Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        SecondaryButton(
                            text = "Test Connection",
                            icon = Icons.Default.Refresh,
                            accentColor = BrightPurple,
                            borderColor = ElectricPurple.copy(alpha = 0.55f),
                            onClick = onTestConnection,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("activate_test_connection_button")
                        )
                        if (directStatus.isActive) {
                            SecondaryButton(
                                text = "Stop Helper",
                                icon = MacroXIcons.Stop,
                                accentColor = StatusError,
                                borderColor = StatusError.copy(alpha = 0.55f),
                                onClick = onStopHelper,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("activate_stop_helper_button")
                            )
                        }
                    }
                }
            }

            // Activation Channel Selector
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ActivationChannelTab.entries.forEach { tab ->
                        val selected = selectedTab == tab
                        FilterChip(
                            selected = selected,
                            onClick = { selectedTab = tab },
                            label = {
                                Text(
                                    text = tab.label,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = PurpleSubtle,
                                selectedLabelColor = BrightPurple
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("activate_tab_${tab.name.lowercase()}")
                        )
                    }
                }
            }

            // Active Channel Card
            item {
                when (selectedTab) {
                    ActivationChannelTab.SHIZUKU -> ShizukuChannelCard(
                        shizukuStatus = shizukuStatus,
                        isDirectActive = directStatus.isActive && directStatus.channel == DirectActivationChannel.SHIZUKU,
                        onOpenShizukuApp = onOpenShizukuApp,
                        onRequestPermission = onRequestShizukuPermission,
                        onActivate = onActivateShizuku
                    )

                    ActivationChannelTab.WIRELESS_ADB -> WirelessAdbChannelCard(
                        wirelessState = wirelessState,
                        notificationsGranted = notificationsGranted,
                        isDirectActive = directStatus.isActive && directStatus.channel == DirectActivationChannel.WIRELESS_ADB,
                        onOpenDeveloperOptions = onOpenDeveloperOptions,
                        onStartPairingNotification = onStartPairingNotification,
                        onToggleScan = {
                            if (wirelessState.isScanning) onStopWirelessDiscovery() else onStartWirelessDiscovery()
                        },
                        onPairCodeSubmit = onPairWirelessCode,
                        onReconnect = onReconnectWireless,
                        onCopyCommand = { cmd ->
                            clipboard.setText(AnnotatedString(cmd))
                            onCopiedMessage("Wireless ADB command")
                        }
                    )

                    ActivationChannelTab.USB_ADB -> UsbAdbChannelCard(
                        onCopyCommand = { label, cmd ->
                            clipboard.setText(AnnotatedString(cmd))
                            onCopiedMessage(label)
                        }
                    )
                }
            }

            // Routing & Fallback Preferences
            item {
                MacroStatusCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Direct Routing & Fallback",
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary
                    )
                    Spacer(Modifier.height(10.dp))
                    SettingsRow(
                        title = "Prefer Direct Mode for Playback",
                        subtitle = "Uses Direct Touch Injection automatically for macro playback & hold-to-repeat when active. Recording mode (Direct, Overlay Pad, or Accessibility) is chosen explicitly on the Record tab.",
                        trailing = {
                            Switch(
                                checked = settings.preferDirectMode,
                                onCheckedChange = onSetPreferDirectMode,
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = TextPrimary,
                                    checkedTrackColor = ElectricPurple,
                                    uncheckedTrackColor = SurfaceElevated
                                ),
                                modifier = Modifier.testTag("direct_prefer_switch")
                            )
                        }
                    )
                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = SurfaceDivider)
                    SettingsRow(
                        title = "Auto-Fallback on Disconnect / Reboot",
                        subtitle = "Falls back to Overlay Touch Pad + Accessibility automatically if Direct Helper stops or the phone reboots",
                        trailing = {
                            Switch(
                                checked = settings.autoFallbackOnDisconnect,
                                onCheckedChange = onSetAutoFallback,
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = TextPrimary,
                                    checkedTrackColor = ElectricPurple,
                                    uncheckedTrackColor = SurfaceElevated
                                ),
                                modifier = Modifier.testTag("direct_autofallback_switch")
                            )
                        }
                    )
                }
            }

            // Honest Technical Notes Card
            item {
                MacroStatusCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = SurfaceSecondary,
                    borderColor = SurfaceDivider
                ) {
                    Text(
                        text = "Important Technical Notes",
                        style = MaterialTheme.typography.titleSmall,
                        color = TextPrimary
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "• Reboot behavior: Android terminates shell-level helpers after every reboot. MacroX detects the reboot automatically and falls back to Overlay Touch Pad + Accessibility until you reactivate.\n" +
                            "• Latency honesty: Direct passive capture avoids overlay touch interception delay, but exact latency still depends on hardware touch sampling, game frame rate, and device load.\n" +
                            "• Device compatibility: Reading /dev/input/eventX under UID 2000 works on many Android devices, though stricter OEM SELinux policies may restrict raw input access while still supporting direct playback or standard fallback.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
            }

            item { Spacer(Modifier.height(12.dp)) }
        }
    }
}

@Composable
private fun ShizukuChannelCard(
    shizukuStatus: ShizukuStatusSnapshot,
    isDirectActive: Boolean,
    onOpenShizukuApp: () -> Unit,
    onRequestPermission: () -> Unit,
    onActivate: () -> Unit
) {
    MacroStatusCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "Shizuku One-Tap Activation",
            style = MaterialTheme.typography.titleMedium,
            color = TextPrimary
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Recommended on-device activation without a PC. Launches MacroX's Direct Helper inside a Shizuku UserService (UID 2000 shell).",
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary
        )
        Spacer(Modifier.height(12.dp))

        ChecklistRow("Shizuku Installed", shizukuStatus.isInstalled)
        Spacer(Modifier.height(6.dp))
        ChecklistRow("Shizuku Service Running", shizukuStatus.isBinderRunning)
        Spacer(Modifier.height(6.dp))
        ChecklistRow("MacroX Permission Granted", shizukuStatus.isPermissionGranted)

        Spacer(Modifier.height(10.dp))
        Text(
            text = shizukuStatus.statusDetail,
            style = MaterialTheme.typography.bodySmall,
            color = if (shizukuStatus.isReadyToActivate) StatusSuccess else TextSecondary
        )

        AnimatedVisibility(visible = shizukuStatus.isActivating && shizukuStatus.activationStage != null) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = PurpleSubtle.copy(alpha = 0.45f),
                border = BorderStroke(1.dp, ElectricPurple.copy(alpha = 0.6f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp)
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = BrightPurple
                    )
                    Text(
                        text = shizukuStatus.activationStage.orEmpty(),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextPrimary
                    )
                }
            }
        }

        AnimatedVisibility(visible = !shizukuStatus.isActivating && shizukuStatus.lastError != null) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = StatusError.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, StatusError.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp)
            ) {
                Text(
                    text = shizukuStatus.lastError.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = StatusError,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = SurfaceSecondary,
            border = BorderStroke(1.dp, SurfaceDivider),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = "OEM setup (Shizuku guide): Set Shizuku & MacroX battery to Unrestricted. " +
                    "On Realme / OPPO (ColorOS), enable 'Disable permission monitoring' in Developer Options. " +
                    "On Xiaomi (MIUI/HyperOS), enable 'USB debugging (Security settings)'.",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary,
                modifier = Modifier.padding(10.dp)
            )
        }

        Spacer(Modifier.height(14.dp))

        when {
            !shizukuStatus.isInstalled -> {
                SecondaryButton(
                    text = "Install Shizuku from Play Store / GitHub",
                    onClick = onOpenShizukuApp,
                    enabled = false,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            !shizukuStatus.isBinderRunning -> {
                PrimaryPurpleButton(
                    text = "Open Shizuku to Start Service",
                    icon = Icons.Default.PlayArrow,
                    onClick = onOpenShizukuApp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("activate_open_shizuku_button")
                )
            }
            shizukuStatus.isPreV11 -> {
                PrimaryPurpleButton(
                    text = "Open Shizuku to Update (v11+ Required)",
                    icon = Icons.Default.Settings,
                    onClick = onOpenShizukuApp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("activate_update_shizuku_button")
                )
            }
            !shizukuStatus.isPermissionGranted && shizukuStatus.shouldShowPermissionRationale -> {
                PrimaryPurpleButton(
                    text = "Open Shizuku to Allow MacroX",
                    icon = Icons.Default.Settings,
                    onClick = onOpenShizukuApp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("activate_shizuku_rationale_button")
                )
            }
            !shizukuStatus.isPermissionGranted -> {
                PrimaryPurpleButton(
                    text = "Grant Shizuku Permission",
                    icon = Icons.Default.Check,
                    onClick = onRequestPermission,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("activate_grant_shizuku_button")
                )
            }
            else -> {
                PrimaryPurpleButton(
                    text = when {
                        shizukuStatus.isActivating -> "Connecting Shizuku Helper..."
                        shizukuStatus.lastError != null -> "Retry Shizuku Activation"
                        isDirectActive -> "Re-Sync Shizuku Direct Helper"
                        else -> "Activate Direct Mode via Shizuku"
                    },
                    icon = Icons.Default.PlayArrow,
                    enabled = !shizukuStatus.isActivating,
                    onClick = onActivate,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("activate_shizuku_button")
                )
            }
        }
    }
}

@Composable
private fun WirelessAdbChannelCard(
    wirelessState: WirelessAdbDiscoveryState,
    notificationsGranted: Boolean,
    isDirectActive: Boolean,
    onOpenDeveloperOptions: () -> Unit,
    onStartPairingNotification: () -> Unit,
    onToggleScan: () -> Unit,
    onPairCodeSubmit: (code: String, manualPairingEndpoint: String?, manualConnectEndpoint: String?) -> Unit,
    onReconnect: (manualConnectEndpoint: String?) -> Unit,
    onCopyCommand: (String) -> Unit
) {
    val manualCommand = remember { UsbAdbActivationHelper.buildManualAdbLaunchCommand() }
    var pairingCode by rememberSaveable { mutableStateOf("") }
    var showManualEndpoints by rememberSaveable { mutableStateOf(false) }
    var manualPairingEndpoint by rememberSaveable { mutableStateOf("") }
    var manualConnectEndpoint by rememberSaveable { mutableStateOf("") }
    var showPcFallback by rememberSaveable { mutableStateOf(false) }

    MacroStatusCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("wireless_pairing_code_card")
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Wireless Debugging (Android 11+)",
                style = MaterialTheme.typography.titleMedium,
                color = TextPrimary,
                modifier = Modifier.weight(1f)
            )
            if (wirelessState.isPairedKeyReady) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = StatusSuccess.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, StatusSuccess.copy(alpha = 0.45f))
                ) {
                    Text(
                        text = "PAIRED KEY READY",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                        color = StatusSuccess,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
        }

        Spacer(Modifier.height(6.dp))
        Text(
            text = wirelessState.statusNote,
            style = MaterialTheme.typography.bodySmall,
            color = when {
                !wirelessState.isSupportedOnDevice -> StatusWarning
                wirelessState.phase == WirelessPairingPhase.FAILED -> StatusError
                isDirectActive || wirelessState.phase == WirelessPairingPhase.ACTIVE -> StatusSuccess
                else -> TextSecondary
            }
        )

        AnimatedVisibility(visible = wirelessState.isBusy) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = PurpleSubtle.copy(alpha = 0.45f),
                border = BorderStroke(1.dp, ElectricPurple.copy(alpha = 0.6f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp)
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = BrightPurple
                    )
                    Text(
                        text = "${wirelessState.phase.label}...",
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                        color = TextPrimary
                    )
                }
            }
        }

        AnimatedVisibility(visible = !wirelessState.isBusy && !wirelessState.lastError.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = StatusError.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, StatusError.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp)
                    .testTag("wireless_error_banner")
            ) {
                Text(
                    text = wirelessState.lastError.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = StatusError,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // Detected endpoints readout
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = SurfaceSecondary,
            border = BorderStroke(
                1.dp,
                if (wirelessState.pairingEndpoint != null || wirelessState.connectEndpoint != null) {
                    ElectricPurple.copy(alpha = 0.5f)
                } else {
                    SurfaceDivider
                }
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "Pairing IP:Port: ${wirelessState.pairingEndpoint ?: "Waiting for 'Pair with pairing code' popup..."}",
                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                    color = if (wirelessState.pairingEndpoint != null) BrightPurple else TextMuted
                )
                Text(
                    text = "Connect IP:Port: ${wirelessState.connectEndpoint ?: "Waiting for Wireless Debugging toggle..."}",
                    style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                    color = if (wirelessState.connectEndpoint != null) StatusSuccess else TextMuted
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // 1. Recommended Shade Notification + Developer Options button
        if (wirelessState.isSupportedOnDevice) {
            PrimaryPurpleButton(
                text = if (notificationsGranted) {
                    "Pairing Notification & Settings"
                } else {
                    "Allow Notifications & Pair"
                },
                icon = Icons.Default.Notifications,
                enabled = !wirelessState.isBusy,
                onClick = onStartPairingNotification,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("activate_wireless_notification_button")
            )

            Spacer(Modifier.height(8.dp))
            Text(
                text = "Leaving Settings changes the 6-digit code. Keep 'Pair device with pairing code' open, pull down the notification shade, and enter the code right inside MacroX's notification.",
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary
            )

            Spacer(Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                SecondaryButton(
                    text = "Dev Options",
                    icon = Icons.Default.Settings,
                    accentColor = BrightPurple,
                    borderColor = ElectricPurple.copy(alpha = 0.55f),
                    onClick = onOpenDeveloperOptions,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("activate_open_dev_options_button")
                )
                SecondaryButton(
                    text = if (wirelessState.isScanning) "Stop Scan" else "Scan Wi-Fi",
                    icon = Icons.Default.Refresh,
                    enabled = wirelessState.isSupportedOnDevice && !wirelessState.isBusy,
                    accentColor = BrightPurple,
                    borderColor = ElectricPurple.copy(alpha = 0.55f),
                    onClick = onToggleScan,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("activate_wireless_scan_button")
                )
            }

            Spacer(Modifier.height(14.dp))
            HorizontalDivider(color = SurfaceDivider)
            Spacer(Modifier.height(14.dp))

            // 2. In-App 6-Digit Pairing Card
            Text(
                text = "Or Enter 6-Digit Pairing Code Here",
                style = MaterialTheme.typography.titleSmall,
                color = TextPrimary
            )
            Spacer(Modifier.height(8.dp))

            OutlinedTextField(
                value = pairingCode,
                onValueChange = { input ->
                    val filtered = input.filter { it.isDigit() }.take(6)
                    pairingCode = filtered
                },
                label = { Text("6-digit Wireless Debugging code") },
                placeholder = { Text("e.g. 482913") },
                singleLine = true,
                enabled = !wirelessState.isBusy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                textStyle = MaterialTheme.typography.titleMedium.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                    letterSpacing = 4.sp,
                    color = TextPrimary
                ),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = ElectricPurple,
                    unfocusedBorderColor = SurfaceDivider,
                    focusedLabelColor = BrightPurple,
                    unfocusedLabelColor = TextSecondary,
                    cursorColor = BrightPurple
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("wireless_pairing_code_input")
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(
                    onClick = { showManualEndpoints = !showManualEndpoints },
                    modifier = Modifier.testTag("wireless_manual_endpoint_toggle")
                ) {
                    Text(
                        text = if (showManualEndpoints) "Hide Manual IP:Port" else "Enter IP:Port Manually",
                        color = BrightPurple
                    )
                }
            }

            AnimatedVisibility(visible = showManualEndpoints) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(bottom = 10.dp)
                ) {
                    OutlinedTextField(
                        value = manualPairingEndpoint,
                        onValueChange = { manualPairingEndpoint = it },
                        label = { Text("Pairing IP:Port (optional override)") },
                        placeholder = { Text("e.g. 192.168.1.25:37421") },
                        singleLine = true,
                        enabled = !wirelessState.isBusy,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            fontFamily = JetBrainsMonoFontFamily,
                            color = TextPrimary
                        ),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = ElectricPurple,
                            unfocusedBorderColor = SurfaceDivider,
                            focusedLabelColor = BrightPurple,
                            unfocusedLabelColor = TextSecondary
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("wireless_manual_pairing_input")
                    )
                    OutlinedTextField(
                        value = manualConnectEndpoint,
                        onValueChange = { manualConnectEndpoint = it },
                        label = { Text("Connect IP:Port (optional override)") },
                        placeholder = { Text("e.g. 192.168.1.25:41835") },
                        singleLine = true,
                        enabled = !wirelessState.isBusy,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            fontFamily = JetBrainsMonoFontFamily,
                            color = TextPrimary
                        ),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = ElectricPurple,
                            unfocusedBorderColor = SurfaceDivider,
                            focusedLabelColor = BrightPurple,
                            unfocusedLabelColor = TextSecondary
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("wireless_manual_connect_input")
                    )
                }
            }

            PrimaryPurpleButton(
                text = if (wirelessState.isBusy) {
                    wirelessState.phase.label + "..."
                } else {
                    "Pair & Start Direct Helper"
                },
                icon = Icons.Default.PlayArrow,
                enabled = pairingCode.length == 6 && !wirelessState.isBusy,
                onClick = {
                    onPairCodeSubmit(
                        pairingCode,
                        manualPairingEndpoint.trim().ifEmpty { null },
                        manualConnectEndpoint.trim().ifEmpty { null }
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("wireless_pair_activate_button")
            )

            // 3. One-tap Reconnect if already paired
            if (wirelessState.isPairedKeyReady) {
                Spacer(Modifier.height(10.dp))
                SecondaryButton(
                    text = if (isDirectActive) "Re-Sync Wireless Direct Helper" else "Reconnect Direct Helper (Already Paired)",
                    icon = Icons.Default.Refresh,
                    enabled = !wirelessState.isBusy,
                    accentColor = StatusSuccess,
                    borderColor = StatusSuccess.copy(alpha = 0.55f),
                    onClick = {
                        onReconnect(manualConnectEndpoint.trim().ifEmpty { null })
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("wireless_reconnect_button")
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        TextButton(
            onClick = { showPcFallback = !showPcFallback },
            modifier = Modifier.testTag("wireless_pc_fallback_toggle")
        ) {
            Text(
                text = if (showPcFallback) "Hide PC ADB Fallback Command" else "Advanced: PC / Manual ADB Command",
                color = TextSecondary
            )
        }

        AnimatedVisibility(visible = showPcFallback) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "If you prefer activating from a Windows PC instead of on-phone pairing, run MacroX-Direct-Wireless-Activate.bat or the manual command below after adb connect.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
                CommandBox(
                    label = "Manual Wireless/USB ADB Command",
                    command = manualCommand,
                    copyTestTag = "copy_wireless_adb_command_button",
                    onCopy = { onCopyCommand(manualCommand) }
                )
            }
        }
    }
}

@Composable
private fun UsbAdbChannelCard(
    onCopyCommand: (String, String) -> Unit
) {
    val launchCmd = remember { UsbAdbActivationHelper.buildManualAdbLaunchCommand() }
    val checkCmd = remember { UsbAdbActivationHelper.buildEntryPointCheckCommand() }

    MacroStatusCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "USB ADB Activation (Windows / PC)",
            style = MaterialTheme.typography.titleMedium,
            color = TextPrimary
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Works on Android 10–15 without installing any extra app on your phone. Run MacroX-Direct-Activate.bat on Windows 10/11 — Direct Helper launches from MacroX's installed APK and connects automatically.",
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary
        )

        Spacer(Modifier.height(12.dp))

        Text(
            text = "1. Enable USB Debugging in Android Developer Options and connect via USB.\n" +
                "2. Accept the 'Allow USB debugging' RSA prompt on your phone.\n" +
                "3. Run MacroX-Direct-Activate.bat (or copy the manual command below).\n" +
                "4. You can unplug USB once status turns ACTIVE until the next phone reboot.",
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary
        )

        Spacer(Modifier.height(12.dp))

        CommandBox(
            label = "Manual PC ADB Launch Command (No CLI Token)",
            command = launchCmd,
            copyTestTag = "copy_usb_adb_command_button",
            onCopy = { onCopyCommand("USB ADB launch command", launchCmd) }
        )

        Spacer(Modifier.height(10.dp))

        CommandBox(
            label = "Verify Helper Entry Point",
            command = checkCmd,
            copyTestTag = "copy_usb_check_command_button",
            onCopy = { onCopyCommand("Entry-point check command", checkCmd) }
        )
    }
}

@Composable
private fun CommandBox(
    label: String,
    command: String,
    copyTestTag: String,
    onCopy: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = TextSecondary
        )
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = ObsidianBg,
            border = BorderStroke(1.dp, SurfaceDivider),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = command,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFontFamily),
                    color = TextPrimary
                )
                Spacer(Modifier.height(8.dp))
                SecondaryButton(
                    text = "Copy Command",
                    icon = MacroXIcons.ContentCopy,
                    accentColor = BrightPurple,
                    borderColor = ElectricPurple.copy(alpha = 0.55f),
                    onClick = onCopy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(copyTestTag)
                )
            }
        }
    }
}

@Composable
private fun ChecklistRow(label: String, passed: Boolean) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier
                .size(9.dp)
                .clip(CircleShape)
                .background(if (passed) StatusSuccess else StatusWarning)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = if (passed) TextPrimary else TextSecondary
        )
    }
}

@Composable
private fun CapabilityBadge(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier
) {
    val color = if (active) StatusSuccess else TextMuted
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = color.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.35f)),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(color)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = if (active) TextPrimary else TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun DirectStatePill(
    directStatus: DirectEngineStatus,
    modifier: Modifier = Modifier
) {
    val (label, color) = when (directStatus.state) {
        DirectConnectionState.ACTIVE -> "DIRECT" to StatusSuccess
        DirectConnectionState.ACTIVATING -> "CONNECTING" to BrightPurple
        DirectConnectionState.DEGRADED -> "DEGRADED" to StatusWarning
        DirectConnectionState.FALLBACK_DISCONNECTED -> "FALLBACK" to StatusWarning
        DirectConnectionState.INACTIVE -> "STANDARD" to TextMuted
    }
    Surface(
        shape = RoundedCornerShape(50),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.45f)),
        modifier = modifier.wrapContentWidth(unbounded = true)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(color)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                color = color,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}
