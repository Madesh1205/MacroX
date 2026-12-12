package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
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
import com.example.model.MacroData
import com.example.overlay.DockAutoHideController
import com.example.permissions.PermissionStatus
import com.example.ui.components.EmptyStateView
import com.example.ui.components.FloatingButtonPreview
import com.example.ui.components.MacroStatusCard
import com.example.ui.components.MacroXIcons
import com.example.ui.components.PermissionStatusRow
import com.example.ui.components.PrimaryPurpleButton
import com.example.ui.components.SecondaryButton
import com.example.ui.theme.BrightPurple
import com.example.ui.theme.ButtonColorPresets
import com.example.ui.theme.ElectricPurple
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.PurpleSubtle
import com.example.ui.theme.StatusError
import com.example.ui.theme.SurfaceDivider
import com.example.ui.theme.SurfaceElevated
import com.example.ui.theme.SurfaceSecondary
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlin.math.roundToInt

@Composable
fun FloatingControlsScreen(
    buttons: List<FloatingButtonConfig>,
    macros: List<MacroData>,
    settings: AppSettings,
    permissionStatus: PermissionStatus,
    isMacroOverlayActive: Boolean,
    onToggleMacroOverlay: (Boolean) -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onStopAllPlayback: () -> Unit,
    onAddButton: () -> Unit,
    onUpdateButton: (FloatingButtonConfig) -> Unit,
    onDeleteButton: (Long) -> Unit,
    onResetPositions: () -> Unit,
    onUpdateCollapsedByDefault: (Boolean) -> Unit,
    onUpdateDockAutoHideDelaySec: (Int) -> Unit,
    onUpdateAutoCreateButtonOnQuickSave: (Boolean) -> Unit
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
                        text = "Configure draggable macro buttons rendered over other apps.",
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
                            "Grant 'Display over other apps' to enable"
                        },
                        isGranted = permissionStatus.overlayGranted,
                        actionLabel = if (permissionStatus.overlayGranted) null else "Grant",
                        onActionClick = onOpenOverlaySettings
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

                    Button(
                        onClick = onStopAllPlayback,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = StatusError,
                            contentColor = TextPrimary
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp)
                            .testTag("floating_stop_all_button")
                    ) {
                        Icon(MacroXIcons.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("STOP ALL PLAYBACK", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }

            // Live Visual Preview of Floating Buttons
            item {
                FloatingButtonPreview(
                    buttons = buttons,
                    panelCollapsed = settings.floatingPanelCollapsedByDefault
                )
            }

            // Buttons Header & Actions
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Macro Buttons (${buttons.size})",
                        style = MaterialTheme.typography.titleLarge,
                        color = TextPrimary
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (buttons.isNotEmpty()) {
                            SecondaryButton(
                                text = "Reset",
                                icon = MacroXIcons.RestartAlt,
                                onClick = onResetPositions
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
                        onActionClick = onAddButton
                    )
                }
            } else {
                items(buttons, key = { it.id }) { btn ->
                    FloatingButtonConfigCard(
                        config = btn,
                        macros = macros,
                        onUpdate = onUpdateButton,
                        onDelete = { onDeleteButton(btn.id) }
                    )
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@Composable
private fun FloatingButtonConfigCard(
    config: FloatingButtonConfig,
    macros: List<MacroData>,
    onUpdate: (FloatingButtonConfig) -> Unit,
    onDelete: () -> Unit
) {
    var macroMenuExpanded by remember { mutableStateOf(false) }
    var labelText by remember(config.id, config.label) { mutableStateOf(config.label) }
    val assignedMacroName = macros.firstOrNull { it.id == config.macroId }?.name ?: "Unassigned"
    val accentColor = Color(config.colorArgb)

    MacroStatusCard(
        modifier = Modifier.fillMaxWidth(),
        borderColor = if (config.isEnabled) accentColor.copy(alpha = 0.45f) else SurfaceDivider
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
                Text(
                    text = assignedMacroName,
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "Pos (${config.posX}, ${config.posY})  ·  ${config.sizeDp}dp  ·  ${(config.alpha * 100).roundToInt()}%",
                    style = MaterialTheme.typography.labelMedium,
                    color = TextSecondary
                )
            }
            Switch(
                checked = config.isEnabled,
                onCheckedChange = { onUpdate(config.copy(isEnabled = it)) },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = TextPrimary,
                    checkedTrackColor = ElectricPurple,
                    uncheckedTrackColor = SurfaceElevated
                )
            )
            IconButton(onClick = onDelete, modifier = Modifier.size(40.dp)) {
                Icon(Icons.Default.Delete, contentDescription = "Delete button", tint = TextMuted)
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
                label = { Text("Label") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = ElectricPurple,
                    unfocusedBorderColor = SurfaceDivider,
                    focusedContainerColor = SurfaceSecondary,
                    unfocusedContainerColor = SurfaceSecondary
                ),
                modifier = Modifier.weight(0.42f)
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
                ) {
                    Text(
                        text = assignedMacroName,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = TextPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(Icons.Default.ArrowDropDown, contentDescription = null, tint = TextSecondary)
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

        Spacer(Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Accent", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            Spacer(Modifier.width(2.dp))
            ButtonColorPresets.forEach { (argb, _) ->
                val isSelected = config.colorArgb == argb
                Box(
                    modifier = Modifier
                        .size(if (isSelected) 30.dp else 24.dp)
                        .clip(CircleShape)
                        .background(Color(argb))
                        .border(
                            width = if (isSelected) 2.dp else 1.dp,
                            color = if (isSelected) TextPrimary else SurfaceDivider,
                            shape = CircleShape
                        )
                        .clickable { onUpdate(config.copy(colorArgb = argb)) }
                )
            }
        }

        Spacer(Modifier.height(12.dp))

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
