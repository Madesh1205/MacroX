package com.example

import com.example.accessibility.GestureDispatchOutcome
import com.example.model.GestureStroke
import com.example.model.MacroData
import com.example.model.RepeatMode
import com.example.model.TouchPoint
import com.example.playback.DispatchBatch
import com.example.playback.GestureBatchDispatcher
import com.example.playback.PlaybackEngine
import com.example.playback.PlaybackState
import com.example.recording.QuickSaveRecordingHandler
import com.example.recording.QuickSaveResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class PlaybackAndQuickSaveTest {

    private class FakeBatchDispatcher(
        private val connected: AtomicBoolean = AtomicBoolean(true),
        private val onDispatch: suspend (Int, DispatchBatch) -> GestureDispatchOutcome = { _, _ ->
            GestureDispatchOutcome.Completed
        }
    ) : GestureBatchDispatcher {
        val dispatchCount = AtomicInteger(0)
        val activeDispatches = AtomicInteger(0)
        val maxConcurrentDispatches = AtomicInteger(0)

        override fun isConnected(): Boolean = connected.get()
        override fun maxStrokeCount(): Int = 10
        override fun maxGestureDurationMs(): Long = 60_000L

        override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome {
            val idx = dispatchCount.incrementAndGet()
            val concurrent = activeDispatches.incrementAndGet()
            maxConcurrentDispatches.updateAndGet { prev -> maxOf(prev, concurrent) }
            return try {
                onDispatch(idx, batch)
            } finally {
                activeDispatches.decrementAndGet()
            }
        }
    }

    private fun sampleMacro(
        repeatMode: RepeatMode = RepeatMode.ONCE,
        repeatCount: Int = 1
    ): MacroData = MacroData(
        id = 1L,
        name = "Emote Spam",
        strokes = listOf(
            GestureStroke(
                id = "s1",
                fingerId = 0,
                startTimeMs = 0L,
                durationMs = 40L,
                points = listOf(TouchPoint(500f, 500f, 0L))
            ),
            GestureStroke(
                id = "s2",
                fingerId = 0,
                startTimeMs = 100L,
                durationMs = 40L,
                points = listOf(TouchPoint(600f, 600f, 0L))
            )
        ),
        defaultSpeed = 10.0f,
        repeatMode = repeatMode,
        repeatCount = repeatCount
    )

    @Test
    fun `STOP ALL immediately cancels infinite loop playback and returns to Idle`() = runBlocking {
        val firstDispatchEntered = CompletableDeferred<Unit>()
        val dispatcher = FakeBatchDispatcher { idx, _ ->
            if (idx == 1) firstDispatchEntered.complete(Unit)
            delay(15L)
            GestureDispatchOutcome.Completed
        }
        val engine = PlaybackEngine(
            dispatcher = dispatcher,
            coroutineDispatcher = Dispatchers.Default
        )

        engine.playMacro(
            macro = sampleMacro(repeatMode = RepeatMode.INFINITE),
            targetWidth = 1080,
            targetHeight = 2400,
            speedOverride = 20.0f,
            turboZeroGap = true
        )

        firstDispatchEntered.await()
        engine.stopAll()
        val countAtStop = dispatcher.dispatchCount.get()
        delay(80L)
        val countAfterWait = dispatcher.dispatchCount.get()

        assertEquals(PlaybackState.Idle, engine.state.value)
        // At most the single in-flight dispatch finishes; no further loop iterations execute
        assertTrue(
            "Expected playback to halt after stopAll (atStop=$countAtStop, afterWait=$countAfterWait)",
            countAfterWait <= countAtStop + 1
        )
    }

    @Test
    fun `playback never overlaps dispatches across multiple batches or iterations`() = runBlocking {
        val done = CompletableDeferred<Unit>()
        val dispatcher = FakeBatchDispatcher { idx, _ ->
            delay(5L)
            if (idx >= 6) done.complete(Unit)
            GestureDispatchOutcome.Completed
        }
        val engine = PlaybackEngine(
            dispatcher = dispatcher,
            coroutineDispatcher = Dispatchers.Default
        )

        engine.playMacro(
            macro = sampleMacro(repeatMode = RepeatMode.COUNT, repeatCount = 3),
            targetWidth = 1080,
            targetHeight = 2400,
            speedOverride = 2.0f,
            turboZeroGap = false
        )

        done.await()
        delay(50L)

        assertEquals(1, dispatcher.maxConcurrentDispatches.get())
        assertEquals(6, dispatcher.dispatchCount.get())
        assertEquals(PlaybackState.Idle, engine.state.value)
    }

    @Test
    fun `accessibility disconnection stops playback with explicit Error state`() = runBlocking {
        val connected = AtomicBoolean(true)
        val dispatcher = FakeBatchDispatcher(connected = connected) { idx, _ ->
            if (idx == 1) {
                connected.set(false)
            }
            GestureDispatchOutcome.Completed
        }
        val engine = PlaybackEngine(
            dispatcher = dispatcher,
            coroutineDispatcher = Dispatchers.Default
        )

        engine.playMacro(
            macro = sampleMacro(repeatMode = RepeatMode.INFINITE),
            targetWidth = 1080,
            targetHeight = 2400,
            speedOverride = 20.0f,
            turboZeroGap = true
        )

        var waited = 0
        while (engine.state.value !is PlaybackState.Error && waited < 50) {
            delay(10L)
            waited++
        }

        assertTrue(engine.state.value is PlaybackState.Error)
        assertEquals(1, dispatcher.dispatchCount.get())
    }

    @Test
    fun `quick save handles empty recording without clearing buffers or writing to database`() = runBlocking {
        var persisted = false
        var selectedId: Long? = null
        var cleared = false

        val handler = QuickSaveRecordingHandler(
            buildSnapshot = { _, _, _, _ -> null },
            persistMacro = {
                persisted = true
                10L
            },
            onSelectSavedMacro = { selectedId = it },
            onClearRecordingBuffers = { cleared = true }
        )

        val result = handler.quickSave("Macro 1", 10.0f, RepeatMode.ONCE, 1)

        assertEquals(QuickSaveResult.EmptyRecording, result)
        assertFalse(persisted)
        assertNull(selectedId)
        assertFalse(cleared)
    }

    @Test
    fun `quick save persists to Room, auto-selects saved macro, and clears buffers only after success`() = runBlocking {
        val callOrder = mutableListOf<String>()
        var selectedId: Long? = null
        val snapshot = sampleMacro()

        val handler = QuickSaveRecordingHandler(
            buildSnapshot = { name, speed, repeatMode, repeatCount ->
                snapshot.copy(
                    id = 0L,
                    name = name,
                    defaultSpeed = speed,
                    repeatMode = repeatMode,
                    repeatCount = repeatCount
                )
            },
            persistMacro = {
                callOrder.add("persist")
                42L
            },
            onSelectSavedMacro = { id ->
                callOrder.add("select:$id")
                selectedId = id
            },
            onClearRecordingBuffers = {
                callOrder.add("clear")
            }
        )

        val result = handler.quickSave("Free Fire Emote", 20.0f, RepeatMode.INFINITE, 1)

        assertTrue(result is QuickSaveResult.Saved)
        val saved = result as QuickSaveResult.Saved
        assertEquals(42L, saved.macroId)
        assertEquals(42L, selectedId)
        assertEquals(20.0f, saved.macro.defaultSpeed, 0.001f)
        assertEquals(listOf("persist", "select:42", "clear"), callOrder)
    }

    @Test
    fun `quick save preserves recorded gestures when Room database write throws exception`() = runBlocking {
        var selectedId: Long? = null
        var buffersCleared = false
        val snapshot = sampleMacro()

        val handler = QuickSaveRecordingHandler(
            buildSnapshot = { name, speed, repeatMode, repeatCount ->
                snapshot.copy(
                    id = 0L,
                    name = name,
                    defaultSpeed = speed,
                    repeatMode = repeatMode,
                    repeatCount = repeatCount
                )
            },
            persistMacro = {
                throw IllegalStateException("SQLite disk full")
            },
            onSelectSavedMacro = { selectedId = it },
            onClearRecordingBuffers = { buffersCleared = true }
        )

        val result = handler.quickSave("Emote Backup", 10.0f, RepeatMode.ONCE, 1)

        assertTrue(result is QuickSaveResult.Failed)
        assertTrue((result as QuickSaveResult.Failed).reason.contains("SQLite disk full"))
        assertNull(selectedId)
        assertFalse("Recorded strokes must NOT be cleared when DB save fails", buffersCleared)
    }
}
