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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.example.playback.PlaybackState
import com.example.ui.components.ConfirmationDialog
import com.example.ui.components.EmptyStateView
import com.example.ui.components.MacroListItem
import com.example.ui.components.PlaybackControlBar
import com.example.ui.components.RenameMacroDialog
import com.example.ui.components.SecondaryButton
import com.example.ui.theme.BrightPurple
import com.example.ui.theme.ElectricPurple
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.SurfaceDivider
import com.example.ui.theme.SurfaceElevated
import com.example.ui.theme.SurfacePrimary
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

@Composable
fun LibraryScreen(
    macros: List<MacroData>,
    searchQuery: String,
    sortOption: MacroSortOption,
    playbackState: PlaybackState,
    onSearchQueryChange: (String) -> Unit,
    onSortOptionChange: (MacroSortOption) -> Unit,
    onPlayOrStopMacro: (MacroData) -> Unit,
    onStopAllPlayback: () -> Unit,
    onDismissPlaybackError: () -> Unit,
    onEditMacro: (Long) -> Unit,
    onRenameMacro: (Long, String) -> Unit,
    onDuplicateMacro: (Long) -> Unit,
    onDeleteMacro: (Long) -> Unit,
    onImportJson: () -> Unit,
    onExportAllJson: () -> Unit,
    onExportSingleJson: (MacroData) -> Unit,
    onCreateBlankMacro: () -> Unit
) {
    var sortMenuExpanded by remember { mutableStateOf(false) }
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
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. Header: "My Macros" + New button
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "My Macros",
                            style = MaterialTheme.typography.headlineMedium,
                            color = TextPrimary
                        )
                        Text(
                            text = "${macros.size} saved locally",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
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

            // 2. Active Playback Control Bar
            item {
                PlaybackControlBar(
                    playbackState = playbackState,
                    onStopAll = onStopAllPlayback,
                    onDismissMessage = onDismissPlaybackError
                )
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
                            IconButton(onClick = { onSearchQueryChange("") }) {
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

            // 4. Sort Menu + Import / Export Actions
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box {
                        SecondaryButton(
                            text = "Sort: ${sortOption.label}",
                            icon = Icons.AutoMirrored.Filled.Sort,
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

                    Spacer(Modifier.weight(1f))

                    SecondaryButton(
                        text = "Import",
                        icon = Icons.Default.FileUpload,
                        accentColor = TextPrimary,
                        onClick = onImportJson,
                        modifier = Modifier.testTag("library_import_json_button")
                    )

                    SecondaryButton(
                        text = "Export",
                        icon = Icons.Default.FileDownload,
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
                        icon = Icons.Default.FolderOpen,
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
                        showEditButton = true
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
}
