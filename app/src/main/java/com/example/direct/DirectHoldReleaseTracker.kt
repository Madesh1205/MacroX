package com.example.direct

import android.view.MotionEvent
import com.example.direct.capture.ProtocolBParser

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

            // Associate pointers with either the held button or outside game area when coords are known
            for (pt in frame.pointers) {
                if (pt.pointerId == ProtocolBParser.ALL_TOUCH_RELEASED_POINTER_ID) {
                    continue
                }
                if (pt.x >= 0f && pt.y >= 0f) {
                    if (isNearButton(pt.x, pt.y)) {
                        if (trackedHoldPointerId == null) {
                            trackedHoldPointerId = pt.pointerId
                        }
                        knownPointersOutsideButton.remove(pt.pointerId)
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
                        // Orphan motionless lift (coords unknown -1,-1) -> held finger lifted
                        lifted.x < 0f || lifted.y < 0f -> {
                            trackedHoldPointerId == null || lifted.pointerId == trackedHoldPointerId
                        }
                        // Lifted inside or near held button bounds
                        isNearButton(lifted.x, lifted.y) -> true
                        // A different tracked finger outside the button (e.g. game joystick) lifted
                        // while the held button finger remained motionless on glass -> keep holding!
                        lifted.pointerId in knownPointersOutsideButton -> {
                            knownPointersOutsideButton.remove(lifted.pointerId)
                            false
                        }
                        else -> true
                    }
                }

                MotionEvent.ACTION_POINTER_UP -> {
                    val lifted = frame.pointers.getOrNull(frame.actionIndex) ?: return true
                    when {
                        lifted.pointerId == ProtocolBParser.ALL_TOUCH_RELEASED_POINTER_ID -> true
                        trackedHoldPointerId != null && lifted.pointerId == trackedHoldPointerId -> true
                        lifted.x < 0f || lifted.y < 0f -> trackedHoldPointerId == null
                        isNearButton(lifted.x, lifted.y) -> true
                        else -> {
                            knownPointersOutsideButton.remove(lifted.pointerId)
                            false
                        }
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
