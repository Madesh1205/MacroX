package com.example.overlay

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Single-timer controller for automatic floating dock hiding.
 *
 * Guarantees:
 * - Only one countdown job can ever exist at a time (cancels previous before starting new).
 * - Resets cleanly on any meaningful dock interaction.
 * - Automatically pauses/cancels while recording, browsing the drawer, dragging, or holding Play.
 * - Supports Off (0s), 3s, 5s, and 10s (or any configured non-negative delay).
 * - Cancels all pending timers immediately when the overlay service stops.
 */
class DockAutoHideController(
    private val scope: CoroutineScope,
    private val onAutoHide: () -> Unit
) {
    private val lock = Any()
    private var timerJob: Job? = null
    private var currentDelaySec: Int = DEFAULT_DELAY_SEC
    private var canAutoHide: Boolean = false
    private var timerGeneration: Long = 0L

    val isTimerPending: Boolean
        get() = synchronized(lock) { timerJob?.isActive == true }

    /**
     * Updates auto-hide eligibility and delay.
     * Should be called whenever dock state, drag state, hold state, or settings delay changes.
     */
    fun updateConditions(
        dockState: DockState,
        isDragging: Boolean,
        isHoldingTrigger: Boolean,
        delaySec: Int
    ) {
        val eligible = dockState == DockState.DOCK_IDLE &&
            !isDragging &&
            !isHoldingTrigger &&
            delaySec > 0

        synchronized(lock) {
            currentDelaySec = delaySec.coerceAtLeast(0)
            canAutoHide = eligible
            if (!eligible) {
                cancelTimerLocked()
            } else {
                restartTimerLocked()
            }
        }
    }

    /**
     * Resets the inactivity countdown after a meaningful user interaction on the dock.
     */
    fun onUserInteraction() {
        synchronized(lock) {
            if (canAutoHide && currentDelaySec > 0) {
                restartTimerLocked()
            }
        }
    }

    /**
     * Cancels any pending auto-hide timer immediately (e.g., on service shutdown).
     */
    fun cancelAll() {
        synchronized(lock) {
            canAutoHide = false
            cancelTimerLocked()
        }
    }

    private fun cancelTimerLocked() {
        timerGeneration++
        timerJob?.cancel()
        timerJob = null
    }

    private fun restartTimerLocked() {
        timerGeneration++
        val generation = timerGeneration
        timerJob?.cancel()
        val delayMs = currentDelaySec * 1000L
        timerJob = scope.launch {
            delay(delayMs)
            val shouldFire = synchronized(lock) {
                if (timerGeneration == generation && canAutoHide && currentDelaySec > 0) {
                    timerJob = null
                    canAutoHide = false
                    true
                } else {
                    false
                }
            }
            if (shouldFire) {
                onAutoHide()
            }
        }
    }

    companion object {
        const val DEFAULT_DELAY_SEC = 3
        val DELAY_PRESETS_SEC = listOf(0, 3, 5, 10)
    }
}
