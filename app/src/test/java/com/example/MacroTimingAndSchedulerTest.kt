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
}
