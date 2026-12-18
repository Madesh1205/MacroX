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
    private val onVisualHoldChanged: (isHolding: Boolean) -> Unit = {},
    private val shouldIgnoreActionCancelWhileHolding: () -> Boolean = { false },
    private val onPressDown: () -> Unit = {},
    private val onPressEndedWithoutHold: () -> Unit = {}
) {
    private var startX: Float = 0f
    private var startY: Float = 0f
    private var isPressed: Boolean = false
    private var isDragging: Boolean = false
    private var holdModeCapturedOnDown: Boolean = false
    private var awaitingHardwareAfterViewCancel: Boolean = false
    private var pendingHoldJob: Job? = null

    var isHoldActive: Boolean = false
        private set

    val isAwaitingHardwareAfterViewCancel: Boolean
        get() = awaitingHardwareAfterViewCancel

    fun onActionDown(rawX: Float, rawY: Float) {
        cancelPendingHold()
        if (isHoldActive) {
            stopActiveHold()
        }

        startX = rawX
        startY = rawY
        isPressed = true
        isDragging = false
        awaitingHardwareAfterViewCancel = false
        holdModeCapturedOnDown = isHoldModeEnabled()
        onPressDown()

        if (holdModeCapturedOnDown) {
            if (holdStartDelayMs <= 0L) {
                startActiveHold()
            } else {
                pendingHoldJob = scope.launch {
                    delay(holdStartDelayMs)
                    if ((isPressed || awaitingHardwareAfterViewCancel) && !isDragging && !isHoldActive) {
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
        // Once Hold-to-Repeat is already active, tolerate normal thumb micro-shifts on the button
        // while still allowing deliberate drag-away (> 3x touchSlopPx) to stop hold and move the button.
        val effectiveSlop = if (isHoldActive) touchSlopPx * ACTIVE_HOLD_DRAG_SLOP_MULTIPLIER else touchSlopPx
        val exceededSlop = abs(dx) > effectiveSlop || abs(dy) > effectiveSlop

        if (isDraggable && !isDragging && exceededSlop) {
            // Dragging cancels any pending hold timer so drag gestures never trigger playback
            val wasHoldActive = isHoldActive
            cancelPendingHold()
            awaitingHardwareAfterViewCancel = false
            if (isHoldActive) {
                stopActiveHold()
            } else if (holdModeCapturedOnDown && !wasHoldActive) {
                onPressEndedWithoutHold()
            }
            isDragging = true
            onDragStart()
        }

        if (isDragging) {
            onDragMove(dx, dy)
        }
    }

    fun onActionUp() {
        if (!isPressed && !awaitingHardwareAfterViewCancel) return
        isPressed = false
        awaitingHardwareAfterViewCancel = false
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
            else -> {
                // In hold mode, lifting before holdStartDelayMs cleanly does nothing (no stuck playback)
                onPressEndedWithoutHold()
            }
        }
    }

    fun onActionCancel() {
        // In Direct Mode, injecting synthetic touches causes Android's InputDispatcher to send
        // ACTION_CANCEL to the held overlay button even though the user's physical finger is still
        // down. When the hardware /dev/input/eventX release monitor is active or starting, preserve
        // both an already-active hold AND an in-flight drag-disambiguation pending hold until the
        // hardware monitor signals physical finger release (via onExternalCancel).
        val canPreserveViaHardware =
            holdModeCapturedOnDown &&
                !isDragging &&
                (isHoldActive || (isPressed && pendingHoldJob != null)) &&
                shouldIgnoreActionCancelWhileHolding()
        if (canPreserveViaHardware) {
            isPressed = false
            awaitingHardwareAfterViewCancel = true
            return
        }
        cancelInternal(finishDragIfActive = true)
    }

    /**
     * Called when hardware finger release is detected, Accessibility disconnects, STOP ALL
     * triggers, or the overlay closes mid-hold.
     */
    fun onExternalCancel() {
        cancelInternal(finishDragIfActive = false)
    }

    private fun cancelInternal(finishDragIfActive: Boolean) {
        val hadUnstartedHoldPress =
            holdModeCapturedOnDown &&
                !isHoldActive &&
                !isDragging &&
                (isPressed || awaitingHardwareAfterViewCancel || pendingHoldJob != null)
        isPressed = false
        awaitingHardwareAfterViewCancel = false
        cancelPendingHold()
        if (isHoldActive) {
            stopActiveHold()
        } else if (hadUnstartedHoldPress) {
            onPressEndedWithoutHold()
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
        const val ACTIVE_HOLD_DRAG_SLOP_MULTIPLIER = 3
    }
}
