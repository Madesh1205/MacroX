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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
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
import com.example.model.AppSettings
import com.example.model.FloatingButtonConfig
import com.example.model.FloatingButtonTriggerMode
import com.example.model.MacroData
import com.example.overlay.OverlayLayoutSafety
import com.example.overlay.OverlayOverlapReport
import com.example.playback.ActiveMacroPlayback
import com.example.playback.PlaybackState
import com.example.recording.RecordingStatus
import com.example.repository.ProcessRecoveryNotice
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
import com.example.util.MacroFormatters
import java.util.Locale

data class NavDestinationItem(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
)

@Composable
fun GameMacroTopBar(
    title: String = "MacroX",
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
                    painter = painterResource(id = R.drawable.app_icon_macrox_1796911979916),
                    contentDescription = "MacroX icon",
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
                        .size(48.dp)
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
        modifier = modifier.height(48.dp)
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
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = btnMod.height(48.dp)
            ) {
                Text(
                    text = actionLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isGranted) TextSecondary else BrightPurple,
                    maxLines = 1,
                    softWrap = false
                )
            }
        } else {
            Text(
                text = statusLabel,
                style = MaterialTheme.typography.labelMedium,
                color = statusColor,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
fun MacroListItem(
    macro: MacroData,
    isPlaying: Boolean,
    isPaused: Boolean = false,
    onPlayOrStop: () -> Unit,
    onPauseOrResume: (() -> Unit)? = null,
    onEdit: () -> Unit,
    onRename: (() -> Unit)? = null,
    onDuplicate: (() -> Unit)? = null,
    onExport: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
    showEditButton: Boolean = true,
    selectionMode: Boolean = false,
    isSelected: Boolean = false,
    onToggleSelect: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val hasMenu = onRename != null || onDuplicate != null || onExport != null || onDelete != null
    val isActiveSession = isPlaying || isPaused

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = when {
            isSelected -> PurpleSubtle.copy(alpha = 0.7f)
            isPlaying -> PurpleSubtle.copy(alpha = 0.55f)
            isPaused -> SurfaceSecondary
            else -> SurfacePrimary
        },
        border = BorderStroke(
            width = 1.dp,
            color = when {
                isSelected -> BrightPurple
                isPlaying -> ElectricPurple
                isPaused -> StatusWarning.copy(alpha = 0.7f)
                else -> SurfaceDivider
            }
        ),
        modifier = modifier
            .fillMaxWidth()
            .clickable {
                if (selectionMode && onToggleSelect != null) {
                    onToggleSelect()
                } else {
                    onEdit()
                }
            }
            .testTag("macro_card_${macro.id}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = if (selectionMode) 4.dp else 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (selectionMode && onToggleSelect != null) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clickable(onClick = onToggleSelect)
                        .testTag("macro_select_${macro.id}"),
                    contentAlignment = Alignment.Center
                ) {
                    Checkbox(
                        checked = isSelected,
                        onCheckedChange = null,
                        colors = CheckboxDefaults.colors(
                            checkedColor = ElectricPurple,
                            uncheckedColor = TextMuted,
                            checkmarkColor = TextPrimary
                        )
                    )
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = macro.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(3.dp))
                Text(
                    text = "${MacroFormatters.formatActionCount(macro.strokes.size)} · ${MacroFormatters.formatDuration(macro.totalDurationMs)} · ${MacroFormatters.formatSpeed(macro.defaultSpeed)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                val dateSummary = if (macro.lastPlayedAt != null && macro.lastPlayedAt > 0L) {
                    "Modified ${MacroFormatters.formatModifiedDate(macro.updatedAt)} · Used ${MacroFormatters.formatModifiedDate(macro.lastPlayedAt)}"
                } else {
                    "Modified ${MacroFormatters.formatModifiedDate(macro.updatedAt)}"
                }
                Text(
                    text = dateSummary,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isPaused) StatusWarning else TextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (!selectionMode) {
                Spacer(Modifier.width(4.dp))

                if (isActiveSession && onPauseOrResume != null) {
                    IconButton(
                        onClick = onPauseOrResume,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("macro_pause_resume_${macro.id}")
                    ) {
                        Icon(
                            imageVector = if (isPaused) Icons.Default.PlayArrow else MacroXIcons.Pause,
                            contentDescription = if (isPaused) "Resume ${macro.name}" else "Pause ${macro.name}",
                            tint = if (isPaused) StatusSuccess else StatusWarning,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                // 48dp touch target wrapping 38dp visual pill
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(onClick = onPlayOrStop)
                        .testTag("macro_play_${macro.id}"),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        shape = CircleShape,
                        color = if (isActiveSession) StatusError else ElectricPurple,
                        modifier = Modifier.size(38.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (isActiveSession) MacroXIcons.Stop else Icons.Default.PlayArrow,
                                contentDescription = if (isActiveSession) "Stop ${macro.name}" else "Play ${macro.name}",
                                tint = TextPrimary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }

                if (showEditButton) {
                    IconButton(
                        onClick = onEdit,
                        modifier = Modifier
                            .size(48.dp)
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
                                .size(48.dp)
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
                                    leadingIcon = { Icon(MacroXIcons.RenameOutline, contentDescription = null, tint = TextSecondary) },
                                    onClick = { menuExpanded = false; it() }
                                )
                            }
                            onDuplicate?.let {
                                DropdownMenuItem(
                                    text = { Text("Duplicate", color = TextPrimary) },
                                    leadingIcon = { Icon(MacroXIcons.ContentCopy, contentDescription = null, tint = TextSecondary) },
                                    onClick = { menuExpanded = false; it() }
                                )
                            }
                            onExport?.let {
                                DropdownMenuItem(
                                    text = { Text("Export JSON", color = TextPrimary) },
                                    leadingIcon = { Icon(MacroXIcons.FileDownload, contentDescription = null, tint = TextSecondary) },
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
}

@Composable
fun ProcessRecoveryBanner(
    notice: ProcessRecoveryNotice?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = notice != null,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
        modifier = modifier
    ) {
        if (notice != null) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = SurfaceSecondary,
                border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.7f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("process_recovery_banner")
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = MacroXIcons.WarningAmber,
                        contentDescription = null,
                        tint = StatusWarning,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Previous Session Cleared Safely",
                            style = MaterialTheme.typography.titleSmall,
                            color = TextPrimary
                        )
                        val detailText = when (notice.kind.uppercase()) {
                            "PLAYBACK" -> "Playback for '${notice.label}' was cleared safely after a system restart (started ${MacroFormatters.formatShortDateTime(notice.startedAtMs)}). Tap Play whenever you want to run it."
                            else -> "Previous ${notice.kind.lowercase()} session '${notice.label}' ended when the app closed. Auto-replay stays disabled for safety."
                        }
                        Text(
                            text = detailText,
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("process_recovery_dismiss_btn")
                    ) {
                        Text("Dismiss", color = BrightPurple)
                    }
                }
            }
        }
    }
}

@Composable
fun PlaybackControlBar(
    playbackState: PlaybackState,
    activePlaybacks: Map<Long, ActiveMacroPlayback> = emptyMap(),
    onPauseMacro: ((Long) -> Unit)? = null,
    onResumeMacro: ((Long) -> Unit)? = null,
    onStopMacro: ((Long) -> Unit)? = null,
    onStopAll: () -> Unit,
    onDismissMessage: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = playbackState !is PlaybackState.Idle || activePlaybacks.isNotEmpty(),
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
        modifier = modifier
    ) {
        if (activePlaybacks.size > 1) {
            val entries = remember(activePlaybacks) {
                activePlaybacks.values.sortedBy { it.macroName.lowercase() }
            }
            val pausedCount = entries.count { it.isPaused }
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = PurpleSubtle,
                border = BorderStroke(1.dp, ElectricPurple),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("multi_playback_banner")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${entries.size} Macros Active",
                                style = MaterialTheme.typography.titleSmall,
                                color = TextPrimary
                            )
                            Text(
                                text = if (pausedCount > 0) {
                                    "${entries.size - pausedCount} running · $pausedCount paused"
                                } else {
                                    "Concurrent playback running"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = BrightPurple
                            )
                        }
                        Button(
                            onClick = onStopAll,
                            colors = ButtonDefaults.buttonColors(containerColor = StatusError, contentColor = TextPrimary),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("banner_stop_all_button")
                        ) {
                            Icon(MacroXIcons.Stop, contentDescription = "Stop All", modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Stop All", style = MaterialTheme.typography.labelLarge)
                        }
                    }

                    entries.forEach { session ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = SurfacePrimary.copy(alpha = 0.85f),
                            border = BorderStroke(1.dp, if (session.isPaused) StatusWarning.copy(alpha = 0.55f) else SurfaceDivider)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = session.macroName,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val statusPrefix = if (session.isPaused) "Paused" else "Running"
                                    Text(
                                        text = "$statusPrefix · ${MacroFormatters.formatSpeed(session.speedMultiplier)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (session.isPaused) StatusWarning else TextSecondary
                                    )
                                }
                                if (onPauseMacro != null && onResumeMacro != null) {
                                    IconButton(
                                        onClick = {
                                            if (session.isPaused) onResumeMacro(session.macroId) else onPauseMacro(session.macroId)
                                        },
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("banner_pause_resume_${session.macroId}")
                                    ) {
                                        Icon(
                                            imageVector = if (session.isPaused) Icons.Default.PlayArrow else MacroXIcons.Pause,
                                            contentDescription = if (session.isPaused) "Resume ${session.macroName}" else "Pause ${session.macroName}",
                                            tint = if (session.isPaused) StatusSuccess else StatusWarning,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = { onStopMacro?.invoke(session.macroId) ?: onStopAll() },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("banner_stop_${session.macroId}")
                                ) {
                                    Icon(
                                        imageVector = MacroXIcons.Stop,
                                        contentDescription = "Stop ${session.macroName}",
                                        tint = StatusError,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            when (playbackState) {
                is PlaybackState.Playing -> {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = PurpleSubtle,
                        border = BorderStroke(1.dp, ElectricPurple),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("playing_banner")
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
                                    text = "$loopStr · ${MacroFormatters.formatSpeed(playbackState.speedMultiplier)} · Step ${playbackState.currentBatchIndex}/${playbackState.totalBatches}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = BrightPurple,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (onPauseMacro != null) {
                                IconButton(
                                    onClick = { onPauseMacro(playbackState.macroId) },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("banner_pause_button")
                                ) {
                                    Icon(
                                        imageVector = MacroXIcons.Pause,
                                        contentDescription = "Pause ${playbackState.macroName}",
                                        tint = StatusWarning,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                            Spacer(Modifier.width(4.dp))
                            Button(
                                onClick = onStopAll,
                                colors = ButtonDefaults.buttonColors(containerColor = StatusError, contentColor = TextPrimary),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("banner_stop_all_button")
                            ) {
                                Icon(MacroXIcons.Stop, contentDescription = "Stop All", modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Stop", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }

                is PlaybackState.Paused -> {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = SurfaceSecondary,
                        border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.75f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("paused_banner")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Paused: ${playbackState.macroName}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = StatusWarning,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "Loop #${playbackState.currentIteration} · ${MacroFormatters.formatSpeed(playbackState.speedMultiplier)}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = TextSecondary
                                )
                            }
                            if (onResumeMacro != null) {
                                Button(
                                    onClick = { onResumeMacro(playbackState.macroId) },
                                    colors = ButtonDefaults.buttonColors(containerColor = ElectricPurple, contentColor = TextPrimary),
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                    modifier = Modifier
                                        .height(48.dp)
                                        .testTag("banner_resume_button")
                                ) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = "Resume", modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Resume", style = MaterialTheme.typography.labelLarge)
                                }
                                Spacer(Modifier.width(6.dp))
                            }
                            OutlinedButton(
                                onClick = onStopAll,
                                border = BorderStroke(1.dp, StatusError.copy(alpha = 0.7f)),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("banner_stop_all_button")
                            ) {
                                Text("Stop", color = StatusError, style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }

                is PlaybackState.Interrupted -> {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = SurfaceSecondary,
                        border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.65f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("interrupted_banner")
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(MacroXIcons.WarningAmber, contentDescription = null, tint = StatusWarning)
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Playback Interrupted", style = MaterialTheme.typography.titleSmall, color = TextPrimary)
                                Text(playbackState.reason, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                            }
                            TextButton(
                                onClick = onDismissMessage,
                                modifier = Modifier.height(48.dp)
                            ) {
                                Text("OK", color = BrightPurple)
                            }
                        }
                    }
                }

                is PlaybackState.Error -> {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = SurfaceSecondary,
                        border = BorderStroke(1.dp, StatusError.copy(alpha = 0.7f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("playback_error_banner")
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(MacroXIcons.ErrorOutline, contentDescription = null, tint = StatusError)
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Playback Error", style = MaterialTheme.typography.titleSmall, color = StatusError)
                                Text(playbackState.message, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                            }
                            TextButton(
                                onClick = onDismissMessage,
                                modifier = Modifier.height(48.dp)
                            ) {
                                Text("Dismiss", color = TextSecondary)
                            }
                        }
                    }
                }

                PlaybackState.Idle -> Unit
            }
        }
    }
}

@Composable
fun FloatingButtonPreview(
    buttons: List<FloatingButtonConfig>,
    settings: AppSettings = AppSettings(),
    overlapReport: OverlayOverlapReport? = null,
    screenWidthPx: Int = OverlayLayoutSafety.DEFAULT_SCREEN_WIDTH_PX,
    screenHeightPx: Int = OverlayLayoutSafety.DEFAULT_SCREEN_HEIGHT_PX,
    density: Float = 2.75f,
    panelCollapsed: Boolean = settings.floatingPanelCollapsedByDefault,
    modifier: Modifier = Modifier
) {
    val safeWidth = screenWidthPx.coerceAtLeast(360)
    val safeHeight = screenHeightPx.coerceAtLeast(640)
    val effectiveSettings = remember(settings, panelCollapsed) {
        settings.copy(floatingPanelCollapsedByDefault = panelCollapsed)
    }
    val report = remember(buttons, effectiveSettings, overlapReport, safeWidth, safeHeight, density) {
        overlapReport ?: OverlayLayoutSafety.detectLayoutOverlaps(
            buttons = buttons,
            settings = effectiveSettings,
            screenWidthPx = safeWidth,
            screenHeightPx = safeHeight,
            density = density
        )
    }

    MacroStatusCard(
        modifier = modifier
            .fillMaxWidth()
            .testTag("floating_button_preview_card"),
        containerColor = SurfacePrimary,
        borderColor = if (report.hasAnyOverlap) StatusWarning.copy(alpha = 0.65f) else SurfaceDivider
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Live Screen Layout Preview",
                    style = MaterialTheme.typography.titleSmall,
                    color = TextPrimary
                )
                Text(
                    text = if (panelCollapsed) "Dock starts hidden as edge tab" else "Dock starts expanded at saved position",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary
                )
            }
            Surface(
                shape = RoundedCornerShape(50),
                color = if (report.hasAnyOverlap) StatusWarning.copy(alpha = 0.14f) else StatusSuccess.copy(alpha = 0.14f),
                border = BorderStroke(
                    1.dp,
                    if (report.hasAnyOverlap) StatusWarning.copy(alpha = 0.55f) else StatusSuccess.copy(alpha = 0.45f)
                )
            ) {
                Text(
                    text = if (report.hasAnyOverlap) "Overlap" else "Clear",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (report.hasAnyOverlap) StatusWarning else StatusSuccess,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(210.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(ObsidianBg)
                .border(1.dp, SurfaceDivider, RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center
        ) {
            val phoneAspect = (safeWidth.toFloat() / safeHeight.toFloat()).coerceIn(0.42f, 0.72f)
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxHeight()
                    .padding(vertical = 8.dp)
                    .aspectRatio(phoneAspect)
                    .clip(RoundedCornerShape(12.dp))
                    .background(SurfaceSecondary.copy(alpha = 0.65f))
                    .border(1.dp, SurfaceDivider, RoundedCornerShape(12.dp))
            ) {
                val canvasW = maxWidth
                val canvasH = maxHeight

                // Proportional dock representation at actual resolved dock coordinates
                val dockLeftRatio = (report.dockBox.left.toFloat() / safeWidth.toFloat()).coerceIn(0f, 0.85f)
                val dockTopRatio = (report.dockBox.top.toFloat() / safeHeight.toFloat()).coerceIn(0f, 0.90f)
                val dockWidthRatio = (report.dockBox.width.toFloat() / safeWidth.toFloat()).coerceIn(0.12f, 0.68f)
                val dockHeightRatio = (report.dockBox.height.toFloat() / safeHeight.toFloat()).coerceIn(0.06f, 0.14f)

                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = SurfacePrimary.copy(alpha = 0.95f),
                    border = BorderStroke(
                        1.dp,
                        if (report.hasDockOverlap) StatusWarning else ElectricPurple.copy(alpha = 0.8f)
                    ),
                    modifier = Modifier
                        .offset(x = canvasW * dockLeftRatio, y = canvasH * dockTopRatio)
                        .width((canvasW * dockWidthRatio).coerceAtLeast(24.dp))
                        .height((canvasH * dockHeightRatio).coerceAtLeast(18.dp))
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                        Text(
                            text = if (panelCollapsed) "MX" else "MX Dock",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
                            color = BrightPurple,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                val enabledButtons = buttons.filter { it.isEnabled }
                if (enabledButtons.isEmpty()) {
                    Text(
                        text = "No enabled buttons",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextMuted,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp)
                    )
                } else {
                    enabledButtons.forEach { btn ->
                        val box = OverlayLayoutSafety.estimateButtonBox(btn, density)
                        val leftRatio = (box.left.toFloat() / safeWidth.toFloat()).coerceIn(0f, 0.92f)
                        val topRatio = (box.top.toFloat() / safeHeight.toFloat()).coerceIn(0f, 0.92f)
                        val sizeDp = (canvasW * (box.width.toFloat() / safeWidth.toFloat())).coerceIn(18.dp, 32.dp)
                        val isOverlapping = btn.id in report.dockOverlappingButtonIds || btn.id in report.buttonOverlappingIds
                        val borderColor = if (isOverlapping) StatusWarning else Color(btn.colorArgb)

                        Box(
                            modifier = Modifier
                                .offset(x = canvasW * leftRatio, y = canvasH * topRatio)
                                .size(sizeDp)
                                .alpha(btn.alpha.coerceIn(0.35f, 1f))
                                .clip(CircleShape)
                                .background(SurfacePrimary.copy(alpha = 0.92f))
                                .border(if (isOverlapping) 2.dp else 1.5.dp, borderColor, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = btn.label.ifBlank { "M" }.take(3),
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
                                color = if (isOverlapping) StatusWarning else TextPrimary,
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

fun formatDuration(ms: Long): String = MacroFormatters.formatDuration(ms)

fun formatModifiedDate(timestampMs: Long): String = MacroFormatters.formatModifiedDate(timestampMs)

