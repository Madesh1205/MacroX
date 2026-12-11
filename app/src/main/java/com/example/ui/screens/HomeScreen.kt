package com.example.ui.screens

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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import com.example.R
import com.example.model.MacroData
import com.example.permissions.DeviceCompatibilityReport
import com.example.permissions.PermissionStatus
import com.example.playback.PlaybackState
import com.example.recording.RecordingSessionState
import com.example.ui.components.ConfirmationDialog
import com.example.ui.components.EmptyStateView
import com.example.ui.components.GameMacroTopBar
import com.example.ui.components.MacroListItem
import com.example.ui.components.MacroStatusCard
import com.example.ui.components.PermissionStatusRow
import com.example.ui.components.PlaybackControlBar
import com.example.ui.components.PrimaryPurpleButton
import com.example.ui.components.RecordingIndicator
import com.example.ui.components.RenameMacroDialog
import com.example.ui.theme.BrightPurple
import com.example.ui.theme.ElectricPurple
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.PurpleSubtle
import com.example.ui.theme.SurfaceDivider
import com.example.ui.theme.SurfacePrimary
import com.example.ui.theme.SurfaceSecondary
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

@Composable
fun HomeScreen(
    recentMacros: List<MacroData>,
    totalMacrosCount: Int,
    floatingButtonsCount: Int,
    permissionStatus: PermissionStatus,
    compatibilityReport: DeviceCompatibilityReport,
    playbackState: PlaybackState,
    recordingState: RecordingSessionState,
    isMacroOverlayActive: Boolean,
    isRecordingOverlayActive: Boolean,
    onStartRecordingClick: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onOpenOverlaySettings: () -> Unit,
    onPlayOrStopMacro: (MacroData) -> Unit,
    onStopAllPlayback: () -> Unit,
    onDismissPlaybackError: () -> Unit,
    onEditMacro: (Long) -> Unit,
    onRenameMacro: (Long, String) -> Unit,
    onDuplicateMacro: (Long) -> Unit,
    onExportSingleJson: (MacroData) -> Unit,
    onDeleteMacro: (Long) -> Unit,
    onNavigateToLibrary: () -> Unit,
    onNavigateToFloating: () -> Unit,
    onNavigateToSettings: () -> Unit,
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
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            // 1. Top Bar: Wordmark + Small Icon + Settings Shortcut
            item {
                GameMacroTopBar(
                    title = "MacroX",
                    showBrandLogo = true,
                    onSettingsClick = onNavigateToSettings
                )
            }

            // 2. Main Welcome Heading
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Welcome back",
                        style = MaterialTheme.typography.displaySmall,
                        color = TextPrimary
                    )
                    Text(
                        text = "Your gaming automation workspace.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = TextSecondary
                    )
                }
            }

            // 3. Active Playback / Error Control Bar
            item {
                PlaybackControlBar(
                    playbackState = playbackState,
                    onStopAll = onStopAllPlayback,
                    onDismissMessage = onDismissPlaybackError
                )
            }

            // 4. Recording & System Status Card + Primary Purple CTA
            item {
                MacroStatusCard(
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = SurfacePrimary,
                    borderColor = SurfaceDivider
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Recording Engine",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            Text(
                                text = if (compatibilityReport.supportsAccessibilityMotionCapture) {
                                    "Overlay Pad & Android 14+ Motion Capture"
                                } else {
                                    "Overlay Touch Pad · ${compatibilityReport.androidVersionLabel}"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        RecordingIndicator(
                            status = recordingState.status,
                            isOverlayRunning = isRecordingOverlayActive
                        )
                    }

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 14.dp),
                        color = SurfaceDivider
                    )

                    PermissionStatusRow(
                        title = "Accessibility Service",
                        subtitle = if (permissionStatus.isPlaybackReady) {
                            "Gesture playback ready"
                        } else {
                            "Required to dispatch recorded touches"
                        },
                        isGranted = permissionStatus.isPlaybackReady,
                        actionLabel = if (permissionStatus.isPlaybackReady) null else "Enable",
                        onActionClick = onOpenAccessibilitySettings,
                        testTag = "home_enable_accessibility_button"
                    )

                    Spacer(Modifier.height(12.dp))

                    PermissionStatusRow(
                        title = "Overlay Permission",
                        subtitle = if (permissionStatus.overlayGranted) {
                            if (isMacroOverlayActive) "Floating controls active" else "Ready for floating toolbar & buttons"
                        } else {
                            "Required to draw controls over games"
                        },
                        isGranted = permissionStatus.overlayGranted,
                        actionLabel = if (permissionStatus.overlayGranted) null else "Enable",
                        onActionClick = onOpenOverlaySettings,
                        testTag = "home_enable_overlay_button"
                    )

                    Spacer(Modifier.height(18.dp))

                    PrimaryPurpleButton(
                        text = if (isRecordingOverlayActive) "Open Active Recording" else "Start Recording",
                        icon = Icons.Default.FiberManualRecord,
                        onClick = onStartRecordingClick,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("record_new_macro_button")
                    )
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
                            icon = Icons.Default.FolderOpen,
                            title = "Library",
                            subtitle = "$totalMacrosCount saved",
                            onClick = onNavigateToLibrary,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("home_quick_library")
                        )
                        QuickAccessTile(
                            icon = Icons.Default.Layers,
                            title = "Floating",
                            subtitle = if (isMacroOverlayActive) "Active ($floatingButtonsCount)" else "$floatingButtonsCount buttons",
                            highlight = isMacroOverlayActive,
                            onClick = onNavigateToFloating,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("home_quick_floating")
                        )
                        QuickAccessTile(
                            icon = Icons.Default.Memory,
                            title = "Diagnostics",
                            subtitle = "API ${compatibilityReport.apiLevel}",
                            onClick = onNavigateToSettings,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("home_quick_diagnostics")
                        )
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
                        icon = Icons.Default.TouchApp,
                        title = "No macros yet",
                        description = "Start a recording session over your game or build a custom touch sequence in the timeline editor.",
                        actionLabel = "Create in Editor",
                        onActionClick = onCreateBlankMacro,
                        actionTestTag = "home_create_manual_macro_button"
                    )
                }
            } else {
                items(recentMacros, key = { it.id }) { macro ->
                    val isPlaying = playbackState is PlaybackState.Playing && playbackState.macroId == macro.id
                    MacroListItem(
                        macro = macro,
                        isPlaying = isPlaying,
                        onPlayOrStop = { onPlayOrStopMacro(macro) },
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
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
