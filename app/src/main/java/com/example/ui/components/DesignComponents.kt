package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.model.FloatingButtonConfig
import com.example.model.MacroData
import com.example.playback.PlaybackState
import com.example.recording.RecordingStatus
import com.example.ui.theme.BrightPurple
import com.example.ui.theme.ElectricPurple
import com.example.ui.theme.MutedPurple
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.PurpleSubtle
import com.example.ui.theme.RajdhaniFontFamily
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class NavDestinationItem(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
)

@Composable
fun GameMacroTopBar(
    title: String = "Game Macro",
    showBrandLogo: Boolean = true,
    onSettingsClick: (() -> Unit)? = null,
    trailingContent: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f)
        ) {
            if (showBrandLogo) {
                Image(
                    painter = painterResource(id = R.drawable.app_icon_gamemacro_1796880252098),
                    contentDescription = "Game Macro icon",
                    modifier = Modifier
                        .size(30.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .border(1.dp, SurfaceDivider, RoundedCornerShape(8.dp))
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontFamily = if (showBrandLogo) RajdhaniFontFamily else MaterialTheme.typography.titleLarge.fontFamily,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = if (showBrandLogo) 0.4.sp else (-0.1).sp
                ),
                color = TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            trailingContent?.invoke()
            if (onSettingsClick != null) {
                IconButton(
                    onClick = onSettingsClick,
                    modifier = Modifier
                        .size(44.dp)
                        .testTag("topbar_settings_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = "Open Settings",
                        tint = TextSecondary,
                        modifier = Modifier.size(21.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun GameMacroBottomNavigation(
    items: List<NavDestinationItem>,
    currentRoute: String?,
    onSelect: (NavDestinationItem) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        HorizontalDivider(thickness = 1.dp, color = SurfaceDivider)
        NavigationBar(
            containerColor = SurfacePrimary,
            tonalElevation = 0.dp,
            windowInsets = WindowInsets.navigationBars
        ) {
            items.forEach { item ->
                val selected = currentRoute == item.route
                NavigationBarItem(
                    selected = selected,
                    onClick = { onSelect(item) },
                    icon = {
                        Icon(
                            imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                            contentDescription = item.label,
                            modifier = Modifier.size(22.dp)
                        )
                    },
                    label = {
                        Text(
                            text = item.label,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    colors = NavigationBarItemDefaults.colors(
                        selectedIconColor = ElectricPurple,
                        selectedTextColor = ElectricPurple,
                        indicatorColor = PurpleSubtle,
                        unselectedIconColor = TextMuted,
                        unselectedTextColor = TextMuted
                    ),
                    modifier = Modifier.testTag("nav_${item.route}")
                )
            }
        }
    }
}

@Composable
fun GameMacroNavigationRail(
    items: List<NavDestinationItem>,
    currentRoute: String?,
    onSelect: (NavDestinationItem) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(modifier = modifier) {
        NavigationRail(
            containerColor = SurfacePrimary,
            contentColor = TextPrimary
        ) {
            Spacer(Modifier.height(12.dp))
            items.forEach { item ->
                val selected = currentRoute == item.route
                NavigationRailItem(
                    selected = selected,
                    onClick = { onSelect(item) },
                    icon = {
                        Icon(
                            imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                            contentDescription = item.label,
                            modifier = Modifier.size(22.dp)
                        )
                    },
                    label = { Text(item.label, style = MaterialTheme.typography.labelSmall) },
                    colors = NavigationRailItemDefaults.colors(
                        selectedIconColor = ElectricPurple,
                        selectedTextColor = ElectricPurple,
                        indicatorColor = PurpleSubtle,
                        unselectedIconColor = TextMuted,
                        unselectedTextColor = TextMuted
                    ),
                    modifier = Modifier.testTag("rail_${item.route}")
                )
            }
        }
        Box(
            modifier = Modifier
                .width(1.dp)
                .background(SurfaceDivider)
        )
    }
}

@Composable
fun PrimaryPurpleButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    containerColor: Color = ElectricPurple
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = TextPrimary,
            disabledContainerColor = SurfaceElevated,
            disabledContentColor = TextMuted
        ),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp),
        modifier = modifier.height(50.dp)
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun SecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    accentColor: Color = TextPrimary,
    borderColor: Color = SurfaceDivider
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, if (enabled) borderColor else SurfaceDivider.copy(alpha = 0.5f)),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = SurfaceSecondary,
            contentColor = accentColor,
            disabledContentColor = TextMuted
        ),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
        modifier = modifier.height(44.dp)
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (enabled) accentColor else TextMuted,
                modifier = Modifier.size(17.dp)
            )
            Spacer(Modifier.width(6.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun MacroStatusCard(
    modifier: Modifier = Modifier,
    containerColor: Color = SurfacePrimary,
    borderColor: Color = SurfaceDivider,
    onClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = if (onClick != null) modifier.clickable(onClick = onClick) else modifier
    ) {
        Column(
            modifier = Modifier.padding(contentPadding),
            content = content
        )
    }
}

@Composable
fun RecordingIndicator(
    status: RecordingStatus,
    isOverlayRunning: Boolean,
    modifier: Modifier = Modifier
) {
    val activeRecording = status == RecordingStatus.RECORDING
    val label = when {
        activeRecording -> "Recording"
        status == RecordingStatus.PAUSED -> "Paused"
        isOverlayRunning || status == RecordingStatus.READY -> "Toolbar Ready"
        else -> "Standby"
    }
    val dotColor = when {
        activeRecording -> StatusError
        status == RecordingStatus.PAUSED -> StatusWarning
        isOverlayRunning || status == RecordingStatus.READY -> ElectricPurple
        else -> TextMuted
    }

    val pulseAlpha = if (activeRecording) {
        val transition = rememberInfiniteTransition(label = "rec_pulse")
        transition.animateFloat(
            initialValue = 1f,
            targetValue = 0.25f,
            animationSpec = infiniteRepeatable(
                animation = tween(700, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "rec_dot_alpha"
        ).value
    } else {
        1f
    }

    Surface(
        shape = RoundedCornerShape(50),
        color = dotColor.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, dotColor.copy(alpha = 0.35f)),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .alpha(pulseAlpha)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = dotColor,
                maxLines = 1
            )
        }
    }
}

@Composable
fun PermissionStatusRow(
    title: String,
    subtitle: String,
    isGranted: Boolean,
    statusLabel: String = if (isGranted) "Active" else "Required",
    actionLabel: String? = if (isGranted) null else "Enable",
    onActionClick: (() -> Unit)? = null,
    testTag: String? = null,
    modifier: Modifier = Modifier
) {
    val statusColor = if (isGranted) StatusSuccess else StatusWarning
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f)
        ) {
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(statusColor)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Spacer(Modifier.width(10.dp))

        if (actionLabel != null && onActionClick != null) {
            val btnMod = if (testTag != null) Modifier.testTag(testTag) else Modifier
            OutlinedButton(
                onClick = onActionClick,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, if (isGranted) SurfaceDivider else MutedPurple),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = btnMod.height(36.dp)
            ) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isGranted) TextSecondary else BrightPurple
                )
            }
        } else {
            Text(
                text = statusLabel,
                style = MaterialTheme.typography.labelMedium,
                color = statusColor
            )
        }
    }
}

@Composable
fun MacroListItem(
    macro: MacroData,
    isPlaying: Boolean,
    onPlayOrStop: () -> Unit,
    onEdit: () -> Unit,
    onRename: (() -> Unit)? = null,
    onDuplicate: (() -> Unit)? = null,
    onExport: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    showEditButton: Boolean = true,
    modifier: Modifier = Modifier
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val hasMenu = onRename != null || onDuplicate != null || onExport != null || onDelete != null

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isPlaying) PurpleSubtle.copy(alpha = 0.55f) else SurfacePrimary,
        border = BorderStroke(1.dp, if (isPlaying) ElectricPurple else SurfaceDivider),
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onEdit)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = macro.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "${macro.strokes.size} gestures  ·  ${formatDuration(macro.totalDurationMs)}  ·  ${formatModifiedDate(macro.updatedAt)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(Modifier.width(8.dp))

            // Quick Play / Stop button
            Surface(
                shape = CircleShape,
                color = if (isPlaying) StatusError else ElectricPurple,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onPlayOrStop)
                    .testTag("macro_play_${macro.id}")
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Default.Stop else Icons.Default.PlayArrow,
                        contentDescription = if (isPlaying) "Stop ${macro.name}" else "Play ${macro.name}",
                        tint = TextPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            if (showEditButton) {
                IconButton(
                    onClick = onEdit,
                    modifier = Modifier
                        .size(40.dp)
                        .testTag("macro_edit_${macro.id}")
                ) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = "Edit ${macro.name}",
                        tint = TextSecondary,
                        modifier = Modifier.size(19.dp)
                    )
                }
            }

            if (hasMenu) {
                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier
                            .size(40.dp)
                            .testTag("macro_more_${macro.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = "More actions for ${macro.name}",
                            tint = TextSecondary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                        containerColor = SurfaceElevated
                    ) {
                        DropdownMenuItem(
                            text = { Text("Edit Timeline", color = TextPrimary) },
                            leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null, tint = BrightPurple) },
                            onClick = { menuExpanded = false; onEdit() }
                        )
                        onRename?.let {
                            DropdownMenuItem(
                                text = { Text("Rename", color = TextPrimary) },
                                leadingIcon = { Icon(Icons.Default.DriveFileRenameOutline, contentDescription = null, tint = TextSecondary) },
                                onClick = { menuExpanded = false; it() }
                            )
                        }
                        onDuplicate?.let {
                            DropdownMenuItem(
                                text = { Text("Duplicate", color = TextPrimary) },
                                leadingIcon = { Icon(Icons.Default.ContentCopy, contentDescription = null, tint = TextSecondary) },
                                onClick = { menuExpanded = false; it() }
                            )
                        }
                        onExport?.let {
                            DropdownMenuItem(
                                text = { Text("Export JSON", color = TextPrimary) },
                                leadingIcon = { Icon(Icons.Default.FileDownload, contentDescription = null, tint = TextSecondary) },
                                onClick = { menuExpanded = false; it() }
                            )
                        }
                        onDelete?.let {
                            HorizontalDivider(color = SurfaceDivider)
                            DropdownMenuItem(
                                text = { Text("Delete", color = StatusError) },
                                leadingIcon = { Icon(Icons.Default.Delete, contentDescription = null, tint = StatusError) },
                                onClick = { menuExpanded = false; it() }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun PlaybackControlBar(
    playbackState: PlaybackState,
    onStopAll: () -> Unit,
    onDismissMessage: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = playbackState !is PlaybackState.Idle,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
        modifier = modifier
    ) {
        when (playbackState) {
            is PlaybackState.Playing -> {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = PurpleSubtle,
                    border = BorderStroke(1.dp, ElectricPurple),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            val loopStr = playbackState.totalIterations?.let {
                                "Run ${playbackState.currentIteration}/$it"
                            } ?: "Loop #${playbackState.currentIteration}"
                            Text(
                                text = "Playing ${playbackState.macroName}",
                                style = MaterialTheme.typography.titleSmall,
                                color = TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "$loopStr  ·  ${String.format("%.2fx", playbackState.speedMultiplier)}  ·  Step ${playbackState.currentBatchIndex}/${playbackState.totalBatches}",
                                style = MaterialTheme.typography.labelMedium,
                                color = BrightPurple
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Button(
                            onClick = onStopAll,
                            colors = ButtonDefaults.buttonColors(containerColor = StatusError, contentColor = TextPrimary),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            modifier = Modifier.testTag("banner_stop_all_button")
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = "Stop All", modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Stop All", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }

            is PlaybackState.Interrupted -> {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = SurfaceSecondary,
                    border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.65f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.WarningAmber, contentDescription = null, tint = StatusWarning)
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Playback Interrupted", style = MaterialTheme.typography.titleSmall, color = TextPrimary)
                            Text(playbackState.reason, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        }
                        TextButton(onClick = onDismissMessage) { Text("OK", color = BrightPurple) }
                    }
                }
            }

            is PlaybackState.Error -> {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = SurfaceSecondary,
                    border = BorderStroke(1.dp, StatusError.copy(alpha = 0.7f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.ErrorOutline, contentDescription = null, tint = StatusError)
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Playback Error", style = MaterialTheme.typography.titleSmall, color = StatusError)
                            Text(playbackState.message, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                        }
                        TextButton(onClick = onDismissMessage) { Text("Dismiss", color = TextSecondary) }
                    }
                }
            }

            PlaybackState.Idle -> Unit
        }
    }
}

@Composable
fun FloatingButtonPreview(
    buttons: List<FloatingButtonConfig>,
    panelCollapsed: Boolean,
    modifier: Modifier = Modifier
) {
    MacroStatusCard(
        modifier = modifier.fillMaxWidth(),
        containerColor = SurfacePrimary,
        borderColor = SurfaceDivider
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Overlay Preview",
                style = MaterialTheme.typography.titleSmall,
                color = TextPrimary
            )
            Text(
                text = if (panelCollapsed) "Hub Collapsed" else "Hub Expanded",
                style = MaterialTheme.typography.labelMedium,
                color = TextSecondary
            )
        }

        Spacer(Modifier.height(12.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(132.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(ObsidianBg)
                .border(1.dp, SurfaceDivider, RoundedCornerShape(12.dp))
                .padding(12.dp)
        ) {
            // Simulated Control Hub Pill on left
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = SurfacePrimary.copy(alpha = 0.94f),
                border = BorderStroke(1.dp, ElectricPurple.copy(alpha = 0.7f)),
                modifier = Modifier.align(Alignment.TopStart)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(22.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(ElectricPurple),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("GM", style = MaterialTheme.typography.labelSmall, color = TextPrimary, fontWeight = FontWeight.Bold)
                    }
                    if (!panelCollapsed) {
                        Text("Ready", style = MaterialTheme.typography.labelMedium, color = StatusSuccess)
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = StatusError
                        ) {
                            Text(
                                text = "STOP",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextPrimary,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }

            // Configured enabled floating macro buttons preview
            val enabledButtons = buttons.filter { it.isEnabled }.take(5)
            if (enabledButtons.isEmpty()) {
                Text(
                    text = "Add a floating button below to preview it here",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted,
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            } else {
                Row(
                    modifier = Modifier.align(Alignment.BottomEnd),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    enabledButtons.forEach { btn ->
                        val previewSize = (btn.sizeDp * 0.72f).coerceIn(36f, 58f).dp
                        val accent = Color(btn.colorArgb)
                        Box(
                            modifier = Modifier
                                .size(previewSize)
                                .alpha(btn.alpha.coerceIn(0.3f, 1f))
                                .clip(CircleShape)
                                .background(SurfaceSecondary.copy(alpha = 0.92f))
                                .border(1.5.dp, accent, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = btn.label.ifBlank { "M" }.take(5),
                                style = MaterialTheme.typography.labelSmall,
                                color = TextPrimary,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun EmptyStateView(
    icon: ImageVector,
    title: String,
    description: String,
    actionLabel: String? = null,
    onActionClick: (() -> Unit)? = null,
    actionTestTag: String? = null,
    modifier: Modifier = Modifier
) {
    MacroStatusCard(
        modifier = modifier.fillMaxWidth(),
        containerColor = SurfacePrimary,
        borderColor = SurfaceDivider
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 18.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(PurpleSubtle),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = BrightPurple,
                    modifier = Modifier.size(24.dp)
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = TextPrimary
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = TextSecondary
            )
            if (actionLabel != null && onActionClick != null) {
                Spacer(Modifier.height(4.dp))
                val btnMod = if (actionTestTag != null) Modifier.testTag(actionTestTag) else Modifier
                PrimaryPurpleButton(
                    text = actionLabel,
                    onClick = onActionClick,
                    modifier = btnMod
                )
            }
        }
    }
}

@Composable
fun SettingsSection(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = title.uppercase(Locale.US),
            style = MaterialTheme.typography.labelMedium,
            color = TextMuted,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
        )
        MacroStatusCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = SurfacePrimary,
            borderColor = SurfaceDivider,
            contentPadding = PaddingValues(16.dp),
            content = content
        )
    }
}

@Composable
fun SettingsRow(
    title: String,
    subtitle: String? = null,
    valueText: String? = null,
    valueColor: Color = TextSecondary,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = TextPrimary
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        if (trailing != null) {
            trailing()
        } else if (valueText != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = valueText,
                    style = MaterialTheme.typography.labelMedium,
                    color = valueColor
                )
                if (onClick != null) {
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = TextMuted,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

fun formatDuration(ms: Long): String {
    return when {
        ms < 1000L -> "${ms}ms"
        ms < 60_000L -> String.format(Locale.US, "%.2fs", ms / 1000f)
        else -> {
            val mins = ms / 60_000L
            val secs = (ms % 60_000L) / 1000f
            String.format(Locale.US, "%dm %.1fs", mins, secs)
        }
    }
}

fun formatModifiedDate(timestampMs: Long): String {
    val diff = (System.currentTimeMillis() - timestampMs).coerceAtLeast(0L)
    return when {
        diff < 60_000L -> "Just now"
        diff < 3_600_000L -> "${diff / 60_000L}m ago"
        diff < 86_400_000L -> "${diff / 3_600_000L}h ago"
        else -> SimpleDateFormat("MMM d", Locale.US).format(Date(timestampMs))
    }
}
