package com.example

import com.example.accessibility.GestureDispatchOutcome
import com.example.accessibility.VolumeKeyController
import com.example.model.AppSettings
import com.example.model.DockEdge
import com.example.model.FloatingButtonConfig
import com.example.model.GestureStroke
import com.example.model.MacroData
import com.example.model.RecordingMode
import com.example.model.RepeatMode
import com.example.model.TouchPoint
import com.example.overlay.AutoButtonPlacementPlanner
import com.example.overlay.DockAutoHideController
import com.example.overlay.DockState
import com.example.overlay.HoldTriggerTouchController
import com.example.overlay.ScreenBox
import com.example.playback.DispatchBatch
import com.example.playback.GestureBatchDispatcher
import com.example.playback.PlaybackEngine
import com.example.playback.PlaybackState
import com.example.model.MacroJsonSerializer
import com.example.recording.LiveEchoOutcome
import com.example.recording.LiveTouchEchoCoordinator
import com.example.recording.OverlaySuspendResult
import com.example.recording.QuickSaveRecordingHandler
import com.example.recording.QuickSaveResult
import com.example.recording.RecordingEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class InteractiveRecordingAndHoldTest {

    private class FakeDispatcher(
        private val connected: AtomicBoolean = AtomicBoolean(true),
        private val onDispatch: suspend (Int, DispatchBatch) -> GestureDispatchOutcome = { _, _ ->
            GestureDispatchOutcome.Completed
        }
    ) : GestureBatchDispatcher {
        val dispatchCount = AtomicInteger(0)
        val dispatchedBatches = mutableListOf<DispatchBatch>()

        override fun isConnected(): Boolean = connected.get()
        override fun maxStrokeCount(): Int = 10
        override fun maxGestureDurationMs(): Long = 60_000L

        override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome {
            val idx = dispatchCount.incrementAndGet()
            synchronized(dispatchedBatches) { dispatchedBatches.add(batch) }
            return onDispatch(idx, batch)
        }
    }

    private fun sampleMacro(
        id: Long = 1L,
        name: String = "Emote Combo",
        repeatMode: RepeatMode = RepeatMode.HOLD_TO_REPEAT
    ): MacroData = MacroData(
        id = id,
        name = name,
        strokes = listOf(
            GestureStroke(
                id = "s1",
                fingerId = 0,
                startTimeMs = 0L,
                durationMs = 35L,
                points = listOf(TouchPoint(420f, 900f, 0L))
            ),
            GestureStroke(
                id = "s2",
                fingerId = 0,
                startTimeMs = 70L,
                durationMs = 35L,
                points = listOf(TouchPoint(620f, 1100f, 0L))
            )
        ),
        recordedWidth = 1080,
        recordedHeight = 2400,
        defaultSpeed = 10.0f,
        repeatMode = repeatMode,
        repeatCount = 1
    )

    // -------------------------------------------------------------------------
    // 1. Echo recording preservation when dispatch fails, disconnects, or cancels
    // -------------------------------------------------------------------------

    @Test
    fun `1a echo dispatch failure preserves recorded gesture and restores overlay touchability`() = runBlocking {
        val clock = AtomicLong(1000L)
        val engine = RecordingEngine(clockProvider = { clock.get() })
        engine.prepareSession(RecordingMode.OVERLAY_CAPTURE, 1080, 2400, 1)
        engine.startRecording(1080, 2400, 1)

        var capturedCluster: List<GestureStroke>? = null
        engine.setOnGestureClusterCompleted { cluster -> capturedCluster = cluster }

        engine.recordPointerDown(0, 300f, 700f, 1000L)
        clock.set(1050L)
        engine.recordPointerUp(0, 300f, 700f, 1050L)

        // Recorded gesture is ALREADY persisted in RecordingEngine before echo dispatch even runs
        assertEquals(1, engine.state.value.recordedStrokes.size)
        assertNotNull(capturedCluster)

        val suspendCount = AtomicInteger(0)
        val restoreCount = AtomicInteger(0)
        val dispatcher = FakeDispatcher { _, _ ->
            GestureDispatchOutcome.Failed("Accessibility gesture rejected by OEM")
        }
        val coordinator = LiveTouchEchoCoordinator(
            dispatcher = dispatcher,
            suspendCapture = {
                suspendCount.incrementAndGet()
                OverlaySuspendResult.Confirmed
            },
            restoreCapture = { restoreCount.incrementAndGet() },
            onSuspendClock = { engine.suspendClockForEcho() },
            onResumeClock = { engine.resumeClockAfterEcho() }
        )

        val outcome = coordinator.echoCompletedCluster(
            strokes = capturedCluster!!,
            screenWidth = 1080,
            screenHeight = 2400,
            echoEnabled = true
        )

        assertTrue(outcome is LiveEchoOutcome.DispatchFailed)
        assertEquals(1, suspendCount.get())
        assertEquals(1, restoreCount.get())
        assertFalse(coordinator.isEchoing)
        assertFalse(engine.isEchoSuspended)
        // Original recorded stroke must remain completely intact
        assertEquals(1, engine.state.value.recordedStrokes.size)
        assertEquals(300f, engine.state.value.recordedStrokes.first().points.first().x, 0.01f)
    }

    @Test
    fun `1b echo restores overlay touchability even when dispatch throws or coroutine cancels`() = runBlocking {
        val restoreCalls = AtomicInteger(0)
        val resumeClockCalls = AtomicInteger(0)

        // Case A: exception thrown inside dispatcher
        val throwingDispatcher = FakeDispatcher { _, _ ->
            throw IllegalStateException("Binder died mid-dispatch")
        }
        val throwingCoordinator = LiveTouchEchoCoordinator(
            dispatcher = throwingDispatcher,
            suspendCapture = { OverlaySuspendResult.Confirmed },
            restoreCapture = { restoreCalls.incrementAndGet() },
            onSuspendClock = {},
            onResumeClock = { resumeClockCalls.incrementAndGet() }
        )
        val failOutcome = throwingCoordinator.echoCompletedCluster(
            strokes = sampleMacro().strokes,
            screenWidth = 1080,
            screenHeight = 2400,
            echoEnabled = true
        )
        assertTrue(failOutcome is LiveEchoOutcome.DispatchFailed)
        assertEquals(1, restoreCalls.get())
        assertEquals(1, resumeClockCalls.get())
        assertFalse(throwingCoordinator.isEchoing)

        // Case B: coroutine cancelled while waiting for dispatch
        val dispatchEntered = CompletableDeferred<Unit>()
        val blockingDispatcher = FakeDispatcher { _, _ ->
            dispatchEntered.complete(Unit)
            delay(5_000L)
            GestureDispatchOutcome.Completed
        }
        val cancelCoordinator = LiveTouchEchoCoordinator(
            dispatcher = blockingDispatcher,
            suspendCapture = { OverlaySuspendResult.Confirmed },
            restoreCapture = { restoreCalls.incrementAndGet() },
            onSuspendClock = {},
            onResumeClock = { resumeClockCalls.incrementAndGet() }
        )
        val job = launch(Dispatchers.Default) {
            cancelCoordinator.echoCompletedCluster(
                strokes = sampleMacro().strokes,
                screenWidth = 1080,
                screenHeight = 2400,
                echoEnabled = true
            )
        }
        dispatchEntered.await()
        job.cancel()
        job.join()

        assertEquals(2, restoreCalls.get())
        assertEquals(2, resumeClockCalls.get())
        assertFalse(cancelCoordinator.isEchoing)
    }

    // -------------------------------------------------------------------------
    // 2. Multi-touch echo timing and pointer identity
    // -------------------------------------------------------------------------

    @Test
    fun `2 multi-touch echo preserves pointer identities, coordinates, durations, and subtracts echo clock`() = runBlocking {
        val clock = AtomicLong(2000L)
        val engine = RecordingEngine(clockProvider = { clock.get() })
        engine.prepareSession(RecordingMode.OVERLAY_CAPTURE, 1080, 2400, 1)
        engine.startRecording(1080, 2400, 1)

        val emittedClusters = mutableListOf<List<GestureStroke>>()
        engine.setOnGestureClusterCompleted { emittedClusters.add(it) }

        // Finger 0 down at t=2000, Finger 1 down at t=2030 -> overlapping multi-touch gesture cluster
        engine.recordPointerDown(pointerId = 10, rawX = 200f, rawY = 500f, eventTimeMs = 2000L)
        clock.set(2030L)
        engine.recordPointerDown(pointerId = 20, rawX = 800f, rawY = 1200f, eventTimeMs = 2030L)
        clock.set(2080L)
        engine.recordPointerMove(pointerId = 10, rawX = 260f, rawY = 540f, eventTimeMs = 2080L)
        clock.set(2120L)
        // Finger 0 lifts while Finger 1 is still down -> cluster MUST NOT emit yet
        engine.recordPointerUp(pointerId = 10, rawX = 280f, rawY = 560f, eventTimeMs = 2120L)
        assertTrue("Cluster must not emit until all fingers lift", emittedClusters.isEmpty())

        clock.set(2160L)
        engine.recordPointerUp(pointerId = 20, rawX = 800f, rawY = 1200f, eventTimeMs = 2160L)
        assertEquals(1, emittedClusters.size)
        val cluster = emittedClusters.first()
        assertEquals(2, cluster.size)

        val dispatcher = FakeDispatcher { _, _ ->
            // Simulate 65ms echo latency on the clock
            clock.addAndGet(65L)
            GestureDispatchOutcome.Completed
        }
        val coordinator = LiveTouchEchoCoordinator(
            dispatcher = dispatcher,
            suspendCapture = { OverlaySuspendResult.Confirmed },
            restoreCapture = {},
            onSuspendClock = { engine.suspendClockForEcho() },
            onResumeClock = { engine.resumeClockAfterEcho() }
        )

        val outcome = coordinator.echoCompletedCluster(
            strokes = cluster,
            screenWidth = 1080,
            screenHeight = 2400,
            echoEnabled = true
        )
        assertEquals(LiveEchoOutcome.Echoed, outcome)
        assertEquals(1, dispatcher.dispatchedBatches.size)

        val dispatched = dispatcher.dispatchedBatches.first().strokes
        assertEquals(2, dispatched.size)
        val f0 = dispatched.first { it.fingerId == 0 }
        val f1 = dispatched.first { it.fingerId == 1 }
        // Relative start times: f0 starts at 0ms, f1 starts at 30ms
        assertEquals(0L, f0.relativeStartTimeMs)
        assertEquals(30L, f1.relativeStartTimeMs)
        // Durations preserved 1:1
        assertEquals(120L, f0.durationMs)
        assertEquals(130L, f1.durationMs)
        // Coordinates preserved 1:1
        assertEquals(200f, f0.points.first().x, 0.01f)
        assertEquals(500f, f0.points.first().y, 0.01f)
        assertEquals(800f, f1.points.first().x, 0.01f)
        assertEquals(1200f, f1.points.first().y, 0.01f)

        // Next user tap 100ms after echo finishes should NOT include the 65ms echo suspension gap
        // t = 2160 + 65 (echo) + 100 = 2325 -> macroStart = (2325 - 2000 - 65) = 260ms
        clock.set(2325L)
        engine.recordPointerDown(pointerId = 10, rawX = 500f, rawY = 500f, eventTimeMs = 2325L)
        clock.set(2365L)
        engine.recordPointerUp(pointerId = 10, rawX = 500f, rawY = 500f, eventTimeMs = 2365L)

        val thirdStroke = engine.state.value.recordedStrokes.last()
        assertEquals(260L, thirdStroke.startTimeMs)
    }

    // -------------------------------------------------------------------------
    // 3. Echo-loop prevention
    // -------------------------------------------------------------------------

    @Test
    fun `3 echo-loop prevention drops stray touch events while echoing and rejects re-entrant echo`() = runBlocking {
        val clock = AtomicLong(1000L)
        val engine = RecordingEngine(clockProvider = { clock.get() })
        engine.prepareSession(RecordingMode.OVERLAY_CAPTURE, 1080, 2400, 1)
        engine.startRecording(1080, 2400, 1)

        engine.recordPointerDown(0, 400f, 400f, 1000L)
        engine.recordPointerUp(0, 400f, 400f, 1040L)
        assertEquals(1, engine.state.value.recordedStrokes.size)

        val insideDispatch = CompletableDeferred<Unit>()
        val releaseDispatch = CompletableDeferred<Unit>()
        val dispatcher = FakeDispatcher { _, _ ->
            insideDispatch.complete(Unit)
            releaseDispatch.await()
            GestureDispatchOutcome.Completed
        }

        val coordinator = LiveTouchEchoCoordinator(
            dispatcher = dispatcher,
            suspendCapture = { OverlaySuspendResult.Confirmed },
            restoreCapture = {},
            onSuspendClock = { engine.suspendClockForEcho() },
            onResumeClock = { engine.resumeClockAfterEcho() }
        )

        val echoJob = launch(Dispatchers.Default) {
            coordinator.echoCompletedCluster(
                strokes = engine.state.value.recordedStrokes,
                screenWidth = 1080,
                screenHeight = 2400,
                echoEnabled = true
            )
        }

        insideDispatch.await()
        assertTrue(coordinator.isEchoing)
        assertTrue(engine.isEchoSuspended)

        // Simulate a stray synthetic/echo touch hitting RecordingEngine during echo
        engine.recordPointerDown(0, 400f, 400f, 1060L)
        engine.recordPointerUp(0, 400f, 400f, 1100L)
        assertEquals("Echo touch must NOT be re-captured", 1, engine.state.value.recordedStrokes.size)

        // Re-entrant echo attempt must be ignored
        val reentrantOutcome = coordinator.echoCompletedCluster(
            strokes = engine.state.value.recordedStrokes,
            screenWidth = 1080,
            screenHeight = 2400,
            echoEnabled = true
        )
        assertEquals(LiveEchoOutcome.SkippedAlreadyEchoing, reentrantOutcome)

        releaseDispatch.complete(Unit)
        echoJob.join()
        assertFalse(coordinator.isEchoing)
        assertFalse(engine.isEchoSuspended)
    }

    // -------------------------------------------------------------------------
    // 4. Auto-button creation and duplicate prevention
    // -------------------------------------------------------------------------

    @Test
    fun `4 auto-button creation runs only after DB persistence, avoids overlaps, and blocks duplicates`() = runBlocking {
        val persistedButtons = mutableListOf(
            FloatingButtonConfig(
                id = 1L,
                macroId = 99L,
                label = "Manual",
                posX = 880,
                posY = 110,
                sizeDp = 58,
                isEnabled = true
            )
        )
        val settings = AppSettings(
            dockEdge = DockEdge.LEFT,
            defaultButtonSizeDp = 58,
            autoCreateButtonOnQuickSave = true
        )
        val dockBox = ScreenBox(left = 0, top = 260, right = 420, bottom = 380)

        // Case A: Quick-save fails -> auto-button hook MUST NOT run
        var autoHookCalledOnFailure = false
        val failingHandler = QuickSaveRecordingHandler(
            buildSnapshot = { name, speed, repeatMode, repeatCount ->
                sampleMacro(id = 0L, name = name, repeatMode = repeatMode).copy(
                    defaultSpeed = speed,
                    repeatCount = repeatCount
                )
            },
            persistMacro = { throw IllegalStateException("Room write error") },
            onSelectSavedMacro = {},
            onClearRecordingBuffers = {},
            onAutoCreateFloatingButton = { _, _ ->
                autoHookCalledOnFailure = true
                true
            }
        )
        val failRes = failingHandler.quickSave("Macro 1", 10f, RepeatMode.ONCE, 1)
        assertTrue(failRes is QuickSaveResult.Failed)
        assertFalse(autoHookCalledOnFailure)
        assertEquals(1, persistedButtons.size)

        // Case B: Quick-save succeeds -> spawns non-overlapping button within safe bounds
        val successHandler = QuickSaveRecordingHandler(
            buildSnapshot = { name, speed, repeatMode, repeatCount ->
                sampleMacro(id = 0L, name = name, repeatMode = repeatMode).copy(
                    defaultSpeed = speed,
                    repeatCount = repeatCount
                )
            },
            persistMacro = { 55L },
            onSelectSavedMacro = {},
            onClearRecordingBuffers = {},
            onAutoCreateFloatingButton = { _, savedMacro ->
                val planned = AutoButtonPlacementPlanner.buildAutoButtonForMacro(
                    macro = savedMacro,
                    existingButtons = persistedButtons.toList(),
                    settings = settings,
                    screenWidthPx = 1080,
                    screenHeightPx = 2400,
                    buttonSizePx = 160,
                    dockBox = dockBox
                )
                if (planned != null) {
                    persistedButtons.add(planned.copy(id = 2L))
                    true
                } else {
                    false
                }
            }
        )

        val saveRes = successHandler.quickSave("Macro 2", 20f, RepeatMode.HOLD_TO_REPEAT, 1)
        assertTrue(saveRes is QuickSaveResult.Saved)
        assertTrue((saveRes as QuickSaveResult.Saved).autoButtonCreated)
        assertEquals(2, persistedButtons.size)

        val autoBtn = persistedButtons.last()
        assertEquals(55L, autoBtn.macroId)
        assertEquals("M2", autoBtn.label)
        assertTrue("posX in safe bounds", autoBtn.posX in 24..(1080 - 160 - 24))
        assertTrue("posY in safe bounds", autoBtn.posY in 110..(2400 - 160 - 140))

        val autoBox = ScreenBox(autoBtn.posX, autoBtn.posY, autoBtn.posX + 160, autoBtn.posY + 160)
        val manualBox = ScreenBox(880, 110, 880 + 160, 110 + 160)
        assertFalse("Auto button must not overlap manual button", autoBox.overlaps(manualBox))
        assertFalse("Auto button must not overlap dock", autoBox.overlaps(dockBox))

        // Case C: Retry / duplicate prevention -> planner returns null for same macroId
        val duplicateAttempt = AutoButtonPlacementPlanner.buildAutoButtonForMacro(
            macro = sampleMacro(id = 55L, name = "Macro 2"),
            existingButtons = persistedButtons.toList(),
            settings = settings,
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            buttonSizePx = 160,
            dockBox = dockBox
        )
        assertNull("Duplicate button for same macroId must be prevented", duplicateAttempt)
    }

    // -------------------------------------------------------------------------
    // 5. Auto-hide timer reset, pause, cancellation, and no competing timers
    // -------------------------------------------------------------------------

    @Test
    fun `5 auto-hide controller resets on interaction, pauses during active states, and cancels cleanly`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val hideCount = AtomicInteger(0)
            val controller = DockAutoHideController(
                scope = scope,
                onAutoHide = { hideCount.incrementAndGet() }
            )

            // Disabled at 0s -> never schedules
            controller.updateConditions(DockState.DOCK_IDLE, isDragging = false, isHoldingTrigger = false, delaySec = 0)
            assertFalse(controller.isTimerPending)

            // Paused in DOCK_RECORDING, DOCK_DRAWER_OPEN, dragging, or holding trigger
            controller.updateConditions(DockState.DOCK_RECORDING, isDragging = false, isHoldingTrigger = false, delaySec = 1)
            assertFalse(controller.isTimerPending)
            controller.updateConditions(DockState.DOCK_DRAWER_OPEN, isDragging = false, isHoldingTrigger = false, delaySec = 1)
            assertFalse(controller.isTimerPending)
            controller.updateConditions(DockState.DOCK_IDLE, isDragging = true, isHoldingTrigger = false, delaySec = 1)
            assertFalse(controller.isTimerPending)
            controller.updateConditions(DockState.DOCK_IDLE, isDragging = false, isHoldingTrigger = true, delaySec = 1)
            assertFalse(controller.isTimerPending)

            // Start 1s timer, then reset via onUserInteraction() at 500ms -> should NOT fire at 1000ms
            controller.updateConditions(DockState.DOCK_IDLE, isDragging = false, isHoldingTrigger = false, delaySec = 1)
            assertTrue(controller.isTimerPending)
            delay(500L)
            controller.onUserInteraction()
            // Rapid duplicate interactions must replace timer, never create competing timers
            controller.onUserInteraction()
            delay(600L)
            assertEquals("Timer should have reset and not fired yet", 0, hideCount.get())

            // Wait remaining time -> should fire exactly once
            delay(650L)
            assertEquals("Timer must fire exactly once", 1, hideCount.get())

            // Start timer again and cancelAll() (service stop) -> must never fire again
            controller.updateConditions(DockState.DOCK_IDLE, isDragging = false, isHoldingTrigger = false, delaySec = 1)
            assertTrue(controller.isTimerPending)
            controller.cancelAll()
            assertFalse(controller.isTimerPending)
            delay(1_150L)
            assertEquals("Cancelled timer must not fire after shutdown", 1, hideCount.get())
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 6. HOLD_TO_REPEAT start, release cancellation, and screen-hold OEM retry
    // -------------------------------------------------------------------------

    @Test
    fun `6a HOLD_TO_REPEAT loops continuously while held and halts immediately on release`() = runBlocking {
        val reachedMultipleIterations = CompletableDeferred<Unit>()
        val dispatcher = FakeDispatcher { idx, _ ->
            if (idx >= 3) reachedMultipleIterations.complete(Unit)
            delay(10L)
            GestureDispatchOutcome.Completed
        }
        val engine = PlaybackEngine(dispatcher = dispatcher, coroutineDispatcher = Dispatchers.Default)

        engine.playMacro(
            macro = sampleMacro(repeatMode = RepeatMode.HOLD_TO_REPEAT),
            targetWidth = 1080,
            targetHeight = 2400,
            speedOverride = 20.0f,
            repeatModeOverride = RepeatMode.HOLD_TO_REPEAT,
            turboZeroGap = true
        )

        reachedMultipleIterations.await()
        assertTrue(engine.state.value is PlaybackState.Playing)
        assertNull("HOLD_TO_REPEAT totalIterations is unbounded", (engine.state.value as PlaybackState.Playing).totalIterations)

        // Release finger / key -> immediate stopAll()
        engine.stopAll()
        val countAtRelease = dispatcher.dispatchCount.get()
        delay(80L)
        val countAfterRelease = dispatcher.dispatchCount.get()

        assertEquals(PlaybackState.Idle, engine.state.value)
        assertTrue(
            "No further queued loops after release (atRelease=$countAtRelease, after=$countAfterRelease)",
            countAfterRelease <= countAtRelease + 1
        )
    }

    @Test
    fun `6b screen-touch hold surfaces actionable guidance if OEM cancels injected touch`() = runBlocking {
        val dispatcher = FakeDispatcher { _, _ ->
            GestureDispatchOutcome.Cancelled
        }
        val engine = PlaybackEngine(dispatcher = dispatcher, coroutineDispatcher = Dispatchers.Default)

        engine.playMacro(
            macro = sampleMacro(repeatMode = RepeatMode.HOLD_TO_REPEAT),
            targetWidth = 1080,
            targetHeight = 2400,
            speedOverride = 10.0f,
            repeatModeOverride = RepeatMode.HOLD_TO_REPEAT,
            turboZeroGap = true,
            fromScreenTouchHold = true
        )

        var waited = 0
        while (engine.state.value !is PlaybackState.Interrupted && waited < 40) {
            delay(15L)
            waited++
        }

        assertTrue(engine.state.value is PlaybackState.Interrupted)
        val reason = (engine.state.value as PlaybackState.Interrupted).reason
        assertTrue("Guidance should mention Volume Up fallback", reason.contains("Volume Up"))
        assertEquals("Should retry once on transient screen-hold cancel before interrupting", 2, dispatcher.dispatchCount.get())
    }

    // -------------------------------------------------------------------------
    // 7. ACTION_CANCEL and drag handling on HoldTriggerTouchController
    // -------------------------------------------------------------------------

    @Test
    fun `7a draggable floating button drag never triggers playback and ACTION_CANCEL stops active hold`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val tapCount = AtomicInteger(0)
            val holdStarts = AtomicInteger(0)
            val holdStops = AtomicInteger(0)
            val dragMoves = AtomicInteger(0)
            val dragFinishes = AtomicInteger(0)
            var holdMode = true

            val controller = HoldTriggerTouchController(
                scope = scope,
                isDraggable = true,
                touchSlopPx = 12,
                holdStartDelayMs = 80L,
                isHoldModeEnabled = { holdMode },
                onTap = { tapCount.incrementAndGet() },
                onHoldStart = { holdStarts.incrementAndGet() },
                onHoldStop = { holdStops.incrementAndGet() },
                onDragMove = { _, _ -> dragMoves.incrementAndGet() },
                onDragFinished = { dragFinishes.incrementAndGet() }
            )

            // Drag immediately before hold delay expires -> MUST NOT start hold or tap
            controller.onActionDown(100f, 100f)
            delay(25L)
            controller.onActionMove(140f, 120f)
            delay(100L)
            controller.onActionUp()
            assertEquals(0, holdStarts.get())
            assertEquals(0, tapCount.get())
            assertTrue(dragMoves.get() > 0)
            assertEquals(1, dragFinishes.get())

            // Hold cleanly past delay -> starts hold, then ACTION_CANCEL stops hold immediately
            controller.onActionDown(200f, 200f)
            delay(120L)
            assertEquals(1, holdStarts.get())
            assertTrue(controller.isHoldActive)
            controller.onActionCancel()
            assertEquals(1, holdStops.get())
            assertFalse(controller.isHoldActive)

            // Hold cleanly past delay -> dragging away mid-hold also stops active hold
            controller.onActionDown(200f, 200f)
            delay(120L)
            assertEquals(2, holdStarts.get())
            controller.onActionMove(260f, 200f)
            assertEquals(2, holdStops.get())
            assertFalse(controller.isHoldActive)
            controller.onActionUp()

            // When Hold mode is OFF -> normal tap invokes onTap, drag does not
            holdMode = false
            controller.onActionDown(300f, 300f)
            controller.onActionUp()
            assertEquals(1, tapCount.get())
            assertEquals(2, holdStarts.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `7b non-draggable dock Play starts hold immediately on press and stops on release`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val starts = AtomicInteger(0)
            val stops = AtomicInteger(0)

            val dockPlay = HoldTriggerTouchController(
                scope = scope,
                isDraggable = false,
                touchSlopPx = 12,
                isHoldModeEnabled = { true },
                onTap = {},
                onHoldStart = { starts.incrementAndGet() },
                onHoldStop = { stops.incrementAndGet() }
            )

            dockPlay.onActionDown(50f, 50f)
            assertEquals("Non-draggable dock Play starts immediately (0ms delay)", 1, starts.get())
            assertTrue(dockPlay.isHoldActive)

            dockPlay.onActionUp()
            assertEquals(1, stops.get())
            assertFalse(dockPlay.isHoldActive)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 8. Volume Up key-down / key-up behavior and Volume Down emergency stop
    // -------------------------------------------------------------------------

    @Test
    fun `8 Volume Up tracks hold without duplicating on auto-repeat and preserves Volume Down STOP ALL`() {
        val controller = VolumeKeyController()
        val holdStarts = AtomicInteger(0)
        val holdStops = AtomicInteger(0)
        val emergencyStops = AtomicInteger(0)

        // When overlay is NOT active, Volume Up is NOT intercepted (normal phone volume works)
        val ignoredWhenInactive = controller.onKeyEvent(
            keyCode = VolumeKeyController.KEYCODE_VOLUME_UP,
            action = VolumeKeyController.ACTION_DOWN,
            repeatCount = 0,
            volumeDownStopEnabled = true,
            volumeUpHoldEnabled = true,
            isOverlayActive = false,
            isRecordingActive = false,
            isPlaybackOrCaptureActive = false,
            onEmergencyStop = { emergencyStops.incrementAndGet() },
            onVolumeUpHoldStart = { holdStarts.incrementAndGet() },
            onVolumeUpHoldStop = { holdStops.incrementAndGet() }
        )
        assertFalse(ignoredWhenInactive)
        assertEquals(0, holdStarts.get())

        // While recording, Volume Up is NOT intercepted
        val ignoredWhileRecording = controller.onKeyEvent(
            keyCode = VolumeKeyController.KEYCODE_VOLUME_UP,
            action = VolumeKeyController.ACTION_DOWN,
            repeatCount = 0,
            volumeDownStopEnabled = true,
            volumeUpHoldEnabled = true,
            isOverlayActive = true,
            isRecordingActive = true,
            isPlaybackOrCaptureActive = false,
            onEmergencyStop = { emergencyStops.incrementAndGet() },
            onVolumeUpHoldStart = { holdStarts.incrementAndGet() },
            onVolumeUpHoldStop = { holdStops.incrementAndGet() }
        )
        assertFalse(ignoredWhileRecording)
        assertEquals(0, holdStarts.get())

        // Initial press while dock is active -> starts hold once and consumes key
        val initialDown = controller.onKeyEvent(
            keyCode = VolumeKeyController.KEYCODE_VOLUME_UP,
            action = VolumeKeyController.ACTION_DOWN,
            repeatCount = 0,
            volumeDownStopEnabled = true,
            volumeUpHoldEnabled = true,
            isOverlayActive = true,
            isRecordingActive = false,
            isPlaybackOrCaptureActive = false,
            onEmergencyStop = { emergencyStops.incrementAndGet() },
            onVolumeUpHoldStart = { holdStarts.incrementAndGet() },
            onVolumeUpHoldStop = { holdStops.incrementAndGet() }
        )
        assertTrue(initialDown)
        assertTrue(controller.isVolumeUpHeld)
        assertEquals(1, holdStarts.get())

        // Repeated OS ACTION_DOWN events -> consumed, NEVER trigger another hold start
        repeat(5) { repeatIdx ->
            val repeated = controller.onKeyEvent(
                keyCode = VolumeKeyController.KEYCODE_VOLUME_UP,
                action = VolumeKeyController.ACTION_DOWN,
                repeatCount = repeatIdx + 1,
                volumeDownStopEnabled = true,
                volumeUpHoldEnabled = true,
                isOverlayActive = true,
                isRecordingActive = false,
                isPlaybackOrCaptureActive = true,
                onEmergencyStop = { emergencyStops.incrementAndGet() },
                onVolumeUpHoldStart = { holdStarts.incrementAndGet() },
                onVolumeUpHoldStop = { holdStops.incrementAndGet() }
            )
            assertTrue(repeated)
        }
        assertEquals(1, holdStarts.get())

        // Release Volume Up -> stops hold once and consumes key
        val upConsumed = controller.onKeyEvent(
            keyCode = VolumeKeyController.KEYCODE_VOLUME_UP,
            action = VolumeKeyController.ACTION_UP,
            repeatCount = 0,
            volumeDownStopEnabled = true,
            volumeUpHoldEnabled = true,
            isOverlayActive = true,
            isRecordingActive = false,
            isPlaybackOrCaptureActive = true,
            onEmergencyStop = { emergencyStops.incrementAndGet() },
            onVolumeUpHoldStart = { holdStarts.incrementAndGet() },
            onVolumeUpHoldStop = { holdStops.incrementAndGet() }
        )
        assertTrue(upConsumed)
        assertFalse(controller.isVolumeUpHeld)
        assertEquals(1, holdStops.get())

        // Volume Down while Volume Up is held triggers Emergency STOP ALL and clears held state
        controller.onKeyEvent(
            keyCode = VolumeKeyController.KEYCODE_VOLUME_UP,
            action = VolumeKeyController.ACTION_DOWN,
            repeatCount = 0,
            volumeDownStopEnabled = true,
            volumeUpHoldEnabled = true,
            isOverlayActive = true,
            isRecordingActive = false,
            isPlaybackOrCaptureActive = false,
            onEmergencyStop = { emergencyStops.incrementAndGet() },
            onVolumeUpHoldStart = { holdStarts.incrementAndGet() },
            onVolumeUpHoldStop = { holdStops.incrementAndGet() }
        )
        assertTrue(controller.isVolumeUpHeld)

        val emergencyHandled = controller.onKeyEvent(
            keyCode = VolumeKeyController.KEYCODE_VOLUME_DOWN,
            action = VolumeKeyController.ACTION_DOWN,
            repeatCount = 0,
            volumeDownStopEnabled = true,
            volumeUpHoldEnabled = true,
            isOverlayActive = true,
            isRecordingActive = false,
            isPlaybackOrCaptureActive = true,
            onEmergencyStop = { emergencyStops.incrementAndGet() },
            onVolumeUpHoldStart = { holdStarts.incrementAndGet() },
            onVolumeUpHoldStop = { holdStops.incrementAndGet() }
        )
        assertTrue(emergencyHandled)
        assertFalse(controller.isVolumeUpHeld)
        assertEquals(1, emergencyStops.get())
    }

    // -------------------------------------------------------------------------
    // 9. Existing RepeatMode and JSON backward compatibility
    // -------------------------------------------------------------------------

    @Test
    fun `9 JSON serialization round-trips all RepeatModes and preserves legacy v1 JSON compatibility`() {
        val macros = listOf(
            sampleMacro(id = 1L, name = "Once Macro", repeatMode = RepeatMode.ONCE),
            sampleMacro(id = 2L, name = "Count Macro", repeatMode = RepeatMode.COUNT).copy(repeatCount = 5),
            sampleMacro(id = 3L, name = "Infinite Macro", repeatMode = RepeatMode.INFINITE),
            sampleMacro(id = 4L, name = "Hold Macro", repeatMode = RepeatMode.HOLD_TO_REPEAT)
        )

        val json = MacroJsonSerializer.exportMacrosToJson(macros)
        val imported = MacroJsonSerializer.importMacrosFromJson(json).getOrThrow()

        assertEquals(4, imported.size)
        assertEquals(RepeatMode.ONCE, imported[0].repeatMode)
        assertEquals(RepeatMode.COUNT, imported[1].repeatMode)
        assertEquals(5, imported[1].repeatCount)
        assertEquals(RepeatMode.INFINITE, imported[2].repeatMode)
        assertEquals(RepeatMode.HOLD_TO_REPEAT, imported[3].repeatMode)

        // Legacy v1.0 JSON snippet (unknown future/legacy keys tolerated, ONCE/COUNT/INFINITE intact)
        val legacyJson = """
            {
              "schemaVersion": 1,
              "exportedAt": 1700000000000,
              "macros": [
                {
                  "name": "Legacy Combo",
                  "recordedWidth": 1080,
                  "recordedHeight": 2400,
                  "defaultSpeed": 1.5,
                  "repeatMode": "COUNT",
                  "repeatCount": 3,
                  "strokes": [
                    {
                      "id": "legacy-1",
                      "fingerId": 0,
                      "startTimeMs": 0,
                      "durationMs": 50,
                      "gestureType": "TAP",
                      "points": [{"x": 540.0, "y": 1200.0, "relativeTimeMs": 0}]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        val legacyImported = MacroJsonSerializer.importMacrosFromJson(legacyJson).getOrThrow()
        assertEquals(1, legacyImported.size)
        assertEquals("Legacy Combo", legacyImported.first().name)
        assertEquals(RepeatMode.COUNT, legacyImported.first().repeatMode)
        assertEquals(3, legacyImported.first().repeatCount)
    }

    // -------------------------------------------------------------------------
    // 10. STOP ALL and Accessibility disconnection during Hold-to-Repeat
    // -------------------------------------------------------------------------

    @Test
    fun `10 accessibility disconnection during HOLD_TO_REPEAT halts cleanly with Error state`() = runBlocking {
        val connected = AtomicBoolean(true)
        val dispatcher = FakeDispatcher(connected = connected) { idx, _ ->
            if (idx == 2) {
                connected.set(false)
            }
            GestureDispatchOutcome.Completed
        }
        val engine = PlaybackEngine(dispatcher = dispatcher, coroutineDispatcher = Dispatchers.Default)

        engine.playMacro(
            macro = sampleMacro(repeatMode = RepeatMode.HOLD_TO_REPEAT),
            targetWidth = 1080,
            targetHeight = 2400,
            speedOverride = 20.0f,
            repeatModeOverride = RepeatMode.HOLD_TO_REPEAT,
            turboZeroGap = true
        )

        var waited = 0
        while (engine.state.value !is PlaybackState.Error && waited < 50) {
            delay(10L)
            waited++
        }

        assertTrue("Expected Error state on Accessibility disconnect", engine.state.value is PlaybackState.Error)
        assertEquals(2, dispatcher.dispatchCount.get())
    }
}
