package com.example.direct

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
 * Modular recording router separating:
 * 1. Direct passive capture (when Direct Mode is enabled, active, preferred, and touch device readable)
 * 2. Android 10–13 Overlay Touch Pad + Live Touch Echo (independent fallback)
 * 3. Android 14+ Accessibility Motion Capture (independent fallback)
 *
 * Guarantees that if Direct Mode disconnects mid-recording, all already captured gestures in
 * [RecordingEngine] are preserved intact and active strokes are cleanly finalized before falling back.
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
     * Pauses recording so active strokes finalize cleanly and zero captured gestures are lost.
     */
    fun handleDirectDisconnectDuringRecording(recordingEngine: RecordingEngine): Int {
        if (recordingEngine.state.value.status == RecordingStatus.RECORDING) {
            recordingEngine.pauseRecording()
        }
        return recordingEngine.state.value.strokeCount
    }

    companion object {
        const val API_LEVEL_ANDROID_14 = 34
    }
}
