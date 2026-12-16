package com.example.playback

import com.example.direct.protocol.DirectIpcProtocol
import com.example.model.TouchPoint
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Shared gesture-point and IPC frame-size budget coordinator (HIGH-05).
 *
 * Keeps [com.example.recording.RecordingEngine], [com.example.direct.DirectEngineClient], and
 * [DirectIpcProtocol] aligned on the same point and byte limits so long drags and dense
 * multi-touch strokes never exceed `MAX_STROKE_POINTS` (512) or `MAX_FRAME_BYTES` (64 KB) when
 * sent to Direct Mode.
 */
object GesturePointBudget {

    const val MAX_POINTS_PER_STROKE: Int = DirectIpcProtocol.MAX_STROKE_POINTS
    const val MAX_LIVE_STROKE_BUFFER_POINTS: Int = MAX_POINTS_PER_STROKE * 2
    const val SAFE_IPC_FRAME_BYTES: Int = 60_000

    private data class SegmentCandidate(
        val startIdx: Int,
        val endIdx: Int,
        val bestIdx: Int,
        val score: Double
    ) : Comparable<SegmentCandidate> {
        override fun compareTo(other: SegmentCandidate): Int {
            val scoreCmp = other.score.compareTo(this.score)
            if (scoreCmp != 0) return scoreCmp
            val spanCmp = (other.endIdx - other.startIdx).compareTo(this.endIdx - this.startIdx)
            if (spanCmp != 0) return spanCmp
            return this.bestIdx.compareTo(other.bestIdx)
        }
    }

    /**
     * Deterministically simplifies [points] to at most [maxPoints] points while:
     * 1. Leaving strokes with `<= maxPoints` completely untouched.
     * 2. Always preserving the exact start point (index 0) and end point (last index).
     * 3. Retaining highest-curvature corners/inflections first (Ramer–Douglas–Peucker priority
     *    subdivision) and falling back to well-spaced temporal samples on straight segments.
     * 4. Preserving strictly non-decreasing `relativeTimeMs` ordering.
     */
    fun simplifyStrokePoints(
        points: List<TouchPoint>,
        maxPoints: Int = MAX_POINTS_PER_STROKE
    ): List<TouchPoint> {
        val target = maxPoints.coerceAtLeast(2)
        if (points.size <= target) return points

        val lastIndex = points.lastIndex
        if (target == 2) {
            return listOf(points.first(), points.last())
        }

        val selected = BooleanArray(points.size)
        selected[0] = true
        selected[lastIndex] = true
        var selectedCount = 2

        val heap = PriorityQueue<SegmentCandidate>()
        bestSplitForSegment(points, 0, lastIndex)?.let { heap.add(it) }

        while (selectedCount < target && heap.isNotEmpty()) {
            val candidate = heap.poll() ?: break
            if (!selected[candidate.bestIdx]) {
                selected[candidate.bestIdx] = true
                selectedCount++
                bestSplitForSegment(points, candidate.startIdx, candidate.bestIdx)?.let { heap.add(it) }
                bestSplitForSegment(points, candidate.bestIdx, candidate.endIdx)?.let { heap.add(it) }
            }
        }

        val result = ArrayList<TouchPoint>(selectedCount)
        var prevTime = 0L
        for (i in points.indices) {
            if (selected[i]) {
                val pt = points[i]
                val safeTime = maxOf(prevTime, pt.relativeTimeMs.coerceAtLeast(0L))
                result.add(if (safeTime == pt.relativeTimeMs) pt else pt.copy(relativeTimeMs = safeTime))
                prevTime = safeTime
            }
        }
        return result
    }

    /**
     * Ensures every stroke in [batch] obeys [maxPointsPerStroke] AND the encoded UTF-8
     * `INJECT_GESTURE` IPC frame fits safely inside [maxFrameBytes] (under Direct Mode's 64 KB cap).
     */
    fun fitBatchToIpcBudget(
        batch: DispatchBatch,
        token: String,
        gestureId: String,
        maxPointsPerStroke: Int = MAX_POINTS_PER_STROKE,
        maxFrameBytes: Int = SAFE_IPC_FRAME_BYTES
    ): DispatchBatch {
        if (batch.strokes.isEmpty()) return batch

        val effectiveMaxBytes = maxFrameBytes.coerceIn(1_024, DirectIpcProtocol.MAX_FRAME_BYTES - 512)
        var perStrokeCap = maxPointsPerStroke.coerceIn(2, MAX_POINTS_PER_STROKE)
        var candidate = simplifyBatchStrokes(batch, perStrokeCap)

        var encodedBytes = DirectIpcProtocol.encodeInjectRequest(
            token = token,
            batch = candidate,
            gestureId = gestureId
        ).toByteArray(Charsets.UTF_8).size

        var iterations = 0
        while (encodedBytes > effectiveMaxBytes && perStrokeCap > 2 && iterations < 12) {
            val ratio = (effectiveMaxBytes.toDouble() * 0.88) / encodedBytes.toDouble()
            val maxCurrentPoints = candidate.strokes.maxOfOrNull { it.points.size } ?: perStrokeCap
            val nextCap = (maxCurrentPoints * ratio).toInt().coerceIn(2, perStrokeCap - 1)
            perStrokeCap = nextCap
            candidate = simplifyBatchStrokes(candidate, perStrokeCap)
            encodedBytes = DirectIpcProtocol.encodeInjectRequest(
                token = token,
                batch = candidate,
                gestureId = gestureId
            ).toByteArray(Charsets.UTF_8).size
            iterations++
        }

        return candidate
    }

    private fun simplifyBatchStrokes(batch: DispatchBatch, maxPoints: Int): DispatchBatch {
        val updated = batch.strokes.map { stroke ->
            if (stroke.points.size <= maxPoints) {
                stroke
            } else {
                stroke.copy(points = simplifyStrokePoints(stroke.points, maxPoints))
            }
        }
        return batch.copy(strokes = updated)
    }

    private fun bestSplitForSegment(
        points: List<TouchPoint>,
        startIdx: Int,
        endIdx: Int
    ): SegmentCandidate? {
        if (endIdx - startIdx <= 1) return null
        val a = points[startIdx]
        val b = points[endIdx]
        val dx = (b.x - a.x).toDouble()
        val dy = (b.y - a.y).toDouble()
        val segLen = hypot(dx, dy)
        val dtTotal = (b.relativeTimeMs - a.relativeTimeMs).coerceAtLeast(1L).toDouble()

        var bestIdx = (startIdx + endIdx) / 2
        var bestScore = -1.0

        for (i in (startIdx + 1) until endIdx) {
            val p = points[i]
            val perpDist = if (segLen > 1e-6) {
                abs((p.x - a.x) * dy - (p.y - a.y) * dx) / segLen
            } else {
                hypot((p.x - a.x).toDouble(), (p.y - a.y).toDouble())
            }
            // Small temporal-centrality tiebreaker so perfectly collinear drags subdivide evenly
            // rather than clumping at one end.
            val tFrac = ((p.relativeTimeMs - a.relativeTimeMs).coerceAtLeast(0L).toDouble() / dtTotal)
                .coerceIn(0.0, 1.0)
            val centralityBonus = (1.0 - abs(tFrac - 0.5) * 2.0) * 1e-3
            val score = perpDist + centralityBonus
            if (score > bestScore) {
                bestScore = score
                bestIdx = i
            }
        }

        return SegmentCandidate(
            startIdx = startIdx,
            endIdx = endIdx,
            bestIdx = bestIdx,
            score = bestScore
        )
    }
}
