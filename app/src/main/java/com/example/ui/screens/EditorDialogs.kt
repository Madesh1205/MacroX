package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.model.GestureStroke
import com.example.model.GestureType
import com.example.model.TouchPoint
import com.example.ui.theme.BrightPurple
import com.example.ui.theme.ElectricPurple
import com.example.ui.theme.PurpleSubtle
import com.example.ui.theme.SurfaceElevated
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import java.util.UUID

@Composable
fun InsertGestureDialog(
    defaultStartMs: Long,
    screenWidth: Int,
    screenHeight: Int,
    onDismiss: () -> Unit,
    onInsert: (GestureStroke) -> Unit
) {
    var gestureType by remember { mutableStateOf(GestureType.TAP) }
    var fingerId by remember { mutableIntStateOf(0) }
    var startMsText by remember { mutableStateOf(defaultStartMs.toString()) }
    var durationMsText by remember { mutableStateOf("60") }
    var startXText by remember { mutableStateOf((screenWidth / 2).toString()) }
    var startYText by remember { mutableStateOf((screenHeight / 2).toString()) }
    var endXText by remember { mutableStateOf(((screenWidth * 3) / 4).toString()) }
    var endYText by remember { mutableStateOf((screenHeight / 2).toString()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SurfaceElevated,
        title = {
            Text("Insert Action", style = MaterialTheme.typography.titleLarge, color = TextPrimary)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    GestureType.entries.forEach { type ->
                        val label = when (type) {
                            GestureType.TAP -> "Tap"
                            GestureType.LONG_PRESS -> "Hold"
                            GestureType.SWIPE -> "Swipe"
                        }
                        FilterChip(
                            selected = gestureType == type,
                            onClick = {
                                gestureType = type
                                durationMsText = when (type) {
                                    GestureType.TAP -> "60"
                                    GestureType.LONG_PRESS -> "600"
                                    GestureType.SWIPE -> "300"
                                }
                            },
                            label = { Text(label) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = PurpleSubtle,
                                selectedLabelColor = BrightPurple
                            )
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    (0..3).forEach { f ->
                        FilterChip(
                            selected = fingerId == f,
                            onClick = { fingerId = f },
                            label = { Text("F${f + 1}") },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = PurpleSubtle,
                                selectedLabelColor = BrightPurple
                            )
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = startMsText,
                        onValueChange = { startMsText = it.filter(Char::isDigit) },
                        label = { Text("Delay (ms)") },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = durationMsText,
                        onValueChange = { durationMsText = it.filter(Char::isDigit) },
                        label = { Text("Duration (ms)") },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = startXText,
                        onValueChange = { startXText = it.filter(Char::isDigit) },
                        label = { Text(if (gestureType == GestureType.SWIPE) "Start X" else "X") },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = startYText,
                        onValueChange = { startYText = it.filter(Char::isDigit) },
                        label = { Text(if (gestureType == GestureType.SWIPE) "Start Y" else "Y") },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                }

                if (gestureType == GestureType.SWIPE) {
                    Spacer(Modifier.height(2.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = endXText,
                            onValueChange = { endXText = it.filter(Char::isDigit) },
                            label = { Text("End X") },
                            singleLine = true,
                            shape = RoundedCornerShape(10.dp),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = endYText,
                            onValueChange = { endYText = it.filter(Char::isDigit) },
                            label = { Text("End Y") },
                            singleLine = true,
                            shape = RoundedCornerShape(10.dp),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val startMs = (startMsText.toLongOrNull() ?: defaultStartMs).coerceAtLeast(0L)
                    val durationMs = (durationMsText.toLongOrNull() ?: 60L).coerceIn(20L, 60_000L)
                    val sx = (startXText.toFloatOrNull() ?: (screenWidth / 2f)).coerceIn(1f, screenWidth.toFloat())
                    val sy = (startYText.toFloatOrNull() ?: (screenHeight / 2f)).coerceIn(1f, screenHeight.toFloat())

                    val points = if (gestureType == GestureType.SWIPE) {
                        val ex = (endXText.toFloatOrNull() ?: (sx + 200f)).coerceIn(1f, screenWidth.toFloat())
                        val ey = (endYText.toFloatOrNull() ?: sy).coerceIn(1f, screenHeight.toFloat())
                        listOf(
                            TouchPoint(sx, sy, 0L),
                            TouchPoint((sx + ex) / 2f, (sy + ey) / 2f, durationMs / 2L),
                            TouchPoint(ex, ey, durationMs)
                        )
                    } else {
                        listOf(
                            TouchPoint(sx, sy, 0L),
                            TouchPoint(sx, sy, durationMs)
                        )
                    }

                    onInsert(
                        GestureStroke(
                            id = UUID.randomUUID().toString(),
                            fingerId = fingerId,
                            startTimeMs = startMs,
                            durationMs = durationMs,
                            points = points,
                            gestureType = gestureType
                        )
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = ElectricPurple, contentColor = TextPrimary),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.testTag("confirm_insert_gesture_button")
            ) {
                Text("Insert")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel", color = TextSecondary) }
        }
    )
}
