package com.example.recording

import com.example.model.MacroData
import com.example.model.RepeatMode

sealed class QuickSaveResult {
    data class Saved(
        val macroId: Long,
        val macro: MacroData,
        val autoButtonCreated: Boolean = false
    ) : QuickSaveResult()
    data object EmptyRecording : QuickSaveResult()
    data class Failed(val reason: String) : QuickSaveResult()
}

/**
 * Coordinates safe quick-saving from the Unified Floating Dock.
 * Guarantees that:
 * 1. Empty recordings never close or silently discard the session.
 * 2. The Room database write completes BEFORE clearing recorded strokes or removing recording UI.
 * 3. Newly saved macros are automatically selected as active on the dock.
 * 4. Optional floating button auto-creation runs ONLY after persistence succeeds and never causes
 *    a persisted macro to be reported as failed.
 * 5. Database failures preserve all recorded strokes so the user can retry without data loss.
 */
class QuickSaveRecordingHandler(
    private val buildSnapshot: (defaultName: String, speed: Float, repeatMode: RepeatMode, repeatCount: Int) -> MacroData?,
    private val persistMacro: suspend (MacroData) -> Long,
    private val onSelectSavedMacro: suspend (Long) -> Unit,
    private val onClearRecordingBuffers: () -> Unit,
    private val onAutoCreateFloatingButton: (suspend (savedId: Long, savedMacro: MacroData) -> Boolean)? = null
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
                val savedMacro = snapshot.copy(id = savedId)
                // Persistence confirmed: select newly saved macro, optionally spawn floating button, then clear buffers
                runCatching { onSelectSavedMacro(savedId) }
                val createdButton = onAutoCreateFloatingButton?.let { creator ->
                    runCatching { creator(savedId, savedMacro) }.getOrDefault(false)
                } ?: false
                onClearRecordingBuffers()
                QuickSaveResult.Saved(savedId, savedMacro, autoButtonCreated = createdButton)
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
