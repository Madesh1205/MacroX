package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.model.AppSettings
import com.example.model.FloatingButtonConfig
import com.example.model.FloatingButtonTriggerMode
import com.example.model.GameProfile
import com.example.model.MacroData
import com.example.model.RepeatMode
import com.example.overlay.DockAutoHideController
import com.example.overlay.OverlayLayoutSafety
import com.example.overlay.OverlayOverlapReport
import com.example.permissions.PermissionStatus
import com.example.ui.components.ConfirmationDialog
import com.example.ui.components.EmptyStateView
import com.example.ui.components.FloatingButtonPreview
import com.example.ui.components.MacroStatusCard
import com.example.ui.components.MacroXIcons
import com.example.ui.components.PermissionStatusRow
import com.example.ui.components.SecondaryButton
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
import com.example.ui.theme.SurfacePrimary
import com.example.ui.theme.SurfaceSecondary
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.util.MacroFormatters
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FloatingControlsScreen(
    buttons: List<FloatingButtonConfig>,
    macros: List<MacroData>,
    settings: AppSettings,
    permissionStatus: PermissionStatus,
    isMacroOverlayActive: Boolean,
    gameProfiles: List<GameProfile> = emptyList(),
    overlapReport: OverlayOverlapReport = OverlayLayoutSafety.detectLayoutOverlaps(buttons, settings),
    previewScreenWidthPx: Int = OverlayLayoutSafety.DEFAULT_SCREEN_WIDTH_PX,
    previewScreenHeightPx: Int = OverlayLayoutSafety.DEFAULT_SCREEN_HEIGHT_PX,
    displayDensity: Float = 2.75f,
    onToggleMacroOverlay: (Boolean) -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onStopAllPlayback: () -> Unit,
    onAddButton: () -> Unit,
    onUpdateButton: (FloatingButtonConfig) -> Unit,
    onDeleteButton: (Long) -> Unit,
    onResetPositions: () -> Unit,
    onResetDockPosition: () -> Unit = {},
    onUpdateCollapsedByDefault: (Boolean) -> Unit,
    onUpdateDockAutoHideDelaySec: (Int) -> Unit,
    onUpdateAutoCreateButtonOnQuickSave: (Boolean) -> Unit,
    onCreateProfile: (String) -> Unit = {},
    onActivateProfile: (Long) -> Unit = {},
    onSyncProfile: (Long) -> Unit = {},
    onRenameProfile: (Long, String) -> Unit = { _, _ -> },
    onDuplicateProfile: (Long) -> Unit = {},
    onDeleteProfile: (Long) -> Unit = {}
) {
    var showCreateProfileDialog by remember { mutableStateOf(false) }
    var profileToRename by remember { mutableStateOf<GameProfile?>(null) }
    var profileToDelete by remember { mutableStateOf<GameProfile?>(null) }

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
            // Header
            item {
                Column {
                    Text(
                        text = "Floating Controls",
                        style = MaterialTheme.typography.headlineMedium,
                        color = TextPrimary
                    )
                    Text(
                        text = "Manage game profiles, button layouts, and overlay safety.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
            }

            // Master Control + Overlay Permission + STOP ALL
            item {
                MacroStatusCard(
                    modifier = Modifier.fillMaxWidth(),
                    borderColor = if (isMacroOverlayActive) ElectricPurple else SurfaceDivider
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Unified Gaming Dock",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            Text(
                                text = if (isMacroOverlayActive) {
                                    "Dock active · Record, switch speed, or hide to screen edge over games"
                                } else {
                                    "Show the unified dock & custom floating buttons above games"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                        Switch(
                            checked = isMacroOverlayActive,
                            onCheckedChange = onToggleMacroOverlay,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = TextPrimary,
                                checkedTrackColor = ElectricPurple,
                                uncheckedTrackColor = SurfaceElevated
                            ),
                            modifier = Modifier.testTag("floating_master_switch")
                        )
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp), color = SurfaceDivider)

                    PermissionStatusRow(
                        title = "Overlay Permission",
                        subtitle = if (permissionStatus.overlayGranted) {
                            "Granted · WindowManager overlay ready"
                        } else {
                            "Enable 'Display over other apps' to launch overlays"
                        },
                        isGranted = permissionStatus.overlayGranted,
                        actionLabel = if (permissionStatus.overlayGranted) null else "Enable",
                        onActionClick = onOpenOverlaySettings,
                        testTag = "floating_enable_overlay_btn"
                    )

                    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp), color = SurfaceDivider)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Start Dock Hidden as Edge Tab",
                                style = MaterialTheme.typography.titleSmall,
                                color = TextPrimary
                            )
                            Text(
                                text = "Snap directly into a translucent edge handle until tapped",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                        Switch(
                            checked = settings.floatingPanelCollapsedByDefault,
                            onCheckedChange = onUpdateCollapsedByDefault,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = TextPrimary,
                                checkedTrackColor = ElectricPurple,
                                uncheckedTrackColor = SurfaceElevated
                            )
                        )
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp), color = SurfaceDivider)

                    Text(
                        text = "Auto-Hide Dock Delay",
                        style = MaterialTheme.typography.titleSmall,
                        color = TextPrimary
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Tuck the idle dock to a screen edge automatically",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        DockAutoHideController.DELAY_PRESETS_SEC.forEach { sec ->
                            FilterChip(
                                selected = settings.dockAutoHideDelaySec == sec,
                                onClick = { onUpdateDockAutoHideDelaySec(sec) },
                                label = { Text(if (sec == 0) "Off" else "${sec}s", maxLines = 1) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = PurpleSubtle,
                                    selectedLabelColor = BrightPurple
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("floating_autohide_${sec}s")
                            )
                        }
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp), color = SurfaceDivider)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Auto-Create Button on Quick-Save",
                                style = MaterialTheme.typography.titleSmall,
                                color = TextPrimary
                            )
                            Text(
                                text = "Spawn a non-overlapping trigger button after each saved recording",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                        Switch(
                            checked = settings.autoCreateButtonOnQuickSave,
                            onCheckedChange = onUpdateAutoCreateButtonOnQuickSave,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = TextPrimary,
                                checkedTrackColor = ElectricPurple,
                                uncheckedTrackColor = SurfaceElevated
                            ),
                            modifier = Modifier.testTag("floating_auto_create_btn_switch")
                        )
                    }

                    Spacer(Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = onStopAllPlayback,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = StatusError,
                                contentColor = TextPrimary
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("floating_stop_all_button")
                        ) {
                            Icon(MacroXIcons.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("STOP ALL", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                        }
                        SecondaryButton(
                            text = "Reset Dock",
                            icon = MacroXIcons.RestartAlt,
                            onClick = onResetDockPosition,
                            modifier = Modifier.testTag("floating_reset_dock_button")
                        )
                    }
                }
            }

            // Game Profiles Section
            item {
                MacroStatusCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("floating_profiles_section")
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Game Profiles",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            Text(
                                text = "Save and switch button layouts, speed, and repeat presets per game.",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        SecondaryButton(
                            text = "Save Profile",
                            icon = Icons.Default.Add,
                            accentColor = BrightPurple,
                            borderColor = ElectricPurple.copy(alpha = 0.55f),
                            onClick = { showCreateProfileDialog = true },
                            modifier = Modifier.testTag("floating_create_profile_btn")
                        )
                    }

                    if (gameProfiles.isEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = "No profiles yet. Tap Save Profile to store your current buttons and playback settings.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextMuted
                        )
                    } else {
                        Spacer(Modifier.height(12.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            gameProfiles.forEach { profile ->
                                GameProfileRowCard(
                                    profile = profile,
                                    onActivate = { onActivateProfile(profile.id) },
                                    onSync = { onSyncProfile(profile.id) },
                                    onRename = { profileToRename = profile },
                                    onDuplicate = { onDuplicateProfile(profile.id) },
                                    onDelete = { profileToDelete = profile }
                                )
                            }
                        }
                    }
                }
            }

            // Live Visual Preview of Floating Buttons + Dock
            item {
                FloatingButtonPreview(
                    buttons = buttons,
                    settings = settings,
                    overlapReport = overlapReport,
                    screenWidthPx = previewScreenWidthPx,
                    screenHeightPx = previewScreenHeightPx,
                    density = displayDensity,
                    panelCollapsed = settings.floatingPanelCollapsedByDefault
                )
            }

            // Dock / Button Overlap Warning Banner
            if (overlapReport.hasAnyOverlap) {
                item {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = SurfaceSecondary,
                        border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.7f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("floating_overlap_warning_banner")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    imageVector = MacroXIcons.WarningAmber,
                                    contentDescription = null,
                                    tint = StatusWarning,
                                    modifier = Modifier.size(20.dp)
                                )
                                Column {
                                    Text(
                                        text = if (overlapReport.hasDockOverlap) {
                                            "Floating Button Overlaps Dock"
                                        } else {
                                            "Floating Buttons Overlap"
                                        },
                                        style = MaterialTheme.typography.titleSmall,
                                        color = StatusWarning
                                    )
                                    Text(
                                        text = "Auto-arrange moves buttons into safe screen zones away from the dock.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TextSecondary
                                    )
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            TextButton(
                                onClick = onResetPositions,
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("floating_auto_arrange_btn")
                            ) {
                                Text("Auto-Arrange", color = BrightPurple, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }

            // Buttons Header & Actions
            item {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Macro Buttons (${buttons.size})",
                        style = MaterialTheme.typography.titleLarge,
                        color = TextPrimary
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (buttons.isNotEmpty()) {
                            SecondaryButton(
                                text = "Auto-Arrange",
                                icon = MacroXIcons.RestartAlt,
                                onClick = onResetPositions,
                                modifier = Modifier.testTag("reset_floating_positions_button")
                            )
                        }
                        SecondaryButton(
                            text = "Add",
                            icon = Icons.Default.Add,
                            accentColor = BrightPurple,
                            borderColor = ElectricPurple.copy(alpha = 0.6f),
                            onClick = onAddButton,
                            modifier = Modifier.testTag("add_floating_button")
                        )
                    }
                }
            }

            if (buttons.isEmpty()) {
                item {
                    EmptyStateView(
                        icon = MacroXIcons.LayersFilled,
                        title = "No floating buttons",
                        description = "Add a customizable floating trigger button, assign one of your macros, and drag it anywhere on screen.",
                        actionLabel = "Add Floating Button",
                        onActionClick = onAddButton,
                        actionTestTag = "empty_add_floating_button"
                    )
                }
            } else {
                items(buttons, key = { it.id }) { btn ->
                    val isOverlapping = btn.id in overlapReport.dockOverlappingButtonIds ||
                        btn.id in overlapReport.buttonOverlappingIds
                    FloatingButtonConfigCard(
                        config = btn,
                        macros = macros,
                        isOverlapping = isOverlapping,
                        overlapsDock = btn.id in overlapReport.dockOverlappingButtonIds,
                        onUpdate = onUpdateButton,
                        onDelete = { onDeleteButton(btn.id) }
                    )
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }

    if (showCreateProfileDialog) {
        ProfileNameDialog(
            title = "Save Game Profile",
            confirmLabel = "Save",
            initialName = "Profile ${gameProfiles.size + 1}",
            onConfirm = { name ->
                onCreateProfile(name)
                showCreateProfileDialog = false
            },
            onDismiss = { showCreateProfileDialog = false }
        )
    }

    profileToRename?.let { target ->
        ProfileNameDialog(
            title = "Rename Profile",
            confirmLabel = "Save",
            initialName = target.name,
            onConfirm = { name ->
                onRenameProfile(target.id, name)
                profileToRename = null
            },
            onDismiss = { profileToRename = null }
        )
    }

    profileToDelete?.let { target ->
        ConfirmationDialog(
            title = "Delete Profile?",
            message = "Delete profile '${target.name}'? Your saved macros remain in the Library.",
            confirmLabel = "Delete",
            isDestructive = true,
            onConfirm = {
                onDeleteProfile(target.id)
                profileToDelete = null
            },
            onDismiss = { profileToDelete = null }
        )
    }
}

@Composable
private fun GameProfileRowCard(
    profile: GameProfile,
    onActivate: () -> Unit,
    onSync: () -> Unit,
    onRename: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val repeatSummary = when (profile.repeatMode) {
        RepeatMode.ONCE -> "Once"
        RepeatMode.COUNT -> "${profile.repeatCount}x"
        RepeatMode.INFINITE -> "Infinite"
        RepeatMode.HOLD_TO_REPEAT -> "Hold"
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (profile.isActive) PurpleSubtle.copy(alpha = 0.55f) else SurfaceSecondary,
        border = BorderStroke(1.dp, if (profile.isActive) ElectricPurple else SurfaceDivider),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("game_profile_card_${profile.id}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.titleSmall,
                        color = TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (profile.isActive) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = StatusSuccess.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, StatusSuccess.copy(alpha = 0.5f))
                        ) {
                            Text(
                                text = "Active",
                                style = MaterialTheme.typography.labelSmall,
                                color = StatusSuccess,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "${profile.buttonSnapshots.size} buttons · ${MacroFormatters.formatSpeed(profile.defaultSpeed)} · $repeatSummary",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(Modifier.width(6.dp))

            if (profile.isActive) {
                TextButton(
                    onClick = onSync,
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("profile_sync_${profile.id}")
                ) {
                    Text("Update", color = BrightPurple, maxLines = 1, softWrap = false)
                }
            } else {
                TextButton(
                    onClick = onActivate,
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("profile_activate_${profile.id}")
                ) {
                    Text("Switch", color = BrightPurple, maxLines = 1, softWrap = false)
                }
            }

            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("profile_more_${profile.id}")
                ) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "Profile options for ${profile.name}",
                        tint = TextSecondary,
                        modifier = Modifier.size(19.dp)
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                    containerColor = SurfaceElevated
                ) {
                    DropdownMenuItem(
                        text = { Text("Update with Current Layout", color = TextPrimary) },
                        onClick = { menuExpanded = false; onSync() }
                    )
                    DropdownMenuItem(
                        text = { Text("Rename", color = TextPrimary) },
                        onClick = { menuExpanded = false; onRename() }
                    )
                    DropdownMenuItem(
                        text = { Text("Duplicate", color = TextPrimary) },
                        onClick = { menuExpanded = false; onDuplicate() }
                    )
                    HorizontalDivider(color = SurfaceDivider)
                    DropdownMenuItem(
                        text = { Text("Delete", color = StatusError) },
                        onClick = { menuExpanded = false; onDelete() }
                    )
                }
            }
        }
    }
}

@Composable
private fun ProfileNameDialog(
    title: String,
    confirmLabel: String,
    initialName: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var draftName by remember(initialName) { mutableStateOf(initialName) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SurfaceElevated,
        title = {
            Text(title, style = MaterialTheme.typography.titleLarge, color = TextPrimary)
        },
        text = {
            OutlinedTextField(
                value = draftName,
                onValueChange = { draftName = it.take(40) },
                label = { Text("Profile Name") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("profile_name_input")
            )
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(draftName) },
                enabled = draftName.trim().isNotEmpty(),
                colors = ButtonDefaults.buttonColors(containerColor = ElectricPurple, contentColor = TextPrimary),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.testTag("profile_dialog_confirm")
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = TextSecondary)
            }
        }
    )
}

@Composable
private fun FloatingButtonConfigCard(
    config: FloatingButtonConfig,
    macros: List<MacroData>,
    isOverlapping: Boolean,
    overlapsDock: Boolean,
    onUpdate: (FloatingButtonConfig) -> Unit,
    onDelete: () -> Unit
) {
    var macroMenuExpanded by remember { mutableStateOf(false) }
    var labelText by remember(config.id, config.label) { mutableStateOf(config.label) }
    val assignedMacroName = macros.firstOrNull { it.id == config.macroId }?.name ?: "Unassigned"
    val accentColor = Color(config.colorArgb)

    MacroStatusCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("floating_btn_card_${config.id}"),
        borderColor = when {
            isOverlapping -> StatusWarning.copy(alpha = 0.7f)
            config.isEnabled -> accentColor.copy(alpha = 0.45f)
            else -> SurfaceDivider
        }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .alpha(config.alpha.coerceIn(0.3f, 1f))
                    .clip(CircleShape)
                    .background(SurfaceSecondary)
                    .border(1.5.dp, accentColor, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = labelText.ifBlank { "M" }.take(6),
                    style = MaterialTheme.typography.labelLarge,
                    color = TextPrimary,
                    maxLines = 1
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "Button '${labelText.ifBlank { "M" }}'",
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (isOverlapping) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = StatusWarning.copy(alpha = 0.14f),
                            border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.55f))
                        ) {
                            Text(
                                text = if (overlapsDock) "Dock Overlap" else "Overlap",
                                style = MaterialTheme.typography.labelSmall,
                                color = StatusWarning,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
                Text(
                    text = "Runs: $assignedMacroName · ${config.triggerMode.label}",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "Pos (${config.posX}, ${config.posY}) · ${config.sizeDp}dp · ${(config.alpha * 100).roundToInt()}%",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Switch(
                checked = config.isEnabled,
                onCheckedChange = { onUpdate(config.copy(isEnabled = it)) },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = TextPrimary,
                    checkedTrackColor = ElectricPurple,
                    uncheckedTrackColor = SurfaceElevated
                ),
                modifier = Modifier.testTag("floating_btn_enabled_${config.id}")
            )
            IconButton(
                onClick = onDelete,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("floating_btn_delete_${config.id}")
            ) {
                Icon(Icons.Default.Delete, contentDescription = "Delete button ${config.label}", tint = TextMuted)
            }
        }

        Spacer(Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = labelText,
                onValueChange = {
                    val trimmed = it.take(8)
                    labelText = trimmed
                    onUpdate(config.copy(label = trimmed))
                },
                label = { Text("On-Screen Label") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = ElectricPurple,
                    unfocusedBorderColor = SurfaceDivider,
                    focusedContainerColor = SurfaceSecondary,
                    unfocusedContainerColor = SurfaceSecondary
                ),
                modifier = Modifier
                    .weight(0.42f)
                    .testTag("floating_btn_label_input_${config.id}")
            )
            Box(modifier = Modifier.weight(0.58f)) {
                OutlinedButton(
                    onClick = { macroMenuExpanded = true },
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, SurfaceDivider),
                    colors = ButtonDefaults.outlinedButtonColors(containerColor = SurfaceSecondary),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .testTag("floating_btn_macro_picker_${config.id}")
                ) {
                    Text(
                        text = assignedMacroName,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = TextPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(Icons.Default.ArrowDropDown, contentDescription = "Select macro", tint = TextSecondary)
                }
                DropdownMenu(
                    expanded = macroMenuExpanded,
                    onDismissRequest = { macroMenuExpanded = false },
                    containerColor = SurfaceElevated
                ) {
                    DropdownMenuItem(
                        text = { Text("Unassigned", color = TextSecondary) },
                        onClick = {
                            macroMenuExpanded = false
                            onUpdate(config.copy(macroId = null))
                        }
                    )
                    macros.forEach { macro ->
                        DropdownMenuItem(
                            text = { Text(macro.name, color = TextPrimary) },
                            onClick = {
                                macroMenuExpanded = false
                                onUpdate(config.copy(macroId = macro.id))
                            }
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // Per-button Trigger Mode selector
        Text("Trigger Mode", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FloatingButtonTriggerMode.entries.forEach { mode ->
                val selected = config.triggerMode == mode
                FilterChip(
                    selected = selected,
                    onClick = { onUpdate(config.copy(triggerMode = mode)) },
                    label = {
                        Text(
                            text = when (mode) {
                                FloatingButtonTriggerMode.FOLLOW_MACRO -> "Macro"
                                FloatingButtonTriggerMode.TOGGLE -> "Toggle"
                                FloatingButtonTriggerMode.HOLD_TO_REPEAT -> "Hold"
                            },
                            maxLines = 1,
                            softWrap = false
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = PurpleSubtle,
                        selectedLabelColor = BrightPurple
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("floating_btn_trigger_${config.id}_${mode.name.lowercase()}")
                )
            }
        }

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Accent", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            Spacer(Modifier.width(8.dp))
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ButtonColorPresets.forEach { (argb, colorName) ->
                    val isSelected = config.colorArgb == argb
                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .clickable { onUpdate(config.copy(colorArgb = argb)) }
                            .testTag("floating_btn_color_${config.id}_$colorName"),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(if (isSelected) 28.dp else 22.dp)
                                .clip(CircleShape)
                                .background(Color(argb))
                                .border(
                                    width = if (isSelected) 2.dp else 1.dp,
                                    color = if (isSelected) TextPrimary else SurfaceDivider,
                                    shape = CircleShape
                                )
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Size · ${config.sizeDp}dp", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
            Text("Opacity · ${(config.alpha * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Slider(
                value = config.sizeDp.toFloat(),
                onValueChange = { onUpdate(config.copy(sizeDp = it.roundToInt())) },
                valueRange = 48f..88f,
                colors = SliderDefaults.colors(
                    thumbColor = accentColor,
                    activeTrackColor = accentColor,
                    inactiveTrackColor = SurfaceDivider
                ),
                modifier = Modifier.weight(1f)
            )
            Slider(
                value = config.alpha,
                onValueChange = { onUpdate(config.copy(alpha = it)) },
                valueRange = 0.30f..1.0f,
                colors = SliderDefaults.colors(
                    thumbColor = ElectricPurple,
                    activeTrackColor = ElectricPurple,
                    inactiveTrackColor = SurfaceDivider
                ),
                modifier = Modifier.weight(1f)
            )
        }
    }
}
