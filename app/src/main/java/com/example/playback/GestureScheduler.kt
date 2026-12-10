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
    val warnings: List<String> = emptyList()
)

sealed class PlaybackPlanResult {
    data class Valid(val plan: PlaybackPlan) : PlaybackPlanResult()
    data class Invalid(val reason: String) : PlaybackPlanResult()
}

/**
 * Pure Kotlin gesture scheduler and validator.
 * Converts recorded MacroData into speed-adjusted, screen-scaled, simultaneously grouped
 * Android GestureDescription batches while enforcing Android stroke count & duration limits.
 */
object GestureScheduler {

    const val MIN_SPEED = 0.25f
    const val MAX_SPEED = 4.0f
    const val MIN_STROKE_DURATION_MS = 10L
    const val DEFAULT_MAX_SIMULTANEOUS_STROKES = 10
    const val DEFAULT_MAX_GESTURE_DURATION_MS = 60_000L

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
        maxGestureDurationMs: Long = DEFAULT_MAX_GESTURE_DURATION_MS
    ): PlaybackPlanResult {
        if (macro.strokes.isEmpty()) {
            return PlaybackPlanResult.Invalid("Macro '${macro.name}' contains no gestures to replay.")
        }

        val clampedSpeed = speedMultiplier.coerceIn(MIN_SPEED, MAX_SPEED)
        val warnings = mutableListOf<String>()

        // 1. Validate & scale every stroke
        val adjustedStrokes = mutableListOf<AdjustedStroke>()
        val sorted = macro.strokes.sortedWith(compareBy<GestureStroke> { it.startTimeMs }.thenBy { it.fingerId })

        for ((index, stroke) in sorted.withIndex()) {
            if (stroke.points.isEmpty()) {
                return PlaybackPlanResult.Invalid("Gesture #${index + 1} has no touch coordinates.")
            }
            if (stroke.startTimeMs < 0L) {
                return PlaybackPlanResult.Invalid("Gesture #${index + 1} has an invalid negative delay.")
            }

            val scaledStart = (stroke.startTimeMs / clampedSpeed).roundToLong().coerceAtLeast(0L)
            val scaledDuration = (stroke.durationMs / clampedSpeed).roundToLong()
                .coerceAtLeast(MIN_STROKE_DURATION_MS)

            if (scaledDuration > maxGestureDurationMs) {
                return PlaybackPlanResult.Invalid(
                    "Gesture #${index + 1} duration (${scaledDuration}ms) exceeds Android's maximum single gesture duration (${maxGestureDurationMs}ms)."
                )
            }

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

        // 2. Partition overlapping strokes into synchronized DispatchBatches
        val batches = mutableListOf<DispatchBatch>()
        var cursor = 0
        var previousBatchEndMs = 0L

        while (cursor < adjustedStrokes.size) {
            val cluster = mutableListOf<AdjustedStroke>()
            val first = adjustedStrokes[cursor]
            cluster.add(first)
            var clusterStartMs = first.absoluteStartMs
            var clusterEndMs = first.absoluteEndMs
            cursor++

            while (cursor < adjustedStrokes.size) {
                val next = adjustedStrokes[cursor]
                // Group into same GestureDescription if it starts before or right as the cluster ends
                if (next.absoluteStartMs < clusterEndMs) {
                    val candidateEnd = maxOf(clusterEndMs, next.absoluteEndMs)
                    val candidateSpan = candidateEnd - clusterStartMs
                    if (candidateSpan > maxGestureDurationMs) {
                        return PlaybackPlanResult.Invalid(
                            "Overlapping gesture chain (${candidateSpan}ms) exceeds Android's ${maxGestureDurationMs}ms GestureDescription limit."
                        )
                    }
                    cluster.add(next)
                    clusterEndMs = candidateEnd
                    cursor++
                } else {
                    break
                }
            }

            // Validate Android's simultaneous stroke count limit within this cluster
            if (cluster.size > maxSimultaneousStrokes) {
                val peakConcurrency = computeMaxSimultaneousPointers(cluster)
                if (peakConcurrency > maxSimultaneousStrokes) {
                    return PlaybackPlanResult.Invalid(
                        "Macro uses $peakConcurrency simultaneous touches, exceeding this device's Android limit of $maxSimultaneousStrokes strokes."
                    )
                }
                // Even if peak concurrency <= limit, GestureDescription enforces total strokes per dispatch
                return PlaybackPlanResult.Invalid(
                    "Overlapping gesture cluster contains ${cluster.size} strokes, exceeding this device's GestureDescription limit ($maxSimultaneousStrokes). Add a short gap between sequential gestures in the Editor."
                )
            }

            val delayBefore = (clusterStartMs - previousBatchEndMs).coerceAtLeast(0L)
            val batchDuration = (clusterEndMs - clusterStartMs).coerceAtLeast(MIN_STROKE_DURATION_MS)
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
