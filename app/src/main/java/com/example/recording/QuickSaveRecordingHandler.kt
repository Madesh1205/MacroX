package com.example.recording

import com.example.model.MacroData
import com.example.model.RepeatMode

sealed class QuickSaveResult {
    data class Saved(val macroId: Long, val macro: MacroData) : QuickSaveResult()
    data object EmptyRecording : QuickSaveResult()
    data class Failed(val reason: String) : QuickSaveResult()
}

/**
 * Coordinates safe quick-saving from the Unified Floating Dock.
 * Guarantees that:
 * 1. Empty recordings never close or silently discard the session.
 * 2. The Room database write completes BEFORE clearing recorded strokes or removing recording UI.
 * 3. Newly saved macros are automatically selected as active on the dock.
 * 4. Database failures preserve all recorded strokes so the user can retry without data loss.
 */
class QuickSaveRecordingHandler(
    private val buildSnapshot: (defaultName: String, speed: Float, repeatMode: RepeatMode, repeatCount: Int) -> MacroData?,
    private val persistMacro: suspend (MacroData) -> Long,
    private val onSelectSavedMacro: suspend (Long) -> Unit,
    private val onClearRecordingBuffers: () -> Unit
) {
    suspend fun quickSave(
        defaultName: String,
        defaultSpeed: Float,
        repeatMode: RepeatMode,
        repeatCount: Int
    ): QuickSaveResult {
        val snapshot = buildSnapshot(defaultName, defaultSpeed, repeatMode, repeatCount)
            ?: return QuickSaveResult.EmptyRecording

        if (snapshot.strokes.isEmpty()) {
            return QuickSaveResult.EmptyRecording
        }

        return try {
            val savedId = persistMacro(snapshot)
            if (savedId <= 0L) {
                QuickSaveResult.Failed("Database did not return a valid macro ID. Recorded gestures were kept.")
            } else {
                // Persistence confirmed: select newly saved macro, then clear buffers
                runCatching { onSelectSavedMacro(savedId) }
                onClearRecordingBuffers()
                QuickSaveResult.Saved(savedId, snapshot.copy(id = savedId))
            }
        } catch (e: Exception) {
            // Preserve all recorded gestures in RecordingEngine on failure
            QuickSaveResult.Failed(
                e.message?.takeIf { it.isNotBlank() }
                    ?: "Failed to save macro to database. Your recorded gestures are still intact."
            )
        }
    }
}
