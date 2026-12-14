package com.example

import android.accessibilityservice.AccessibilityServiceInfo
import android.view.InputDevice
import android.view.MotionEvent
import com.example.accessibility.AccessibilityMotionCaptureController
import com.example.accessibility.GestureDispatchOutcome
import com.example.accessibility.MotionCaptureServiceAdapter
import com.example.accessibility.MotionCaptureServiceInfoSnapshot
import com.example.accessibility.MotionCaptureToggleResult
import com.example.accessibility.MotionEventRouteDecision
import com.example.model.GestureType
import com.example.model.RecordingMode
import com.example.playback.DispatchBatch
import com.example.playback.GestureBatchDispatcher
import com.example.recording.LiveEchoOutcome
import com.example.recording.LiveTouchEchoCoordinator
import com.example.recording.OverlaySuspendResult
import com.example.recording.RecordingEngine
import com.example.recording.RecordingEngine.PointerSample
import com.example.recording.RecordingStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class AccessibilityMotionCaptureTest {

    private class FakeMotionServiceAdapter(
        override var apiLevel: Int = 34,
        override var isServiceConnected: Boolean = true,
        override var isTouchExplorationActive: Boolean = false,
        var flags: Int = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS,
        var capabilities: Int = AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES,
        var motionEventSources: Int = 0,
        var failApply: Boolean = false,
        var dropTouchscreenOnReadback: Boolean = false
    ) : MotionCaptureServiceAdapter {
        val applyCalls = AtomicInteger(0)
        val appliedHistory = mutableListOf<Pair<Int, Int>>()

        override fun getServiceInfoSnapshot(): MotionCaptureServiceInfoSnapshot? {
            if (!isServiceConnected) return null
            return MotionCaptureServiceInfoSnapshot(
                flags = flags,
                capabilities = capabilities,
                motionEventSources = motionEventSources
            )
        }

        override fun applyServiceInfo(flags: Int, motionEventSources: Int): Boolean {
            applyCalls.incrementAndGet()
            if (failApply) return false
            this.flags = flags
            this.motionEventSources = if (dropTouchscreenOnReadback) 0 else motionEventSources
            appliedHistory.add(flags to motionEventSources)
            return true
        }
    }

    private class RecordingFakeDispatcher : GestureBatchDispatcher {
        val dispatchCount = AtomicInteger(0)
        override fun isConnected(): Boolean = true
        override fun canDispatchGestures(): Boolean = true
        override fun maxStrokeCount(): Int = 10
        override fun maxGestureDurationMs(): Long = 60_000L
        override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome {
            dispatchCount.incrementAndGet()
            return GestureDispatchOutcome.Completed
        }
    }

    // -------------------------------------------------------------------------
    // 1. Android 14 touchscreen source registration & idempotent setServiceInfo
    // -------------------------------------------------------------------------

    @Test
    fun `Android 14 registers SOURCE_TOUCHSCREEN idempotently without spamming setServiceInfo`() {
        val adapter = FakeMotionServiceAdapter(apiLevel = 34, isServiceConnected = true)
        val controller = AccessibilityMotionCaptureController(adapter)

        // onServiceConnected initializes with sources=0 (no redundant apply since already 0)
        val initResult = controller.onServiceConnected()
        assertTrue(initResult is MotionCaptureToggleResult.Applied)
        assertEquals(0, adapter.motionEventSources)
        assertEquals(0, adapter.applyCalls.get())

        // Enabling touchscreen capture applies SOURCE_TOUCHSCREEN exactly once
        val enableResult = controller.setTouchscreenCaptureEnabled(true)
        assertTrue(enableResult is MotionCaptureToggleResult.Applied)
        val applied = enableResult as MotionCaptureToggleResult.Applied
        assertTrue(applied.enabled)
        assertTrue(applied.serviceInfoUpdated)
        assertEquals(InputDevice.SOURCE_TOUCHSCREEN, applied.appliedSourcesMask)
        assertEquals(InputDevice.SOURCE_TOUCHSCREEN, adapter.motionEventSources)
        assertEquals(1, adapter.applyCalls.get())
        assertTrue(controller.isCaptureActive)

        // Repeated calls (e.g. 100ms timer ticks or active trail updates) MUST NOT call setServiceInfo() again
        repeat(20) {
            val repeatResult = controller.setTouchscreenCaptureEnabled(true)
            assertTrue(repeatResult is MotionCaptureToggleResult.Applied)
            assertFalse((repeatResult as MotionCaptureToggleResult.Applied).serviceInfoUpdated)
        }
        assertEquals(
            "Idempotent enable MUST NOT spam setServiceInfo() and reset AccessibilityInputFilter",
            1,
            adapter.applyCalls.get()
        )

        // Disabling resets motionEventSources to 0 exactly once
        val disableResult = controller.setTouchscreenCaptureEnabled(false)
        assertTrue(disableResult is MotionCaptureToggleResult.Applied)
        assertEquals(0, adapter.motionEventSources)
        assertFalse(controller.isCaptureActive)
        assertEquals(2, adapter.applyCalls.get())
    }

    @Test
    fun `Android 13 and below rejects Accessibility Motion Capture registration`() {
        val adapter = FakeMotionServiceAdapter(apiLevel = 33, isServiceConnected = true)
        val controller = AccessibilityMotionCaptureController(adapter)

        val result = controller.setTouchscreenCaptureEnabled(true)
        assertTrue(result is MotionCaptureToggleResult.Rejected)
        assertEquals(0, adapter.applyCalls.get())
        assertFalse(controller.isCaptureActive)
    }

    // -------------------------------------------------------------------------
    // 2. Service configuration (no FLAG_REQUEST_TOUCH_EXPLORATION_MODE, connected check)
    // -------------------------------------------------------------------------

    @Test
    fun `service configuration strips FLAG_REQUEST_TOUCH_EXPLORATION_MODE and verifies connection`() {
        val adapter = FakeMotionServiceAdapter(
            apiLevel = 34,
            isServiceConnected = true,
            isTouchExplorationActive = true,
            flags = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS or
                AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
        )
        val controller = AccessibilityMotionCaptureController(adapter)

        val enableResult = controller.setTouchscreenCaptureEnabled(true)
        assertTrue(enableResult is MotionCaptureToggleResult.Applied)
        val applied = enableResult as MotionCaptureToggleResult.Applied
        assertTrue("System Touch Exploration conflict must be flagged", applied.touchExplorationWarning)
        assertEquals(
            "MacroX must NEVER retain FLAG_REQUEST_TOUCH_EXPLORATION_MODE",
            0,
            adapter.flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
        )
        assertEquals(
            "FLAG_REQUEST_FILTER_KEY_EVENTS must be preserved",
            AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS,
            adapter.flags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        )

        // Disconnected service must be rejected cleanly
        adapter.isServiceConnected = false
        val disconnectedResult = controller.setTouchscreenCaptureEnabled(true)
        assertTrue(disconnectedResult is MotionCaptureToggleResult.Rejected)
        assertFalse(controller.isCaptureActive)
    }

    // -------------------------------------------------------------------------
    // 3. Motion event callback delivery, filtering, toolbar routing & diagnostics
    // -------------------------------------------------------------------------

    @Test
    fun `motion event routing delivers touchscreen events, filters non-touchscreen, and handles toolbar cleanly`() {
        val adapter = FakeMotionServiceAdapter(apiLevel = 34, isServiceConnected = true)
        val controller = AccessibilityMotionCaptureController(adapter)
        controller.setTouchscreenCaptureEnabled(true)

        val toolbarHit: (Float, Float) -> Boolean = { x, y -> x in 0f..220f && y in 0f..80f }

        // Non-touchscreen source (mouse) is ignored
        val mouseDecision = controller.routeMotionEvent(
            source = InputDevice.SOURCE_MOUSE,
            actionMasked = MotionEvent.ACTION_DOWN,
            actionIndex = 0,
            pointerCount = 1,
            actionPointerId = 0,
            primaryPointerId = 0,
            rawX = 500f,
            rawY = 800f,
            isRecordingActive = true,
            isInToolbarBounds = toolbarHit
        )
        assertTrue(mouseDecision is MotionEventRouteDecision.Ignored)

        // Toolbar tap is consumed on DOWN/MOVE/UP without forwarding to RecordingEngine
        val tbDown = controller.routeMotionEvent(
            source = InputDevice.SOURCE_TOUCHSCREEN,
            actionMasked = MotionEvent.ACTION_DOWN,
            actionIndex = 0,
            pointerCount = 1,
            actionPointerId = 0,
            primaryPointerId = 0,
            rawX = 100f,
            rawY = 40f,
            isRecordingActive = true,
            isInToolbarBounds = toolbarHit
        )
        assertEquals(MotionEventRouteDecision.ConsumedByToolbar(triggerTap = false), tbDown)

        val tbUp = controller.routeMotionEvent(
            source = InputDevice.SOURCE_TOUCHSCREEN,
            actionMasked = MotionEvent.ACTION_UP,
            actionIndex = 0,
            pointerCount = 1,
            actionPointerId = 0,
            primaryPointerId = 0,
            rawX = 100f,
            rawY = 40f,
            isRecordingActive = true,
            isInToolbarBounds = toolbarHit
        )
        assertEquals(MotionEventRouteDecision.ConsumedByToolbar(triggerTap = true), tbUp)

        // Touchscreen event outside toolbar forwards to RecordingEngine
        val gameDown = controller.routeMotionEvent(
            source = InputDevice.SOURCE_TOUCHSCREEN,
            actionMasked = MotionEvent.ACTION_DOWN,
            actionIndex = 0,
            pointerCount = 1,
            actionPointerId = 0,
            primaryPointerId = 0,
            rawX = 540f,
            rawY = 1200f,
            isRecordingActive = true,
            isInToolbarBounds = toolbarHit
        )
        assertEquals(MotionEventRouteDecision.ForwardToRecorder, gameDown)

        val diag = controller.getDiagnostics()
        assertEquals(4L, diag.eventsReceivedCount)
        assertEquals(1L, diag.eventsForwardedCount)
        assertEquals(1L, diag.eventsFilteredOutCount)
        assertEquals(2L, diag.toolbarEventsConsumedCount)
        assertEquals(InputDevice.SOURCE_TOUCHSCREEN, diag.lastEventSource)
    }

    // -------------------------------------------------------------------------
    // 4. Rapid taps
    // -------------------------------------------------------------------------

    @Test
    fun `rapid taps are all captured in order without drops`() {
        val clock = AtomicLong(1_000L)
        val engine = RecordingEngine(clockProvider = { clock.get() })
        engine.prepareSession(RecordingMode.ACCESSIBILITY_MOTION, 1080, 2400, 1)
        engine.startRecording()

        val tapCount = 10
        var t = 1_000L
        for (i in 0 until tapCount) {
            val x = 200f + i * 60f
            val y = 900f + (i % 3) * 80f
            clock.set(t)
            engine.recordMotionFrame(MotionEvent.ACTION_DOWN, 0, listOf(PointerSample(0, x, y)), t)
            t += 25L
            clock.set(t)
            engine.recordMotionFrame(MotionEvent.ACTION_UP, 0, listOf(PointerSample(0, x, y)), t)
            t += 30L
        }

        val macro = engine.stopAndBuildMacro("Rapid Taps")
        assertNotNull(macro)
        assertEquals(tapCount, macro!!.strokes.size)
        macro.strokes.forEachIndexed { idx, stroke ->
            assertEquals(GestureType.TAP, stroke.gestureType)
            assertEquals(200f + idx * 60f, stroke.points.first().x, 0.1f)
            if (idx > 0) {
                assertTrue(
                    "Rapid tap #$idx startTimeMs must be monotonically increasing",
                    stroke.startTimeMs > macro.strokes[idx - 1].startTimeMs
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // 5. Swipes
    // -------------------------------------------------------------------------

    @Test
    fun `swipe motion events capture full path and classify as SWIPE`() {
        val clock = AtomicLong(2_000L)
        val engine = RecordingEngine(clockProvider = { clock.get() })
        engine.prepareSession(RecordingMode.ACCESSIBILITY_MOTION, 1080, 2400, 1)
        engine.startRecording()

        engine.recordMotionFrame(MotionEvent.ACTION_DOWN, 0, listOf(PointerSample(0, 200f, 1500f)), 2_000L)
        engine.recordMotionFrame(MotionEvent.ACTION_MOVE, 0, listOf(PointerSample(0, 350f, 1400f)), 2_030L)
        engine.recordMotionFrame(MotionEvent.ACTION_MOVE, 0, listOf(PointerSample(0, 520f, 1280f)), 2_060L)
        engine.recordMotionFrame(MotionEvent.ACTION_MOVE, 0, listOf(PointerSample(0, 740f, 1100f)), 2_095L)
        engine.recordMotionFrame(MotionEvent.ACTION_UP, 0, listOf(PointerSample(0, 820f, 1050f)), 2_120L)

        val macro = engine.stopAndBuildMacro("Swipe")
        assertNotNull(macro)
        assertEquals(1, macro!!.strokes.size)
        val swipe = macro.strokes.first()
        assertEquals(GestureType.SWIPE, swipe.gestureType)
        assertEquals(120L, swipe.durationMs)
        assertTrue("Swipe should preserve intermediate path points", swipe.points.size >= 4)
        assertEquals(200f, swipe.points.first().x, 0.1f)
        assertEquals(820f, swipe.points.last().x, 0.1f)
    }

    // -------------------------------------------------------------------------
    // 6 & 7. Multi-touch & Pointer ID preservation
    // -------------------------------------------------------------------------

    @Test
    fun `multi-touch preserves distinct pointer IDs and counts when fingers overlap and lift out of order`() {
        val clock = AtomicLong(5_000L)
        val engine = RecordingEngine(clockProvider = { clock.get() })
        engine.prepareSession(RecordingMode.ACCESSIBILITY_MOTION, 2400, 1080, 2)
        engine.startRecording()

        // Finger A (pointerId=7) down at left joystick
        engine.recordMotionFrame(
            actionMasked = MotionEvent.ACTION_DOWN,
            actionIndex = 0,
            pointers = listOf(PointerSample(pointerId = 7, rawX = 280f, rawY = 780f)),
            eventTimeMs = 5_000L
        )
        assertEquals(1, engine.state.value.activePointerCount)

        // Finger B (pointerId=12) down at right fire button while Finger A is still held
        engine.recordMotionFrame(
            actionMasked = MotionEvent.ACTION_POINTER_DOWN,
            actionIndex = 1,
            pointers = listOf(
                PointerSample(pointerId = 7, rawX = 290f, rawY = 760f),
                PointerSample(pointerId = 12, rawX = 2050f, rawY = 720f)
            ),
            eventTimeMs = 5_040L
        )
        assertEquals(2, engine.state.value.activePointerCount)

        // Both fingers move simultaneously
        engine.recordMotionFrame(
            actionMasked = MotionEvent.ACTION_MOVE,
            actionIndex = 0,
            pointers = listOf(
                PointerSample(pointerId = 7, rawX = 360f, rawY = 640f),
                PointerSample(pointerId = 12, rawX = 2060f, rawY = 710f)
            ),
            eventTimeMs = 5_080L
        )

        // Finger A (index 0, pointerId=7) lifts FIRST via ACTION_POINTER_UP while Finger B remains down
        engine.recordMotionFrame(
            actionMasked = MotionEvent.ACTION_POINTER_UP,
            actionIndex = 0,
            pointers = listOf(
                PointerSample(pointerId = 7, rawX = 410f, rawY = 580f),
                PointerSample(pointerId = 12, rawX = 2065f, rawY = 705f)
            ),
            eventTimeMs = 5_110L
        )
        assertEquals(1, engine.state.value.activePointerCount)

        // Finger B (pointerId=12) finally lifts via ACTION_UP
        engine.recordMotionFrame(
            actionMasked = MotionEvent.ACTION_UP,
            actionIndex = 0,
            pointers = listOf(PointerSample(pointerId = 12, rawX = 2065f, rawY = 705f)),
            eventTimeMs = 5_160L
        )
        assertEquals(0, engine.state.value.activePointerCount)

        val macro = engine.stopAndBuildMacro("Two Finger Move+Fire")
        assertNotNull(macro)
        assertEquals(2, macro!!.strokes.size)

        val fingerA = macro.strokes[0]
        val fingerB = macro.strokes[1]
        assertNotEquals("Overlapping pointers MUST preserve distinct finger IDs", fingerA.fingerId, fingerB.fingerId)
        assertEquals(0L, fingerA.startTimeMs)
        assertEquals(110L, fingerA.durationMs)
        assertEquals(GestureType.SWIPE, fingerA.gestureType)

        assertEquals(40L, fingerB.startTimeMs)
        assertEquals(120L, fingerB.durationMs)
        assertEquals(2050f, fingerB.points.first().x, 0.1f)
    }

    // -------------------------------------------------------------------------
    // 8. ACTION_CANCEL handling
    // -------------------------------------------------------------------------

    @Test
    fun `ACTION_CANCEL finalizes active strokes, clears active trails, and does not emit completed cluster`() {
        val clock = AtomicLong(3_000L)
        val engine = RecordingEngine(clockProvider = { clock.get() })
        val clusterCallbacks = AtomicInteger(0)
        engine.setOnGestureClusterCompleted { clusterCallbacks.incrementAndGet() }

        engine.prepareSession(RecordingMode.ACCESSIBILITY_MOTION, 1080, 2400, 1)
        engine.startRecording()

        engine.recordMotionFrame(MotionEvent.ACTION_DOWN, 0, listOf(PointerSample(0, 400f, 1000f)), 3_000L)
        engine.recordMotionFrame(MotionEvent.ACTION_MOVE, 0, listOf(PointerSample(0, 480f, 960f)), 3_040L)
        assertEquals(1, engine.state.value.activePointerCount)

        engine.recordMotionFrame(MotionEvent.ACTION_CANCEL, 0, listOf(PointerSample(0, 480f, 960f)), 3_070L)

        assertEquals("Active trails must be cleared on ACTION_CANCEL", 0, engine.state.value.activePointerCount)
        assertEquals("Cancelled gestures must not fire Live Touch Echo cluster callback", 0, clusterCallbacks.get())
        assertEquals(1, engine.state.value.strokeCount)
    }

    // -------------------------------------------------------------------------
    // 9. Event ordering and timestamps
    // -------------------------------------------------------------------------

    @Test
    fun `point relative timestamps stay strictly monotonic even if out-of-order timestamps arrive`() {
        val clock = AtomicLong(4_000L)
        val engine = RecordingEngine(clockProvider = { clock.get() })
        engine.prepareSession(RecordingMode.ACCESSIBILITY_MOTION, 1080, 2400, 1)
        engine.startRecording()

        engine.recordMotionFrame(MotionEvent.ACTION_DOWN, 0, listOf(PointerSample(0, 100f, 100f)), 4_000L)
        engine.recordMotionFrame(MotionEvent.ACTION_MOVE, 0, listOf(PointerSample(0, 160f, 100f)), 4_050L)
        // Out-of-order earlier historical timestamp (e.g. OEM driver jitter)
        engine.recordMotionFrame(MotionEvent.ACTION_MOVE, 0, listOf(PointerSample(0, 220f, 100f)), 4_030L)
        engine.recordMotionFrame(MotionEvent.ACTION_UP, 0, listOf(PointerSample(0, 290f, 100f)), 4_090L)

        val macro = engine.stopAndBuildMacro("Monotonic")
        assertNotNull(macro)
        val pts = macro!!.strokes.first().points
        for (i in 1 until pts.size) {
            assertTrue(
                "Point #$i timestamp (${pts[i].relativeTimeMs}) must be >= previous (${pts[i - 1].relativeTimeMs})",
                pts[i].relativeTimeMs >= pts[i - 1].relativeTimeMs
            )
        }
    }

    // -------------------------------------------------------------------------
    // 10. No echo invocation in Accessibility Motion Capture
    // -------------------------------------------------------------------------

    @Test
    fun `Android 14 Accessibility Motion Capture NEVER invokes LiveTouchEchoCoordinator`() = runBlocking {
        val clock = AtomicLong(10_000L)
        val engine = RecordingEngine(clockProvider = { clock.get() })
        val dispatcher = RecordingFakeDispatcher()
        val suspendCalls = AtomicInteger(0)

        val echoCoordinator = LiveTouchEchoCoordinator(
            dispatcher = dispatcher,
            suspendCapture = {
                suspendCalls.incrementAndGet()
                OverlaySuspendResult.Confirmed
            },
            restoreCapture = {}
        )

        // Mirrors FloatingOverlayService.enterRecordingMode() isolation rule:
        val mode = RecordingMode.ACCESSIBILITY_MOTION
        engine.prepareSession(mode, 1080, 2400, 1)
        if (mode == RecordingMode.OVERLAY_CAPTURE) {
            engine.setOnGestureClusterCompleted { cluster ->
                runBlocking {
                    echoCoordinator.echoClusterSerialized(cluster, 1080, 2400, echoEnabled = true)
                }
            }
        } else {
            engine.setOnGestureClusterCompleted(null)
        }
        engine.startRecording()

        // Perform taps & swipes
        engine.recordMotionFrame(MotionEvent.ACTION_DOWN, 0, listOf(PointerSample(0, 500f, 900f)), 10_000L)
        engine.recordMotionFrame(MotionEvent.ACTION_UP, 0, listOf(PointerSample(0, 500f, 900f)), 10_040L)
        engine.recordMotionFrame(MotionEvent.ACTION_DOWN, 0, listOf(PointerSample(0, 300f, 1200f)), 10_100L)
        engine.recordMotionFrame(MotionEvent.ACTION_MOVE, 0, listOf(PointerSample(0, 600f, 1200f)), 10_150L)
        engine.recordMotionFrame(MotionEvent.ACTION_UP, 0, listOf(PointerSample(0, 700f, 1200f)), 10_190L)

        assertEquals(2, engine.state.value.strokeCount)
        assertEquals("LiveTouchEchoCoordinator MUST NOT dispatch in Accessibility Motion Capture", 0, dispatcher.dispatchCount.get())
        assertEquals("Overlay suspend MUST NOT run in Accessibility Motion Capture", 0, suspendCalls.get())
        assertFalse(engine.isEchoSuspended)
        assertFalse(echoCoordinator.isEchoing)
    }

    // -------------------------------------------------------------------------
    // 11. Android 12 Overlay Touch Pad compatibility (independent pipeline intact)
    // -------------------------------------------------------------------------

    @Test
    fun `Android 12 Overlay Touch Pad remains independent and delivers Live Touch Echo cleanly`() = runBlocking {
        val clock = AtomicLong(20_000L)
        val engine = RecordingEngine(clockProvider = { clock.get() })
        val dispatcher = RecordingFakeDispatcher()
        val overlayTouchable = AtomicBoolean(true)
        val echoOutcomes = mutableListOf<LiveEchoOutcome>()

        val echoCoordinator = LiveTouchEchoCoordinator(
            dispatcher = dispatcher,
            suspendCapture = {
                overlayTouchable.set(false)
                OverlaySuspendResult.Confirmed
            },
            restoreCapture = { overlayTouchable.set(true) },
            onSuspendClock = { engine.suspendClockForEcho() },
            onResumeClock = { engine.resumeClockAfterEcho() }
        )

        val mode = RecordingMode.OVERLAY_CAPTURE
        engine.prepareSession(mode, 2400, 1080, 2)
        engine.setOnGestureClusterCompleted { cluster ->
            val outcome = runBlocking {
                echoCoordinator.echoClusterSerialized(
                    strokes = cluster,
                    screenWidth = 2400,
                    screenHeight = 1080,
                    echoEnabled = true
                )
            }
            echoOutcomes.add(outcome)
        }
        engine.startRecording()

        // Gesture 1: tap
        engine.recordMotionFrame(MotionEvent.ACTION_DOWN, 0, listOf(PointerSample(0, 1920f, 820f)), 20_000L)
        engine.recordMotionFrame(MotionEvent.ACTION_UP, 0, listOf(PointerSample(0, 1920f, 820f)), 20_035L)

        // Gesture 2: swipe
        engine.recordMotionFrame(MotionEvent.ACTION_DOWN, 0, listOf(PointerSample(0, 400f, 700f)), 20_100L)
        engine.recordMotionFrame(MotionEvent.ACTION_MOVE, 0, listOf(PointerSample(0, 620f, 680f)), 20_140L)
        engine.recordMotionFrame(MotionEvent.ACTION_UP, 0, listOf(PointerSample(0, 740f, 660f)), 20_180L)

        assertEquals(2, engine.state.value.strokeCount)
        assertEquals(2, dispatcher.dispatchCount.get())
        assertEquals(listOf(LiveEchoOutcome.Echoed, LiveEchoOutcome.Echoed), echoOutcomes)
        assertTrue("Overlay touchability must be restored after echo", overlayTouchable.get())
        assertFalse(engine.isEchoSuspended)
        assertEquals(RecordingStatus.RECORDING, engine.state.value.status)
    }

    @Test
    fun `hover and scroll actions are ignored and zero-event diagnostic explains Touch Exploration or 0-event delivery`() {
        val adapter = FakeMotionServiceAdapter(
            apiLevel = 34,
            isServiceConnected = true,
            isTouchExplorationActive = true
        )
        val controller = AccessibilityMotionCaptureController(adapter)
        controller.setTouchscreenCaptureEnabled(true)

        val hoverDecision = controller.routeMotionEvent(
            source = InputDevice.SOURCE_TOUCHSCREEN,
            actionMasked = MotionEvent.ACTION_HOVER_MOVE,
            actionIndex = 0,
            pointerCount = 1,
            actionPointerId = 0,
            primaryPointerId = 0,
            rawX = 500f,
            rawY = 800f,
            isRecordingActive = true,
            isInToolbarBounds = { _, _ -> false }
        )
        assertTrue("Hover events must be ignored rather than forwarded", hoverDecision is MotionEventRouteDecision.Ignored)
        assertTrue(
            "Touch Exploration diagnostic should mention TalkBack / Touch Exploration",
            controller.getDiagnostics().formatZeroEventHint().contains("Touch Exploration", ignoreCase = true)
        )

        adapter.isTouchExplorationActive = false
        assertTrue(
            "Filtered-only diagnostic should report received count",
            controller.getDiagnostics().formatZeroEventHint().contains("received 1 event", ignoreCase = true)
        )
    }
}
