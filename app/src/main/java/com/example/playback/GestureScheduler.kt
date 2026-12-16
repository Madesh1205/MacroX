package com.example.playback

import com.example.model.GestureStroke
import com.example.model.MacroData
import com.example.model.TouchPoint
import kotlin.math.roundToLong

data class ScaledStroke(
    val strokeId: String,
    val fingerId: Int,
    val relativeStartTimeMs: Long,
    val durationMs: Long,
    val points: List<TouchPoint>
)

data class DispatchBatch(
    val delayBeforeBatchMs: Long,
    val batchDurationMs: Long,
    val strokes: List<ScaledStroke>
)

data class PlaybackPlan(
    val batches: List<DispatchBatch>,
    val totalPlannedDurationMs: Long,
    val turboZeroGapApplied: Boolean = false,
    val warnings: List<String> = emptyList()
)

sealed class PlaybackPlanResult {
    data class Valid(val plan: PlaybackPlan) : PlaybackPlanResult()
    data class Invalid(val reason: String) : PlaybackPlanResult()
}

/**
 * Pure Kotlin gesture scheduler and validator.
 * Converts recorded MacroData into speed-adjusted, screen-scaled, Android-compliant
 * GestureDescription dispatch batches while enforcing stroke count, gesture duration,
 * and same-finger non-overlap constraints.
 *
 * In Standard mode, only genuinely overlapping multi-touch strokes share a batch.
 * In Turbo Zero-Gap mode, rapid sequential strokes are also safely combined into a single
 * GestureDescription when Android's stroke-count, duration, and same-finger constraints permit,
 * with automatic fallback to separate sequential batches whenever a constraint would be exceeded.
 */
object GestureScheduler {

    const val MIN_SPEED = 0.25f
    const val MAX_SPEED = 20.0f
    const val MIN_STROKE_DURATION_MS = 10L
    const val TURBO_MIN_STROKE_DURATION_MS = 4L
    const val SAME_FINGER_SAFE_GAP_MS = 1L
    const val TURBO_BATCH_WINDOW_MS = 350L
    const val TURBO_MAX_BATCH_SPAN_MS = 1_500L
    const val DEFAULT_MAX_SIMULTANEOUS_STROKES = 10
    const val DEFAULT_MAX_GESTURE_DURATION_MS = 60_000L

    val SPEED_PRESETS = listOf(1.0f, 2.0f, 5.0f, 10.0f, 20.0f)

    fun scalePoint(
        point: TouchPoint,
        recordedWidth: Int,
        recordedHeight: Int,
        targetWidth: Int,
        targetHeight: Int
    ): TouchPoint {
        val safeRecW = recordedWidth.coerceAtLeast(1).toFloat()
        val safeRecH = recordedHeight.coerceAtLeast(1).toFloat()
        val safeTargetW = targetWidth.coerceAtLeast(2).toFloat()
        val safeTargetH = targetHeight.coerceAtLeast(2).toFloat()

        val safeX = if (point.x.isFinite()) point.x else 1f
        val safeY = if (point.y.isFinite()) point.y else 1f
        val scaledX = ((safeX / safeRecW) * safeTargetW).coerceIn(1f, safeTargetW - 1f)
        val scaledY = ((safeY / safeRecH) * safeTargetH).coerceIn(1f, safeTargetH - 1f)
        return point.copy(x = scaledX, y = scaledY)
    }

    fun planPlayback(
        macro: MacroData,
        speedMultiplier: Float = macro.defaultSpeed,
        targetWidth: Int = macro.recordedWidth,
        targetHeight: Int = macro.recordedHeight,
        maxSimultaneousStrokes: Int = DEFAULT_MAX_SIMULTANEOUS_STROKES,
        maxGestureDurationMs: Long = DEFAULT_MAX_GESTURE_DURATION_MS,
        turboZeroGap: Boolean = false,
        maxBatchStrokes: Int = maxSimultaneousStrokes
    ): PlaybackPlanResult {
        if (macro.strokes.isEmpty()) {
            return PlaybackPlanResult.Invalid("Macro '${macro.name}' contains no gestures to replay.")
        }

        val safeMaxStrokes = maxSimultaneousStrokes.coerceAtLeast(1)
        val safeMaxBatchStrokes = maxBatchStrokes.coerceAtLeast(safeMaxStrokes)
        val safeMaxDuration = maxGestureDurationMs.coerceAtLeast(1L)
        val clampedSpeed = speedMultiplier.coerceIn(MIN_SPEED, MAX_SPEED)
        val minDurationFloor = if (turboZeroGap) TURBO_MIN_STROKE_DURATION_MS else MIN_STROKE_DURATION_MS
        val warnings = mutableListOf<String>()

        // 1. Validate & scale every stroke while preserving finger identity and preventing
        //    rounding-induced same-finger overlaps between distinct sequential strokes.
        val adjustedStrokes = mutableListOf<AdjustedStroke>()
        val sorted = macro.strokes.sortedWith(
            compareBy<GestureStroke> { it.startTimeMs }.thenBy { it.fingerId }
        )

        val lastRawEndByFinger = HashMap<Int, Long>()
        val lastScaledEndByFinger = HashMap<Int, Long>()

        for ((index, stroke) in sorted.withIndex()) {
            if (stroke.points.isEmpty()) {
                return PlaybackPlanResult.Invalid("Gesture #${index + 1} has no touch coordinates.")
            }
            if (stroke.startTimeMs < 0L) {
                return PlaybackPlanResult.Invalid("Gesture #${index + 1} has an invalid negative delay.")
            }

            var scaledStart = (stroke.startTimeMs / clampedSpeed).roundToLong().coerceAtLeast(0L)
            val scaledDuration = (stroke.durationMs / clampedSpeed).roundToLong()
                .coerceAtLeast(minDurationFloor)

            if (scaledDuration > safeMaxDuration) {
                return PlaybackPlanResult.Invalid(
                    "Gesture #${index + 1} duration (${scaledDuration}ms) exceeds Android's maximum single gesture duration (${safeMaxDuration}ms)."
                )
            }

            // If this stroke was sequential (or touching) after an earlier stroke on the same finger,
            // guarantee a >= 1ms separation after scaling so Android never rejects or merges them.
            val prevRawEnd = lastRawEndByFinger[stroke.fingerId]
            val prevScaledEnd = lastScaledEndByFinger[stroke.fingerId]
            if (prevRawEnd != null && prevScaledEnd != null && stroke.startTimeMs >= prevRawEnd) {
                val minSafeStart = prevScaledEnd + SAME_FINGER_SAFE_GAP_MS
                if (scaledStart < minSafeStart) {
                    scaledStart = minSafeStart
                }
            }

            lastRawEndByFinger[stroke.fingerId] = maxOf(prevRawEnd ?: 0L, stroke.endTimeMs)
            lastScaledEndByFinger[stroke.fingerId] = maxOf(prevScaledEnd ?: 0L, scaledStart + scaledDuration)

            val scaledPoints = stroke.points.map { pt ->
                scalePoint(
                    point = pt,
                    recordedWidth = macro.recordedWidth,
                    recordedHeight = macro.recordedHeight,
                    targetWidth = targetWidth,
                    targetHeight = targetHeight
                )
            }

            adjustedStrokes.add(
                AdjustedStroke(
                    strokeId = stroke.id,
                    fingerId = stroke.fingerId,
                    absoluteStartMs = scaledStart,
                    durationMs = scaledDuration,
                    points = scaledPoints
                )
            )
        }

        // Re-sort in case a same-finger safe nudge slightly reordered adjacent strokes
        adjustedStrokes.sortWith(compareBy<AdjustedStroke> { it.absoluteStartMs }.thenBy { it.fingerId })

        // 2. Partition strokes into Android-compliant DispatchBatches.
        val batches = mutableListOf<DispatchBatch>()
        val turboSpanCap = minOf(safeMaxDuration, TURBO_MAX_BATCH_SPAN_MS)
        var cursor = 0
        var previousBatchEndMs = 0L

        while (cursor < adjustedStrokes.size) {
            val cluster = mutableListOf<AdjustedStroke>()
            val clusterLastEndByFinger = HashMap<Int, Long>()

            val first = adjustedStrokes[cursor]
            cluster.add(first)
            clusterLastEndByFinger[first.fingerId] = first.absoluteEndMs
            val clusterStartMs = first.absoluteStartMs
            var clusterEndMs = first.absoluteEndMs
            cursor++

            while (cursor < adjustedStrokes.size) {
                val next = adjustedStrokes[cursor]
                val overlapsCurrentCluster = next.absoluteStartMs < clusterEndMs

                if (overlapsCurrentCluster) {
                    // Genuinely overlapping multi-touch MUST remain in the same GestureDescription.
                    // Check whether same finger is still active inside this cluster; if so, nudge past it.
                    val existingSameFingerEnd = clusterLastEndByFinger[next.fingerId]
                    val candidateStroke = if (existingSameFingerEnd != null && next.absoluteStartMs < existingSameFingerEnd + SAME_FINGER_SAFE_GAP_MS) {
                        next.copy(absoluteStartMs = existingSameFingerEnd + SAME_FINGER_SAFE_GAP_MS)
                    } else {
                        next
                    }

                    val candidateEnd = maxOf(clusterEndMs, candidateStroke.absoluteEndMs)
                    val candidateSpan = candidateEnd - clusterStartMs
                    if (candidateSpan > safeMaxDuration) {
                        return PlaybackPlanResult.Invalid(
                            "Overlapping gesture chain (${candidateSpan}ms) exceeds Android's ${safeMaxDuration}ms GestureDescription limit."
                        )
                    }

                    cluster.add(candidateStroke)
                    clusterLastEndByFinger[candidateStroke.fingerId] = maxOf(
                        clusterLastEndByFinger[candidateStroke.fingerId] ?: 0L,
                        candidateStroke.absoluteEndMs
                    )
                    clusterEndMs = candidateEnd
                    cursor++
                } else if (turboZeroGap) {
                    // Turbo Zero-Gap sequential batching: only merge if ALL Android & safety constraints hold.
                    val gapSinceClusterEnd = next.absoluteStartMs - clusterEndMs
                    if (cluster.size >= safeMaxBatchStrokes || gapSinceClusterEnd > TURBO_BATCH_WINDOW_MS) {
                        break
                    }

                    val existingSameFingerEnd = clusterLastEndByFinger[next.fingerId]
                    val safeStart = if (existingSameFingerEnd != null) {
                        maxOf(next.absoluteStartMs, existingSameFingerEnd + SAME_FINGER_SAFE_GAP_MS)
                    } else {
                        next.absoluteStartMs
                    }
                    val candidateStroke = if (safeStart != next.absoluteStartMs) {
                        next.copy(absoluteStartMs = safeStart)
                    } else {
                        next
                    }
                    val candidateEnd = maxOf(clusterEndMs, candidateStroke.absoluteEndMs)
                    val candidateSpan = candidateEnd - clusterStartMs

                    if (candidateSpan > turboSpanCap) {
                        // Fall back cleanly to a separate sequential batch
                        break
                    }

                    cluster.add(candidateStroke)
                    clusterLastEndByFinger[candidateStroke.fingerId] = maxOf(
                        clusterLastEndByFinger[candidateStroke.fingerId] ?: 0L,
                        candidateStroke.absoluteEndMs
                    )
                    clusterEndMs = candidateEnd
                    cursor++
                } else {
                    break
                }
            }

            // Validate simultaneous pointer concurrency and per-batch stroke count limits
            val peakConcurrency = computeMaxSimultaneousPointers(cluster)
            if (peakConcurrency > safeMaxStrokes) {
                return PlaybackPlanResult.Invalid(
                    "Macro uses $peakConcurrency simultaneous touches, exceeding this device's Android limit of $safeMaxStrokes strokes."
                )
            }
            if (cluster.size > safeMaxBatchStrokes) {
                return PlaybackPlanResult.Invalid(
                    "Overlapping gesture cluster contains ${cluster.size} strokes, exceeding this channel's batch limit ($safeMaxBatchStrokes). Add a short gap between sequential gestures in the Editor."
                )
            }

            val delayBefore = (clusterStartMs - previousBatchEndMs).coerceAtLeast(0L)
            val batchDuration = (clusterEndMs - clusterStartMs).coerceAtLeast(minDurationFloor)
            val scaledCluster = cluster.map { item ->
                ScaledStroke(
                    strokeId = item.strokeId,
                    fingerId = item.fingerId,
                    relativeStartTimeMs = (item.absoluteStartMs - clusterStartMs).coerceAtLeast(0L),
                    durationMs = item.durationMs,
                    points = item.points
                )
            }

            batches.add(
                DispatchBatch(
                    delayBeforeBatchMs = delayBefore,
                    batchDurationMs = batchDuration,
                    strokes = scaledCluster
                )
            )
            previousBatchEndMs = clusterEndMs
        }

        if (targetWidth != macro.recordedWidth || targetHeight != macro.recordedHeight) {
            warnings.add(
                "Scaled coordinates from ${macro.recordedWidth}x${macro.recordedHeight} to ${targetWidth}x${targetHeight}."
            )
        }

        return PlaybackPlanResult.Valid(
            PlaybackPlan(
                batches = batches,
                totalPlannedDurationMs = previousBatchEndMs,
                turboZeroGapApplied = turboZeroGap,
                warnings = warnings
            )
        )
    }

    fun computeMaxSimultaneousPointers(strokes: List<AdjustedStroke>): Int {
        if (strokes.isEmpty()) return 0
        val events = mutableListOf<Pair<Long, Int>>()
        for (s in strokes) {
            events.add(s.absoluteStartMs to +1)
            events.add(s.absoluteEndMs to -1)
        }
        events.sortWith(compareBy<Pair<Long, Int>> { it.first }.thenBy { it.second })
        var current = 0
        var max = 0
        for ((_, delta) in events) {
            current += delta
            if (current > max) max = current
        }
        return max
    }

    data class AdjustedStroke(
        val strokeId: String,
        val fingerId: Int,
        val absoluteStartMs: Long,
        val durationMs: Long,
        val points: List<TouchPoint>
    ) {
        val absoluteEndMs: Long get() = absoluteStartMs + durationMs
    }
}
