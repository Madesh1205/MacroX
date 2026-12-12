package com.example.playback

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.util.Log
import com.example.accessibility.AccessibilityServiceBridge
import com.example.accessibility.GestureDispatchOutcome
import com.example.model.MacroData
import com.example.model.RepeatMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.hypot

sealed class PlaybackState {
    data object Idle : PlaybackState()
    data class Playing(
        val macroId: Long,
        val macroName: String,
        val currentIteration: Int,
        val totalIterations: Int?, // null for INFINITE
        val speedMultiplier: Float,
        val currentBatchIndex: Int,
        val totalBatches: Int,
        val turboZeroGap: Boolean = false
    ) : PlaybackState()

    data class Interrupted(
        val macroName: String,
        val reason: String
    ) : PlaybackState()

    data class Error(
        val message: String
    ) : PlaybackState()
}

/**
 * Abstraction over Android AccessibilityService gesture dispatch so PlaybackEngine can execute
 * against the real AccessibilityServiceBridge in production and deterministic fakes in JVM tests.
 */
interface GestureBatchDispatcher {
    fun isConnected(): Boolean
    fun canDispatchGestures(): Boolean = isConnected()
    fun maxStrokeCount(): Int
    fun maxGestureDurationMs(): Long
    suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome
    suspend fun dispatchBatch(batch: DispatchBatch, gestureId: String): GestureDispatchOutcome =
        dispatchBatch(batch)
    fun onCancelRequested() {}
}

object AccessibilityGestureBatchDispatcher : GestureBatchDispatcher {
    override fun isConnected(): Boolean = AccessibilityServiceBridge.isConnected.value

    override fun canDispatchGestures(): Boolean = AccessibilityServiceBridge.canDispatchGestures()

    override fun maxStrokeCount(): Int = runCatching {
        GestureDescription.getMaxStrokeCount()
    }.getOrDefault(GestureScheduler.DEFAULT_MAX_SIMULTANEOUS_STROKES)

    override fun maxGestureDurationMs(): Long = runCatching {
        GestureDescription.getMaxGestureDuration()
    }.getOrDefault(GestureScheduler.DEFAULT_MAX_GESTURE_DURATION_MS)

    override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome {
        return dispatchBatch(batch, gestureId = "")
    }

    override suspend fun dispatchBatch(batch: DispatchBatch, gestureId: String): GestureDispatchOutcome {
        val gesture = buildGestureDescription(batch)
        return AccessibilityServiceBridge.dispatchGesture(gesture, gestureId)
    }

    internal fun buildGestureDescription(batch: DispatchBatch): GestureDescription {
        val builder = GestureDescription.Builder()
        for (stroke in batch.strokes) {
            val path = Path()
            val first = stroke.points.first()
            path.moveTo(first.x, first.y)

            var hasMovement = false
            if (stroke.points.size > 1) {
                for (i in 1 until stroke.points.size) {
                    val pt = stroke.points[i]
                    if (hypot((pt.x - first.x).toDouble(), (pt.y - first.y).toDouble()) >= 0.5) {
                        hasMovement = true
                    }
                    path.lineTo(pt.x, pt.y)
                }
            }
            if (!hasMovement) {
                // Tiny sub-pixel offset ensures reliable Path length across OEM Android builds
                path.lineTo(first.x + 0.5f, first.y + 0.5f)
            }

            val strokeDesc = GestureDescription.StrokeDescription(
                path,
                stroke.relativeStartTimeMs.coerceAtLeast(0L),
                stroke.durationMs.coerceAtLeast(1L)
            )
            builder.addStroke(strokeDesc)
        }
        return builder.build()
    }
}

/**
 * Executes planned gesture batches sequentially through GameMacroAccessibilityService.dispatchGesture().
 *
 * Cancellation & Android Platform Limitation Note:
 * Android's AccessibilityService.dispatchGesture() does not expose a mid-flight abort API.
 * Calling stopAll() (from STOP ALL, Volume Down, dock close, or service destruction) immediately
 * cancels all pending delays, subsequent batches, and loop iterations. A single batch already
 * handed to Android's input pipeline may finish before Android releases touch control.
 */
class PlaybackEngine(
    private val onMacroPlayed: suspend (Long) -> Unit = {},
    private val dispatcher: GestureBatchDispatcher = AccessibilityGestureBatchDispatcher,
    coroutineDispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    private val scope = CoroutineScope(SupervisorJob() + coroutineDispatcher)

    private val _state = MutableStateFlow<PlaybackState>(PlaybackState.Idle)
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    private val sessionSequence = AtomicLong(0L)

    fun isPlayingMacro(macroId: Long): Boolean {
        val current = _state.value
        return current is PlaybackState.Playing && current.macroId == macroId
    }

    fun playMacro(
        macro: MacroData,
        targetWidth: Int,
        targetHeight: Int,
        speedOverride: Float? = null,
        repeatModeOverride: RepeatMode? = null,
        repeatCountOverride: Int? = null,
        turboZeroGap: Boolean = false,
        fromScreenTouchHold: Boolean = false
    ) {
        stopAll()

        if (!dispatcher.isConnected()) {
            _state.value = PlaybackState.Error(
                "Accessibility Service is not active. Enable MacroX Gesture Engine in Android Settings."
            )
            return
        }

        val speed = (speedOverride ?: macro.defaultSpeed).coerceIn(
            GestureScheduler.MIN_SPEED,
            GestureScheduler.MAX_SPEED
        )
        val repeatMode = repeatModeOverride ?: macro.repeatMode
        val totalIterations: Int? = when (repeatMode) {
            RepeatMode.ONCE -> 1
            RepeatMode.COUNT -> (repeatCountOverride ?: macro.repeatCount).coerceAtLeast(1)
            RepeatMode.INFINITE, RepeatMode.HOLD_TO_REPEAT -> null
        }

        val maxStrokes = dispatcher.maxStrokeCount()
        val maxDuration = dispatcher.maxGestureDurationMs()

        val planResult = GestureScheduler.planPlayback(
            macro = macro,
            speedMultiplier = speed,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            maxSimultaneousStrokes = maxStrokes,
            maxGestureDurationMs = maxDuration,
            turboZeroGap = turboZeroGap
        )

        val plan = when (planResult) {
            is PlaybackPlanResult.Invalid -> {
                safeLogWarn("Playback validation failed: ${planResult.reason}")
                _state.value = PlaybackState.Error(planResult.reason)
                return
            }
            is PlaybackPlanResult.Valid -> planResult.plan
        }

        val sessionId = sessionSequence.incrementAndGet()
        activeJob = scope.launch {
            if (macro.id > 0L) {
                runCatching { onMacroPlayed(macro.id) }
            }

            var iteration = 0
            var consecutiveScreenHoldCancels = 0
            try {
                while (
                    isActive &&
                    sessionSequence.get() == sessionId &&
                    (totalIterations == null || iteration < totalIterations)
                ) {
                    if (!dispatcher.isConnected()) {
                        updateStateIfCurrent(
                            sessionId,
                            PlaybackState.Error("Accessibility Service disconnected.")
                        )
                        return@launch
                    }

                    iteration++
                    for ((batchIdx, batch) in plan.batches.withIndex()) {
                        if (!isActive || sessionSequence.get() != sessionId) break

                        updateStateIfCurrent(
                            sessionId,
                            PlaybackState.Playing(
                                macroId = macro.id,
                                macroName = macro.name,
                                currentIteration = iteration,
                                totalIterations = totalIterations,
                                speedMultiplier = speed,
                                currentBatchIndex = batchIdx + 1,
                                totalBatches = plan.batches.size,
                                turboZeroGap = turboZeroGap
                            )
                        )

                        if (batch.delayBeforeBatchMs > 0L) {
                            delay(batch.delayBeforeBatchMs)
                        }
                        if (!isActive || sessionSequence.get() != sessionId) break

                        if (!dispatcher.isConnected()) {
                            updateStateIfCurrent(
                                sessionId,
                                PlaybackState.Error("Accessibility Service disconnected.")
                            )
                            return@launch
                        }

                        // Strictly await each dispatch completion before sending the next batch
                        // so Android never cancels an in-flight gesture due to overlapping dispatches.
                        when (val outcome = dispatcher.dispatchBatch(batch)) {
                            GestureDispatchOutcome.Completed -> {
                                consecutiveScreenHoldCancels = 0
                            }
                            GestureDispatchOutcome.Cancelled -> {
                                if (repeatMode == RepeatMode.HOLD_TO_REPEAT && fromScreenTouchHold) {
                                    consecutiveScreenHoldCancels++
                                    if (consecutiveScreenHoldCancels == 1 && isActive && sessionSequence.get() == sessionId) {
                                        // Allow one brief retry in case cancellation was a transient finger settle
                                        delay(25L)
                                        continue
                                    }
                                    safeLogWarn("Screen hold gesture collision on '${macro.name}'")
                                    updateStateIfCurrent(
                                        sessionId,
                                        PlaybackState.Interrupted(
                                            macroName = macro.name,
                                            reason = "Your device blocks screen touch + macro together — hold Volume Up for uninterrupted Hold-to-Repeat."
                                        )
                                    )
                                    return@launch
                                }
                                if (repeatMode == RepeatMode.HOLD_TO_REPEAT &&
                                    !fromScreenTouchHold &&
                                    isActive &&
                                    sessionSequence.get() == sessionId
                                ) {
                                    // Hardware Volume Up Hold: continue repeating until the key is released
                                    // even if a transient screen touch cancelled one Accessibility batch.
                                    delay(40L)
                                    break
                                }
                                safeLogWarn("Gesture cancelled during '${macro.name}'")
                                updateStateIfCurrent(
                                    sessionId,
                                    PlaybackState.Interrupted(
                                        macroName = macro.name,
                                        reason = "Gesture was interrupted by screen touch or system event."
                                    )
                                )
                                return@launch
                            }
                            is GestureDispatchOutcome.Failed -> {
                                safeLogError("Gesture dispatch failed: ${outcome.reason}", null)
                                updateStateIfCurrent(sessionId, PlaybackState.Error(outcome.reason))
                                return@launch
                            }
                        }

                        if (!isActive || sessionSequence.get() != sessionId) break
                    }

                    if (
                        isActive &&
                        sessionSequence.get() == sessionId &&
                        (totalIterations == null || iteration < totalIterations)
                    ) {
                        if (turboZeroGap) {
                            // Zero inter-loop cooldown in Turbo mode while still cooperating with cancellation
                            yield()
                        } else {
                            delay(STANDARD_LOOP_GAP_MS)
                        }
                    }
                }
                updateStateIfCurrent(sessionId, PlaybackState.Idle)
            } catch (_: CancellationException) {
                updateStateIfCurrent(sessionId, PlaybackState.Idle)
            } catch (e: Exception) {
                safeLogError("Playback error", e)
                updateStateIfCurrent(
                    sessionId,
                    PlaybackState.Error(e.message ?: "Unexpected playback error.")
                )
            }
        }
    }

    fun stopAll() {
        sessionSequence.incrementAndGet()
        activeJob?.cancel()
        activeJob = null
        dispatcher.onCancelRequested()
        _state.value = PlaybackState.Idle
        safeLogInfo("Playback stopped (STOP ALL)")
    }

    fun clearMessageState() {
        if (_state.value is PlaybackState.Error || _state.value is PlaybackState.Interrupted) {
            _state.value = PlaybackState.Idle
        }
    }

    private fun updateStateIfCurrent(sessionId: Long, newState: PlaybackState) {
        if (sessionSequence.get() == sessionId) {
            _state.value = newState
        }
    }

    private fun safeLogInfo(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    private fun safeLogWarn(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }

    private fun safeLogError(msg: String, t: Throwable?) {
        runCatching { Log.e(TAG, msg, t) }
    }

    companion object {
        private const val TAG = "PlaybackEngine"
        const val STANDARD_LOOP_GAP_MS = 120L
        const val TURBO_LOOP_GAP_MS = 0L
    }
}
