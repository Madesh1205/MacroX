package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.model.MacroData
import com.example.model.MacroSortOption
import com.example.playback.ActiveMacroPlayback
import com.example.playback.PlaybackState
import com.example.ui.components.ConfirmationDialog
import com.example.ui.components.EmptyStateView
import com.example.ui.components.MacroListItem
import com.example.ui.components.MacroXIcons
import com.example.ui.components.PlaybackControlBar
import com.example.ui.components.RenameMacroDialog
import com.example.ui.components.SecondaryButton
import com.example.ui.theme.BrightPurple
import com.example.ui.theme.ElectricPurple
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.PurpleSubtle
import com.example.ui.theme.StatusError
import com.example.ui.theme.SurfaceDivider
import com.example.ui.theme.SurfaceElevated
import com.example.ui.theme.SurfacePrimary
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.util.MacroFormatters

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LibraryScreen(
    macros: List<MacroData>,
    searchQuery: String,
    sortOption: MacroSortOption,
    playbackState: PlaybackState,
    activePlaybacks: Map<Long, ActiveMacroPlayback> = emptyMap(),
    onSearchQueryChange: (String) -> Unit,
    onSortOptionChange: (MacroSortOption) -> Unit,
    onPlayOrStopMacro: (MacroData) -> Unit,
    onPauseMacro: (Long) -> Unit = {},
    onResumeMacro: (Long) -> Unit = {},
    onStopMacro: (Long) -> Unit = {},
    onStopAllPlayback: () -> Unit,
    onDismissPlaybackError: () -> Unit,
    onEditMacro: (Long) -> Unit,
    onRenameMacro: (Long, String) -> Unit,
    onDuplicateMacro: (Long) -> Unit,
    onDeleteMacro: (Long) -> Unit,
    onDeleteMacros: (Set<Long>) -> Unit = { ids -> ids.forEach(onDeleteMacro) },
    onImportJson: () -> Unit,
    onExportAllJson: () -> Unit,
    onExportSelectedJson: (Set<Long>) -> Unit = { onExportAllJson() },
    onExportSingleJson: (MacroData) -> Unit,
    onCreateBlankMacro: () -> Unit
) {
    var sortMenuExpanded by remember { mutableStateOf(false) }
    var macroToRename by remember { mutableStateOf<MacroData?>(null) }
    var macroToDelete by remember { mutableStateOf<MacroData?>(null) }
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var confirmBatchDelete by remember { mutableStateOf(false) }

    // Keep selectedIds valid when macros list updates
    LaunchedEffect(macros) {
        val visibleIds = macros.map { it.id }.toSet()
        selectedIds = selectedIds.intersect(visibleIds)
        if (macros.isEmpty()) {
            selectionMode = false
        }
    }

    BackHandler(enabled = selectionMode) {
        selectionMode = false
        selectedIds = emptySet()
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
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. Header: "My Macros" + Select / New buttons
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "My Macros",
                            style = MaterialTheme.typography.headlineMedium,
                            color = TextPrimary
                        )
                        Text(
                            text = "${MacroFormatters.formatMacroCount(macros.size)} stored locally",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (macros.isNotEmpty()) {
                            SecondaryButton(
                                text = if (selectionMode) "Done" else "Select",
                                accentColor = if (selectionMode) BrightPurple else TextPrimary,
                                borderColor = if (selectionMode) ElectricPurple else SurfaceDivider,
                                onClick = {
                                    selectionMode = !selectionMode
                                    if (!selectionMode) selectedIds = emptySet()
                                },
                                modifier = Modifier.testTag("library_toggle_select_button")
                            )
                        }
                        if (!selectionMode) {
                            SecondaryButton(
                                text = "New",
                                icon = Icons.Default.Add,
                                accentColor = BrightPurple,
                                borderColor = ElectricPurple.copy(alpha = 0.5f),
                                onClick = onCreateBlankMacro,
                                modifier = Modifier.testTag("library_new_macro_button")
                            )
                        }
                    }
                }
            }

            // 2. Active Playback Control Bar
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

            // 2b. Batch Multi-Select Bar
            if (selectionMode) {
                item {
                    val allSelected = macros.isNotEmpty() && selectedIds.size == macros.size
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = PurpleSubtle.copy(alpha = 0.55f),
                        border = BorderStroke(1.dp, ElectricPurple),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("library_batch_bar")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${selectedIds.size} selected",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = TextPrimary
                                )
                                TextButton(
                                    onClick = {
                                        selectedIds = if (allSelected) {
                                            emptySet()
                                        } else {
                                            macros.map { it.id }.toSet()
                                        }
                                    },
                                    modifier = Modifier
                                        .height(48.dp)
                                        .testTag("library_select_all_button")
                                ) {
                                    Text(
                                        text = if (allSelected) "Clear All" else "Select All",
                                        color = BrightPurple
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                SecondaryButton(
                                    text = "Export (${selectedIds.size})",
                                    icon = MacroXIcons.FileDownload,
                                    accentColor = BrightPurple,
                                    enabled = selectedIds.isNotEmpty(),
                                    onClick = { onExportSelectedJson(selectedIds) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("library_batch_export_button")
                                )
                                SecondaryButton(
                                    text = "Delete (${selectedIds.size})",
                                    icon = Icons.Default.Delete,
                                    accentColor = StatusError,
                                    borderColor = StatusError.copy(alpha = 0.65f),
                                    enabled = selectedIds.isNotEmpty(),
                                    onClick = { confirmBatchDelete = true },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("library_batch_delete_button")
                                )
                            }
                        }
                    }
                }
            }

            // 3. Search Field
            item {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = onSearchQueryChange,
                    placeholder = { Text("Search macros...", color = TextMuted) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = TextMuted,
                            modifier = Modifier.size(20.dp)
                        )
                    },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(
                                onClick = { onSearchQueryChange("") },
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Clear search",
                                    tint = TextSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = SurfacePrimary,
                        unfocusedContainerColor = SurfacePrimary,
                        focusedBorderColor = ElectricPurple,
                        unfocusedBorderColor = SurfaceDivider,
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary,
                        cursorColor = ElectricPurple
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("library_search_input")
                )
            }

            // 4. Responsive Sort Menu + Import / Export Actions
            item {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box {
                        SecondaryButton(
                            text = "Sort: ${sortOption.label}",
                            icon = MacroXIcons.Sort,
                            accentColor = TextPrimary,
                            onClick = { sortMenuExpanded = true },
                            modifier = Modifier.testTag("library_sort_menu_button")
                        )
                        DropdownMenu(
                            expanded = sortMenuExpanded,
                            onDismissRequest = { sortMenuExpanded = false },
                            containerColor = SurfaceElevated
                        ) {
                            MacroSortOption.entries.forEach { option ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = option.label,
                                            color = if (sortOption == option) BrightPurple else TextPrimary
                                        )
                                    },
                                    trailingIcon = {
                                        if (sortOption == option) {
                                            Icon(
                                                imageVector = Icons.Default.Check,
                                                contentDescription = null,
                                                tint = ElectricPurple,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    },
                                    onClick = {
                                        sortMenuExpanded = false
                                        onSortOptionChange(option)
                                    },
                                    modifier = Modifier.testTag("sort_chip_${option.name.lowercase()}")
                                )
                            }
                        }
                    }

                    SecondaryButton(
                        text = "Import",
                        icon = MacroXIcons.FileUpload,
                        accentColor = TextPrimary,
                        onClick = onImportJson,
                        modifier = Modifier.testTag("library_import_json_button")
                    )

                    SecondaryButton(
                        text = "Export All",
                        icon = MacroXIcons.FileDownload,
                        accentColor = BrightPurple,
                        enabled = macros.isNotEmpty(),
                        onClick = onExportAllJson,
                        modifier = Modifier.testTag("library_export_all_json_button")
                    )
                }
            }

            // 5. Macro List or Empty State
            if (macros.isEmpty()) {
                item {
                    EmptyStateView(
                        icon = MacroXIcons.FolderOpenFilled,
                        title = if (searchQuery.isBlank()) "Your library is empty" else "No matching macros",
                        description = if (searchQuery.isBlank()) {
                            "Record touch gestures from the Record tab, import a JSON backup, or compose a sequence manually."
                        } else {
                            "No macros matched \"$searchQuery\". Try another search term."
                        },
                        actionLabel = if (searchQuery.isBlank()) "Create Manual Macro" else "Clear Search",
                        onActionClick = if (searchQuery.isBlank()) onCreateBlankMacro else ({ onSearchQueryChange("") }),
                        actionTestTag = "library_create_macro_button"
                    )
                }
            } else {
                items(macros, key = { it.id }) { macro ->
                    val activeSession = activePlaybacks[macro.id]
                    val isPaused = activeSession?.isPaused == true ||
                        (playbackState is PlaybackState.Paused && playbackState.macroId == macro.id)
                    val isPlaying = (activeSession != null && !activeSession.isPaused) ||
                        (playbackState is PlaybackState.Playing && playbackState.macroId == macro.id)
                    val isSelected = macro.id in selectedIds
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
                        showEditButton = true,
                        selectionMode = selectionMode,
                        isSelected = isSelected,
                        onToggleSelect = {
                            selectedIds = if (isSelected) selectedIds - macro.id else selectedIds + macro.id
                        }
                    )
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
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
            message = "Delete '${target.name}' permanently? Any floating buttons assigned to it will be unassigned.",
            confirmLabel = "Delete",
            isDestructive = true,
            onConfirm = {
                onDeleteMacro(target.id)
                macroToDelete = null
            },
            onDismiss = { macroToDelete = null }
        )
    }

    if (confirmBatchDelete) {
        val count = selectedIds.size
        ConfirmationDialog(
            title = "Delete ${MacroFormatters.formatMacroCount(count)}?",
            message = "Permanently delete $count selected macro${if (count == 1) "" else "s"}? Any floating buttons referencing them will be unassigned.",
            confirmLabel = "Delete",
            isDestructive = true,
            onConfirm = {
                onDeleteMacros(selectedIds)
                selectedIds = emptySet()
                selectionMode = false
                confirmBatchDelete = false
            },
            onDismiss = { confirmBatchDelete = false }
        )
    }
}
