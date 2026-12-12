package com.example.overlay

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure state machine coordinating tap, drag, and Hold-to-Repeat touch gestures on floating
 * trigger buttons and the dock Play button.
 *
 * Guarantees:
 * - For non-draggable targets (dock Play): starts hold playback immediately on press (0ms delay)
 *   and stops immediately on release or ACTION_CANCEL.
 * - For draggable targets (floating buttons): uses a brief drag-disambiguation window so dragging
 *   a button never accidentally triggers macro playback; once hold starts, release, drag-away,
 *   ACTION_CANCEL, or external disconnect immediately stops playback.
 * - Preserves normal tap-to-play / tap-to-stop and drag behavior when Hold-to-Repeat is not active.
 */
class HoldTriggerTouchController(
    private val scope: CoroutineScope,
    private val isDraggable: Boolean,
    private val touchSlopPx: Int,
    private val holdStartDelayMs: Long = if (isDraggable) DEFAULT_DRAGGABLE_HOLD_DELAY_MS else 0L,
    private val isHoldModeEnabled: () -> Boolean,
    private val onTap: () -> Unit,
    private val onHoldStart: () -> Unit,
    private val onHoldStop: () -> Unit,
    private val onDragStart: () -> Unit = {},
    private val onDragMove: (dx: Int, dy: Int) -> Unit = { _, _ -> },
    private val onDragFinished: () -> Unit = {},
    private val onVisualHoldChanged: (isHolding: Boolean) -> Unit = {}
) {
    private var startX: Float = 0f
    private var startY: Float = 0f
    private var isPressed: Boolean = false
    private var isDragging: Boolean = false
    private var holdModeCapturedOnDown: Boolean = false
    private var pendingHoldJob: Job? = null

    var isHoldActive: Boolean = false
        private set

    fun onActionDown(rawX: Float, rawY: Float) {
        cancelPendingHold()
        if (isHoldActive) {
            stopActiveHold()
        }

        startX = rawX
        startY = rawY
        isPressed = true
        isDragging = false
        holdModeCapturedOnDown = isHoldModeEnabled()

        if (holdModeCapturedOnDown) {
            if (holdStartDelayMs <= 0L) {
                startActiveHold()
            } else {
                pendingHoldJob = scope.launch {
                    delay(holdStartDelayMs)
                    if (isPressed && !isDragging && !isHoldActive) {
                        startActiveHold()
                    }
                }
            }
        }
    }

    fun onActionMove(rawX: Float, rawY: Float) {
        if (!isPressed) return
        val dx = (rawX - startX).roundToInt()
        val dy = (rawY - startY).roundToInt()
        val exceededSlop = abs(dx) > touchSlopPx || abs(dy) > touchSlopPx

        if (isDraggable && !isDragging && exceededSlop) {
            // Dragging cancels any pending hold timer so drag gestures never trigger playback
            cancelPendingHold()
            if (isHoldActive) {
                stopActiveHold()
            }
            isDragging = true
            onDragStart()
        }

        if (isDragging) {
            onDragMove(dx, dy)
        }
    }

    fun onActionUp() {
        if (!isPressed) return
        isPressed = false
        cancelPendingHold()

        when {
            isHoldActive -> {
                stopActiveHold()
            }
            isDragging -> {
                isDragging = false
                onDragFinished()
            }
            !holdModeCapturedOnDown -> {
                onTap()
            }
            // In hold mode, lifting before holdStartDelayMs cleanly does nothing (no stuck playback)
        }
    }

    fun onActionCancel() {
        cancelInternal(finishDragIfActive = true)
    }

    /**
     * Called when Accessibility disconnects, STOP ALL triggers, or the overlay closes mid-hold.
     */
    fun onExternalCancel() {
        cancelInternal(finishDragIfActive = false)
    }

    private fun cancelInternal(finishDragIfActive: Boolean) {
        isPressed = false
        cancelPendingHold()
        if (isHoldActive) {
            stopActiveHold()
        }
        if (isDragging) {
            isDragging = false
            if (finishDragIfActive) {
                onDragFinished()
            }
        }
    }

    private fun startActiveHold() {
        isHoldActive = true
        onVisualHoldChanged(true)
        onHoldStart()
    }

    private fun stopActiveHold() {
        isHoldActive = false
        onVisualHoldChanged(false)
        onHoldStop()
    }

    private fun cancelPendingHold() {
        pendingHoldJob?.cancel()
        pendingHoldJob = null
    }

    companion object {
        const val DEFAULT_DRAGGABLE_HOLD_DELAY_MS = 90L
    }
}
