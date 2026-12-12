package com.example.recording

import android.util.Log
import com.example.accessibility.GestureDispatchOutcome
import com.example.model.GestureStroke
import com.example.model.MacroData
import com.example.model.RepeatMode
import com.example.playback.GestureBatchDispatcher
import com.example.playback.GestureScheduler
import com.example.playback.PlaybackPlanResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Confirmation returned by the overlay layer when suspending touch capture before echo dispatch.
 * LiveTouchEchoCoordinator will ONLY call dispatchGesture() when [Confirmed] is returned.
 */
sealed class OverlaySuspendResult {
    data object Confirmed : OverlaySuspendResult()
    data class Failed(val reason: String) : OverlaySuspendResult()
}

sealed class LiveEchoOutcome {
    data object Echoed : LiveEchoOutcome()
    data object SkippedDisabled : LiveEchoOutcome()
    data object SkippedEmpty : LiveEchoOutcome()
    data object SkippedDisconnected : LiveEchoOutcome()
    data object SkippedAlreadyEchoing : LiveEchoOutcome()
    data class OverlayUpdateFailed(val gestureId: String, val reason: String) : LiveEchoOutcome()
    data class RejectedBySystem(val gestureId: String, val reason: String) : LiveEchoOutcome()
    data class Cancelled(val gestureId: String, val reason: String) : LiveEchoOutcome()
    data class TimedOut(val gestureId: String, val reason: String) : LiveEchoOutcome()
    data class DispatchFailed(val gestureId: String, val reason: String) : LiveEchoOutcome()
}

data class EchoDiagnosticRecord(
    val gestureId: String,
    val strokeCount: Int,
    val outcome: LiveEchoOutcome,
    val failureReason: String? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Coordinates Live Touch Echo during interactive recording so the user can open game menus
 * and interact with underlying apps while MacroX records gestures.
 *
 * Delivery guarantees:
 * 1. Only operates on completed gesture clusters that are ALREADY stored in RecordingEngine.
 * 2. Verifies Accessibility connection AND gesture-dispatch capability before every echo & batch.
 * 3. Dispatches ONLY after [suspendCapture] confirms FLAG_NOT_TOUCHABLE + WindowManager commit.
 * 4. Keeps the overlay non-touchable until GestureResultCallback completes or a safe batch timeout
 *    expires; never prematurely restores touchability mid-gesture.
 * 5. Always restores capture touchability and recording clock in a NonCancellable finally block,
 *    including on overlay failure, rejection, cancellation, timeout, exception, or coroutine cancel.
 * 6. Prevents overlapping echoes atomically via [echoingFlag] and supports serialized FIFO
 *    execution via [echoClusterSerialized] for rapid consecutive gestures.
 * 7. Records the exact gestureId and failure reason on every non-success outcome; never silently
 *    reports a failed or timed-out echo as successful.
 */
class LiveTouchEchoCoordinator(
    private val dispatcher: GestureBatchDispatcher,
    private val suspendCapture: suspend () -> OverlaySuspendResult,
    private val restoreCapture: suspend () -> Unit,
    private val onSuspendClock: () -> Unit = {},
    private val onResumeClock: () -> Unit = {},
    private val callbackTimeoutBufferMs: Long = DEFAULT_CALLBACK_TIMEOUT_BUFFER_MS,
    private val onDiagnostic: (EchoDiagnosticRecord) -> Unit = {}
) {
    private val echoingFlag = AtomicBoolean(false)
    private val gestureSequence = AtomicLong(0L)
    private val serialMutex = Mutex()
    private val diagnosticsLock = Any()
    private val diagnosticsHistory = ArrayDeque<EchoDiagnosticRecord>(MAX_DIAGNOSTIC_HISTORY)

    val isEchoing: Boolean
        get() = echoingFlag.get()

    val lastDiagnostic: EchoDiagnosticRecord?
        get() = synchronized(diagnosticsLock) { diagnosticsHistory.lastOrNull() }

    fun getRecentDiagnostics(): List<EchoDiagnosticRecord> =
        synchronized(diagnosticsLock) { diagnosticsHistory.toList() }

    /**
     * Serializes rapid consecutive echo requests in strict FIFO order so a second gesture waits
     * until the first gesture's callback completes and overlay state is cleanly settled, instead
     * of cancelling or overlapping the in-flight echo.
     */
    suspend fun echoClusterSerialized(
        strokes: List<GestureStroke>,
        screenWidth: Int,
        screenHeight: Int,
        echoEnabled: Boolean
    ): LiveEchoOutcome = serialMutex.withLock {
        echoCompletedCluster(
            strokes = strokes,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            echoEnabled = echoEnabled
        )
    }

    suspend fun echoCompletedCluster(
        strokes: List<GestureStroke>,
        screenWidth: Int,
        screenHeight: Int,
        echoEnabled: Boolean
    ): LiveEchoOutcome {
        val seq = gestureSequence.incrementAndGet()
        val firstStrokeTag = strokes.firstOrNull()?.id?.take(8) ?: "none"
        val gestureId = "echo-$seq-$firstStrokeTag"

        if (!echoEnabled) {
            return recordOutcome(gestureId, strokes.size, LiveEchoOutcome.SkippedDisabled, null)
        }
        if (strokes.isEmpty()) {
            return recordOutcome(gestureId, 0, LiveEchoOutcome.SkippedEmpty, null)
        }
        if (!dispatcher.isConnected() || !dispatcher.canDispatchGestures()) {
            val reason = "AccessibilityService disconnected or lacks CAPABILITY_CAN_PERFORM_GESTURES."
            safeLogWarn("[$gestureId] Echo skipped: $reason")
            return recordOutcome(gestureId, strokes.size, LiveEchoOutcome.SkippedDisconnected, reason)
        }
        if (!echoingFlag.compareAndSet(false, true)) {
            val reason = "Previous Live Touch Echo is still in progress; overlapping echo rejected."
            safeLogWarn("[$gestureId] $reason")
            return recordOutcome(gestureId, strokes.size, LiveEchoOutcome.SkippedAlreadyEchoing, reason)
        }

        // Preserve original recorded strokes untouched; build a local normalized cluster copy.
        val minStart = strokes.minOf { it.startTimeMs }
        val safeWidth = screenWidth.coerceAtLeast(240)
        val safeHeight = screenHeight.coerceAtLeast(240)

        var clampedAnyPoint = false
        val normalizedCluster = strokes
            .sortedBy { it.startTimeMs }
            .map { stroke ->
                val verifiedPoints = stroke.points.map { pt ->
                    val cx = pt.x.coerceIn(1f, (safeWidth - 1).toFloat())
                    val cy = pt.y.coerceIn(1f, (safeHeight - 1).toFloat())
                    if (cx != pt.x || cy != pt.y) {
                        clampedAnyPoint = true
                    }
                    pt.copy(x = cx, y = cy)
                }
                stroke.copy(
                    startTimeMs = (stroke.startTimeMs - minStart).coerceAtLeast(0L),
                    points = verifiedPoints
                )
            }

        if (clampedAnyPoint) {
            safeLogWarn(
                "[$gestureId] Clamped out-of-bounds echo point(s) to display bounds ${safeWidth}x${safeHeight}."
            )
        }

        val echoMacro = MacroData(
            id = 0L,
            name = "LiveEchoCluster",
            strokes = normalizedCluster,
            recordedWidth = safeWidth,
            recordedHeight = safeHeight,
            defaultSpeed = 1.0f,
            repeatMode = RepeatMode.ONCE,
            repeatCount = 1
        )

        val planResult = GestureScheduler.planPlayback(
            macro = echoMacro,
            speedMultiplier = 1.0f,
            targetWidth = safeWidth,
            targetHeight = safeHeight,
            maxSimultaneousStrokes = dispatcher.maxStrokeCount(),
            maxGestureDurationMs = dispatcher.maxGestureDurationMs(),
            turboZeroGap = false
        )

        val plan = when (planResult) {
            is PlaybackPlanResult.Invalid -> {
                echoingFlag.set(false)
                safeLogWarn("[$gestureId] Echo plan invalid: ${planResult.reason}")
                return recordOutcome(
                    gestureId,
                    strokes.size,
                    LiveEchoOutcome.DispatchFailed(gestureId, planResult.reason),
                    planResult.reason
                )
            }
            is PlaybackPlanResult.Valid -> planResult.plan
        }

        var outcome: LiveEchoOutcome = LiveEchoOutcome.Echoed
        var failureReason: String? = null
        var clockSuspended = false
        var captureSuspensionAttempted = false

        try {
            onSuspendClock()
            clockSuspended = true
            captureSuspensionAttempted = true

            val suspendResult = try {
                suspendCapture()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                OverlaySuspendResult.Failed(e.message ?: "Overlay suspend threw exception.")
            }

            if (suspendResult is OverlaySuspendResult.Failed) {
                failureReason = suspendResult.reason
                outcome = LiveEchoOutcome.OverlayUpdateFailed(gestureId, suspendResult.reason)
                safeLogError("[$gestureId] Echo aborted before dispatch — overlay update failed: ${suspendResult.reason}")
            } else {
                val firstPt = normalizedCluster.firstOrNull()?.points?.firstOrNull()
                safeLogDebug(
                    "[$gestureId] Overlay confirmed non-touchable; dispatching ${plan.batches.size} batch(es), " +
                        "strokes=${normalizedCluster.size}, firstXY=(${firstPt?.x?.toInt()},${firstPt?.y?.toInt()}), " +
                        "bounds=${safeWidth}x${safeHeight}"
                )
                for ((batchIndex, batch) in plan.batches.withIndex()) {
                    if (!dispatcher.isConnected() || !dispatcher.canDispatchGestures()) {
                        failureReason = "AccessibilityService disconnected before batch #$batchIndex."
                        outcome = LiveEchoOutcome.SkippedDisconnected
                        safeLogWarn("[$gestureId] $failureReason")
                        break
                    }
                    if (batch.delayBeforeBatchMs > 0L) {
                        delay(batch.delayBeforeBatchMs)
                    }

                    val batchTimeoutMs = (batch.batchDurationMs + callbackTimeoutBufferMs)
                        .coerceAtLeast(MIN_BATCH_TIMEOUT_MS)
                    val dispatchResult = withTimeoutOrNull(batchTimeoutMs) {
                        dispatcher.dispatchBatch(batch, gestureId)
                    }

                    if (dispatchResult == null) {
                        failureReason =
                            "Timed out after ${batchTimeoutMs}ms awaiting GestureResultCallback for batch #$batchIndex."
                        outcome = LiveEchoOutcome.TimedOut(gestureId, failureReason)
                        safeLogError("[$gestureId] $failureReason")
                        break
                    }

                    when (dispatchResult) {
                        GestureDispatchOutcome.Completed -> {
                            // Batch delivered and acknowledged by Android GestureResultCallback.onCompleted()
                        }
                        GestureDispatchOutcome.Cancelled -> {
                            failureReason = "GestureResultCallback.onCancelled() invoked on batch #$batchIndex."
                            outcome = LiveEchoOutcome.Cancelled(gestureId, failureReason)
                            safeLogWarn("[$gestureId] $failureReason")
                            break
                        }
                        is GestureDispatchOutcome.Failed -> {
                            failureReason = dispatchResult.reason
                            outcome = if (dispatchResult.rejectedBySystem) {
                                safeLogWarn("[$gestureId] dispatchGesture() rejected by system: ${dispatchResult.reason}")
                                LiveEchoOutcome.RejectedBySystem(gestureId, dispatchResult.reason)
                            } else {
                                safeLogError("[$gestureId] Echo dispatch failed: ${dispatchResult.reason}")
                                LiveEchoOutcome.DispatchFailed(gestureId, dispatchResult.reason)
                            }
                            break
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            failureReason = "Echo coroutine cancelled before completion."
            outcome = LiveEchoOutcome.Cancelled(gestureId, failureReason)
            safeLogWarn("[$gestureId] $failureReason")
            throw e
        } catch (e: Exception) {
            failureReason = e.message ?: "Live Touch Echo dispatch threw unexpected exception."
            outcome = LiveEchoOutcome.DispatchFailed(gestureId, failureReason)
            safeLogError("[$gestureId] $failureReason", e)
        } finally {
            // Always restore overlay touchability & recording clock in every exit path.
            withContext(NonCancellable) {
                if (captureSuspensionAttempted) {
                    runCatching { restoreCapture() }
                        .onFailure { safeLogError("[$gestureId] restoreCapture failed", it) }
                }
                if (clockSuspended) {
                    runCatching { onResumeClock() }
                        .onFailure { safeLogError("[$gestureId] onResumeClock failed", it) }
                }
                echoingFlag.set(false)
                recordOutcome(gestureId, strokes.size, outcome, failureReason)
            }
        }

        return outcome
    }

    private fun recordOutcome(
        gestureId: String,
        strokeCount: Int,
        outcome: LiveEchoOutcome,
        failureReason: String?
    ): LiveEchoOutcome {
        val record = EchoDiagnosticRecord(
            gestureId = gestureId,
            strokeCount = strokeCount,
            outcome = outcome,
            failureReason = failureReason
        )
        synchronized(diagnosticsLock) {
            if (diagnosticsHistory.size >= MAX_DIAGNOSTIC_HISTORY) {
                diagnosticsHistory.removeFirst()
            }
            diagnosticsHistory.addLast(record)
        }
        runCatching { onDiagnostic(record) }
        return outcome
    }

    private fun safeLogDebug(msg: String) {
        runCatching { Log.d(TAG, msg) }
    }

    private fun safeLogWarn(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }

    private fun safeLogError(msg: String, tr: Throwable? = null) {
        runCatching {
            if (tr != null) Log.e(TAG, msg, tr) else Log.e(TAG, msg)
        }
    }

    companion object {
        private const val TAG = "LiveTouchEcho"
        const val DEFAULT_CALLBACK_TIMEOUT_BUFFER_MS = 1_500L
        const val MIN_BATCH_TIMEOUT_MS = 200L
        private const val MAX_DIAGNOSTIC_HISTORY = 32

        /**
         * Reconciles WindowManager / Display bounds against active display rotation so Android 12
         * background Services never clamp landscape game coordinates to stale portrait dimensions.
         */
        fun resolveDisplayBounds(
            rawWidthPx: Int,
            rawHeightPx: Int,
            isLandscape: Boolean,
            overlayRightPx: Int = 0,
            overlayBottomPx: Int = 0
        ): Pair<Int, Int> {
            val baseW = rawWidthPx.coerceAtLeast(240)
            val baseH = rawHeightPx.coerceAtLeast(240)
            val orientedW: Int
            val orientedH: Int
            if (isLandscape && baseW < baseH) {
                orientedW = baseH
                orientedH = baseW
            } else if (!isLandscape && baseW > baseH) {
                orientedW = baseH
                orientedH = baseW
            } else {
                orientedW = baseW
                orientedH = baseH
            }
            return maxOf(orientedW, overlayRightPx) to maxOf(orientedH, overlayBottomPx)
        }
    }
}
