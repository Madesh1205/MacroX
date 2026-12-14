package com.example.accessibility

import android.accessibilityservice.AccessibilityServiceInfo
import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent

/**
 * Snapshot of AccessibilityServiceInfo fields relevant to Android 14+ motion capture.
 */
data class MotionCaptureServiceInfoSnapshot(
    val flags: Int,
    val capabilities: Int,
    val motionEventSources: Int
)

/**
 * Platform adapter allowing [AccessibilityMotionCaptureController] to control the real
 * [GameMacroAccessibilityService] in production and deterministic fakes in JVM unit tests.
 */
interface MotionCaptureServiceAdapter {
    val apiLevel: Int
    val isServiceConnected: Boolean
    val isTouchExplorationActive: Boolean
    fun getServiceInfoSnapshot(): MotionCaptureServiceInfoSnapshot?
    fun applyServiceInfo(flags: Int, motionEventSources: Int): Boolean
}

sealed class MotionCaptureToggleResult {
    data class Applied(
        val enabled: Boolean,
        val serviceInfoUpdated: Boolean,
        val appliedSourcesMask: Int,
        val touchExplorationWarning: Boolean = false
    ) : MotionCaptureToggleResult()

    data class Rejected(val reason: String) : MotionCaptureToggleResult()
}

sealed class MotionEventRouteDecision {
    data object ForwardToRecorder : MotionEventRouteDecision()
    data class ConsumedByToolbar(val triggerTap: Boolean) : MotionEventRouteDecision()
    data class Ignored(val reason: String) : MotionEventRouteDecision()
}

data class MotionCaptureDiagnostics(
    val apiLevel: Int,
    val isCaptureActive: Boolean,
    val appliedMotionEventSources: Int,
    val hasTouchExplorationConflict: Boolean,
    val serviceInfoApplyCount: Int,
    val eventsReceivedCount: Long,
    val eventsForwardedCount: Long,
    val eventsFilteredOutCount: Long,
    val toolbarEventsConsumedCount: Long,
    val lastEventSource: Int,
    val lastActionMasked: Int,
    val lastPointerCount: Int,
    val lastStatusNote: String
) {
    fun formatZeroEventHint(): String = when {
        hasTouchExplorationConflict ->
            "Touch Exploration (e.g. TalkBack) is ON and blocks Android 14+ Accessibility touch capture. Disable it or switch to Overlay Pad / Direct Mode."
        eventsReceivedCount == 0L ->
            "Android delivered 0 touch events to AccessibilityService ($lastStatusNote). Check Accessibility is enabled or switch to Overlay Pad / Direct Mode."
        eventsForwardedCount == 0L && eventsFilteredOutCount > 0L ->
            "Accessibility received $eventsReceivedCount event(s) (source=0x${lastEventSource.toString(16)}) but none were touchscreen touches while REC was active."
        else ->
            "No gestures captured yet — tap ● and perform taps/swipes on screen first."
    }
}

/**
 * Manages Android 14+ (API 34+) AccessibilityService touchscreen motion capture independently
 * from the Android 10-13 Overlay Touch Pad and Live Touch Echo pipelines.
 *
 * Key guarantees:
 * 1. Strictly enforces API >= 34 and live AccessibilityService connection.
 * 2. Registers [InputDevice.SOURCE_TOUCHSCREEN] via setMotionEventSources() + setServiceInfo()
 *    ONLY on actual state transitions (idempotent) so Android's AccessibilityInputFilter is never
 *    reset mid-gesture by periodic UI/timer updates.
 * 3. Guarantees MacroX never sets [AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE],
 *    which would block onMotionEvent() touchscreen delivery.
 * 4. Routes multi-pointer toolbar hit-tests cleanly without dropping game fingers or leaking
 *    stale pointer IDs across ACTION_DOWN / ACTION_POINTER_DOWN / ACTION_POINTER_UP / ACTION_CANCEL.
 * 5. Records structured diagnostics proving whether touchscreen events reach onMotionEvent().
 *
 * Platform limitation (Android 14+):
 * Per Android AccessibilityServiceInfo.setMotionEventSources() documentation, motion events
 * requested from InputDevice.SOURCE_TOUCHSCREEN are intercepted and NOT sent to the rest of the
 * system (the underlying game does not receive original touches while capture is active).
 */
class AccessibilityMotionCaptureController(
    private val adapter: MotionCaptureServiceAdapter,
    private val logger: (level: String, message: String) -> Unit = { _, _ -> }
) {
    private val lock = Any()

    @Volatile
    private var captureActive: Boolean = false

    private var appliedMotionEventSources: Int = 0
    private var serviceInfoApplyCount: Int = 0
    private var eventsReceivedCount: Long = 0L
    private var eventsForwardedCount: Long = 0L
    private var eventsFilteredOutCount: Long = 0L
    private var toolbarEventsConsumedCount: Long = 0L
    private var lastEventSource: Int = 0
    private var lastActionMasked: Int = -1
    private var lastPointerCount: Int = 0
    private var lastStatusNote: String = "Idle"

    private var activeToolbarPointerId: Int = NO_POINTER

    val isCaptureActive: Boolean
        get() = captureActive

    fun getDiagnostics(): MotionCaptureDiagnostics = synchronized(lock) {
        MotionCaptureDiagnostics(
            apiLevel = adapter.apiLevel,
            isCaptureActive = captureActive,
            appliedMotionEventSources = appliedMotionEventSources,
            hasTouchExplorationConflict = adapter.isTouchExplorationActive,
            serviceInfoApplyCount = serviceInfoApplyCount,
            eventsReceivedCount = eventsReceivedCount,
            eventsForwardedCount = eventsForwardedCount,
            eventsFilteredOutCount = eventsFilteredOutCount,
            toolbarEventsConsumedCount = toolbarEventsConsumedCount,
            lastEventSource = lastEventSource,
            lastActionMasked = lastActionMasked,
            lastPointerCount = lastPointerCount,
            lastStatusNote = lastStatusNote
        )
    }

    /**
     * Initializes service configuration on AccessibilityService.onServiceConnected():
     * ensures motionEventSources is 0 (no touch interception while idle) and verifies
     * FLAG_REQUEST_TOUCH_EXPLORATION_MODE is absent.
     */
    fun onServiceConnected(): MotionCaptureToggleResult {
        synchronized(lock) {
            activeToolbarPointerId = NO_POINTER
        }
        return setTouchscreenCaptureEnabled(false)
    }

    /**
     * Enables or disables Android 14+ SOURCE_TOUCHSCREEN motion capture idempotently.
     * Calling enable(true) repeatedly when already configured will NOT call setServiceInfo(),
     * preventing AccessibilityInputFilter pipeline resets during live gestures.
     */
    fun setTouchscreenCaptureEnabled(enabled: Boolean): MotionCaptureToggleResult = synchronized(lock) {
        if (adapter.apiLevel < API_LEVEL_ANDROID_14) {
            captureActive = false
            appliedMotionEventSources = 0
            activeToolbarPointerId = NO_POINTER
            val reason = "Android 14 (API 34+) required for Accessibility Motion Capture; current API=${adapter.apiLevel}."
            lastStatusNote = reason
            return@synchronized MotionCaptureToggleResult.Rejected(reason)
        }

        if (!adapter.isServiceConnected) {
            captureActive = false
            appliedMotionEventSources = 0
            activeToolbarPointerId = NO_POINTER
            val reason = "AccessibilityService is not connected."
            lastStatusNote = reason
            logger("W", "setTouchscreenCaptureEnabled($enabled) rejected: $reason")
            return@synchronized MotionCaptureToggleResult.Rejected(reason)
        }

        val currentInfo = adapter.getServiceInfoSnapshot()
        if (currentInfo == null) {
            captureActive = false
            appliedMotionEventSources = 0
            activeToolbarPointerId = NO_POINTER
            val reason = "AccessibilityService.serviceInfo returned null."
            lastStatusNote = reason
            logger("E", "setTouchscreenCaptureEnabled($enabled) failed: $reason")
            return@synchronized MotionCaptureToggleResult.Rejected(reason)
        }

        val targetSources = if (enabled) InputDevice.SOURCE_TOUCHSCREEN else 0
        // Never allow MacroX itself to enable FLAG_REQUEST_TOUCH_EXPLORATION_MODE
        val sanitizedFlags = currentInfo.flags and
            AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE.inv()

        val touchExplorationActive = adapter.isTouchExplorationActive
        if (!enabled) {
            activeToolbarPointerId = NO_POINTER
        }

        // Strict idempotency: skip setServiceInfo() if Android already has the exact desired config
        if (currentInfo.motionEventSources == targetSources && currentInfo.flags == sanitizedFlags) {
            captureActive = enabled
            appliedMotionEventSources = targetSources
            lastStatusNote = if (enabled) {
                "SOURCE_TOUCHSCREEN already active (no redundant setServiceInfo)."
            } else {
                "Motion capture already idle (sources=0)."
            }
            return@synchronized MotionCaptureToggleResult.Applied(
                enabled = enabled,
                serviceInfoUpdated = false,
                appliedSourcesMask = targetSources,
                touchExplorationWarning = enabled && touchExplorationActive
            )
        }

        val applied = adapter.applyServiceInfo(
            flags = sanitizedFlags,
            motionEventSources = targetSources
        )
        if (!applied) {
            captureActive = false
            val reason = "setServiceInfo() threw or failed while applying motionEventSources=0x${targetSources.toString(16)}."
            lastStatusNote = reason
            logger("E", reason)
            return@synchronized MotionCaptureToggleResult.Rejected(reason)
        }

        serviceInfoApplyCount++

        // Verify read-back from serviceInfo when available
        val verifiedSnapshot = adapter.getServiceInfoSnapshot()
        val verifiedSources = verifiedSnapshot?.motionEventSources ?: targetSources
        val verifiedTouchscreen = (verifiedSources and InputDevice.SOURCE_TOUCHSCREEN) == InputDevice.SOURCE_TOUCHSCREEN
        if (enabled && !verifiedTouchscreen) {
            captureActive = false
            appliedMotionEventSources = verifiedSources
            val reason =
                "setServiceInfo() did not retain SOURCE_TOUCHSCREEN (readback=0x${verifiedSources.toString(16)})."
            lastStatusNote = reason
            logger("E", reason)
            return@synchronized MotionCaptureToggleResult.Rejected(reason)
        }

        captureActive = enabled
        appliedMotionEventSources = verifiedSources
        lastStatusNote = if (enabled) {
            if (touchExplorationActive) {
                "SOURCE_TOUCHSCREEN registered (apply #$serviceInfoApplyCount) — WARNING: system Touch Exploration is active and may block touchscreen onMotionEvent delivery."
            } else {
                "SOURCE_TOUCHSCREEN registered (apply #$serviceInfoApplyCount, flags=0x${sanitizedFlags.toString(16)})."
            }
        } else {
            "Motion capture disabled (sources=0, apply #$serviceInfoApplyCount)."
        }
        logger(if (enabled && touchExplorationActive) "W" else "I", lastStatusNote)

        MotionCaptureToggleResult.Applied(
            enabled = enabled,
            serviceInfoUpdated = true,
            appliedSourcesMask = verifiedSources,
            touchExplorationWarning = enabled && touchExplorationActive
        )
    }

    /**
     * Evaluates an incoming AccessibilityService.onMotionEvent() packet and determines whether
     * it should be forwarded to RecordingEngine, routed to the floating dock toolbar, or ignored.
     *
     * Handles ALL MotionEvent actions (ACTION_DOWN, ACTION_POINTER_DOWN, ACTION_MOVE,
     * ACTION_POINTER_UP, ACTION_UP, ACTION_CANCEL) while preserving pointer IDs and counts.
     */
    fun routeMotionEvent(
        source: Int,
        actionMasked: Int,
        actionIndex: Int,
        pointerCount: Int,
        actionPointerId: Int,
        primaryPointerId: Int,
        rawX: Float,
        rawY: Float,
        isRecordingActive: Boolean,
        isInToolbarBounds: (Float, Float) -> Boolean
    ): MotionEventRouteDecision = synchronized(lock) {
        eventsReceivedCount++
        lastEventSource = source
        lastActionMasked = actionMasked
        lastPointerCount = pointerCount

        if (adapter.apiLevel < API_LEVEL_ANDROID_14) {
            eventsFilteredOutCount++
            return@synchronized MotionEventRouteDecision.Ignored("api_below_34")
        }

        if (!captureActive) {
            eventsFilteredOutCount++
            return@synchronized MotionEventRouteDecision.Ignored("capture_inactive")
        }

        if (!isTouchscreenSource(source)) {
            eventsFilteredOutCount++
            return@synchronized MotionEventRouteDecision.Ignored("non_touchscreen_source_0x${source.toString(16)}")
        }

        if (pointerCount <= 0 || actionIndex !in 0 until pointerCount) {
            eventsFilteredOutCount++
            return@synchronized MotionEventRouteDecision.Ignored("invalid_pointer_index")
        }

        when (actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Always clear any stale toolbar pointer from a previous interrupted stream
                activeToolbarPointerId = NO_POINTER
                if (isInToolbarBounds(rawX, rawY)) {
                    activeToolbarPointerId = actionPointerId
                    toolbarEventsConsumedCount++
                    return@synchronized MotionEventRouteDecision.ConsumedByToolbar(triggerTap = false)
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // Only route a secondary pointer to toolbar if it hits the dock while no toolbar pointer is active
                if (activeToolbarPointerId == NO_POINTER && isInToolbarBounds(rawX, rawY)) {
                    activeToolbarPointerId = actionPointerId
                    toolbarEventsConsumedCount++
                    return@synchronized MotionEventRouteDecision.ConsumedByToolbar(triggerTap = false)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                // Only swallow ACTION_MOVE if the sole active pointer belongs to the toolbar;
                // never discard multi-touch game pointers because of actionIndex == 0.
                if (activeToolbarPointerId != NO_POINTER &&
                    pointerCount == 1 &&
                    primaryPointerId == activeToolbarPointerId
                ) {
                    toolbarEventsConsumedCount++
                    return@synchronized MotionEventRouteDecision.ConsumedByToolbar(triggerTap = false)
                }
            }

            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_POINTER_UP -> {
                if (activeToolbarPointerId != NO_POINTER && actionPointerId == activeToolbarPointerId) {
                    activeToolbarPointerId = NO_POINTER
                    toolbarEventsConsumedCount++
                    return@synchronized MotionEventRouteDecision.ConsumedByToolbar(triggerTap = true)
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                val wasToolbarOnly = activeToolbarPointerId != NO_POINTER &&
                    pointerCount == 1 &&
                    primaryPointerId == activeToolbarPointerId
                activeToolbarPointerId = NO_POINTER
                if (wasToolbarOnly) {
                    toolbarEventsConsumedCount++
                    return@synchronized MotionEventRouteDecision.ConsumedByToolbar(triggerTap = false)
                }
            }

            else -> {
                eventsFilteredOutCount++
                return@synchronized MotionEventRouteDecision.Ignored("non_touch_action_${actionName(actionMasked)}")
            }
        }

        if (!isRecordingActive) {
            eventsFilteredOutCount++
            return@synchronized MotionEventRouteDecision.Ignored("recorder_not_recording")
        }

        eventsForwardedCount++
        MotionEventRouteDecision.ForwardToRecorder
    }

    fun resetOnDisconnect() {
        synchronized(lock) {
            captureActive = false
            appliedMotionEventSources = 0
            activeToolbarPointerId = NO_POINTER
            lastStatusNote = "Service disconnected; motion capture reset."
        }
    }

    companion object {
        const val API_LEVEL_ANDROID_14 = Build.VERSION_CODES.UPSIDE_DOWN_CAKE // 34
        private const val NO_POINTER = -1

        /**
         * Mirrors Android's MotionEvent.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) in pure JVM.
         */
        fun isTouchscreenSource(source: Int): Boolean {
            return (source and InputDevice.SOURCE_TOUCHSCREEN) == InputDevice.SOURCE_TOUCHSCREEN
        }

        fun actionName(actionMasked: Int): String = when (actionMasked) {
            MotionEvent.ACTION_DOWN -> "ACTION_DOWN"
            MotionEvent.ACTION_UP -> "ACTION_UP"
            MotionEvent.ACTION_MOVE -> "ACTION_MOVE"
            MotionEvent.ACTION_CANCEL -> "ACTION_CANCEL"
            MotionEvent.ACTION_POINTER_DOWN -> "ACTION_POINTER_DOWN"
            MotionEvent.ACTION_POINTER_UP -> "ACTION_POINTER_UP"
            else -> "ACTION_$actionMasked"
        }
    }
}
