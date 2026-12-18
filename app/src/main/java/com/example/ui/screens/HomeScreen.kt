package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.R
import com.example.direct.DirectConnectionState
import com.example.direct.DirectEngineStatus
import com.example.model.AppSettings
import com.example.model.GameProfile
import com.example.model.MacroData
import com.example.permissions.DeviceCompatibilityReport
import com.example.permissions.PermissionStatus
import com.example.playback.ActiveMacroPlayback
import com.example.playback.GestureScheduler
import com.example.playback.PlaybackState
import com.example.recording.RecordingSessionState
import com.example.repository.ProcessRecoveryNotice
import com.example.ui.components.ConfirmationDialog
import com.example.ui.components.EmptyStateView
import com.example.ui.components.GameMacroTopBar
import com.example.ui.components.MacroListItem
import com.example.ui.components.MacroStatusCard
import com.example.ui.components.MacroXIcons
import com.example.ui.components.PermissionStatusRow
import com.example.ui.components.PlaybackControlBar
import com.example.ui.components.PrimaryPurpleButton
import com.example.ui.components.ProcessRecoveryBanner
import com.example.ui.components.RecordingIndicator
import com.example.ui.components.RenameMacroDialog
import com.example.ui.components.SecondaryButton
import com.example.ui.theme.BrightPurple
import com.example.ui.theme.ElectricPurple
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
import com.example.util.MacroFormatters
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun HomeScreen(
    recentMacros: List<MacroData>,
    totalMacrosCount: Int,
    floatingButtonsCount: Int,
    settings: AppSettings,
    permissionStatus: PermissionStatus,
    compatibilityReport: DeviceCompatibilityReport,
    playbackState: PlaybackState,
    activePlaybacks: Map<Long, ActiveMacroPlayback> = emptyMap(),
    gameProfiles: List<GameProfile> = emptyList(),
    processRecoveryNotice: ProcessRecoveryNotice? = null,
    recordingState: RecordingSessionState,
    directStatus: DirectEngineStatus = DirectEngineStatus(),
    isMacroOverlayActive: Boolean,
    isRecordingOverlayActive: Boolean,
    onLaunchUnifiedDock: () -> Unit,
    onStartRecordingClick: () -> Unit,
    onOpenActivationCenter: () -> Unit = {},
    onActivateProfile: (Long) -> Unit = {},
    onSetDefaultSpeed: (Float) -> Unit,
    onSetTurboZeroGap: (Boolean) -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onPlayOrStopMacro: (MacroData) -> Unit,
    onPauseMacro: (Long) -> Unit = {},
    onResumeMacro: (Long) -> Unit = {},
    onStopMacro: (Long) -> Unit = {},
    onStopAllPlayback: () -> Unit,
    onDismissPlaybackError: () -> Unit,
    onDismissProcessRecoveryNotice: () -> Unit = {},
    onEditMacro: (Long) -> Unit,
    onRenameMacro: (Long, String) -> Unit,
    onDuplicateMacro: (Long) -> Unit,
    onExportSingleJson: (MacroData) -> Unit,
    onDeleteMacro: (Long) -> Unit,
    onNavigateToLibrary: () -> Unit,
    onNavigateToFloating: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToDiagnostics: () -> Unit = onNavigateToSettings,
    onOpenHelp: () -> Unit = {},
    onCreateBlankMacro: () -> Unit
) {
    var macroToRename by remember { mutableStateOf<MacroData?>(null) }
    var macroToDelete by remember { mutableStateOf<MacroData?>(null) }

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
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1. Top Bar: Wordmark + Small Icon + Help + Settings Shortcut
            item {
                GameMacroTopBar(
                    title = "MacroX",
                    showBrandLogo = true,
                    onSettingsClick = onNavigateToSettings,
                    trailingContent = {
                        androidx.compose.material3.IconButton(
                            onClick = onOpenHelp,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("topbar_help_button")
                        ) {
                            Icon(
                                imageVector = MacroXIcons.HelpOutline,
                                contentDescription = "Tutorial and Help",
                                tint = BrightPurple,
                                modifier = Modifier.size(21.dp)
                            )
                        }
                    }
                )
            }

            // 2. Process-Death Recovery Notice & Active Playback Control Bar
            if (processRecoveryNotice != null) {
                item {
                    ProcessRecoveryBanner(
                        notice = processRecoveryNotice,
                        onDismiss = onDismissProcessRecoveryNotice
                    )
                }
            }

            item {
                PlaybackControlBar(
                    playbackState = playbackState,
                    activePlaybacks = activePlaybacks,
                    onPauseMacro = onPauseMacro,
                    onResumeMacro = onResumeMacro,
                    onStopMacro = onStopMacro,
                    onStopAll = onStopAllPlayback,
                    onDismissMessage = onDismissPlaybackError
                )
            }

            // 2b. Direct Mode Activation Card (Shizuku / Wireless ADB / USB ADB)
            if (BuildConfig.DIRECT_MODE_ENABLED) {
                item {
                    MacroStatusCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("home_direct_activation_card"),
                        containerColor = if (directStatus.isActive) PurpleSubtle.copy(alpha = 0.38f) else SurfacePrimary,
                        borderColor = when {
                            directStatus.isActive -> StatusSuccess.copy(alpha = 0.65f)
                            directStatus.state == DirectConnectionState.FALLBACK_DISCONNECTED ||
                                directStatus.state == DirectConnectionState.DEGRADED -> StatusWarning.copy(alpha = 0.65f)
                            else -> SurfaceDivider
                        },
                        onClick = onOpenActivationCenter
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = "Direct Mode",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = TextPrimary
                                    )
                                    DirectStatePill(directStatus = directStatus)
                                }
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = if (directStatus.isActive) {
                                        "Active via ${directStatus.channel.label} · Passive raw capture & direct playback ready"
                                    } else {
                                        "Activate via Shizuku, Wireless ADB, or USB ADB for passive recording & direct playback"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondary
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            SecondaryButton(
                                text = if (directStatus.isActive) "Manage" else "Activate",
                                accentColor = if (directStatus.isActive) StatusSuccess else BrightPurple,
                                borderColor = if (directStatus.isActive) StatusSuccess.copy(alpha = 0.55f) else ElectricPurple.copy(alpha = 0.6f),
                                onClick = onOpenActivationCenter,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("home_direct_activate_button")
                            )
                        }
                    }
                }
            }

            // 3. Unified Gaming Dock Hero Card (1-Tap Launch + Inline Record + Permissions)
            item {
                MacroStatusCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = SurfacePrimary,
                    borderColor = if (isMacroOverlayActive) ElectricPurple.copy(alpha = 0.75f) else SurfaceDivider
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Unified Gaming Dock",
                                style = MaterialTheme.typography.titleLarge,
                                color = TextPrimary
                            )
                            Text(
                                text = "Record, quick-save, switch speed, and hide to screen edge from one bar.",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        RecordingIndicator(
                            status = recordingState.status,
                            isOverlayRunning = isRecordingOverlayActive || isMacroOverlayActive
                        )
                    }

                    Spacer(Modifier.height(14.dp))

                    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                        if (maxWidth < 360.dp) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                PrimaryPurpleButton(
                                    text = if (isMacroOverlayActive) "Close Floating Dock" else "Launch Floating Dock",
                                    icon = if (isMacroOverlayActive) MacroXIcons.Stop else MacroXIcons.LayersFilled,
                                    containerColor = if (isMacroOverlayActive) StatusError else ElectricPurple,
                                    onClick = onLaunchUnifiedDock,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("launch_unified_dock_button")
                                )
                                SecondaryButton(
                                    text = "Record",
                                    icon = MacroXIcons.FiberManualRecordFilled,
                                    accentColor = BrightPurple,
                                    borderColor = ElectricPurple.copy(alpha = 0.55f),
                                    onClick = onStartRecordingClick,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("record_new_macro_button")
                                )
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                PrimaryPurpleButton(
                                    text = if (isMacroOverlayActive) "Close Floating Dock" else "Launch Floating Dock",
                                    icon = if (isMacroOverlayActive) MacroXIcons.Stop else MacroXIcons.LayersFilled,
                                    containerColor = if (isMacroOverlayActive) StatusError else ElectricPurple,
                                    onClick = onLaunchUnifiedDock,
                                    modifier = Modifier
                                        .weight(1.45f)
                                        .testTag("launch_unified_dock_button")
                                )
                                SecondaryButton(
                                    text = "Record",
                                    icon = MacroXIcons.FiberManualRecordFilled,
                                    accentColor = BrightPurple,
                                    borderColor = ElectricPurple.copy(alpha = 0.55f),
                                    onClick = onStartRecordingClick,
                                    modifier = Modifier
                                        .weight(0.85f)
                                        .height(50.dp)
                                        .testTag("record_new_macro_button")
                                )
                            }
                        }
                    }

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 14.dp),
                        color = SurfaceDivider
                    )

                    PermissionStatusRow(
                        title = "Accessibility Service",
                        subtitle = if (permissionStatus.isPlaybackReady) {
                            "Gesture replay & Volume-Down stop ready"
                        } else {
                            "Required to replay recorded touches"
                        },
                        isGranted = permissionStatus.isPlaybackReady,
                        actionLabel = if (permissionStatus.isPlaybackReady) null else "Enable",
                        onActionClick = onOpenAccessibilitySettings,
                        testTag = "home_enable_accessibility_button"
                    )

                    Spacer(Modifier.height(10.dp))

                    PermissionStatusRow(
                        title = "Overlay Permission",
                        subtitle = if (permissionStatus.overlayGranted) {
                            if (isMacroOverlayActive) "Floating dock active over games" else "Ready to display dock over games"
                        } else {
                            "Required to draw the floating dock over games"
                        },
                        isGranted = permissionStatus.overlayGranted,
                        actionLabel = if (permissionStatus.overlayGranted) null else "Enable",
                        onActionClick = onOpenOverlaySettings,
                        testTag = "home_enable_overlay_button"
                    )
                }
            }

            // 4. Quick Speed & Turbo Zero-Gap Profile Card
            item {
                MacroStatusCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Speed & Turbo Engine",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            Text(
                                text = "Applies to dock playback and new quick-saved macros",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                        Text(
                            text = MacroFormatters.formatSpeed(settings.defaultPlaybackSpeed),
                            style = MaterialTheme.typography.titleMedium,
                            color = BrightPurple
                        )
                    }

                    Spacer(Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        GestureScheduler.SPEED_PRESETS.forEach { preset ->
                            val selected = abs(settings.defaultPlaybackSpeed - preset) < 0.05f
                            FilterChip(
                                selected = selected,
                                onClick = { onSetDefaultSpeed(preset) },
                                label = {
                                    Text(
                                        text = "${preset.roundToInt()}x",
                                        maxLines = 1
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = PurpleSubtle,
                                    selectedLabelColor = BrightPurple
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("home_speed_${preset.roundToInt()}x")
                            )
                        }
                    }

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 10.dp),
                        color = SurfaceDivider
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Turbo Zero-Gap Mode",
                                style = MaterialTheme.typography.titleSmall,
                                color = TextPrimary
                            )
                            Text(
                                text = "Batches rapid taps into one gesture dispatch and removes the 120ms loop gap. Actual game registration still depends on frame rate.",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Switch(
                            checked = settings.turboZeroGapEnabled,
                            onCheckedChange = onSetTurboZeroGap,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = TextPrimary,
                                checkedTrackColor = ElectricPurple,
                                uncheckedTrackColor = SurfaceElevated
                            ),
                            modifier = Modifier.testTag("home_turbo_switch")
                        )
                    }
                }
            }

            // 4b. Game Profile Fast Switcher (shown when profiles exist)
            if (gameProfiles.isNotEmpty()) {
                item {
                    MacroStatusCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("home_game_profiles_card")
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Game Profiles",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            TextButton(
                                onClick = onNavigateToFloating,
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("home_manage_profiles_btn")
                            ) {
                                Text("Manage", color = BrightPurple)
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            gameProfiles.forEach { profile ->
                                FilterChip(
                                    selected = profile.isActive,
                                    onClick = { onActivateProfile(profile.id) },
                                    label = {
                                        Text(
                                            text = profile.name,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = PurpleSubtle,
                                        selectedLabelColor = BrightPurple
                                    ),
                                    modifier = Modifier.testTag("home_profile_chip_${profile.id}")
                                )
                            }
                        }
                    }
                }
            }

            // 5. Quick Access Row
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "QUICK ACCESS",
                        style = MaterialTheme.typography.labelMedium,
                        color = TextMuted
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        QuickAccessTile(
                            icon = MacroXIcons.FolderOpenFilled,
                            title = "Library",
                            subtitle = MacroFormatters.formatMacroCount(totalMacrosCount),
                            onClick = onNavigateToLibrary,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("home_quick_library")
                        )
                        QuickAccessTile(
                            icon = MacroXIcons.LayersFilled,
                            title = "Buttons",
                            subtitle = if (isMacroOverlayActive) "Dock On ($floatingButtonsCount)" else "$floatingButtonsCount custom",
                            highlight = isMacroOverlayActive,
                            onClick = onNavigateToFloating,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("home_quick_floating")
                        )
                        QuickAccessTile(
                            icon = MacroXIcons.Memory,
                            title = "Diagnostics",
                            subtitle = "API ${compatibilityReport.apiLevel}",
                            onClick = onNavigateToDiagnostics,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("home_quick_diagnostics")
                        )
                    }

                    MacroStatusCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("home_tutorial_help_card"),
                        containerColor = PurpleSubtle.copy(alpha = 0.25f),
                        borderColor = ElectricPurple.copy(alpha = 0.45f),
                        onClick = onOpenHelp,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(PurpleSubtle),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = MacroXIcons.MenuBook,
                                        contentDescription = null,
                                        tint = BrightPurple,
                                        modifier = Modifier.size(19.dp)
                                    )
                                }
                                Column {
                                    Text(
                                        text = "Tutorial & Help Guide",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = TextPrimary
                                    )
                                    Text(
                                        text = "Guides for recording, Hold & Direct Mode",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TextSecondary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Open",
                                style = MaterialTheme.typography.labelLarge,
                                color = BrightPurple
                            )
                        }
                    }
                }
            }

            // 6. Recent Macros Header
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Recent Macros",
                        style = MaterialTheme.typography.titleLarge,
                        color = TextPrimary
                    )
                    TextButton(
                        onClick = onNavigateToLibrary,
                        modifier = Modifier.testTag("home_view_all_macros_button")
                    ) {
                        Text("View All", color = BrightPurple)
                    }
                }
            }

            // 7. Recent Macros List or Empty State
            if (recentMacros.isEmpty()) {
                item {
                    EmptyStateView(
                        icon = MacroXIcons.TouchApp,
                        title = "No macros yet",
                        description = "Launch the Floating Dock over your game to record and quick-save in 3 taps, or craft a custom sequence in the Editor.",
                        actionLabel = "Create in Editor",
                        onActionClick = onCreateBlankMacro,
                        actionTestTag = "home_create_manual_macro_button"
                    )
                }
            } else {
                items(recentMacros, key = { it.id }) { macro ->
                    val activeSession = activePlaybacks[macro.id]
                    val isPaused = activeSession?.isPaused == true ||
                        (playbackState is PlaybackState.Paused && playbackState.macroId == macro.id)
                    val isPlaying = (activeSession != null && !activeSession.isPaused) ||
                        (playbackState is PlaybackState.Playing && playbackState.macroId == macro.id)
                    MacroListItem(
                        macro = macro,
                        isPlaying = isPlaying,
                        isPaused = isPaused,
                        onPlayOrStop = { onPlayOrStopMacro(macro) },
                        onPauseOrResume = {
                            if (isPaused) onResumeMacro(macro.id) else onPauseMacro(macro.id)
                        },
                        onEdit = { onEditMacro(macro.id) },
                        onRename = { macroToRename = macro },
                        onDuplicate = { onDuplicateMacro(macro.id) },
                        onExport = { onExportSingleJson(macro) },
                        onDelete = { macroToDelete = macro },
                        showEditButton = false
                    )
                }
            }

            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp, bottom = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.brand_credit_short),
                        style = MaterialTheme.typography.labelMedium,
                        color = TextMuted,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.testTag("home_developer_credit")
                    )
                }
            }
        }
    }

    macroToRename?.let { target ->
        RenameMacroDialog(
            currentName = target.name,
            onConfirm = { newName ->
                onRenameMacro(target.id, newName)
                macroToRename = null
            },
            onDismiss = { macroToRename = null }
        )
    }

    macroToDelete?.let { target ->
        ConfirmationDialog(
            title = "Delete Macro?",
            message = "Remove '${target.name}' permanently? Any floating buttons assigned to it will be unassigned.",
            confirmLabel = "Delete",
            isDestructive = true,
            onConfirm = {
                onDeleteMacro(target.id)
                macroToDelete = null
            },
            onDismiss = { macroToDelete = null }
        )
    }
}

@Composable
private fun QuickAccessTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    highlight: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    MacroStatusCard(
        modifier = modifier,
        containerColor = if (highlight) PurpleSubtle.copy(alpha = 0.55f) else SurfacePrimary,
        borderColor = if (highlight) ElectricPurple.copy(alpha = 0.7f) else SurfaceDivider,
        onClick = onClick,
        contentPadding = PaddingValues(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(
                    if (highlight) {
                        Brush.linearGradient(listOf(ElectricPurple.copy(alpha = 0.35f), PurpleSubtle))
                    } else {
                        Brush.linearGradient(listOf(SurfaceSecondary, SurfaceSecondary))
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = title,
                tint = if (highlight) BrightPurple else TextSecondary,
                modifier = Modifier.size(18.dp)
            )
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.labelMedium,
            color = if (highlight) BrightPurple else TextMuted,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}
