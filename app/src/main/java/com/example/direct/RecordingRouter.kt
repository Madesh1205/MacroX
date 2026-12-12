package com.example.direct

import android.view.MotionEvent
import com.example.model.RecordingMode
import com.example.recording.RecordingEngine
import com.example.recording.RecordingStatus

enum class ActiveRecordingPipeline {
    DIRECT_PASSIVE,
    OVERLAY_TOUCH_PAD,
    ACCESSIBILITY_MOTION
}

data class RecordingRouteDecision(
    val pipeline: ActiveRecordingPipeline,
    val reason: String
)

/**
 * Pure-Kotlin rectangular bounds abstraction so [DirectDockTouchFilter] can be unit-tested
 * cleanly on the JVM without Android `android.graphics.Rect` stubs.
 */
data class DockScreenBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    fun contains(x: Float, y: Float): Boolean {
        val ix = x.toInt()
        val iy = y.toInt()
        return ix in left until right && iy in top until bottom
    }
}

/**
 * Tracks dock-originated pointer IDs during Direct Passive capture so touches on MacroX's
 * floating dock (single-touch, drag, OR multi-touch ACTION_POINTER_DOWN while another finger
 * plays the game) are cleanly excluded without dropping or corrupting game touches (M2).
 */
class DirectDockTouchFilter {
    private val suppressedPointerIds = HashSet<Int>()

    fun reset() {
        suppressedPointerIds.clear()
    }

    /**
     * Filters [frame] against the current floating dock screen bounds.
     * Returns `null` if the entire frame belonged exclusively to dock interaction, or a
     * sanitized [DirectTouchEventFrame] containing only game pointers with corrected action/index.
     */
    fun filter(frame: DirectTouchEventFrame, dockBounds: DockScreenBounds?): DirectTouchEventFrame? {
        if (frame.pointers.isEmpty()) return null
        val safeIdx = frame.actionIndex.coerceIn(0, frame.pointers.lastIndex)
        val actionPointer = frame.pointers[safeIdx]

        return when (frame.actionMasked) {
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (dockBounds != null && dockBounds.contains(actionPointer.x, actionPointer.y)) {
                    suppressedPointerIds.add(actionPointer.pointerId)
                    return null
                }
                val gamePointers = frame.pointers.filterNot { it.pointerId in suppressedPointerIds }
                if (gamePointers.isEmpty()) return null
                val newIdx = gamePointers.indexOfFirst { it.pointerId == actionPointer.pointerId }.coerceAtLeast(0)
                val newAction = if (gamePointers.size == 1) {
                    MotionEvent.ACTION_DOWN
                } else {
                    MotionEvent.ACTION_POINTER_DOWN
                }
                frame.copy(actionMasked = newAction, actionIndex = newIdx, pointers = gamePointers)
            }

            MotionEvent.ACTION_MOVE -> {
                val gamePointers = frame.pointers.filterNot { it.pointerId in suppressedPointerIds }
                if (gamePointers.isEmpty()) return null
                frame.copy(actionMasked = MotionEvent.ACTION_MOVE, actionIndex = 0, pointers = gamePointers)
            }

            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_POINTER_UP -> {
                val wasSuppressed = suppressedPointerIds.remove(actionPointer.pointerId)
                if (wasSuppressed) return null
                val gamePointers = frame.pointers.filterNot { it.pointerId in suppressedPointerIds }
                if (gamePointers.isEmpty()) return null
                val newIdx = gamePointers.indexOfFirst { it.pointerId == actionPointer.pointerId }.coerceAtLeast(0)
                val newAction = if (gamePointers.size <= 1) {
                    MotionEvent.ACTION_UP
                } else {
                    MotionEvent.ACTION_POINTER_UP
                }
                frame.copy(actionMasked = newAction, actionIndex = newIdx, pointers = gamePointers)
            }

            MotionEvent.ACTION_CANCEL -> {
                val gamePointers = frame.pointers.filterNot { it.pointerId in suppressedPointerIds }
                suppressedPointerIds.clear()
                if (gamePointers.isEmpty()) return null
                frame.copy(actionMasked = MotionEvent.ACTION_CANCEL, actionIndex = 0, pointers = gamePointers)
            }

            else -> frame
        }
    }
}

/**
 * Callback interface shared between [FloatingOverlayService] and pure-JVM fallback tests (C2)
 * so Android 10–13 Live Touch Echo restoration and Android 14+ Toolbar Intercept restoration
 * are deterministically verified for both initial setup and mid-recording Direct fallback.
 */
interface RecordingFallbackHooks {
    fun configureDirectPassive()
    fun configureOverlayPadWithEcho()
    fun configureAccessibilityMotionWithToolbarIntercept()
}

/**
 * Modular recording router separating:
 * 1. Direct passive capture (when Direct Mode is enabled, active, preferred, and touch device readable)
 * 2. Android 10–13 Overlay Touch Pad + Live Touch Echo (independent fallback)
 * 3. Android 14+ Accessibility Motion Capture (independent fallback)
 *
 * Guarantees that if Direct Mode disconnects mid-recording, all already captured gestures in
 * [RecordingEngine] are preserved intact and the appropriate fallback hooks (Live Touch Echo on
 * Android 10–13 or Toolbar Interception on Android 14+) are explicitly configured (C2).
 */
class RecordingRouter(
    private val directEngine: DirectEngine,
    private val directModeFeatureEnabled: Boolean = true
) {
    fun resolvePipeline(
        preferredMode: RecordingMode,
        preferDirectMode: Boolean,
        apiLevel: Int,
        accessibilityConnected: Boolean
    ): RecordingRouteDecision {
        val status = directEngine.status.value
        if (
            directModeFeatureEnabled &&
            preferDirectMode &&
            status.isActive &&
            status.capabilities.canCaptureRawTouch
        ) {
            return RecordingRouteDecision(
                pipeline = ActiveRecordingPipeline.DIRECT_PASSIVE,
                reason = "Direct Helper active (${status.channel.label}) with passive touchscreen access."
            )
        }

        if (
            preferredMode == RecordingMode.ACCESSIBILITY_MOTION &&
            apiLevel >= API_LEVEL_ANDROID_14 &&
            accessibilityConnected
        ) {
            return RecordingRouteDecision(
                pipeline = ActiveRecordingPipeline.ACCESSIBILITY_MOTION,
                reason = "Using Android 14+ Accessibility Motion Capture."
            )
        }

        val fallbackNote = if (preferDirectMode && status.state == DirectConnectionState.FALLBACK_DISCONNECTED) {
            "Direct Mode disconnected; automatically fell back to Overlay Touch Pad + Live Touch Echo."
        } else {
            "Using Overlay Touch Pad + Live Touch Echo."
        }
        return RecordingRouteDecision(
            pipeline = ActiveRecordingPipeline.OVERLAY_TOUCH_PAD,
            reason = fallbackNote
        )
    }

    /**
     * Shared pipeline wiring invoked both at initial recording start AND on mid-recording
     * Direct Mode fallback/failure (C2). Guarantees:
     * - Direct Passive: clears echo + toolbar intercept.
     * - Android 10–13 Overlay Pad fallback: restores Live Touch Echo & clears toolbar intercept.
     * - Android 14+ Accessibility Motion fallback: clears Live Touch Echo & restores toolbar intercept.
     */
    fun applyPipelineHooks(
        isDirectPassive: Boolean,
        fallbackMode: RecordingMode,
        hooks: RecordingFallbackHooks
    ) {
        when {
            isDirectPassive -> hooks.configureDirectPassive()
            fallbackMode == RecordingMode.ACCESSIBILITY_MOTION -> hooks.configureAccessibilityMotionWithToolbarIntercept()
            else -> hooks.configureOverlayPadWithEcho()
        }
    }

    /**
     * Forwards a passive Direct touch frame straight into [RecordingEngine] without ever invoking
     * Live Touch Echo (since physical touches already reached the game without interception).
     */
    fun forwardDirectFrame(recordingEngine: RecordingEngine, frame: DirectTouchEventFrame) {
        val samples = frame.pointers.map { pt ->
            RecordingEngine.PointerSample(
                pointerId = pt.pointerId,
                rawX = pt.x,
                rawY = pt.y
            )
        }
        recordingEngine.recordMotionFrame(
            actionMasked = frame.actionMasked,
            actionIndex = frame.actionIndex,
            pointers = samples,
            eventTimeMs = frame.eventTimeMs
        )
    }

    /**
     * Called when Direct Mode drops unexpectedly during an active recording session.
     * Pauses recording so active strokes finalize cleanly and zero captured gestures are lost,
     * and optionally restores the target fallback hooks immediately (C2).
     */
    fun handleDirectDisconnectDuringRecording(
        recordingEngine: RecordingEngine,
        fallbackMode: RecordingMode? = null,
        hooks: RecordingFallbackHooks? = null
    ): Int {
        if (recordingEngine.state.value.status == RecordingStatus.RECORDING) {
            recordingEngine.pauseRecording()
        }
        if (fallbackMode != null && hooks != null) {
            applyPipelineHooks(isDirectPassive = false, fallbackMode = fallbackMode, hooks = hooks)
        }
        return recordingEngine.state.value.strokeCount
    }

    companion object {
        const val API_LEVEL_ANDROID_14 = 34
    }
}
