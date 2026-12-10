package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.SwipeRight
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.model.GestureStroke
import com.example.model.GestureType
import com.example.model.MacroData
import com.example.ui.theme.BrightPurple
import com.example.ui.theme.ElectricPurple
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.StatusError
import com.example.ui.theme.StatusSuccess
import com.example.ui.theme.SurfaceDivider
import com.example.ui.theme.SurfaceElevated
import com.example.ui.theme.SurfacePrimary
import com.example.ui.theme.SurfaceSecondary
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

@Composable
fun TimelineTrack(
    fingerId: Int,
    trackColor: Color,
    strokes: List<GestureStroke>,
    pixelsPerMs: Float,
    selectedStrokeId: String?,
    onSelectStroke: (String) -> Unit,
    trackHeight: Dp = 44.dp,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(trackHeight)
            .clip(RoundedCornerShape(10.dp))
            .background(SurfaceSecondary)
    ) {
        strokes.forEach { stroke ->
            val isSelected = stroke.id == selectedStrokeId
            val leftDp = (stroke.startTimeMs * pixelsPerMs).dp
            val widthDp = (stroke.durationMs * pixelsPerMs).coerceAtLeast(58f).dp
            val icon = when (stroke.gestureType) {
                GestureType.TAP -> Icons.Default.TouchApp
                GestureType.LONG_PRESS -> Icons.Default.PanTool
                GestureType.SWIPE -> Icons.Default.SwipeRight
            }
            val shortType = when (stroke.gestureType) {
                GestureType.TAP -> "Tap"
                GestureType.LONG_PRESS -> "Hold"
                GestureType.SWIPE -> "Swipe"
            }

            Surface(
                shape = RoundedCornerShape(8.dp),
                color = if (isSelected) trackColor else trackColor.copy(alpha = 0.22f),
                border = BorderStroke(
                    width = if (isSelected) 1.5.dp else 1.dp,
                    color = if (isSelected) TextPrimary else trackColor.copy(alpha = 0.7f)
                ),
                modifier = Modifier
                    .offset(x = leftDp)
                    .width(widthDp)
                    .fillMaxHeight()
                    .padding(vertical = 4.dp)
                    .clickable { onSelectStroke(stroke.id) }
                    .testTag("timeline_stroke_${stroke.id}")
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                    modifier = Modifier.padding(horizontal = 5.dp)
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = shortType,
                        tint = if (isSelected) ObsidianBg else trackColor,
                        modifier = Modifier.size(12.dp)
                    )
                    Spacer(Modifier.width(3.dp))
                    Text(
                        text = "$shortType ${stroke.durationMs}ms",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isSelected) ObsidianBg else TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Clip
                    )
                }
            }
        }
    }
}

@Composable
fun ConfirmationDialog(
    title: String,
    message: String,
    confirmLabel: String,
    dismissLabel: String = "Cancel",
    isDestructive: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SurfaceElevated,
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = if (isDestructive) StatusError else TextPrimary
            )
        },
        text = {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = TextSecondary
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isDestructive) StatusError else ElectricPurple,
                    contentColor = TextPrimary
                ),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(dismissLabel, color = TextSecondary)
            }
        }
    )
}

@Composable
fun RenameMacroDialog(
    currentName: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var draftName by remember(currentName) { mutableStateOf(currentName) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SurfaceElevated,
        title = {
            Text("Rename Macro", style = MaterialTheme.typography.titleLarge, color = TextPrimary)
        },
        text = {
            OutlinedTextField(
                value = draftName,
                onValueChange = { draftName = it },
                label = { Text("Macro Name") },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(draftName) },
                enabled = draftName.trim().isNotEmpty(),
                colors = ButtonDefaults.buttonColors(containerColor = ElectricPurple, contentColor = TextPrimary),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text("Save")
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
fun SaveRecordedMacroDialog(
    macro: MacroData,
    onSave: (String, Boolean) -> Unit,
    onDiscard: () -> Unit
) {
    var name by remember(macro) { mutableStateOf(macro.name) }

    AlertDialog(
        onDismissRequest = onDiscard,
        containerColor = SurfaceElevated,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(StatusSuccess.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = StatusSuccess,
                        modifier = Modifier.size(18.dp)
                    )
                }
                Spacer(Modifier.width(10.dp))
                Text("Save Recording", style = MaterialTheme.typography.titleLarge, color = TextPrimary)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Captured ${macro.strokes.size} gestures across ${macro.distinctFingerCount.coerceAtLeast(1)} finger track(s) · ${formatDuration(macro.totalDurationMs)}.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextSecondary
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Macro Name") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("save_macro_name_input")
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { onSave(name, true) },
                    border = BorderStroke(1.dp, SurfaceDivider),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.testTag("save_and_edit_macro_button")
                ) {
                    Text("Save & Edit", color = BrightPurple)
                }
                Button(
                    onClick = { onSave(name, false) },
                    colors = ButtonDefaults.buttonColors(containerColor = ElectricPurple, contentColor = TextPrimary),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.testTag("save_macro_confirm_button")
                ) {
                    Text("Save")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDiscard) {
                Text("Discard", color = StatusError)
            }
        }
    )
}
