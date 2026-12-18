package com.example.direct

import android.view.MotionEvent
import com.example.direct.capture.ProtocolBParser
import kotlin.math.hypot

/**
 * Identifies a physical on-screen hold trigger monitored over the shared Direct Mode
 * `/dev/input/eventX` hardware touch stream.
 */
sealed class HoldTriggerKey {
    data class FloatingButton(val buttonId: Long) : HoldTriggerKey()
    data object DockPlay : HoldTriggerKey()
}

/**
 * Evaluates raw hardware touchscreen frames from `/dev/input/eventX` while the user is holding
 * an overlay trigger button (Floating Macro Button or Dock Play Button) in Direct Mode.
 *
 * Why this is required:
 * When Direct Mode injects synthesized `MotionEvent.ACTION_DOWN` touches into Android's
 * `InputManager`, `InputDispatcher` cancels the active touch stream on the floating overlay
 * window (`MotionEvent.ACTION_CANCEL`) even though the user's physical finger is still pressed
 * on the button. Because `/dev/input/eventX` reports ONLY real physical touchscreen hardware
 * events (never synthetic injected events), this tracker detects the exact moment the physical
 * finger holding the button lifts off the glass—allowing Hold-to-Repeat to keep repeating
 * continuously until actual release, even while a second thumb plays the game.
 */
class DirectHoldReleaseTracker(
    private val buttonBounds: DockScreenBounds?,
    private val marginPx: Float = DEFAULT_BUTTON_MARGIN_PX
) {
    private val lock = Any()
    private var trackedHoldPointerId: Int? = null
    private val knownPointersOutsideButton = HashSet<Int>()

    /**
     * Inspects a single hardware [DirectTouchEventFrame] and returns `true` when the held
     * button's physical finger has been released (or hardware stream was cancelled/dropped).
     */
    fun onHardwareFrame(frame: DirectTouchEventFrame): Boolean {
        synchronized(lock) {
            val action = frame.actionMasked
            if (action == MotionEvent.ACTION_CANCEL) {
                return true
            }

            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                frame.pointers.getOrNull(frame.actionIndex)?.let { downPt ->
                    if (downPt.pointerId != ProtocolBParser.ALL_TOUCH_RELEASED_POINTER_ID) {
                        knownPointersOutsideButton.remove(downPt.pointerId)
                    }
                }
            }

            // Associate pointers with either the held button or outside game area when coords are known.
            // An already-classified outside pointer (e.g. a game swipe) is never promoted into a held button pointer.
            for (pt in frame.pointers) {
                if (pt.pointerId == ProtocolBParser.ALL_TOUCH_RELEASED_POINTER_ID) {
                    continue
                }
                if (pt.x >= 0f && pt.y >= 0f) {
                    if (pt.pointerId in knownPointersOutsideButton) {
                        continue
                    }
                    if (isNearButton(pt.x, pt.y)) {
                        if (trackedHoldPointerId == null) {
                            trackedHoldPointerId = pt.pointerId
                        }
                    } else if (pt.pointerId != trackedHoldPointerId) {
                        knownPointersOutsideButton.add(pt.pointerId)
                    }
                }
            }

            return when (action) {
                MotionEvent.ACTION_UP -> {
                    val lifted = frame.pointers.getOrNull(frame.actionIndex) ?: return true
                    when {
                        // Hardware BTN_TOUCH UP sentinel -> zero physical fingers remain on screen
                        lifted.pointerId == ProtocolBParser.ALL_TOUCH_RELEASED_POINTER_ID -> true
                        // Explicitly tracked button finger lifted
                        trackedHoldPointerId != null && lifted.pointerId == trackedHoldPointerId -> true
                        // A different tracked finger outside the button (e.g. game joystick) lifted
                        // while the held button finger remained motionless on glass -> keep holding!
                        lifted.pointerId in knownPointersOutsideButton -> {
                            knownPointersOutsideButton.remove(lifted.pointerId)
                            false
                        }
                        // Orphan motionless lift (coords unknown -1,-1) -> held finger lifted
                        lifted.x < 0f || lifted.y < 0f -> {
                            trackedHoldPointerId == null || lifted.pointerId == trackedHoldPointerId
                        }
                        // Lifted inside or near held button bounds
                        isNearButton(lifted.x, lifted.y) -> true
                        else -> true
                    }
                }

                MotionEvent.ACTION_POINTER_UP -> {
                    val lifted = frame.pointers.getOrNull(frame.actionIndex) ?: return true
                    when {
                        lifted.pointerId == ProtocolBParser.ALL_TOUCH_RELEASED_POINTER_ID -> true
                        trackedHoldPointerId != null && lifted.pointerId == trackedHoldPointerId -> true
                        lifted.pointerId in knownPointersOutsideButton -> {
                            knownPointersOutsideButton.remove(lifted.pointerId)
                            false
                        }
                        lifted.x < 0f || lifted.y < 0f -> trackedHoldPointerId == null
                        isNearButton(lifted.x, lifted.y) -> true
                        else -> false
                    }
                }

                else -> false
            }
        }
    }

    private fun isNearButton(x: Float, y: Float): Boolean {
        val b = buttonBounds ?: return true
        return x >= (b.left - marginPx) &&
            x <= (b.right + marginPx) &&
            y >= (b.top - marginPx) &&
            y <= (b.bottom + marginPx)
    }

    companion object {
        const val DEFAULT_BUTTON_MARGIN_PX = 96f
    }
}

/**
 * Multi-trigger hardware release tracker sharing a single `/dev/input/eventX` capture stream
 * across any number of concurrent Hold-to-Repeat buttons (plus optional Dock Play hold and
 * outside physical game touches).
 *
 * Unlike single-owner tracking, pressing a second Hold button never overwrites or cancels the
 * first button's hardware tracking, and releasing one physical finger returns ONLY the matching
 * [HoldTriggerKey].
 */
class DirectMultiHoldReleaseTracker(
    private val defaultMarginPx: Float = DirectHoldReleaseTracker.DEFAULT_BUTTON_MARGIN_PX
) {
    private data class RegisteredTrigger(
        val key: HoldTriggerKey,
        val bounds: DockScreenBounds?,
        val marginPx: Float
    )

    private val lock = Any()
    private val triggers = LinkedHashMap<HoldTriggerKey, RegisteredTrigger>()
    private val boundPointerByTrigger = LinkedHashMap<HoldTriggerKey, Int>()
    private val activePointers = LinkedHashMap<Int, DirectPointerPoint>()
    private val knownOutsidePointerIds = HashSet<Int>()

    fun registerTrigger(
        key: HoldTriggerKey,
        bounds: DockScreenBounds?,
        marginPx: Float = defaultMarginPx
    ) {
        synchronized(lock) {
            val trigger = RegisteredTrigger(key = key, bounds = bounds, marginPx = marginPx)
            triggers[key] = trigger

            // If capture was already streaming when ACTION_DOWN arrived on the physical glass,
            // bind immediately to the newest matching unbound physical pointer in activePointers.
            val existingPointer = boundPointerByTrigger[key]
            if (existingPointer != null && !activePointers.containsKey(existingPointer)) {
                boundPointerByTrigger.remove(key)
            }
            if (!boundPointerByTrigger.containsKey(key)) {
                val alreadyBoundIds = boundPointerByTrigger.values.toSet()
                val match = activePointers.values
                    .reversed()
                    .filter { pt ->
                        pt.pointerId !in alreadyBoundIds &&
                            pt.x >= 0f && pt.y >= 0f &&
                            isNearBounds(pt.x, pt.y, bounds, marginPx)
                    }
                    .minByOrNull { pt -> distanceSquaredToBoundsCenter(pt.x, pt.y, bounds) }
                if (match != null) {
                    boundPointerByTrigger[key] = match.pointerId
                    knownOutsidePointerIds.remove(match.pointerId)
                }
            }
        }
    }

    fun unregisterTrigger(key: HoldTriggerKey) {
        synchronized(lock) {
            triggers.remove(key)
            boundPointerByTrigger.remove(key)
        }
    }

    fun hasTrigger(key: HoldTriggerKey): Boolean = synchronized(lock) {
        triggers.containsKey(key)
    }

    fun clear() {
        synchronized(lock) {
            triggers.clear()
            boundPointerByTrigger.clear()
            activePointers.clear()
            knownOutsidePointerIds.clear()
        }
    }

    /**
     * Evaluates one hardware [DirectTouchEventFrame] and returns only the [HoldTriggerKey]s
     * whose physical finger lifted (or all registered triggers on hardware `ACTION_CANCEL` /
     * `BTN_TOUCH UP`).
     */
    fun onHardwareFrame(frame: DirectTouchEventFrame): List<HoldTriggerKey> {
        synchronized(lock) {
            val action = frame.actionMasked
            if (action == MotionEvent.ACTION_CANCEL) {
                val allReleased = triggers.keys.toList()
                triggers.clear()
                boundPointerByTrigger.clear()
                activePointers.clear()
                knownOutsidePointerIds.clear()
                return allReleased
            }

            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                frame.pointers.getOrNull(frame.actionIndex)?.let { downPt ->
                    if (downPt.pointerId != ProtocolBParser.ALL_TOUCH_RELEASED_POINTER_ID) {
                        knownOutsidePointerIds.remove(downPt.pointerId)
                    }
                }
            }

            // Refresh currently-down pointers (for DOWN / POINTER_DOWN / MOVE; UP pointers are removed after check)
            val isLiftAction = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP
            val liftedPtr = if (isLiftAction) frame.pointers.getOrNull(frame.actionIndex) else null
            for ((idx, pt) in frame.pointers.withIndex()) {
                if (pt.pointerId == ProtocolBParser.ALL_TOUCH_RELEASED_POINTER_ID) continue
                if (isLiftAction && idx == frame.actionIndex) continue
                activePointers[pt.pointerId] = pt
            }

            // Bind any unbound triggers to matching unbound physical pointers
            val boundIds = HashSet(boundPointerByTrigger.values)
            for (pt in frame.pointers) {
                if (pt.pointerId == ProtocolBParser.ALL_TOUCH_RELEASED_POINTER_ID) continue
                if (pt.x < 0f || pt.y < 0f) continue
                if (pt.pointerId in boundIds || pt.pointerId in knownOutsidePointerIds) continue

                val matchingTrigger = triggers.values
                    .filter { trig ->
                        trig.key !in boundPointerByTrigger &&
                            isNearBounds(pt.x, pt.y, trig.bounds, trig.marginPx)
                    }
                    .minWithOrNull(
                        compareBy<RegisteredTrigger>(
                            { if (it.bounds == null) 1 else 0 },
                            { distanceSquaredToBoundsCenter(pt.x, pt.y, it.bounds) }
                        )
                    )
                if (matchingTrigger != null) {
                    boundPointerByTrigger[matchingTrigger.key] = pt.pointerId
                    boundIds.add(pt.pointerId)
                } else {
                    knownOutsidePointerIds.add(pt.pointerId)
                }
            }

            if (!isLiftAction) {
                return emptyList()
            }

            if (liftedPtr == null || liftedPtr.pointerId == ProtocolBParser.ALL_TOUCH_RELEASED_POINTER_ID) {
                val allReleased = triggers.keys.toList()
                triggers.clear()
                boundPointerByTrigger.clear()
                activePointers.clear()
                knownOutsidePointerIds.clear()
                return allReleased
            }

            activePointers.remove(liftedPtr.pointerId)
            val wasOutside = knownOutsidePointerIds.remove(liftedPtr.pointerId)

            val boundOwner = boundPointerByTrigger.entries
                .firstOrNull { it.value == liftedPtr.pointerId }
                ?.key
            if (boundOwner != null) {
                triggers.remove(boundOwner)
                boundPointerByTrigger.remove(boundOwner)
                return listOf(boundOwner)
            }

            if (wasOutside) {
                return emptyList()
            }

            if (liftedPtr.x < 0f || liftedPtr.y < 0f) {
                // Pre-existing motionless finger lifted before capture saw its DOWN coords ->
                // release ONLY unbound triggers (leaving triggers bound to other live pointer IDs running).
                val unboundKeys = triggers.keys.filter { it !in boundPointerByTrigger }
                for (k in unboundKeys) {
                    triggers.remove(k)
                }
                return unboundKeys
            }

            val nearMatch = triggers.values
                .filter { trig -> isNearBounds(liftedPtr.x, liftedPtr.y, trig.bounds, trig.marginPx) }
                .minWithOrNull(
                    compareBy<RegisteredTrigger>(
                        { if (it.bounds == null) 1 else 0 },
                        { distanceSquaredToBoundsCenter(liftedPtr.x, liftedPtr.y, it.bounds) }
                    )
                )
            if (nearMatch != null) {
                triggers.remove(nearMatch.key)
                boundPointerByTrigger.remove(nearMatch.key)
                return listOf(nearMatch.key)
            }

            // If ACTION_UP arrived for a single remaining unknown pointer and nothing was marked outside,
            // release unbound triggers defensively so nothing can get stuck.
            if (action == MotionEvent.ACTION_UP) {
                val unboundKeys = triggers.keys.filter { it !in boundPointerByTrigger }
                for (k in unboundKeys) {
                    triggers.remove(k)
                }
                return unboundKeys
            }

            return emptyList()
        }
    }

    private fun isNearBounds(
        x: Float,
        y: Float,
        bounds: DockScreenBounds?,
        marginPx: Float
    ): Boolean {
        val b = bounds ?: return true
        return x >= (b.left - marginPx) &&
            x <= (b.right + marginPx) &&
            y >= (b.top - marginPx) &&
            y <= (b.bottom + marginPx)
    }

    private fun distanceSquaredToBoundsCenter(
        x: Float,
        y: Float,
        bounds: DockScreenBounds?
    ): Double {
        if (bounds == null) return Double.MAX_VALUE / 2.0
        val cx = (bounds.left + bounds.right) / 2.0
        val cy = (bounds.top + bounds.bottom) / 2.0
        val d = hypot(x - cx, y - cy)
        return d * d
    }
}
