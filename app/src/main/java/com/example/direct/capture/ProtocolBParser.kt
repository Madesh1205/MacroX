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
 * Parses `getevent -pl` output to locate touchscreen devices reporting either:
 * - Multi-touch axes: ABS_MT_POSITION_X (0035) and ABS_MT_POSITION_Y (0036), or
 * - Single-touch axes: ABS_X (0000) and ABS_Y (0001) on devices with INPUT_PROP_DIRECT or BTN_TOUCH.
 *
 * Returns all valid touch candidates sorted by priority (primary direct multi-touch first) so
 * multi-display emulators (e.g. `virtio_input_multi_touch_*`), foldables, and stylus+finger
 * devices can monitor all candidate nodes simultaneously without silently picking the wrong node.
 */
object TouchscreenDeviceProber {
    private val DEVICE_REGEX = Regex("""add device \d+:\s+(/dev/input/event\d+)""")
    private val NAME_REGEX = Regex("""name:\s*"([^"]*)"""")
    private val MT_AXIS_X_REGEX = Regex("""(?:ABS_MT_POSITION_X|0035)\s*:.*min\s+(-?\d+),\s*max\s+(-?\d+)""")
    private val MT_AXIS_Y_REGEX = Regex("""(?:ABS_MT_POSITION_Y|0036)\s*:.*min\s+(-?\d+),\s*max\s+(-?\d+)""")
    private val ST_AXIS_X_REGEX = Regex("""(?:^|\s)(?:ABS_X|0000)\s*:.*min\s+(-?\d+),\s*max\s+(-?\d+)""")
    private val ST_AXIS_Y_REGEX = Regex("""(?:^|\s)(?:ABS_Y|0001)\s*:.*min\s+(-?\d+),\s*max\s+(-?\d+)""")
    private val BTN_TOUCH_REGEX = Regex("""(?:^|\s)(?:BTN_TOUCH|014a)(?:\s|$)""")

    private data class Candidate(
        val calibration: TouchAxisCalibration,
        val priority: Int,
        val orderIndex: Int
    )

    fun parseGetEventDevices(geteventPlOutput: String): TouchAxisCalibration? {
        return parseAllGetEventDevices(geteventPlOutput).firstOrNull()
    }

    fun parseAllGetEventDevices(geteventPlOutput: String): List<TouchAxisCalibration> {
        var currentPath: String? = null
        var currentName = ""
        var mtMinX: Int? = null
        var mtMaxX: Int? = null
        var mtMinY: Int? = null
        var mtMaxY: Int? = null
        var stMinX: Int? = null
        var stMaxX: Int? = null
        var stMinY: Int? = null
        var stMaxY: Int? = null
        var isDirectTouch = false
        var hasBtnTouch = false
        var orderCounter = 0
        val candidates = mutableListOf<Candidate>()

        fun isSecondaryOrAuxiliaryName(name: String): Boolean {
            val lower = name.lowercase()
            return lower.contains("fingerprint") ||
                lower.contains("uinput") ||
                lower.contains("stylus") ||
                lower.contains("s-pen") ||
                lower.contains("spen") ||
                lower.contains("pen") ||
                lower.contains("mouse") ||
                lower.contains("trackpad") ||
                lower.contains("rotary")
        }

        fun flushCandidate() {
            val path = currentPath ?: return
            val mtCal = if (mtMinX != null && mtMaxX != null && mtMinY != null && mtMaxY != null) {
                TouchAxisCalibration(path, mtMinX!!, mtMaxX!!, mtMinY!!, mtMaxY!!).takeIf { it.isValid }
            } else {
                null
            }
            val stCal = if (
                (isDirectTouch || hasBtnTouch) &&
                stMinX != null && stMaxX != null && stMinY != null && stMaxY != null
            ) {
                TouchAxisCalibration(path, stMinX!!, stMaxX!!, stMinY!!, stMaxY!!).takeIf { it.isValid }
            } else {
                null
            }
            val cal = mtCal ?: stCal ?: return
            val isAux = isSecondaryOrAuxiliaryName(currentName)
            val priority = when {
                mtCal != null && isDirectTouch && !isAux -> 0
                mtCal != null && isDirectTouch -> 1
                stCal != null && isDirectTouch && !isAux -> 2
                mtCal != null && !isAux -> 3
                stCal != null && isDirectTouch -> 4
                mtCal != null -> 5
                else -> 6
            }
            candidates.add(Candidate(cal, priority, orderCounter++))
        }

        for (line in geteventPlOutput.lineSequence()) {
            val devMatch = DEVICE_REGEX.find(line)
            if (devMatch != null) {
                flushCandidate()
                currentPath = devMatch.groupValues[1]
                currentName = ""
                mtMinX = null
                mtMaxX = null
                mtMinY = null
                mtMaxY = null
                stMinX = null
                stMaxX = null
                stMinY = null
                stMaxY = null
                isDirectTouch = false
                hasBtnTouch = false
                continue
            }
            NAME_REGEX.find(line)?.let { m ->
                currentName = m.groupValues[1]
            }
            if (line.contains("INPUT_PROP_DIRECT", ignoreCase = true)) {
                isDirectTouch = true
            }
            if (BTN_TOUCH_REGEX.containsMatchIn(line)) {
                hasBtnTouch = true
            }
            MT_AXIS_X_REGEX.find(line)?.let { m ->
                mtMinX = m.groupValues[1].toIntOrNull()
                mtMaxX = m.groupValues[2].toIntOrNull()
            }
            MT_AXIS_Y_REGEX.find(line)?.let { m ->
                mtMinY = m.groupValues[1].toIntOrNull()
                mtMaxY = m.groupValues[2].toIntOrNull()
            }
            ST_AXIS_X_REGEX.find(line)?.let { m ->
                stMinX = m.groupValues[1].toIntOrNull()
                stMaxX = m.groupValues[2].toIntOrNull()
            }
            ST_AXIS_Y_REGEX.find(line)?.let { m ->
                stMinY = m.groupValues[1].toIntOrNull()
                stMaxY = m.groupValues[2].toIntOrNull()
            }
        }

        flushCandidate()
        return candidates
            .sortedWith(compareBy<Candidate> { it.priority }.thenBy { it.orderIndex })
            .distinctBy { it.calibration.devicePath }
            .map { it.calibration }
    }
}

/**
 * Routes `getevent -lt` lines across one or more detected touchscreen devices, giving each
 * `/dev/input/eventX` its own calibrated [ProtocolBParser] while ignoring non-touch devices.
 */
class MultiDeviceTouchParser(
    calibrations: List<TouchAxisCalibration>,
    displayWidthPx: Int,
    displayHeightPx: Int,
    displayRotation: Int = Surface.ROTATION_0
) {
    private val parsersByPath: Map<String, ProtocolBParser>
    private val primaryParser: ProtocolBParser?

    init {
        val valid = calibrations.filter { it.isValid }.distinctBy { it.devicePath }
        val map = LinkedHashMap<String, ProtocolBParser>(valid.size)
        for (cal in valid) {
            map[cal.devicePath] = ProtocolBParser(
                calibration = cal,
                displayWidthPx = displayWidthPx,
                displayHeightPx = displayHeightPx,
                displayRotation = displayRotation
            )
        }
        parsersByPath = map
        primaryParser = map.values.firstOrNull()
    }

    fun updateDisplay(widthPx: Int, heightPx: Int, rotation: Int) {
        for (parser in parsersByPath.values) {
            parser.updateDisplay(widthPx, heightPx, rotation)
        }
    }

    fun feedLine(line: String): List<DirectTouchEventFrame> {
        val devMatch = DEVICE_PATH_REGEX.find(line)
        if (devMatch != null) {
            val devicePath = devMatch.groupValues[1]
            val parser = parsersByPath[devicePath] ?: return emptyList()
            return parser.feedLine(line)
        }
        return primaryParser?.feedLine(line) ?: emptyList()
    }

    fun feedBinaryEvent(
        devicePath: String,
        type: Int,
        code: Int,
        value: Int,
        eventTimeMs: Long
    ): List<DirectTouchEventFrame> {
        val parser = parsersByPath[devicePath] ?: primaryParser ?: return emptyList()
        return parser.feedBinaryEvent(type = type, code = code, value = value, eventTimeMs = eventTimeMs)
    }

    fun reset() {
        for (parser in parsersByPath.values) {
            parser.reset()
        }
    }

    companion object {
        // Matches both AOSP `getevent -lt` (`[ 10.0] /dev/input/event5: EV_...`) and
        // prefix-first (`/dev/input/event5: [ 10.0] EV_...`) multi-device lines.
        private val DEVICE_PATH_REGEX = Regex("""(/dev/input/event\d+)\s*:""")
    }
}

/**
 * Pure-Kotlin Linux evdev touchscreen parser supporting:
 * - Multi-Touch Protocol B (`ABS_MT_SLOT`, `ABS_MT_TRACKING_ID`, `ABS_MT_POSITION_X/Y`, `SYN_REPORT`)
 * - Multi-Touch Protocol A (`SYN_MT_REPORT` contact packets without `ABS_MT_SLOT`)
 * - Multi-Touch drivers signaling contact via `BTN_TOUCH` without `ABS_MT_TRACKING_ID`
 * - Single-Touch evdev (`BTN_TOUCH` + `ABS_X`/`ABS_Y` + `SYN_REPORT`, common on emulators/digitizers)
 *
 * Edge-case guarantees (H1, H3):
 * - `SYN_DROPPED` (0003) emits `ACTION_CANCEL` for any active pointers and resets all slot state.
 * - Same-frame DOWN + UP (ultra-fast tap inside one SYN_REPORT) emits both DOWN and UP frames.
 * - Same-slot reuse inside one SYN_REPORT (TRACKING_ID = -1 followed by new TRACKING_ID >= 0)
 *   emits the old finger's UP frame at its previous coordinates before the new finger's DOWN.
 * - Initial `ACTION_DOWN` waits until both `hasX` and `hasY` have been populated at least once.
 * - `BTN_TOUCH UP` properly lifts any tracked active slots with their real pointer IDs before
 *   emitting the `ALL_TOUCH_RELEASED_POINTER_ID` sentinel for untracked pre-existing touches.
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

    private data class ProtocolAContact(
        val trackingId: Int?,
        val rawX: Int,
        val rawY: Int
    )

    private val lock = Any()
    private var displayWidthPx: Int = displayWidthPx.coerceAtLeast(240)
    private var displayHeightPx: Int = displayHeightPx.coerceAtLeast(240)
    private var displayRotation: Int = displayRotation
    private val slots = LinkedHashMap<Int, SlotState>()
    private var currentSlot: Int = 0
    private var pendingBtnTouchDown: Boolean = false
    private var pendingBtnTouchUp: Boolean = false
    private var btnTouchPressed: Boolean = false
    private var sawMultitouchEvents: Boolean = false
    private var sawMtSlot: Boolean = false

    // Protocol A (SYN_MT_REPORT) per-packet accumulator
    private var protocolAActive: Boolean = false
    private var sawSynMtReportThisPacket: Boolean = false
    private var protoAHasX: Boolean = false
    private var protoAHasY: Boolean = false
    private var protoAX: Int = 0
    private var protoAY: Int = 0
    private var protoATrackingId: Int? = null
    private val protoAPacketContacts = mutableListOf<ProtocolAContact>()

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
     * Direct event entry point (usable by both `getevent -lt` text streams and tests).
     */
    fun feedEvent(type: String, code: String, value: Int, eventTimeMs: Long): List<DirectTouchEventFrame> {
        synchronized(lock) {
            when (type) {
                "EV_ABS", "0003" -> handleAbsLocked(code, value)
                "EV_KEY", "0001" -> handleKeyLocked(code, value)
                "EV_SYN", "0000" -> {
                    when (code) {
                        "SYN_MT_REPORT", "0002" -> handleSynMtReportLocked()
                        "SYN_REPORT", "0000" -> return flushSynReportLocked(eventTimeMs)
                        "SYN_DROPPED", "0003" -> return handleSynDroppedLocked(eventTimeMs)
                    }
                }
            }
            return emptyList()
        }
    }

    /**
     * Direct binary Linux `struct input_event` entry point with zero stdio buffering or regex overhead.
     */
    fun feedBinaryEvent(type: Int, code: Int, value: Int, eventTimeMs: Long): List<DirectTouchEventFrame> {
        synchronized(lock) {
            when (type) {
                EV_ABS -> when (code) {
                    ABS_MT_SLOT -> handleAbsLocked("ABS_MT_SLOT", value)
                    ABS_MT_TRACKING_ID -> handleAbsLocked("ABS_MT_TRACKING_ID", value)
                    ABS_MT_POSITION_X -> handleAbsLocked("ABS_MT_POSITION_X", value)
                    ABS_MT_POSITION_Y -> handleAbsLocked("ABS_MT_POSITION_Y", value)
                    ABS_X -> handleAbsLocked("ABS_X", value)
                    ABS_Y -> handleAbsLocked("ABS_Y", value)
                }
                EV_KEY -> if (code == BTN_TOUCH) {
                    handleKeyLocked("BTN_TOUCH", value)
                }
                EV_SYN -> when (code) {
                    SYN_MT_REPORT -> handleSynMtReportLocked()
                    SYN_REPORT -> return flushSynReportLocked(eventTimeMs)
                    SYN_DROPPED -> return handleSynDroppedLocked(eventTimeMs)
                }
            }
            return emptyList()
        }
    }

    fun reset() {
        synchronized(lock) {
            slots.clear()
            currentSlot = 0
            pendingBtnTouchDown = false
            pendingBtnTouchUp = false
            btnTouchPressed = false
            sawMultitouchEvents = false
            sawMtSlot = false
            protocolAActive = false
            clearProtocolAPacketLocked()
        }
    }

    private fun clearProtocolAPacketLocked() {
        sawSynMtReportThisPacket = false
        protoAHasX = false
        protoAHasY = false
        protoAX = 0
        protoAY = 0
        protoATrackingId = null
        protoAPacketContacts.clear()
    }

    private fun handleKeyLocked(code: String, value: Int) {
        if (code == "BTN_TOUCH" || code == "014a") {
            if (value == 0) {
                btnTouchPressed = false
                pendingBtnTouchUp = true
            } else if (value == 1) {
                btnTouchPressed = true
                pendingBtnTouchDown = true
            }
        }
    }

    private fun handleSynMtReportLocked() {
        if (sawMtSlot) return
        protocolAActive = true
        sawSynMtReportThisPacket = true
        if (protoAHasX && protoAHasY) {
            protoAPacketContacts.add(
                ProtocolAContact(
                    trackingId = protoATrackingId,
                    rawX = protoAX,
                    rawY = protoAY
                )
            )
        }
        protoAHasX = false
        protoAHasY = false
        protoATrackingId = null
    }

    private fun handleAbsLocked(code: String, value: Int) {
        when (code) {
            "ABS_MT_SLOT", "002f" -> {
                sawMultitouchEvents = true
                sawMtSlot = true
                protocolAActive = false
                currentSlot = value.coerceAtLeast(0)
                slots.getOrPut(currentSlot) { SlotState(currentSlot) }
            }
            "ABS_MT_TRACKING_ID", "0039" -> {
                sawMultitouchEvents = true
                if (!sawMtSlot) {
                    protoATrackingId = if (value >= 0) value else null
                }
                if (protocolAActive) return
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
                sawMultitouchEvents = true
                protoAX = value
                protoAHasX = true
                if (protocolAActive) return
                val state = slots.getOrPut(currentSlot) { SlotState(currentSlot) }
                state.rawX = value
                state.hasX = true
                if (state.isDown && !state.pendingReuseLiftFirst) state.dirtyMove = true
            }
            "ABS_MT_POSITION_Y", "0036" -> {
                sawMultitouchEvents = true
                protoAY = value
                protoAHasY = true
                if (protocolAActive) return
                val state = slots.getOrPut(currentSlot) { SlotState(currentSlot) }
                state.rawY = value
                state.hasY = true
                if (state.isDown && !state.pendingReuseLiftFirst) state.dirtyMove = true
            }
            // Single-touch fallback axes (only when device does not emit ABS_MT_* events)
            "ABS_X", "0000" -> {
                if (!sawMultitouchEvents) {
                    val state = slots.getOrPut(0) { SlotState(0) }
                    state.rawX = value
                    state.hasX = true
                    if (state.isDown && !state.pendingReuseLiftFirst) state.dirtyMove = true
                }
            }
            "ABS_Y", "0001" -> {
                if (!sawMultitouchEvents) {
                    val state = slots.getOrPut(0) { SlotState(0) }
                    state.rawY = value
                    state.hasY = true
                    if (state.isDown && !state.pendingReuseLiftFirst) state.dirtyMove = true
                }
            }
        }
    }

    private fun handleSynDroppedLocked(eventTimeMs: Long): List<DirectTouchEventFrame> {
        val activeList = buildActivePointerListLocked()
        slots.clear()
        currentSlot = 0
        pendingBtnTouchDown = false
        pendingBtnTouchUp = false
        btnTouchPressed = false
        clearProtocolAPacketLocked()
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

    private fun flushProtocolASynReportLocked(eventTimeMs: Long): List<DirectTouchEventFrame> {
        val frames = mutableListOf<DirectTouchEventFrame>()
        val contacts = if (pendingBtnTouchUp && protoAPacketContacts.isEmpty()) {
            emptyList()
        } else {
            protoAPacketContacts.toList()
        }
        clearProtocolAPacketLocked()
        pendingBtnTouchDown = false
        pendingBtnTouchUp = false

        val activeSlots = slots.values.filter { it.isDown }.toMutableList()
        val matchedSlotIds = HashSet<Int>()
        val newlyDownSlots = mutableListOf<SlotState>()
        var anyMoved = false

        for (contact in contacts) {
            val matched = when {
                contact.trackingId != null -> activeSlots.firstOrNull {
                    it.slot !in matchedSlotIds && it.trackingId == contact.trackingId
                }
                else -> activeSlots
                    .filter { it.slot !in matchedSlotIds }
                    .minByOrNull { slot ->
                        val dx = (slot.rawX - contact.rawX).toLong()
                        val dy = (slot.rawY - contact.rawY).toLong()
                        dx * dx + dy * dy
                    }
            }
            if (matched != null) {
                matchedSlotIds.add(matched.slot)
                if (matched.rawX != contact.rawX || matched.rawY != contact.rawY) {
                    matched.rawX = contact.rawX
                    matched.rawY = contact.rawY
                    anyMoved = true
                }
                matched.hasX = true
                matched.hasY = true
            } else {
                var freeSlot = 0
                while (slots[freeSlot]?.isDown == true || freeSlot in matchedSlotIds) {
                    freeSlot++
                }
                val newState = slots.getOrPut(freeSlot) { SlotState(freeSlot) }
                newState.trackingId = contact.trackingId ?: freeSlot
                newState.rawX = contact.rawX
                newState.rawY = contact.rawY
                newState.hasX = true
                newState.hasY = true
                newState.pendingDown = false
                newState.pendingUp = false
                newState.pendingQuickTap = false
                newState.pendingOrphanUp = false
                matchedSlotIds.add(freeSlot)
                newlyDownSlots.add(newState)
            }
        }

        // 1. Emit DOWN / POINTER_DOWN for new contacts
        for (slot in newlyDownSlots) {
            val wasEmpty = slots.values.none { it.isDown }
            slot.isDown = true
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

        // 2. Emit MOVE if any continuing contact moved
        if (anyMoved) {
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

        // 3. Emit POINTER_UP / UP for contacts that disappeared
        val disappeared = activeSlots.filter { it.slot !in matchedSlotIds }
        for (slot in disappeared) {
            if (!slot.isDown) continue
            val activeList = buildActivePointerListLocked()
            val actionIdx = activeList.indexOfFirst { it.pointerId == slot.slot }.coerceAtLeast(0)
            val isLast = activeList.size <= 1
            frames.add(
                DirectTouchEventFrame(
                    actionMasked = if (isLast) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP,
                    actionIndex = actionIdx,
                    pointers = activeList,
                    eventTimeMs = eventTimeMs
                )
            )
            slot.isDown = false
            slot.trackingId = -1
        }

        // Clear any stray Protocol B pending flags accumulated on slot 0
        slots.values.forEach {
            it.pendingDown = false
            it.pendingUp = false
            it.pendingQuickTap = false
            it.pendingOrphanUp = false
            it.pendingReuseLiftFirst = false
            it.dirtyMove = false
        }

        return frames
    }

    private fun flushSynReportLocked(eventTimeMs: Long): List<DirectTouchEventFrame> {
        if (protocolAActive && (sawSynMtReportThisPacket || pendingBtnTouchUp)) {
            return flushProtocolASynReportLocked(eventTimeMs)
        }

        val frames = mutableListOf<DirectTouchEventFrame>()

        // Synthesize slot 0 pendingDown when a single-touch or BTN_TOUCH-only driver presses
        // without emitting ABS_MT_TRACKING_ID.
        if (pendingBtnTouchDown) {
            val anyMtContactChange = slots.values.any {
                it.isDown || it.pendingDown || it.pendingQuickTap || it.pendingReuseLiftFirst
            }
            if (!anyMtContactChange) {
                val targetSlot = slots.getOrPut(currentSlot) { SlotState(currentSlot) }
                if (pendingBtnTouchUp && targetSlot.hasX && targetSlot.hasY) {
                    targetSlot.pendingQuickTap = true
                    pendingBtnTouchDown = false
                    pendingBtnTouchUp = false
                } else if (targetSlot.hasX && targetSlot.hasY) {
                    targetSlot.pendingDown = true
                    pendingBtnTouchDown = false
                }
            } else {
                pendingBtnTouchDown = false
            }
        } else if (btnTouchPressed && !sawMultitouchEvents) {
            // Single-touch driver where BTN_TOUCH DOWN arrived in an earlier SYN_REPORT before X/Y
            val slot0 = slots[0]
            if (slot0 != null && !slot0.isDown && !slot0.pendingDown && slot0.hasX && slot0.hasY) {
                slot0.pendingDown = true
            }
        }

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

        // 3c. Emit real UP frames for any still-down slots on BTN_TOUCH UP (single-touch / BTN_TOUCH-only
        // drivers), or emit the hardware ALL_TOUCH_RELEASED sentinel when no tracked slots were down
        // (pre-existing motionless finger lift for DirectHoldReleaseTracker).
        if (pendingBtnTouchUp) {
            pendingBtnTouchUp = false
            pendingBtnTouchDown = false
            val remainingDown = slots.values.filter { it.isDown }
            if (remainingDown.isNotEmpty()) {
                for (slot in remainingDown) {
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
                    slot.isDown = false
                    slot.pendingUp = false
                    slot.pendingDown = false
                    slot.dirtyMove = false
                    emittedAnyUp = true
                }
            } else if (!emittedAnyUp) {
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

        // Standard Linux <linux/input-event-codes.h> numeric constants
        const val EV_SYN = 0x00
        const val EV_KEY = 0x01
        const val EV_ABS = 0x03

        const val SYN_REPORT = 0x00
        const val SYN_MT_REPORT = 0x02
        const val SYN_DROPPED = 0x03

        const val BTN_TOUCH = 0x14a

        const val ABS_X = 0x00
        const val ABS_Y = 0x01
        const val ABS_MT_SLOT = 0x2f
        const val ABS_MT_POSITION_X = 0x35
        const val ABS_MT_POSITION_Y = 0x36
        const val ABS_MT_TRACKING_ID = 0x39

        // Matches single-device (`[ 10.0] EV_ABS ...`), AOSP multi-device
        // (`[ 10.0] /dev/input/event5: EV_ABS ...`), and prefix-first multi-device lines.
        // DOWN|UP MUST precede [0-9a-fA-F]+ with a token boundary so "DOWN" is never misparsed as hex 0xD.
        private val GETEVENT_LINE_REGEX = Regex(
            """\[\s*(\d+)\.(\d+)]\s+(?:/dev/input/event\d+\s*:\s+)?(\S+)\s+(\S+)\s+(DOWN|UP|[0-9a-fA-F]+)(?:\s|$)"""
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
