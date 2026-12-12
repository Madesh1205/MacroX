package com.example.direct.capture

import android.view.MotionEvent
import android.view.Surface
import com.example.direct.DirectPointerPoint
import com.example.direct.DirectTouchEventFrame

/**
 * Hardware axis calibration for an Android touchscreen /dev/input/eventX device.
 */
data class TouchAxisCalibration(
    val devicePath: String,
    val minX: Int,
    val maxX: Int,
    val minY: Int,
    val maxY: Int
) {
    val isValid: Boolean
        get() = maxX > minX && maxY > minY

    fun normalizeX(rawX: Int): Float {
        if (maxX <= minX) return 0f
        return ((rawX - minX).toFloat() / (maxX - minX).toFloat()).coerceIn(0f, 1f)
    }

    fun normalizeY(rawY: Int): Float {
        if (maxY <= minY) return 0f
        return ((rawY - minY).toFloat() / (maxY - minY).toFloat()).coerceIn(0f, 1f)
    }
}

/**
 * Maps normalized touchscreen hardware coordinates [0..1] into live Android display pixel space
 * across all four display rotations (0°, 90°, 180°, 270°).
 */
object DisplayRotationMapper {
    fun mapNormalizedToPixels(
        normX: Float,
        normY: Float,
        displayRotation: Int,
        displayWidthPx: Int,
        displayHeightPx: Int
    ): Pair<Float, Float> {
        val nx = normX.coerceIn(0f, 1f)
        val ny = normY.coerceIn(0f, 1f)
        val w = displayWidthPx.coerceAtLeast(240).toFloat()
        val h = displayHeightPx.coerceAtLeast(240).toFloat()

        val (rx, ry) = when (displayRotation) {
            Surface.ROTATION_90 -> ny to (1f - nx)
            Surface.ROTATION_180 -> (1f - nx) to (1f - ny)
            Surface.ROTATION_270 -> (1f - ny) to nx
            else -> nx to ny // ROTATION_0
        }

        val px = (rx * w).coerceIn(0f, w - 1f)
        val py = (ry * h).coerceIn(0f, h - 1f)
        return px to py
    }
}

/**
 * Parses `getevent -pl` output to automatically locate the primary touchscreen device
 * reporting ABS_MT_POSITION_X (0035) and ABS_MT_POSITION_Y (0036) with valid min/max bounds.
 */
object TouchscreenDeviceProber {
    private val DEVICE_REGEX = Regex("""add device \d+:\s+(/dev/input/event\d+)""")
    private val AXIS_X_REGEX = Regex("""(?:ABS_MT_POSITION_X|0035)\s*:.*min\s+(-?\d+),\s*max\s+(-?\d+)""")
    private val AXIS_Y_REGEX = Regex("""(?:ABS_MT_POSITION_Y|0036)\s*:.*min\s+(-?\d+),\s*max\s+(-?\d+)""")

    fun parseGetEventDevices(geteventPlOutput: String): TouchAxisCalibration? {
        var currentPath: String? = null
        var minX: Int? = null
        var maxX: Int? = null
        var minY: Int? = null
        var maxY: Int? = null
        var isDirectTouch = false
        var bestFallback: TouchAxisCalibration? = null

        fun flushCandidate(): TouchAxisCalibration? {
            val path = currentPath ?: return null
            val x0 = minX ?: return null
            val x1 = maxX ?: return null
            val y0 = minY ?: return null
            val y1 = maxY ?: return null
            val cal = TouchAxisCalibration(path, x0, x1, y0, y1)
            if (!cal.isValid) return null
            if (isDirectTouch) return cal
            if (bestFallback == null) bestFallback = cal
            return null
        }

        for (line in geteventPlOutput.lineSequence()) {
            val devMatch = DEVICE_REGEX.find(line)
            if (devMatch != null) {
                flushCandidate()?.let { return it }
                currentPath = devMatch.groupValues[1]
                minX = null
                maxX = null
                minY = null
                maxY = null
                isDirectTouch = false
                continue
            }
            if (line.contains("INPUT_PROP_DIRECT", ignoreCase = true)) {
                isDirectTouch = true
            }
            AXIS_X_REGEX.find(line)?.let { m ->
                minX = m.groupValues[1].toIntOrNull()
                maxX = m.groupValues[2].toIntOrNull()
            }
            AXIS_Y_REGEX.find(line)?.let { m ->
                minY = m.groupValues[1].toIntOrNull()
                maxY = m.groupValues[2].toIntOrNull()
            }
        }

        flushCandidate()?.let { return it }
        return bestFallback
    }
}

/**
 * Pure-Kotlin Linux Multi-Touch Protocol B parser (H1, H3).
 *
 * Consumes passive `getevent -lt` lines (zero touch interception / no EVIOCGRAB) and emits
 * calibrated Android-equivalent multi-pointer [DirectTouchEventFrame] sequences on each
 * `SYN_REPORT`, preserving finger slot identity, pointer lifecycle ordering, and kernel
 * monotonic millisecond timestamps.
 *
 * Edge-case guarantees:
 * - `SYN_DROPPED` (0003) emits `ACTION_CANCEL` for any active pointers and resets all slot state.
 * - Same-frame DOWN + UP (ultra-fast tap inside one SYN_REPORT) emits both DOWN and UP frames.
 * - Same-slot reuse inside one SYN_REPORT (TRACKING_ID = -1 followed by new TRACKING_ID >= 0)
 *   emits the old finger's UP frame at its previous coordinates before the new finger's DOWN.
 * - Initial `ACTION_DOWN` waits until both `hasX` and `hasY` have been populated at least once.
 * - Thread-safe `updateDisplay()` supports live orientation/size changes during recording.
 */
class ProtocolBParser(
    private val calibration: TouchAxisCalibration,
    displayWidthPx: Int,
    displayHeightPx: Int,
    displayRotation: Int = Surface.ROTATION_0
) {
    private data class SlotState(
        val slot: Int,
        var trackingId: Int = -1,
        var rawX: Int = 0,
        var rawY: Int = 0,
        var hasX: Boolean = false,
        var hasY: Boolean = false,
        var isDown: Boolean = false,
        var pendingDown: Boolean = false,
        var pendingUp: Boolean = false,
        var pendingQuickTap: Boolean = false,
        var pendingReuseLiftFirst: Boolean = false,
        var pendingOrphanUp: Boolean = false,
        var prevRawX: Int = 0,
        var prevRawY: Int = 0,
        var dirtyMove: Boolean = false
    )

    private val lock = Any()
    private var displayWidthPx: Int = displayWidthPx.coerceAtLeast(240)
    private var displayHeightPx: Int = displayHeightPx.coerceAtLeast(240)
    private var displayRotation: Int = displayRotation
    private val slots = LinkedHashMap<Int, SlotState>()
    private var currentSlot: Int = 0
    private var pendingBtnTouchUp: Boolean = false

    fun updateDisplay(widthPx: Int, heightPx: Int, rotation: Int) {
        synchronized(lock) {
            displayWidthPx = widthPx.coerceAtLeast(240)
            displayHeightPx = heightPx.coerceAtLeast(240)
            displayRotation = rotation.coerceIn(0, 3)
        }
    }

    /**
     * Parses a single `getevent -lt` line and returns zero or more [DirectTouchEventFrame]s
     * when a `SYN_REPORT` or `SYN_DROPPED` packet completes a frame.
     */
    fun feedLine(line: String): List<DirectTouchEventFrame> {
        val match = GETEVENT_LINE_REGEX.find(line) ?: return emptyList()
        val sec = match.groupValues[1].toLongOrNull() ?: return emptyList()
        val usec = match.groupValues[2].toLongOrNull() ?: return emptyList()
        val type = match.groupValues[3]
        val code = match.groupValues[4]
        val valueHex = match.groupValues[5]

        val eventTimeMs = sec * 1000L + (usec / 1000L)
        val valueInt = parseEventValue(valueHex) ?: return emptyList()

        return feedEvent(type, code, valueInt, eventTimeMs)
    }

    /**
     * Direct event entry point (usable by both `getevent -lt` text streams and binary evdev readers).
     */
    fun feedEvent(type: String, code: String, value: Int, eventTimeMs: Long): List<DirectTouchEventFrame> {
        synchronized(lock) {
            when (type) {
                "EV_ABS", "0003" -> handleAbsLocked(code, value)
                "EV_KEY", "0001" -> handleKeyLocked(code, value)
                "EV_SYN", "0000" -> {
                    when (code) {
                        "SYN_REPORT", "0000" -> return flushSynReportLocked(eventTimeMs)
                        "SYN_DROPPED", "0003" -> return handleSynDroppedLocked(eventTimeMs)
                    }
                }
            }
            return emptyList()
        }
    }

    fun reset() {
        synchronized(lock) {
            slots.clear()
            currentSlot = 0
            pendingBtnTouchUp = false
        }
    }

    private fun handleKeyLocked(code: String, value: Int) {
        if ((code == "BTN_TOUCH" || code == "014a") && value == 0) {
            pendingBtnTouchUp = true
        }
    }

    private fun handleAbsLocked(code: String, value: Int) {
        when (code) {
            "ABS_MT_SLOT", "002f" -> {
                currentSlot = value.coerceAtLeast(0)
                slots.getOrPut(currentSlot) { SlotState(currentSlot) }
            }
            "ABS_MT_TRACKING_ID", "0039" -> {
                val state = slots.getOrPut(currentSlot) { SlotState(currentSlot) }
                if (value >= 0) {
                    if (state.isDown && state.pendingUp) {
                        // Same-slot lift + new touch within one SYN_REPORT packet!
                        state.pendingReuseLiftFirst = true
                        state.prevRawX = state.rawX
                        state.prevRawY = state.rawY
                        state.pendingUp = false
                        state.pendingDown = true
                        state.pendingQuickTap = false
                    } else if (!state.isDown) {
                        state.pendingDown = true
                        state.pendingUp = false
                        state.pendingQuickTap = false
                    }
                    state.trackingId = value
                } else {
                    if (state.pendingDown && !state.isDown) {
                        // Ultra-fast down + up within a single SYN_REPORT packet
                        state.pendingQuickTap = true
                        state.pendingDown = false
                        state.pendingUp = false
                    } else if (state.isDown) {
                        state.pendingUp = true
                        state.pendingDown = false
                    } else {
                        // Pre-existing finger (already down before capture started) lifted
                        state.pendingOrphanUp = true
                    }
                    state.trackingId = -1
                }
            }
            "ABS_MT_POSITION_X", "0035" -> {
                val state = slots.getOrPut(currentSlot) { SlotState(currentSlot) }
                state.rawX = value
                state.hasX = true
                if (state.isDown && !state.pendingReuseLiftFirst) state.dirtyMove = true
            }
            "ABS_MT_POSITION_Y", "0036" -> {
                val state = slots.getOrPut(currentSlot) { SlotState(currentSlot) }
                state.rawY = value
                state.hasY = true
                if (state.isDown && !state.pendingReuseLiftFirst) state.dirtyMove = true
            }
        }
    }

    private fun handleSynDroppedLocked(eventTimeMs: Long): List<DirectTouchEventFrame> {
        val activeList = buildActivePointerListLocked()
        slots.clear()
        currentSlot = 0
        return if (activeList.isNotEmpty()) {
            listOf(
                DirectTouchEventFrame(
                    actionMasked = MotionEvent.ACTION_CANCEL,
                    actionIndex = 0,
                    pointers = activeList,
                    eventTimeMs = eventTimeMs
                )
            )
        } else {
            emptyList()
        }
    }

    private fun flushSynReportLocked(eventTimeMs: Long): List<DirectTouchEventFrame> {
        val frames = mutableListOf<DirectTouchEventFrame>()

        // 0. Handle same-slot reuse: lift the previous finger at its previous coordinates first
        val reusedSlots = slots.values.filter { it.pendingReuseLiftFirst }
        for (slot in reusedSlots) {
            if (slot.isDown) {
                val newX = slot.rawX
                val newY = slot.rawY
                slot.rawX = slot.prevRawX
                slot.rawY = slot.prevRawY
                val activeList = buildActivePointerListLocked()
                val actionIdx = activeList.indexOfFirst { it.pointerId == slot.slot }.coerceAtLeast(0)
                val isLastPointer = activeList.size <= 1
                frames.add(
                    DirectTouchEventFrame(
                        actionMasked = if (isLastPointer) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP,
                        actionIndex = actionIdx,
                        pointers = activeList,
                        eventTimeMs = eventTimeMs
                    )
                )
                slot.rawX = newX
                slot.rawY = newY
                slot.isDown = false
                slot.dirtyMove = false
            }
            slot.pendingReuseLiftFirst = false
        }

        // 1. Emit DOWN / POINTER_DOWN for newly touched slots (only once both X and Y are known)
        val newlyDown = slots.values.filter { it.pendingDown }
        for (slot in newlyDown) {
            if (!slot.hasX || !slot.hasY) {
                // Keep pendingDown = true until both axes arrive so we never emit bogus (0, 0)
                continue
            }
            val wasEmpty = slots.values.none { it.isDown }
            slot.isDown = true
            slot.pendingDown = false
            slot.dirtyMove = false
            val activeList = buildActivePointerListLocked()
            val actionIdx = activeList.indexOfFirst { it.pointerId == slot.slot }.coerceAtLeast(0)
            frames.add(
                DirectTouchEventFrame(
                    actionMasked = if (wasEmpty) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = actionIdx,
                    pointers = activeList,
                    eventTimeMs = eventTimeMs
                )
            )
        }

        // 1b. Emit same-frame ultra-fast taps (DOWN + UP inside one SYN_REPORT)
        val quickTaps = slots.values.filter { it.pendingQuickTap }
        for (slot in quickTaps) {
            slot.pendingQuickTap = false
            if (!slot.hasX || !slot.hasY) continue
            val wasEmpty = slots.values.none { it.isDown }
            slot.isDown = true
            val downList = buildActivePointerListLocked()
            val downIdx = downList.indexOfFirst { it.pointerId == slot.slot }.coerceAtLeast(0)
            frames.add(
                DirectTouchEventFrame(
                    actionMasked = if (wasEmpty) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_POINTER_DOWN,
                    actionIndex = downIdx,
                    pointers = downList,
                    eventTimeMs = eventTimeMs
                )
            )
            val isLast = downList.size <= 1
            frames.add(
                DirectTouchEventFrame(
                    actionMasked = if (isLast) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP,
                    actionIndex = downIdx,
                    pointers = downList,
                    eventTimeMs = eventTimeMs + 1L
                )
            )
            slot.isDown = false
            slot.dirtyMove = false
        }

        // 2. Emit MOVE if any currently-down slot moved
        val moved = slots.values.any { it.isDown && !it.pendingUp && it.dirtyMove }
        if (moved) {
            slots.values.forEach { it.dirtyMove = false }
            val activeList = buildActivePointerListLocked()
            if (activeList.isNotEmpty()) {
                frames.add(
                    DirectTouchEventFrame(
                        actionMasked = MotionEvent.ACTION_MOVE,
                        actionIndex = 0,
                        pointers = activeList,
                        eventTimeMs = eventTimeMs
                    )
                )
            }
        }

        // 3. Emit POINTER_UP / UP for any lifted slots (before removing them from active list)
        var emittedAnyUp = false
        val newlyUp = slots.values.filter { it.pendingUp }
        for (slot in newlyUp) {
            if (!slot.isDown) {
                slot.pendingUp = false
                continue
            }
            val activeList = buildActivePointerListLocked()
            val actionIdx = activeList.indexOfFirst { it.pointerId == slot.slot }.coerceAtLeast(0)
            val isLastPointer = activeList.size <= 1
            frames.add(
                DirectTouchEventFrame(
                    actionMasked = if (isLastPointer) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP,
                    actionIndex = actionIdx,
                    pointers = activeList,
                    eventTimeMs = eventTimeMs
                )
            )
            emittedAnyUp = true
            slot.isDown = false
            slot.pendingUp = false
            slot.dirtyMove = false
        }

        // 3b. Emit UP for any pre-existing finger that was already down before capture began
        val orphanUps = slots.values.filter { it.pendingOrphanUp }
        for (slot in orphanUps) {
            slot.pendingOrphanUp = false
            val liftedPoint = if (slot.hasX && slot.hasY) {
                val (px, py) = DisplayRotationMapper.mapNormalizedToPixels(
                    normX = calibration.normalizeX(slot.rawX),
                    normY = calibration.normalizeY(slot.rawY),
                    displayRotation = displayRotation,
                    displayWidthPx = displayWidthPx,
                    displayHeightPx = displayHeightPx
                )
                DirectPointerPoint(pointerId = slot.slot, x = px, y = py)
            } else {
                DirectPointerPoint(pointerId = slot.slot, x = -1f, y = -1f)
            }
            val activeList = buildActivePointerListLocked()
            val combined = (activeList + liftedPoint).sortedBy { it.pointerId }
            val actionIdx = combined.indexOfFirst { it.pointerId == slot.slot }.coerceAtLeast(0)
            frames.add(
                DirectTouchEventFrame(
                    actionMasked = if (activeList.isEmpty()) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP,
                    actionIndex = actionIdx,
                    pointers = combined,
                    eventTimeMs = eventTimeMs
                )
            )
            emittedAnyUp = true
        }

        // 3c. Emit hardware BTN_TOUCH UP sentinel when all fingers left the screen
        if (pendingBtnTouchUp) {
            pendingBtnTouchUp = false
            if (!emittedAnyUp || slots.values.any { it.isDown }) {
                slots.values.forEach {
                    it.isDown = false
                    it.pendingUp = false
                    it.dirtyMove = false
                }
                frames.add(
                    DirectTouchEventFrame(
                        actionMasked = MotionEvent.ACTION_UP,
                        actionIndex = 0,
                        pointers = listOf(DirectPointerPoint(ALL_TOUCH_RELEASED_POINTER_ID, -1f, -1f)),
                        eventTimeMs = eventTimeMs
                    )
                )
            }
        }

        return frames
    }

    private fun buildActivePointerListLocked(): List<DirectPointerPoint> {
        return slots.values
            .filter { it.isDown }
            .sortedBy { it.slot }
            .map { slot ->
                val nx = calibration.normalizeX(slot.rawX)
                val ny = calibration.normalizeY(slot.rawY)
                val (px, py) = DisplayRotationMapper.mapNormalizedToPixels(
                    normX = nx,
                    normY = ny,
                    displayRotation = displayRotation,
                    displayWidthPx = displayWidthPx,
                    displayHeightPx = displayHeightPx
                )
                DirectPointerPoint(
                    pointerId = slot.slot,
                    x = px,
                    y = py
                )
            }
    }

    companion object {
        const val ALL_TOUCH_RELEASED_POINTER_ID = -1

        private val GETEVENT_LINE_REGEX = Regex(
            """\[\s*(\d+)\.(\d+)]\s+(\S+)\s+(\S+)\s+([0-9a-fA-F]+|UP|DOWN)"""
        )

        internal fun parseEventValue(rawValue: String): Int? {
            return when (rawValue.trim().uppercase()) {
                "UP" -> 0
                "DOWN" -> 1
                else -> parseSignedHex32(rawValue)
            }
        }

        internal fun parseSignedHex32(hex: String): Int? {
            val unsigned = hex.trim().toLongOrNull(16) ?: return null
            return unsigned.toInt()
        }
    }
}
