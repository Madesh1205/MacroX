package com.example

import com.example.accessibility.GestureDispatchOutcome
import com.example.model.GestureStroke
import com.example.model.RecordingMode
import com.example.model.TouchPoint
import com.example.playback.DispatchBatch
import com.example.playback.GestureBatchDispatcher
import com.example.recording.LiveEchoOutcome
import com.example.recording.LiveTouchEchoCoordinator
import com.example.recording.OverlaySuspendResult
import com.example.recording.RecordingEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class LiveTouchEchoDeliveryTest {

    private class ControllableDispatcher(
        private val connected: AtomicBoolean = AtomicBoolean(true),
        private val gestureCapable: AtomicBoolean = AtomicBoolean(true),
        private val onDispatch: suspend (Int, DispatchBatch, String) -> GestureDispatchOutcome = { _, _, _ ->
            GestureDispatchOutcome.Completed
        }
    ) : GestureBatchDispatcher {
        val dispatchCount = AtomicInteger(0)
        val activeDispatches = AtomicInteger(0)
        val maxConcurrentDispatches = AtomicInteger(0)
        val receivedGestureIds = mutableListOf<String>()
        val dispatchedBatches = mutableListOf<DispatchBatch>()

        override fun isConnected(): Boolean = connected.get()
        override fun canDispatchGestures(): Boolean = connected.get() && gestureCapable.get()
        override fun maxStrokeCount(): Int = 10
        override fun maxGestureDurationMs(): Long = 60_000L

        override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome =
            dispatchBatch(batch, "")

        override suspend fun dispatchBatch(batch: DispatchBatch, gestureId: String): GestureDispatchOutcome {
            val idx = dispatchCount.incrementAndGet()
            val concurrent = activeDispatches.incrementAndGet()
            maxConcurrentDispatches.updateAndGet { prev -> maxOf(prev, concurrent) }
            synchronized(receivedGestureIds) { receivedGestureIds.add(gestureId) }
            synchronized(dispatchedBatches) { dispatchedBatches.add(batch) }
            return try {
                onDispatch(idx, batch, gestureId)
            } finally {
                activeDispatches.decrementAndGet()
            }
        }
    }

    private fun tapStroke(id: String, x: Float, y: Float, startMs: Long = 0L, durationMs: Long = 35L): GestureStroke =
        GestureStroke(
            id = id,
            fingerId = 0,
            startTimeMs = startMs,
            durationMs = durationMs,
            points = listOf(TouchPoint(x, y, 0L))
        )

    @Test
    fun `dispatchGesture returning false reports RejectedBySystem, restores overlay, and allows next gesture`() = runBlocking {
        val overlayTouchable = AtomicBoolean(true)
        val dispatcher = ControllableDispatcher { idx, _, _ ->
            assertFalse("Overlay MUST be non-touchable during dispatch", overlayTouchable.get())
            if (idx == 1) {
                GestureDispatchOutcome.Failed(
                    reason = "AccessibilityService.dispatchGesture() returned false.",
                    rejectedBySystem = true
                )
            } else {
                GestureDispatchOutcome.Completed
            }
        }

        val coordinator = LiveTouchEchoCoordinator(
            dispatcher = dispatcher,
            suspendCapture = {
                overlayTouchable.set(false)
                OverlaySuspendResult.Confirmed
            },
            restoreCapture = { overlayTouchable.set(true) }
        )

        val firstOutcome = coordinator.echoCompletedCluster(
            strokes = listOf(tapStroke("tap-1", 500f, 900f)),
            screenWidth = 1080,
            screenHeight = 2400,
            echoEnabled = true
        )

        assertTrue("Expected RejectedBySystem, got $firstOutcome", firstOutcome is LiveEchoOutcome.RejectedBySystem)
        val rejected = firstOutcome as LiveEchoOutcome.RejectedBySystem
        assertTrue(rejected.gestureId.startsWith("echo-1-"))
        assertTrue(rejected.reason.contains("returned false"))
        assertTrue("Overlay MUST be restored after dispatch rejection", overlayTouchable.get())
        assertFalse(coordinator.isEchoing)
        assertNotNull(coordinator.lastDiagnostic?.failureReason)

        // Next gesture proceeds cleanly without getting stuck
        val secondOutcome = coordinator.echoCompletedCluster(
            strokes = listOf(tapStroke("tap-2", 640f, 1020f)),
            screenWidth = 1080,
            screenHeight = 2400,
            echoEnabled = true
        )
        assertEquals(LiveEchoOutcome.Echoed, secondOutcome)
        assertTrue(overlayTouchable.get())
        assertEquals(2, dispatcher.dispatchCount.get())
    }

    @Test
    fun `onCancelled callback records failure with gestureId, preserves recorded gesture, and restores overlay`() = runBlocking {
        val clock = AtomicLong(1000L)
        val recordingEngine = RecordingEngine(clockProvider = { clock.get() })
        recordingEngine.prepareSession(RecordingMode.OVERLAY_CAPTURE, 1080, 2400, 1)
        recordingEngine.startRecording(1080, 2400, 1)

        var cluster: List<GestureStroke>? = null
        recordingEngine.setOnGestureClusterCompleted { cluster = it }
        recordingEngine.recordPointerDown(0, 420f, 880f, 1000L)
        clock.set(1045L)
        recordingEngine.recordPointerUp(0, 420f, 880f, 1045L)
        assertEquals(1, recordingEngine.state.value.recordedStrokes.size)

        val overlayTouchable = AtomicBoolean(true)
        val dispatcher = ControllableDispatcher { _, _, _ ->
            assertFalse(overlayTouchable.get())
            GestureDispatchOutcome.Cancelled
        }

        val coordinator = LiveTouchEchoCoordinator(
            dispatcher = dispatcher,
            suspendCapture = {
                overlayTouchable.set(false)
                OverlaySuspendResult.Confirmed
            },
            restoreCapture = { overlayTouchable.set(true) },
            onSuspendClock = { recordingEngine.suspendClockForEcho() },
            onResumeClock = { recordingEngine.resumeClockAfterEcho() }
        )

        val outcome = coordinator.echoCompletedCluster(
            strokes = cluster!!,
            screenWidth = 1080,
            screenHeight = 2400,
            echoEnabled = true
        )

        assertTrue("Expected Cancelled, got $outcome", outcome is LiveEchoOutcome.Cancelled)
        val cancelled = outcome as LiveEchoOutcome.Cancelled
        assertTrue(cancelled.gestureId.startsWith("echo-1-"))
        assertTrue(cancelled.reason.contains("onCancelled"))
        assertTrue("Overlay must be restored on cancellation", overlayTouchable.get())
        assertFalse(recordingEngine.isEchoSuspended)
        assertEquals("Original captured gesture must remain preserved", 1, recordingEngine.state.value.recordedStrokes.size)
    }

    @Test
    fun `delayed callback keeps overlay non-touchable until GestureResultCallback completes`() = runBlocking {
        val overlayTouchable = AtomicBoolean(true)
        val restoreCount = AtomicInteger(0)
        val dispatchStarted = CompletableDeferred<Unit>()
        val releaseCallback = CompletableDeferred<Unit>()

        val dispatcher = ControllableDispatcher { _, _, _ ->
            dispatchStarted.complete(Unit)
            releaseCallback.await()
            assertFalse("Overlay must STILL be non-touchable when delayed callback arrives", overlayTouchable.get())
            assertEquals("restoreCapture must NOT run before callback completes", 0, restoreCount.get())
            GestureDispatchOutcome.Completed
        }

        val coordinator = LiveTouchEchoCoordinator(
            dispatcher = dispatcher,
            suspendCapture = {
                overlayTouchable.set(false)
                OverlaySuspendResult.Confirmed
            },
            restoreCapture = {
                restoreCount.incrementAndGet()
                overlayTouchable.set(true)
            },
            callbackTimeoutBufferMs = 2_000L
        )

        val echoDeferred = async(Dispatchers.Default) {
            coordinator.echoCompletedCluster(
                strokes = listOf(tapStroke("delayed-1", 700f, 500f)),
                screenWidth = 1080,
                screenHeight = 2400,
                echoEnabled = true
            )
        }

        dispatchStarted.await()
        delay(180L)
        assertFalse("Overlay must remain non-touchable during delayed callback", overlayTouchable.get())
        assertEquals(0, restoreCount.get())
        assertTrue(coordinator.isEchoing)

        releaseCallback.complete(Unit)
        assertEquals(LiveEchoOutcome.Echoed, echoDeferred.await())
        assertTrue("Overlay must be restored immediately after callback completes", overlayTouchable.get())
        assertEquals(1, restoreCount.get())
        assertFalse(coordinator.isEchoing)
    }

    @Test
    fun `overlapping echo request is rejected without interrupting active echo or restoring overlay early`() = runBlocking {
        val overlayTouchable = AtomicBoolean(true)
        val restoreCalls = AtomicInteger(0)
        val firstDispatchStarted = CompletableDeferred<Unit>()
        val finishFirst = CompletableDeferred<Unit>()

        val dispatcher = ControllableDispatcher { _, _, _ ->
            firstDispatchStarted.complete(Unit)
            finishFirst.await()
            assertFalse("Active echo overlay must stay non-touchable", overlayTouchable.get())
            GestureDispatchOutcome.Completed
        }

        val coordinator = LiveTouchEchoCoordinator(
            dispatcher = dispatcher,
            suspendCapture = {
                overlayTouchable.set(false)
                OverlaySuspendResult.Confirmed
            },
            restoreCapture = {
                restoreCalls.incrementAndGet()
                overlayTouchable.set(true)
            }
        )

        val firstJob = async(Dispatchers.Default) {
            coordinator.echoCompletedCluster(
                strokes = listOf(tapStroke("first", 300f, 400f)),
                screenWidth = 1080,
                screenHeight = 2400,
                echoEnabled = true
            )
        }

        firstDispatchStarted.await()

        val overlappingOutcome = coordinator.echoCompletedCluster(
            strokes = listOf(tapStroke("overlap", 600f, 800f)),
            screenWidth = 1080,
            screenHeight = 2400,
            echoEnabled = true
        )

        assertEquals(LiveEchoOutcome.SkippedAlreadyEchoing, overlappingOutcome)
        assertFalse("Overlapping rejection must NOT restore active echo's overlay", overlayTouchable.get())
        assertEquals(0, restoreCalls.get())
        assertEquals(1, dispatcher.dispatchCount.get())

        finishFirst.complete(Unit)
        assertEquals(LiveEchoOutcome.Echoed, firstJob.await())
        assertTrue(overlayTouchable.get())
        assertEquals(1, restoreCalls.get())
        assertEquals(1, dispatcher.maxConcurrentDispatches.get())
    }

    @Test
    fun `overlay update failure aborts before dispatchGesture, restores state, and allows subsequent echo`() = runBlocking {
        val overlayTouchable = AtomicBoolean(true)
        val restoreCalls = AtomicInteger(0)
        val resumeClockCalls = AtomicInteger(0)
        val failFirstOverlayUpdate = AtomicBoolean(true)
        val dispatcher = ControllableDispatcher()

        val coordinator = LiveTouchEchoCoordinator(
            dispatcher = dispatcher,
            suspendCapture = {
                if (failFirstOverlayUpdate.getAndSet(false)) {
                    OverlaySuspendResult.Failed("WindowManager.updateViewLayout failed: View not attached")
                } else {
                    overlayTouchable.set(false)
                    OverlaySuspendResult.Confirmed
                }
            },
            restoreCapture = {
                restoreCalls.incrementAndGet()
                overlayTouchable.set(true)
            },
            onSuspendClock = {},
            onResumeClock = { resumeClockCalls.incrementAndGet() }
        )

        val failedOutcome = coordinator.echoCompletedCluster(
            strokes = listOf(tapStroke("ov-fail", 500f, 500f)),
            screenWidth = 1080,
            screenHeight = 2400,
            echoEnabled = true
        )

        assertTrue("Expected OverlayUpdateFailed, got $failedOutcome", failedOutcome is LiveEchoOutcome.OverlayUpdateFailed)
        assertEquals("dispatchGesture MUST NOT be called if overlay update failed", 0, dispatcher.dispatchCount.get())
        assertEquals(1, restoreCalls.get())
        assertEquals(1, resumeClockCalls.get())
        assertTrue(overlayTouchable.get())
        assertFalse(coordinator.isEchoing)

        // Subsequent gesture recovers cleanly
        val okOutcome = coordinator.echoCompletedCluster(
            strokes = listOf(tapStroke("ov-ok", 520f, 520f)),
            screenWidth = 1080,
            screenHeight = 2400,
            echoEnabled = true
        )
        assertEquals(LiveEchoOutcome.Echoed, okOutcome)
        assertEquals(1, dispatcher.dispatchCount.get())
        assertTrue(overlayTouchable.get())
    }

    @Test
    fun `accessibility disconnection or missing gesture capability prevents dispatch and restores state`() = runBlocking {
        val connected = AtomicBoolean(true)
        val capable = AtomicBoolean(false)
        val suspendCalls = AtomicInteger(0)
        val dispatcher = ControllableDispatcher(connected = connected, gestureCapable = capable)

        val coordinator = LiveTouchEchoCoordinator(
            dispatcher = dispatcher,
            suspendCapture = {
                suspendCalls.incrementAndGet()
                OverlaySuspendResult.Confirmed
            },
            restoreCapture = {}
        )

        // Connected but lacks CAPABILITY_CAN_PERFORM_GESTURES
        val noCapability = coordinator.echoCompletedCluster(
            strokes = listOf(tapStroke("nocap", 400f, 400f)),
            screenWidth = 1080,
            screenHeight = 2400,
            echoEnabled = true
        )
        assertEquals(LiveEchoOutcome.SkippedDisconnected, noCapability)
        assertEquals(0, suspendCalls.get())
        assertEquals(0, dispatcher.dispatchCount.get())

        // Disconnect mid-multi-batch cluster: batch 1 completes, service disconnects before batch 2
        capable.set(true)
        val overlayTouchable = AtomicBoolean(true)
        val midDisconnectDispatcher = ControllableDispatcher(connected = connected, gestureCapable = capable) { idx, _, _ ->
            if (idx == 1) {
                connected.set(false)
            }
            GestureDispatchOutcome.Completed
        }
        val midCoordinator = LiveTouchEchoCoordinator(
            dispatcher = midDisconnectDispatcher,
            suspendCapture = {
                overlayTouchable.set(false)
                OverlaySuspendResult.Confirmed
            },
            restoreCapture = { overlayTouchable.set(true) }
        )

        // Two sequential strokes separated by 500ms -> planned as 2 distinct batches
        val twoBatchCluster = listOf(
            tapStroke("b1", 200f, 200f, startMs = 0L, durationMs = 30L),
            tapStroke("b2", 300f, 300f, startMs = 100L, durationMs = 30L)
        )
        val midOutcome = midCoordinator.echoCompletedCluster(
            strokes = twoBatchCluster,
            screenWidth = 1080,
            screenHeight = 2400,
            echoEnabled = true
        )
        assertEquals(LiveEchoOutcome.SkippedDisconnected, midOutcome)
        assertEquals(1, midDisconnectDispatcher.dispatchCount.get())
        assertTrue("Overlay MUST be restored on mid-cluster disconnect", overlayTouchable.get())
        assertFalse(midCoordinator.isEchoing)
    }

    @Test
    fun `missing GestureResultCallback triggers safe timeout, restores overlay, and unblocks next gesture`() = runBlocking {
        val overlayTouchable = AtomicBoolean(true)
        val restoreCount = AtomicInteger(0)
        val resumeClockCount = AtomicInteger(0)

        val dispatcher = ControllableDispatcher { idx, _, _ ->
            if (idx == 1) {
                // Simulate Android 12 OEM never invoking onCompleted() or onCancelled()
                delay(10_000L)
            }
            GestureDispatchOutcome.Completed
        }

        val coordinator = LiveTouchEchoCoordinator(
            dispatcher = dispatcher,
            suspendCapture = {
                overlayTouchable.set(false)
                OverlaySuspendResult.Confirmed
            },
            restoreCapture = {
                restoreCount.incrementAndGet()
                overlayTouchable.set(true)
            },
            onSuspendClock = {},
            onResumeClock = { resumeClockCount.incrementAndGet() },
            callbackTimeoutBufferMs = 150L
        )

        val timedOutOutcome = coordinator.echoCompletedCluster(
            strokes = listOf(tapStroke("hung-1", 450f, 900f, durationMs = 30L)),
            screenWidth = 1080,
            screenHeight = 2400,
            echoEnabled = true
        )

        assertTrue("Expected TimedOut, got $timedOutOutcome", timedOutOutcome is LiveEchoOutcome.TimedOut)
        val timedOut = timedOutOutcome as LiveEchoOutcome.TimedOut
        assertTrue(timedOut.gestureId.startsWith("echo-1-"))
        assertTrue("Overlay MUST be restored after timeout", overlayTouchable.get())
        assertEquals(1, restoreCount.get())
        assertEquals(1, resumeClockCount.get())
        assertFalse(coordinator.isEchoing)

        // Next gesture succeeds normally after timeout recovery
        val nextOutcome = coordinator.echoCompletedCluster(
            strokes = listOf(tapStroke("after-timeout", 550f, 950f, durationMs = 30L)),
            screenWidth = 1080,
            screenHeight = 2400,
            echoEnabled = true
        )
        assertEquals(LiveEchoOutcome.Echoed, nextOutcome)
        assertTrue(overlayTouchable.get())
        assertEquals(2, dispatcher.dispatchCount.get())
    }

    @Test
    fun `rapid consecutive gestures execute serially in FIFO order with zero overlap and landscape bounds preserved`() = runBlocking {
        val overlayTouchable = AtomicBoolean(true)
        val deliveredXs = mutableListOf<Float>()

        val dispatcher = ControllableDispatcher { _, batch, _ ->
            assertFalse("Overlay must be non-touchable for every serialized echo", overlayTouchable.get())
            delay(25L)
            synchronized(deliveredXs) {
                deliveredXs.add(batch.strokes.first().points.first().x)
            }
            GestureDispatchOutcome.Completed
        }

        val coordinator = LiveTouchEchoCoordinator(
            dispatcher = dispatcher,
            suspendCapture = {
                overlayTouchable.set(false)
                OverlaySuspendResult.Confirmed
            },
            restoreCapture = { overlayTouchable.set(true) }
        )

        // Verify Android 12 landscape rotation display-bounds reconciliation (stale portrait 1080x2400 -> 2400x1080)
        val (landscapeW, landscapeH) = LiveTouchEchoCoordinator.resolveDisplayBounds(
            rawWidthPx = 1080,
            rawHeightPx = 2400,
            isLandscape = true
        )
        assertEquals(2400, landscapeW)
        assertEquals(1080, landscapeH)

        // Fire 3 rapid consecutive gestures targeting the right side of a landscape game screen
        val targets = listOf(1850f, 2050f, 2240f)
        val results = mutableListOf<LiveEchoOutcome>()
        val jobs = targets.mapIndexed { i, x ->
            launch(Dispatchers.Default) {
                val res = coordinator.echoClusterSerialized(
                    strokes = listOf(tapStroke("rapid-$i", x, 540f)),
                    screenWidth = landscapeW,
                    screenHeight = landscapeH,
                    echoEnabled = true
                )
                synchronized(results) { results.add(res) }
            }
        }
        jobs.forEach { it.join() }

        assertEquals(3, results.size)
        assertTrue("All 3 rapid consecutive gestures must echo cleanly", results.all { it == LiveEchoOutcome.Echoed })
        assertEquals("Echoes must NEVER overlap concurrently", 1, dispatcher.maxConcurrentDispatches.get())
        assertEquals(3, dispatcher.dispatchCount.get())
        assertEquals(targets.toSet(), deliveredXs.toSet())
        assertTrue("Overlay must be restored after final serialized gesture", overlayTouchable.get())
        assertFalse(coordinator.isEchoing)
    }
}
