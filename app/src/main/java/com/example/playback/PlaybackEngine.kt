package com.example.playback

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.util.Log
import com.example.accessibility.AccessibilityServiceBridge
import com.example.accessibility.GestureDispatchOutcome
import com.example.model.MacroData
import com.example.model.RepeatMode
import kotlinx.coroutines.CancellationException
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
        val totalBatches: Int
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
 * Executes planned gesture batches through GameMacroAccessibilityService.dispatchGesture().
 */
class PlaybackEngine(
    private val onMacroPlayed: suspend (Long) -> Unit = {}
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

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
        repeatCountOverride: Int? = null
    ) {
        stopAll()

        if (!AccessibilityServiceBridge.isConnected.value) {
            _state.value = PlaybackState.Error(
                "Accessibility Service is not active. Enable Game Macro Gesture Engine in Android Settings."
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
            RepeatMode.INFINITE -> null
        }

        val maxStrokes = runCatching { GestureDescription.getMaxStrokeCount() }
            .getOrDefault(GestureScheduler.DEFAULT_MAX_SIMULTANEOUS_STROKES)
        val maxDuration = runCatching { GestureDescription.getMaxGestureDuration() }
            .getOrDefault(GestureScheduler.DEFAULT_MAX_GESTURE_DURATION_MS)

        val planResult = GestureScheduler.planPlayback(
            macro = macro,
            speedMultiplier = speed,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            maxSimultaneousStrokes = maxStrokes,
            maxGestureDurationMs = maxDuration
        )

        val plan = when (planResult) {
            is PlaybackPlanResult.Invalid -> {
                Log.w(TAG, "Playback validation failed: ${planResult.reason}")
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
            try {
                while (isActive && sessionSequence.get() == sessionId && (totalIterations == null || iteration < totalIterations)) {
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
                                totalBatches = plan.batches.size
                            )
                        )

                        if (batch.delayBeforeBatchMs > 0L) {
                            delay(batch.delayBeforeBatchMs)
                        }
                        if (!isActive || sessionSequence.get() != sessionId) break

                        val gesture = buildGestureDescription(batch)
                        when (val outcome = AccessibilityServiceBridge.dispatchGesture(gesture)) {
                            GestureDispatchOutcome.Completed -> {
                                // Proceed to next batch
                            }
                            GestureDispatchOutcome.Cancelled -> {
                                Log.w(TAG, "Gesture cancelled during '${macro.name}'")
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
                                Log.e(TAG, "Gesture dispatch failed: ${outcome.reason}")
                                updateStateIfCurrent(sessionId, PlaybackState.Error(outcome.reason))
                                return@launch
                            }
                        }
                    }

                    // Short cool-down between loop iterations to avoid starving system input
                    if (isActive && sessionSequence.get() == sessionId && (totalIterations == null || iteration < totalIterations)) {
                        delay(LOOP_GAP_MS)
                    }
                }
                updateStateIfCurrent(sessionId, PlaybackState.Idle)
            } catch (_: CancellationException) {
                updateStateIfCurrent(sessionId, PlaybackState.Idle)
            } catch (e: Exception) {
                Log.e(TAG, "Playback error", e)
                updateStateIfCurrent(sessionId, PlaybackState.Error(e.message ?: "Unexpected playback error."))
            }
        }
    }

    fun stopAll() {
        sessionSequence.incrementAndGet()
        activeJob?.cancel()
        activeJob = null
        _state.value = PlaybackState.Idle
        Log.i(TAG, "Playback stopped (STOP ALL)")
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

    private fun buildGestureDescription(batch: DispatchBatch): GestureDescription {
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

    companion object {
        private const val TAG = "PlaybackEngine"
        private const val LOOP_GAP_MS = 120L
    }
}
