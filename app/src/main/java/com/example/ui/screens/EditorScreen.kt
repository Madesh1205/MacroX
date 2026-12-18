package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.model.GestureStroke
import com.example.model.MacroData
import com.example.model.RepeatMode
import com.example.model.TouchPoint
import com.example.ui.components.MacroStatusCard
import com.example.ui.components.MacroXIcons
import com.example.ui.components.SecondaryButton
import com.example.ui.components.TimelineTrack
import com.example.util.MacroFormatters
import com.example.ui.theme.BrightPurple
import com.example.ui.theme.ElectricPurple
import com.example.ui.theme.FingerTrackColors
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.PurpleSubtle
import com.example.ui.theme.StatusError
import com.example.ui.theme.SurfaceDivider
import com.example.ui.theme.SurfacePrimary
import com.example.ui.theme.SurfaceSecondary
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import com.example.playback.GestureScheduler
import com.example.ui.theme.SurfaceElevated
import kotlin.math.abs

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun EditorScreen(
    macro: MacroData?,
    turboZeroGapEnabled: Boolean,
    onSetTurboZeroGap: (Boolean) -> Unit,
    onBack: () -> Unit,
    onSaveMacro: (MacroData) -> Unit,
    onPlayLiveMacro: (MacroData) -> Unit
) {
    BackHandler(onBack = onBack)

    if (macro == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(ObsidianBg),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Macro not found", style = MaterialTheme.typography.titleLarge, color = TextPrimary)
                SecondaryButton(text = "Back to Library", onClick = onBack)
            }
        }
        return
    }

    var draft by remember(macro.id) { mutableStateOf(macro) }
    var selectedStrokeId by remember(macro.id) { mutableStateOf(macro.strokes.firstOrNull()?.id) }
    var showInsertDialog by remember { mutableStateOf(false) }
    var isPreviewPlaying by remember { mutableStateOf(false) }
    var previewTimeMs by remember { mutableLongStateOf(0L) }

    val totalDuration = draft.totalDurationMs.coerceAtLeast(500L)

    LaunchedEffect(isPreviewPlaying, draft.defaultSpeed, totalDuration) {
        if (!isPreviewPlaying) return@LaunchedEffect
        val stepMs = 24L
        while (isPreviewPlaying) {
            delay(stepMs)
            val advance = (stepMs * draft.defaultSpeed).toLong().coerceAtLeast(1L)
            val next = previewTimeMs + advance
            if (next >= totalDuration) {
                previewTimeMs = 0L
                isPreviewPlaying = false
            } else {
                previewTimeMs = next
            }
        }
    }

    Scaffold(
        containerColor = ObsidianBg,
        topBar = {
            Column {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = SurfacePrimary,
                        titleContentColor = TextPrimary
                    ),
                    navigationIcon = {
                        IconButton(onClick = onBack, modifier = Modifier.testTag("editor_back_button")) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = TextPrimary)
                        }
                    },
                    title = {
                        Text(
                            text = "Macro Editor",
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    actions = {
                        IconButton(
                            onClick = { onPlayLiveMacro(draft) },
                            modifier = Modifier.testTag("editor_play_live_button")
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = "Replay Live", tint = BrightPurple)
                        }
                        Button(
                            onClick = { onSaveMacro(draft) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = ElectricPurple,
                                contentColor = TextPrimary
                            ),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier
                                .padding(end = 12.dp)
                                .testTag("editor_save_button")
                        ) {
                            Icon(MacroXIcons.Save, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("Save")
                        }
                    }
                )
                HorizontalDivider(color = SurfaceDivider)
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 780.dp),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // 1. Macro Name & Metadata
                item {
                    MacroStatusCard(modifier = Modifier.fillMaxWidth()) {
                        OutlinedTextField(
                            value = draft.name,
                            onValueChange = { draft = draft.copy(name = it) },
                            label = { Text("Macro Name") },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = ElectricPurple,
                                unfocusedBorderColor = SurfaceDivider,
                                focusedContainerColor = SurfaceSecondary,
                                unfocusedContainerColor = SurfaceSecondary
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("editor_name_input")
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = "${MacroFormatters.formatActionCount(draft.strokes.size)}  ·  ${MacroFormatters.formatDuration(draft.totalDurationMs)}  ·  ${draft.distinctFingerCount.coerceAtLeast(1)} finger(s)  ·  ${draft.recordedWidth}×${draft.recordedHeight}",
                            style = MaterialTheme.typography.labelMedium,
                            color = TextSecondary
                        )
                    }
                }

                // 2. Playback Preview Canvas
                item {
                    MacroStatusCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text("Playback Preview", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                                Text(
                                    text = "${MacroFormatters.formatDuration(previewTimeMs)} / ${MacroFormatters.formatDuration(draft.totalDurationMs)}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = TextSecondary
                                )
                            }
                            Button(
                                onClick = {
                                    if (isPreviewPlaying) {
                                        isPreviewPlaying = false
                                    } else {
                                        if (previewTimeMs >= totalDuration) previewTimeMs = 0L
                                        isPreviewPlaying = true
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (isPreviewPlaying) StatusError else ElectricPurple,
                                    contentColor = TextPrimary
                                ),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                modifier = Modifier.testTag("editor_preview_toggle_button")
                            ) {
                                Icon(
                                    imageVector = if (isPreviewPlaying) MacroXIcons.Stop else Icons.Default.PlayArrow,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(if (isPreviewPlaying) "Stop" else "Preview")
                            }
                        }

                        Spacer(Modifier.height(12.dp))

                        MacroPreviewCanvas(
                            macro = draft,
                            selectedStrokeId = selectedStrokeId,
                            previewTimeMs = previewTimeMs
                        )

                        Spacer(Modifier.height(6.dp))
                        Slider(
                            value = previewTimeMs.toFloat().coerceIn(0f, totalDuration.toFloat()),
                            onValueChange = {
                                isPreviewPlaying = false
                                previewTimeMs = it.toLong()
                            },
                            valueRange = 0f..totalDuration.toFloat(),
                            colors = SliderDefaults.colors(
                                thumbColor = ElectricPurple,
                                activeTrackColor = ElectricPurple,
                                inactiveTrackColor = SurfaceDivider
                            )
                        )
                    }
                }

                // 3. Multi-Track Chronological Timeline
                item {
                    MacroStatusCard(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text("Timeline", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                                Text(
                                    text = "Scroll horizontally to inspect individual finger tracks",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondary
                                )
                            }
                            SecondaryButton(
                                text = "Insert",
                                icon = Icons.Default.Add,
                                accentColor = BrightPurple,
                                borderColor = ElectricPurple.copy(alpha = 0.5f),
                                onClick = { showInsertDialog = true },
                                modifier = Modifier.testTag("editor_insert_action_button")
                            )
                        }

                        Spacer(Modifier.height(12.dp))

                        if (draft.strokes.isEmpty()) {
                            Text(
                                text = "No gestures yet. Tap Insert to add a tap, hold, or swipe on any finger track.",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        } else {
                            FingerTrackTimelineSection(
                                strokes = draft.strokes,
                                totalDurationMs = totalDuration,
                                selectedStrokeId = selectedStrokeId,
                                previewTimeMs = previewTimeMs,
                                onSelectStroke = { selectedStrokeId = it }
                            )
                        }
                    }
                }

                // 4. Selected Gesture Inspector (Delay, Duration, Finger Track, Delete)
                val selectedStroke = draft.strokes.firstOrNull { it.id == selectedStrokeId }
                if (selectedStroke != null) {
                    item {
                        SelectedGestureInspector(
                            stroke = selectedStroke,
                            onUpdateStroke = { updated ->
                                draft = draft.copy(
                                    strokes = draft.strokes
                                        .map { if (it.id == updated.id) updated else it }
                                        .sortedBy { it.startTimeMs }
                                )
                            },
                            onDeleteStroke = { idToDelete ->
                                val remaining = draft.strokes.filterNot { it.id == idToDelete }
                                draft = draft.copy(strokes = remaining)
                                selectedStrokeId = remaining.firstOrNull()?.id
                            }
                        )
                    }
                }

                // 5. Playback Speed, Turbo Zero-Gap & Repeat Settings
                item {
                    MacroStatusCard(modifier = Modifier.fillMaxWidth()) {
                        Text("Playback & Repeat", style = MaterialTheme.typography.titleMedium, color = TextPrimary)
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("Playback Speed", style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                            Text(
                                text = "${MacroFormatters.formatSpeed(draft.defaultSpeed)} · ${MacroFormatters.formatDuration((draft.totalDurationMs / draft.defaultSpeed).toLong())}",
                                style = MaterialTheme.typography.labelMedium,
                                color = BrightPurple
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            GestureScheduler.SPEED_PRESETS.forEach { preset ->
                                val selected = abs(draft.defaultSpeed - preset) < 0.05f
                                FilterChip(
                                    selected = selected,
                                    onClick = { draft = draft.copy(defaultSpeed = preset) },
                                    label = { Text("${preset.roundToInt()}x", maxLines = 1, softWrap = false) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = PurpleSubtle,
                                        selectedLabelColor = BrightPurple
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp)
                                )
                            }
                        }
                        Slider(
                            value = draft.defaultSpeed.coerceIn(GestureScheduler.MIN_SPEED, GestureScheduler.MAX_SPEED),
                            onValueChange = { raw ->
                                val snapped = if (raw < 2.0f) {
                                    (raw * 4f).roundToInt() / 4f
                                } else {
                                    (raw * 2f).roundToInt() / 2f
                                }
                                draft = draft.copy(
                                    defaultSpeed = snapped.coerceIn(GestureScheduler.MIN_SPEED, GestureScheduler.MAX_SPEED)
                                )
                            },
                            valueRange = GestureScheduler.MIN_SPEED..GestureScheduler.MAX_SPEED,
                            colors = SliderDefaults.colors(
                                thumbColor = ElectricPurple,
                                activeTrackColor = ElectricPurple,
                                inactiveTrackColor = SurfaceDivider
                            )
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = SurfaceDivider)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Turbo Zero-Gap Mode", style = MaterialTheme.typography.titleSmall, color = TextPrimary)
                                Text(
                                    text = "Safely batches rapid sequential taps into one dispatch and removes loop cooldown. Actual game input speed depends on device/game touch sampling.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondary
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Switch(
                                checked = turboZeroGapEnabled,
                                onCheckedChange = onSetTurboZeroGap,
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = TextPrimary,
                                    checkedTrackColor = ElectricPurple,
                                    uncheckedTrackColor = SurfaceElevated
                                )
                            )
                        }
                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = SurfaceDivider)
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            RepeatMode.entries.chunked(2).forEach { rowModes ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    rowModes.forEach { mode ->
                                        FilterChip(
                                            selected = draft.repeatMode == mode,
                                            onClick = { draft = draft.copy(repeatMode = mode) },
                                            label = {
                                                Text(
                                                    text = when (mode) {
                                                        RepeatMode.ONCE -> "Once"
                                                        RepeatMode.COUNT -> "Repeat (${draft.repeatCount}x)"
                                                        RepeatMode.INFINITE -> "Infinite"
                                                        RepeatMode.HOLD_TO_REPEAT -> "Hold"
                                                    },
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            },
                                            colors = FilterChipDefaults.filterChipColors(
                                                selectedContainerColor = PurpleSubtle,
                                                selectedLabelColor = BrightPurple
                                            ),
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = 48.dp)
                                                .testTag("editor_repeat_${mode.name.lowercase()}")
                                        )
                                    }
                                }
                            }
                        }
                        if (draft.repeatMode == RepeatMode.COUNT) {
                            Spacer(Modifier.height(6.dp))
                            Slider(
                                value = draft.repeatCount.toFloat(),
                                onValueChange = { draft = draft.copy(repeatCount = it.roundToInt().coerceAtLeast(1)) },
                                valueRange = 1f..50f,
                                colors = SliderDefaults.colors(
                                    thumbColor = BrightPurple,
                                    activeTrackColor = BrightPurple,
                                    inactiveTrackColor = SurfaceDivider
                                )
                            )
                        } else if (draft.repeatMode == RepeatMode.HOLD_TO_REPEAT) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = "Press and hold a floating button, dock Play, or Volume Up key to loop until released.",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary
                            )
                        }
                    }
                }

                item { Spacer(Modifier.height(16.dp)) }
            }
        }
    }

    if (showInsertDialog) {
        InsertGestureDialog(
            defaultStartMs = (draft.totalDurationMs + 100L),
            screenWidth = draft.recordedWidth,
            screenHeight = draft.recordedHeight,
            onDismiss = { showInsertDialog = false },
            onInsert = { newStroke ->
                draft = draft.copy(strokes = (draft.strokes + newStroke).sortedBy { it.startTimeMs })
                selectedStrokeId = newStroke.id
                showInsertDialog = false
            }
        )
    }
}

@Composable
private fun MacroPreviewCanvas(
    macro: MacroData,
    selectedStrokeId: String?,
    previewTimeMs: Long
) {
    val aspect = (macro.recordedWidth.toFloat() / macro.recordedHeight.coerceAtLeast(1).toFloat())
        .coerceIn(0.45f, 1.8f)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(200.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(ObsidianBg)
            .border(1.dp, SurfaceDivider, RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxHeight()
                .padding(10.dp)
                .aspectRatio(aspect)
                .clip(RoundedCornerShape(10.dp))
                .background(SurfacePrimary)
                .border(1.dp, SurfaceDivider, RoundedCornerShape(10.dp))
        ) {
            val scaleX = size.width / macro.recordedWidth.coerceAtLeast(1).toFloat()
            val scaleY = size.height / macro.recordedHeight.coerceAtLeast(1).toFloat()

            val gridColor = SurfaceDivider.copy(alpha = 0.55f)
            for (i in 1..3) {
                val x = size.width * (i / 4f)
                val y = size.height * (i / 4f)
                drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
                drawLine(gridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
            }

            macro.strokes.forEach { stroke ->
                val color = FingerTrackColors[stroke.fingerId % FingerTrackColors.size]
                val isSelected = stroke.id == selectedStrokeId
                val isActiveNow = previewTimeMs in stroke.startTimeMs..stroke.endTimeMs
                val alpha = when {
                    isActiveNow -> 1f
                    isSelected -> 0.85f
                    else -> 0.35f
                }

                val pts = stroke.points
                if (pts.size >= 2) {
                    val path = Path().apply {
                        moveTo(pts.first().x * scaleX, pts.first().y * scaleY)
                        for (i in 1 until pts.size) {
                            lineTo(pts[i].x * scaleX, pts[i].y * scaleY)
                        }
                    }
                    drawPath(
                        path = path,
                        color = color.copy(alpha = alpha),
                        style = Stroke(width = if (isSelected || isActiveNow) 4.5f else 2.5f, cap = StrokeCap.Round)
                    )
                }

                pts.firstOrNull()?.let { startPt ->
                    drawCircle(
                        color = color.copy(alpha = alpha),
                        radius = if (isSelected) 8f else 5.5f,
                        center = Offset(startPt.x * scaleX, startPt.y * scaleY)
                    )
                }

                if (isActiveNow && pts.isNotEmpty()) {
                    val rel = (previewTimeMs - stroke.startTimeMs).coerceIn(0L, stroke.durationMs)
                    val interpolated = interpolatePointAt(pts, rel, stroke.durationMs)
                    val cx = interpolated.x * scaleX
                    val cy = interpolated.y * scaleY
                    drawCircle(color = color.copy(alpha = 0.28f), radius = 20f, center = Offset(cx, cy))
                    drawCircle(color = color, radius = 9f, center = Offset(cx, cy))
                }
            }
        }
    }
}

private fun interpolatePointAt(points: List<TouchPoint>, relMs: Long, totalMs: Long): TouchPoint {
    if (points.size == 1) return points.first()
    val frac = (relMs.toFloat() / totalMs.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
    val scaledIdx = frac * (points.size - 1)
    val lower = scaledIdx.toInt().coerceIn(0, points.size - 1)
    val upper = (lower + 1).coerceIn(0, points.size - 1)
    val t = scaledIdx - lower
    val p0 = points[lower]
    val p1 = points[upper]
    return TouchPoint(
        x = p0.x + (p1.x - p0.x) * t,
        y = p0.y + (p1.y - p0.y) * t,
        relativeTimeMs = relMs
    )
}

@Composable
private fun FingerTrackTimelineSection(
    strokes: List<GestureStroke>,
    totalDurationMs: Long,
    selectedStrokeId: String?,
    previewTimeMs: Long,
    onSelectStroke: (String) -> Unit
) {
    val tracks = remember(strokes) {
        strokes.map { it.fingerId }.distinct().sorted().ifEmpty { listOf(0) }
    }
    val pixelsPerMs = 0.14f
    val timelineWidthDp = ((totalDurationMs * pixelsPerMs).coerceAtLeast(300f) + 80f).dp
    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(ObsidianBg)
            .border(1.dp, SurfaceDivider, RoundedCornerShape(12.dp))
            .padding(10.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth()) {
            // Sticky left track headers
            Column(
                modifier = Modifier.width(48.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(modifier = Modifier.height(22.dp), contentAlignment = Alignment.CenterStart) {
                    Text("TRK", style = MaterialTheme.typography.labelMedium, color = TextMuted)
                }
                tracks.forEach { fingerId ->
                    val color = FingerTrackColors[fingerId % FingerTrackColors.size]
                    Box(
                        modifier = Modifier
                            .height(44.dp)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(color.copy(alpha = 0.14f))
                            .border(1.dp, color.copy(alpha = 0.45f), RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("F${fingerId + 1}", style = MaterialTheme.typography.labelMedium, color = color)
                    }
                }
            }

            Spacer(Modifier.width(8.dp))

            // Horizontally scrollable tracks with timestamps & playhead
            Box(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(scrollState)
            ) {
                Column(
                    modifier = Modifier.width(timelineWidthDp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(modifier = Modifier.fillMaxWidth().height(22.dp)) {
                        val tickStep = 500L
                        var t = 0L
                        while (t <= totalDurationMs + tickStep) {
                            Text(
                                text = String.format(Locale.US, "%.1fs", t / 1000f),
                                style = MaterialTheme.typography.labelMedium,
                                color = TextMuted,
                                modifier = Modifier.offset(x = (t * pixelsPerMs).dp)
                            )
                            t += tickStep
                        }
                    }

                    tracks.forEach { fingerId ->
                        val color = FingerTrackColors[fingerId % FingerTrackColors.size]
                        TimelineTrack(
                            fingerId = fingerId,
                            trackColor = color,
                            strokes = strokes.filter { it.fingerId == fingerId },
                            pixelsPerMs = pixelsPerMs,
                            selectedStrokeId = selectedStrokeId,
                            onSelectStroke = onSelectStroke
                        )
                    }
                }

                // Vertical Electric Purple playhead
                Box(
                    modifier = Modifier
                        .offset(x = (previewTimeMs * pixelsPerMs).dp)
                        .width(2.dp)
                        .height(((tracks.size * 52) + 24).dp)
                        .background(ElectricPurple)
                )
            }
        }
    }
}

@Composable
private fun SelectedGestureInspector(
    stroke: GestureStroke,
    onUpdateStroke: (GestureStroke) -> Unit,
    onDeleteStroke: (String) -> Unit
) {
    val trackColor = FingerTrackColors[stroke.fingerId % FingerTrackColors.size]
    val startPt = stroke.points.firstOrNull()

    MacroStatusCard(
        modifier = Modifier.fillMaxWidth(),
        borderColor = trackColor.copy(alpha = 0.55f)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "${stroke.gestureType.name.replace('_', ' ')} · Finger ${stroke.fingerId + 1}",
                    style = MaterialTheme.typography.titleMedium,
                    color = trackColor
                )
                if (startPt != null) {
                    Text(
                        text = "Position (${startPt.x.roundToInt()}, ${startPt.y.roundToInt()}) · ${stroke.points.size} pts",
                        style = MaterialTheme.typography.labelMedium,
                        color = TextSecondary
                    )
                }
            }
            OutlinedButton(
                onClick = { onDeleteStroke(stroke.id) },
                border = BorderStroke(1.dp, StatusError.copy(alpha = 0.65f)),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("editor_delete_stroke_button")
            ) {
                Icon(Icons.Default.Delete, contentDescription = null, tint = StatusError, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Delete", color = StatusError, maxLines = 1, softWrap = false)
            }
        }

        Spacer(Modifier.height(14.dp))

        NudgeRow(
            label = "Start Delay",
            valueText = "${stroke.startTimeMs} ms",
            onDecreaseLarge = {
                onUpdateStroke(stroke.copy(startTimeMs = (stroke.startTimeMs - 50L).coerceAtLeast(0L)))
            },
            onDecreaseFine = {
                onUpdateStroke(stroke.copy(startTimeMs = (stroke.startTimeMs - 10L).coerceAtLeast(0L)))
            },
            onIncreaseFine = {
                onUpdateStroke(stroke.copy(startTimeMs = stroke.startTimeMs + 10L))
            },
            onIncreaseLarge = {
                onUpdateStroke(stroke.copy(startTimeMs = stroke.startTimeMs + 50L))
            }
        )

        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = SurfaceDivider)

        NudgeRow(
            label = "Gesture Duration",
            valueText = "${stroke.durationMs} ms",
            onDecreaseLarge = {
                val nextDur = (stroke.durationMs - 50L).coerceAtLeast(5L)
                onUpdateStroke(stroke.copy(durationMs = nextDur))
            },
            onDecreaseFine = {
                val nextDur = (stroke.durationMs - 10L).coerceAtLeast(5L)
                onUpdateStroke(stroke.copy(durationMs = nextDur))
            },
            onIncreaseFine = {
                val nextDur = (stroke.durationMs + 10L).coerceAtMost(60_000L)
                onUpdateStroke(stroke.copy(durationMs = nextDur))
            },
            onIncreaseLarge = {
                val nextDur = (stroke.durationMs + 50L).coerceAtMost(60_000L)
                onUpdateStroke(stroke.copy(durationMs = nextDur))
            }
        )

        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = SurfaceDivider)

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text("Track", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            Spacer(Modifier.width(4.dp))
            (0..3).forEach { f ->
                val chipColor = FingerTrackColors[f]
                FilterChip(
                    selected = stroke.fingerId == f,
                    onClick = { onUpdateStroke(stroke.copy(fingerId = f)) },
                    label = { Text("F${f + 1}", maxLines = 1, softWrap = false) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = chipColor.copy(alpha = 0.22f),
                        selectedLabelColor = chipColor
                    ),
                    modifier = Modifier.heightIn(min = 48.dp)
                )
            }
        }
    }
}

@Composable
private fun NudgeRow(
    label: String,
    valueText: String,
    onDecreaseLarge: () -> Unit,
    onDecreaseFine: () -> Unit,
    onIncreaseFine: () -> Unit,
    onIncreaseLarge: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
            Text(valueText, style = MaterialTheme.typography.titleSmall, color = TextPrimary)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            OutlinedButton(
                onClick = onDecreaseLarge,
                border = BorderStroke(1.dp, SurfaceDivider),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
            ) { Text("-50ms", color = TextPrimary, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false) }
            OutlinedButton(
                onClick = onDecreaseFine,
                border = BorderStroke(1.dp, SurfaceDivider),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
            ) { Text("-10ms", color = BrightPurple, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false) }
            OutlinedButton(
                onClick = onIncreaseFine,
                border = BorderStroke(1.dp, SurfaceDivider),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
            ) { Text("+10ms", color = BrightPurple, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false) }
            OutlinedButton(
                onClick = onIncreaseLarge,
                border = BorderStroke(1.dp, SurfaceDivider),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
            ) { Text("+50ms", color = TextPrimary, style = MaterialTheme.typography.labelMedium, maxLines = 1, softWrap = false) }
        }
    }
}
