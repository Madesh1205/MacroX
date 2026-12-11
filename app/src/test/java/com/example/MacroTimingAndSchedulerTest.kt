package com.example

import com.example.model.GestureStroke
import com.example.model.GestureType
import com.example.model.MacroData
import com.example.model.TouchPoint
import com.example.playback.GestureScheduler
import com.example.playback.PlaybackPlanResult
import com.example.recording.RecordingEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MacroTimingAndSchedulerTest {

    @Test
    fun `simultaneous overlapping multi-touch strokes merge into a single dispatch batch`() {
        val finger0 = GestureStroke(
            id = "s1",
            fingerId = 0,
            startTimeMs = 100L,
            durationMs = 400L,
            points = listOf(TouchPoint(200f, 500f, 0L), TouchPoint(200f, 500f, 400L)),
            gestureType = GestureType.LONG_PRESS
        )
        val finger1 = GestureStroke(
            id = "s2",
            fingerId = 1,
            startTimeMs = 250L,
            durationMs = 200L,
            points = listOf(TouchPoint(800f, 900f, 0L), TouchPoint(950f, 900f, 200L)),
            gestureType = GestureType.SWIPE
        )
        val laterTap = GestureStroke(
            id = "s3",
            fingerId = 0,
            startTimeMs = 1000L,
            durationMs = 50L,
            points = listOf(TouchPoint(540f, 1200f, 0L)),
            gestureType = GestureType.TAP
        )

        val macro = MacroData(
            name = "Combo Attack",
            strokes = listOf(finger0, finger1, laterTap),
            recordedWidth = 1080,
            recordedHeight = 2400
        )

        val result = GestureScheduler.planPlayback(
            macro = macro,
            speedMultiplier = 1.0f,
            targetWidth = 1080,
            targetHeight = 2400
        )

        assertTrue(result is PlaybackPlanResult.Valid)
        val plan = (result as PlaybackPlanResult.Valid).plan
        assertEquals(2, plan.batches.size)

        // First batch contains both overlapping multi-touch fingers
        val batch1 = plan.batches[0]
        assertEquals(100L, batch1.delayBeforeBatchMs)
        assertEquals(2, batch1.strokes.size)
        assertEquals(0L, batch1.strokes[0].relativeStartTimeMs)
        assertEquals(150L, batch1.strokes[1].relativeStartTimeMs)
        assertEquals(400L, batch1.batchDurationMs)

        // Second batch starts 500ms after batch1 ends (1000 - 500)
        val batch2 = plan.batches[1]
        assertEquals(500L, batch2.delayBeforeBatchMs)
        assertEquals(1, batch2.strokes.size)
        assertEquals(50L, batch2.strokes[0].durationMs)
    }

    @Test
    fun `playback speed 2x halves delays and gesture durations`() {
        val macro = MacroData(
            name = "Fast Tap",
            strokes = listOf(
                GestureStroke(
                    id = "a",
                    fingerId = 0,
                    startTimeMs = 200L,
                    durationMs = 100L,
                    points = listOf(TouchPoint(100f, 100f, 0L))
                ),
                GestureStroke(
                    id = "b",
                    fingerId = 0,
                    startTimeMs = 800L,
                    durationMs = 200L,
                    points = listOf(TouchPoint(300f, 300f, 0L))
                )
            ),
            recordedWidth = 1000,
            recordedHeight = 2000
        )

        val result = GestureScheduler.planPlayback(
            macro = macro,
            speedMultiplier = 2.0f,
            targetWidth = 1000,
            targetHeight = 2000
        )

        assertTrue(result is PlaybackPlanResult.Valid)
        val plan = (result as PlaybackPlanResult.Valid).plan
        assertEquals(2, plan.batches.size)
        assertEquals(100L, plan.batches[0].delayBeforeBatchMs)
        assertEquals(50L, plan.batches[0].strokes[0].durationMs)
        // Batch 1 ended at 150ms, Batch 2 starts at 400ms => delay = 250ms
        assertEquals(250L, plan.batches[1].delayBeforeBatchMs)
        assertEquals(100L, plan.batches[1].strokes[0].durationMs)
        assertEquals(500L, plan.totalPlannedDurationMs)
    }

    @Test
    fun `coordinates scale accurately across different screen resolutions`() {
        val pt = TouchPoint(x = 500f, y = 1000f, relativeTimeMs = 0L)
        val scaled = GestureScheduler.scalePoint(
            point = pt,
            recordedWidth = 1000,
            recordedHeight = 2000,
            targetWidth = 1440,
            targetHeight = 3200
        )
        assertEquals(720f, scaled.x, 0.01f)
        assertEquals(1600f, scaled.y, 0.01f)
    }

    @Test
    fun `exceeding Android simultaneous stroke limit returns Invalid`() {
        val strokes = (0 until 12).map { i ->
            GestureStroke(
                id = "s$i",
                fingerId = i % 10,
                startTimeMs = 0L,
                durationMs = 300L,
                points = listOf(TouchPoint(100f + i * 20f, 400f, 0L))
            )
        }
        val macro = MacroData(name = "Too Many Fingers", strokes = strokes)
        val result = GestureScheduler.planPlayback(
            macro = macro,
            maxSimultaneousStrokes = 10
        )
        assertTrue(result is PlaybackPlanResult.Invalid)
    }

    @Test
    fun `exceeding Android max gesture duration returns Invalid`() {
        val stroke = GestureStroke(
            id = "long",
            fingerId = 0,
            startTimeMs = 0L,
            durationMs = 40_000L,
            points = listOf(TouchPoint(100f, 100f, 0L))
        )
        val macro = MacroData(name = "Ultra Hold", strokes = listOf(stroke))
        // At 0.5x speed, 40s becomes 80s > 60s Android limit
        val result = GestureScheduler.planPlayback(
            macro = macro,
            speedMultiplier = 0.5f,
            maxGestureDurationMs = 60_000L
        )
        assertTrue(result is PlaybackPlanResult.Invalid)
    }

    @Test
    fun `recording classifier distinguishes tap, long press, and swipe`() {
        val tapPoints = listOf(TouchPoint(100f, 100f, 0L), TouchPoint(104f, 103f, 60L))
        val holdPoints = listOf(TouchPoint(100f, 100f, 0L), TouchPoint(102f, 101f, 650L))
        val swipePoints = listOf(TouchPoint(100f, 100f, 0L), TouchPoint(350f, 120f, 180L))

        assertEquals(GestureType.TAP, RecordingEngine.classifyGesture(tapPoints, 60L))
        assertEquals(GestureType.LONG_PRESS, RecordingEngine.classifyGesture(holdPoints, 650L))
        assertEquals(GestureType.SWIPE, RecordingEngine.classifyGesture(swipePoints, 180L))
    }

    @Test
    fun `normalizeStartTimes shifts first gesture to zero while keeping relative gaps`() {
        val strokes = listOf(
            GestureStroke(id = "2", fingerId = 0, startTimeMs = 900L, durationMs = 50L, points = listOf(TouchPoint(10f, 10f, 0L))),
            GestureStroke(id = "1", fingerId = 0, startTimeMs = 400L, durationMs = 50L, points = listOf(TouchPoint(10f, 10f, 0L)))
        )
        val normalized = RecordingEngine.normalizeStartTimes(strokes)
        assertEquals("1", normalized[0].id)
        assertEquals(0L, normalized[0].startTimeMs)
        assertEquals("2", normalized[1].id)
        assertEquals(500L, normalized[1].startTimeMs)
    }

    @Test
    fun `scalePoint sanitizes non-finite coordinates into valid screen bounds`() {
        val scaled = GestureScheduler.scalePoint(
            point = TouchPoint(Float.NaN, Float.POSITIVE_INFINITY, 0L),
            recordedWidth = 1080,
            recordedHeight = 2400,
            targetWidth = 1080,
            targetHeight = 2400
        )
        assertTrue(scaled.x.isFinite() && scaled.x >= 1f && scaled.x <= 1079f)
        assertTrue(scaled.y.isFinite() && scaled.y >= 1f && scaled.y <= 2399f)
    }

    @Test
    fun `playback speed 20x scales delays and respects Turbo 4ms vs Standard 10ms duration floors`() {
        val macro = MacroData(
            name = "Emote Combo",
            strokes = listOf(
                GestureStroke(
                    id = "open_wheel",
                    fingerId = 0,
                    startTimeMs = 0L,
                    durationMs = 40L,
                    points = listOf(TouchPoint(900f, 300f, 0L))
                ),
                GestureStroke(
                    id = "pick_emote",
                    fingerId = 0,
                    startTimeMs = 400L,
                    durationMs = 40L,
                    points = listOf(TouchPoint(700f, 500f, 0L))
                )
            ),
            recordedWidth = 1080,
            recordedHeight = 2400
        )

        val standardRes = GestureScheduler.planPlayback(
            macro = macro,
            speedMultiplier = 20.0f,
            turboZeroGap = false
        )
        assertTrue(standardRes is PlaybackPlanResult.Valid)
        val standardPlan = (standardRes as PlaybackPlanResult.Valid).plan
        assertEquals(2, standardPlan.batches.size)
        assertEquals(GestureScheduler.MIN_STROKE_DURATION_MS, standardPlan.batches[0].strokes[0].durationMs)
        assertEquals(GestureScheduler.MIN_STROKE_DURATION_MS, standardPlan.batches[1].strokes[0].durationMs)
        // 400ms / 20 = 20ms start; stroke 1 ends at 10ms -> delay = 10ms
        assertEquals(10L, standardPlan.batches[1].delayBeforeBatchMs)

        val turboRes = GestureScheduler.planPlayback(
            macro = macro,
            speedMultiplier = 20.0f,
            turboZeroGap = true
        )
        assertTrue(turboRes is PlaybackPlanResult.Valid)
        val turboPlan = (turboRes as PlaybackPlanResult.Valid).plan
        assertTrue(turboPlan.turboZeroGapApplied)
        // Rapid sequential taps combine into 1 single-IPC dispatch batch in Turbo mode
        assertEquals(1, turboPlan.batches.size)
        assertEquals(2, turboPlan.batches[0].strokes.size)
        assertEquals(GestureScheduler.TURBO_MIN_STROKE_DURATION_MS, turboPlan.batches[0].strokes[0].durationMs)
        assertEquals(GestureScheduler.TURBO_MIN_STROKE_DURATION_MS, turboPlan.batches[0].strokes[1].durationMs)
        assertEquals(0L, turboPlan.batches[0].strokes[0].relativeStartTimeMs)
        assertEquals(20L, turboPlan.batches[0].strokes[1].relativeStartTimeMs)
    }

    @Test
    fun `same-finger rapid sequential taps never overlap at 20x speed`() {
        // Two sequential taps on finger 0 separated by 5ms in recording: at 20x speed both would
        // scale to startTime 0ms/0ms unless same-finger overlap prevention nudges tap 2 past tap 1.
        val macro = MacroData(
            name = "Rapid Same Finger",
            strokes = listOf(
                GestureStroke(
                    id = "tap1",
                    fingerId = 0,
                    startTimeMs = 0L,
                    durationMs = 40L,
                    points = listOf(TouchPoint(500f, 500f, 0L))
                ),
                GestureStroke(
                    id = "tap2",
                    fingerId = 0,
                    startTimeMs = 45L,
                    durationMs = 40L,
                    points = listOf(TouchPoint(520f, 520f, 0L))
                ),
                GestureStroke(
                    id = "tap3",
                    fingerId = 0,
                    startTimeMs = 90L,
                    durationMs = 40L,
                    points = listOf(TouchPoint(540f, 540f, 0L))
                )
            )
        )

        val result = GestureScheduler.planPlayback(
            macro = macro,
            speedMultiplier = 20.0f,
            turboZeroGap = true
        )
        assertTrue(result is PlaybackPlanResult.Valid)
        val plan = (result as PlaybackPlanResult.Valid).plan
        assertEquals(1, plan.batches.size)

        val strokes = plan.batches[0].strokes
        assertEquals(3, strokes.size)
        for (i in 1 until strokes.size) {
            val prev = strokes[i - 1]
            val curr = strokes[i]
            val prevEnd = prev.relativeStartTimeMs + prev.durationMs
            assertTrue(
                "Same-finger stroke $i (${curr.relativeStartTimeMs}ms) overlapped previous end (${prevEnd}ms)",
                curr.relativeStartTimeMs >= prevEnd + GestureScheduler.SAME_FINGER_SAFE_GAP_MS
            )
        }
    }

    @Test
    fun `turbo mode splits sequential strokes safely across batches when exceeding Android max stroke count`() {
        // 15 sequential rapid taps with maxSimultaneousStrokes = 10 should safely produce 2 batches (10 + 5)
        val strokes = (0 until 15).map { idx ->
            GestureStroke(
                id = "t$idx",
                fingerId = idx % 2,
                startTimeMs = idx * 60L,
                durationMs = 20L,
                points = listOf(TouchPoint(200f + idx * 10f, 400f, 0L))
            )
        }
        val macro = MacroData(name = "15 Tap Burst", strokes = strokes)

        val result = GestureScheduler.planPlayback(
            macro = macro,
            speedMultiplier = 10.0f,
            maxSimultaneousStrokes = 10,
            turboZeroGap = true
        )
        assertTrue(result is PlaybackPlanResult.Valid)
        val plan = (result as PlaybackPlanResult.Valid).plan
        assertEquals(2, plan.batches.size)
        assertEquals(10, plan.batches[0].strokes.size)
        assertEquals(5, plan.batches[1].strokes.size)
        assertTrue(plan.batches.all { it.strokes.size <= 10 })
    }

    @Test
    fun `turbo mode falls back to separate sequential batches when span or gap exceeds safe batch limits`() {
        // Long combo with 2 taps separated by 2000ms (> TURBO_BATCH_WINDOW_MS) plus long hold
        val macro = MacroData(
            name = "Long Mixed Combo",
            strokes = listOf(
                GestureStroke(
                    id = "s1",
                    fingerId = 0,
                    startTimeMs = 0L,
                    durationMs = 1200L,
                    points = listOf(TouchPoint(200f, 200f, 0L))
                ),
                GestureStroke(
                    id = "s2",
                    fingerId = 1,
                    startTimeMs = 1300L,
                    durationMs = 500L,
                    points = listOf(TouchPoint(400f, 400f, 0L))
                ),
                GestureStroke(
                    id = "s3",
                    fingerId = 0,
                    startTimeMs = 3000L,
                    durationMs = 100L,
                    points = listOf(TouchPoint(600f, 600f, 0L))
                )
            )
        )

        val result = GestureScheduler.planPlayback(
            macro = macro,
            speedMultiplier = 1.0f,
            maxGestureDurationMs = 60_000L,
            turboZeroGap = true
        )
        assertTrue(result is PlaybackPlanResult.Valid)
        val plan = (result as PlaybackPlanResult.Valid).plan
        // s1 (0..1200) + s2 (1300..1800) would span 1800ms > TURBO_MAX_BATCH_SPAN_MS (1500ms),
        // and s3 has a 1200ms gap > TURBO_BATCH_WINDOW_MS (350ms), so all 3 safely fall back into separate batches.
        assertEquals(3, plan.batches.size)
    }

    @Test
    fun `multi-touch finger identity and simultaneous overlap are preserved in Turbo mode`() {
        val macro = MacroData(
            name = "2-Finger Emote",
            strokes = listOf(
                GestureStroke(
                    id = "f0",
                    fingerId = 0,
                    startTimeMs = 0L,
                    durationMs = 200L,
                    points = listOf(TouchPoint(100f, 500f, 0L), TouchPoint(100f, 500f, 200L))
                ),
                GestureStroke(
                    id = "f1",
                    fingerId = 1,
                    startTimeMs = 100L,
                    durationMs = 100L,
                    points = listOf(TouchPoint(900f, 500f, 0L))
                )
            )
        )

        val result = GestureScheduler.planPlayback(
            macro = macro,
            speedMultiplier = 10.0f,
            turboZeroGap = true
        )
        assertTrue(result is PlaybackPlanResult.Valid)
        val plan = (result as PlaybackPlanResult.Valid).plan
        assertEquals(1, plan.batches.size)
        val batch = plan.batches[0]
        assertEquals(2, batch.strokes.size)
        assertEquals(0, batch.strokes[0].fingerId)
        assertEquals(1, batch.strokes[1].fingerId)
        assertEquals(0L, batch.strokes[0].relativeStartTimeMs)
        assertEquals(10L, batch.strokes[1].relativeStartTimeMs)
    }
}
