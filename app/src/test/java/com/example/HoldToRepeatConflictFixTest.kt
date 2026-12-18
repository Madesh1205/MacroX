package com.example

import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import com.example.accessibility.GestureDispatchOutcome
import com.example.direct.DirectActivationChannel
import com.example.direct.DirectCapabilities
import com.example.direct.DirectConnectResult
import com.example.direct.DirectConnectionState
import com.example.direct.DirectEngineClient
import com.example.direct.DirectHoldReleaseTracker
import com.example.direct.DirectMultiHoldReleaseTracker
import com.example.direct.DirectPointerPoint
import com.example.direct.DirectTouchEventFrame
import com.example.direct.DockScreenBounds
import com.example.direct.HoldTriggerKey
import com.example.direct.PlaybackRouter
import com.example.direct.capture.ProtocolBParser
import com.example.direct.capture.TouchAxisCalibration
import com.example.direct.helper.DirectHelperServer
import com.example.direct.helper.DirectMotionEventSink
import com.example.direct.helper.DirectTouchInjector
import com.example.direct.helper.RawTouchStreamSource
import com.example.direct.protocol.DirectIpcProtocol
import com.example.model.GestureStroke
import com.example.model.GestureType
import com.example.model.MacroData
import com.example.model.RepeatMode
import com.example.model.TouchPoint
import com.example.overlay.FloatingButtonTapOutcome
import com.example.overlay.FloatingMacroButtonToggleController
import com.example.overlay.FloatingOverlayService
import com.example.overlay.HoldPlaybackSessionCoordinator
import com.example.overlay.HoldTriggerTouchController
import com.example.playback.DispatchBatch
import com.example.playback.GestureBatchDispatcher
import com.example.playback.PlaybackEngine
import com.example.playback.PlaybackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HoldToRepeatConflictFixTest {

    private fun buildTapMacro(
        id: Long,
        name: String,
        x: Float = 400f,
        y: Float = 700f,
        repeatMode: RepeatMode = RepeatMode.HOLD_TO_REPEAT
    ): MacroData = MacroData(
        id = id,
        name = name,
        strokes = listOf(
            GestureStroke(
                fingerId = 0,
                gestureType = GestureType.TAP,
                startTimeMs = 0L,
                durationMs = 5L,
                points = listOf(TouchPoint(x, y, 0L))
            )
        ),
        recordedWidth = 1080,
        recordedHeight = 2400,
        repeatMode = repeatMode
    )

    private fun buildMultitouchMacro(id: Long, name: String): MacroData = MacroData(
        id = id,
        name = name,
        strokes = listOf(
            GestureStroke(
                fingerId = 0,
                gestureType = GestureType.TAP,
                startTimeMs = 0L,
                durationMs = 15L,
                points = listOf(TouchPoint(200f, 500f, 0L), TouchPoint(200f, 500f, 15L))
            ),
            GestureStroke(
                fingerId = 1,
                gestureType = GestureType.SWIPE,
                startTimeMs = 0L,
                durationMs = 30L,
                points = listOf(TouchPoint(300f, 600f, 0L), TouchPoint(500f, 600f, 30L))
            ),
            GestureStroke(
                fingerId = 2,
                gestureType = GestureType.LONG_PRESS,
                startTimeMs = 5L,
                durationMs = 25L,
                points = listOf(TouchPoint(700f, 900f, 0L), TouchPoint(700f, 900f, 25L))
            )
        ),
        recordedWidth = 1080,
        recordedHeight = 2400,
        repeatMode = RepeatMode.HOLD_TO_REPEAT
    )

    // -------------------------------------------------------------------------
    // RC-1: Pending-hold window must survive synthetic ACTION_CANCEL in Direct Mode
    // -------------------------------------------------------------------------

    @Test
    fun holdTriggerController_survivesSyntheticActionCancelDuringDragDisambiguationWindow_whenHardwareMonitorProtected() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val pressDowns = AtomicInteger(0)
                val pressEndedWithoutHold = AtomicInteger(0)
                val holdStarts = AtomicInteger(0)
                val holdStops = AtomicInteger(0)
                val holdActivatedLatch = CountDownLatch(1)
                val hwMonitorProtected = AtomicBoolean(true)

                val controller = HoldTriggerTouchController(
                    scope = scope,
                    isDraggable = true,
                    touchSlopPx = 12,
                    holdStartDelayMs = 80L,
                    isHoldModeEnabled = { true },
                    onTap = {},
                    onHoldStart = {
                        holdStarts.incrementAndGet()
                        holdActivatedLatch.countDown()
                    },
                    onHoldStop = { holdStops.incrementAndGet() },
                    shouldIgnoreActionCancelWhileHolding = { hwMonitorProtected.get() },
                    onPressDown = { pressDowns.incrementAndGet() },
                    onPressEndedWithoutHold = { pressEndedWithoutHold.incrementAndGet() }
                )

                // User presses floating hold button while another macro is ALREADY injecting touches.
                controller.onActionDown(920f, 1540f)
                assertEquals(1, pressDowns.get())
                assertFalse("Hold must not fire before drag-disambiguation delay", controller.isHoldActive)

                // 15ms later (inside the 80ms delay window!), InputDispatcher sends synthetic ACTION_CANCEL.
                delay(15L)
                controller.onActionCancel()
                assertTrue(
                    "Controller must remember view touch was cancelled in favor of hardware monitoring",
                    controller.isAwaitingHardwareAfterViewCancel
                )

                // After remaining delay elapses, Hold-to-Repeat MUST still activate!
                assertTrue(
                    "Hold must activate after delay despite synthetic ACTION_CANCEL during pending window",
                    holdActivatedLatch.await(2, TimeUnit.SECONDS)
                )
                assertTrue(controller.isHoldActive)
                assertEquals(1, holdStarts.get())
                assertEquals(0, holdStops.get())
                assertEquals(0, pressEndedWithoutHold.get())

                // Physical lift arrives via hardware monitor -> stops cleanly
                controller.onExternalCancel()
                assertFalse(controller.isHoldActive)
                assertFalse(controller.isAwaitingHardwareAfterViewCancel)
                assertEquals(1, holdStops.get())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun holdTriggerController_earlyLiftDuringPendingWindowAfterCancel_cleansUpWithoutStartingHold() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val holdStarts = AtomicInteger(0)
                val holdStops = AtomicInteger(0)
                val pressEndedWithoutHold = AtomicInteger(0)

                val controller = HoldTriggerTouchController(
                    scope = scope,
                    isDraggable = true,
                    touchSlopPx = 12,
                    holdStartDelayMs = 90L,
                    isHoldModeEnabled = { true },
                    onTap = {},
                    onHoldStart = { holdStarts.incrementAndGet() },
                    onHoldStop = { holdStops.incrementAndGet() },
                    shouldIgnoreActionCancelWhileHolding = { true },
                    onPressEndedWithoutHold = { pressEndedWithoutHold.incrementAndGet() }
                )

                controller.onActionDown(500f, 500f)
                delay(10L)
                controller.onActionCancel()
                assertTrue(controller.isAwaitingHardwareAfterViewCancel)

                // Physical lift detected BEFORE 90ms delay finishes
                controller.onExternalCancel()
                delay(120L)

                assertFalse(controller.isHoldActive)
                assertFalse(controller.isAwaitingHardwareAfterViewCancel)
                assertEquals("Early lift must never start hold", 0, holdStarts.get())
                assertEquals(0, holdStops.get())
                assertEquals("Must invoke onPressEndedWithoutHold so pending trigger registration is cleared", 1, pressEndedWithoutHold.get())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun accessibilityMode_actionCancelDuringPendingOrActiveHold_stopsImmediatelyWithoutOrphanedHold() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val holdStarts = AtomicInteger(0)
                val holdStops = AtomicInteger(0)
                val pressEndedWithoutHold = AtomicInteger(0)

                val controller = HoldTriggerTouchController(
                    scope = scope,
                    isDraggable = true,
                    touchSlopPx = 12,
                    holdStartDelayMs = 40L,
                    isHoldModeEnabled = { true },
                    onTap = {},
                    onHoldStart = { holdStarts.incrementAndGet() },
                    onHoldStop = { holdStops.incrementAndGet() },
                    shouldIgnoreActionCancelWhileHolding = { false }, // Accessibility mode
                    onPressEndedWithoutHold = { pressEndedWithoutHold.incrementAndGet() }
                )

                // 1. Cancel during pending window in Accessibility mode -> aborts cleanly
                controller.onActionDown(400f, 400f)
                delay(10L)
                controller.onActionCancel()
                delay(60L)
                assertFalse(controller.isHoldActive)
                assertEquals(0, holdStarts.get())
                assertEquals(1, pressEndedWithoutHold.get())

                // 2. Cancel during active hold in Accessibility mode -> stops immediately (never stuck)
                controller.onActionDown(400f, 400f)
                delay(70L)
                assertTrue(controller.isHoldActive)
                assertEquals(1, holdStarts.get())
                controller.onActionCancel()
                assertFalse(controller.isHoldActive)
                assertEquals(1, holdStops.get())
            } finally {
                scope.cancel()
            }
        }

    // -------------------------------------------------------------------------
    // RC-4: Outside finger swiping near held button must NEVER hijack/stop hold
    // -------------------------------------------------------------------------

    @Test
    fun directHoldTrackers_outsideFingerMovingNearHeldButtonAndLifting_doesNotStopHeldButton() {
        val buttonBounds = DockScreenBounds(left = 900, top = 1600, right = 1020, bottom = 1720)
        val singleTracker = DirectHoldReleaseTracker(buttonBounds = buttonBounds, marginPx = 40f)
        val multiTracker = DirectMultiHoldReleaseTracker(defaultMarginPx = 40f)
        val btnKey = HoldTriggerKey.FloatingButton(1L)
        multiTracker.registerTrigger(btnKey, buttonBounds, marginPx = 40f)

        // Button finger pressed first (id=0)
        val downFrame = DirectTouchEventFrame(
            actionMasked = MotionEvent.ACTION_DOWN,
            actionIndex = 0,
            pointers = listOf(DirectPointerPoint(0, 960f, 1660f)),
            eventTimeMs = 10L
        )
        assertFalse(singleTracker.onHardwareFrame(downFrame))
        assertTrue(multiTracker.onHardwareFrame(downFrame).isEmpty())

        // Wait: now simulate second test with button pre-existing (unbound) + game swipe finger (id=1)
        val singlePreExisting = DirectHoldReleaseTracker(buttonBounds = buttonBounds, marginPx = 40f)
        val multiPreExisting = DirectMultiHoldReleaseTracker(defaultMarginPx = 40f)
        multiPreExisting.registerTrigger(btnKey, buttonBounds, marginPx = 40f)

        // Outside finger touches down at x=200, y=1200 -> classified as OUTSIDE
        val outsideDown = DirectTouchEventFrame(
            actionMasked = MotionEvent.ACTION_DOWN,
            actionIndex = 0,
            pointers = listOf(DirectPointerPoint(1, 200f, 1200f)),
            eventTimeMs = 20L
        )
        assertFalse(singlePreExisting.onHardwareFrame(outsideDown))
        assertTrue(multiPreExisting.onHardwareFrame(outsideDown).isEmpty())

        // Game swipe finger drags right up to x=910, y=1650 (inside button margin) and lifts!
        val outsideSwipeIntoMargin = DirectTouchEventFrame(
            actionMasked = MotionEvent.ACTION_MOVE,
            actionIndex = 0,
            pointers = listOf(DirectPointerPoint(1, 910f, 1650f)),
            eventTimeMs = 35L
        )
        assertFalse(singlePreExisting.onHardwareFrame(outsideSwipeIntoMargin))
        assertTrue(multiPreExisting.onHardwareFrame(outsideSwipeIntoMargin).isEmpty())

        val outsideUpNearButton = DirectTouchEventFrame(
            actionMasked = MotionEvent.ACTION_POINTER_UP,
            actionIndex = 0,
            pointers = listOf(DirectPointerPoint(1, 910f, 1650f)),
            eventTimeMs = 50L
        )
        assertFalse(
            "Single tracker must NOT promote outside swipe pointer to held button on MOVE/UP",
            singlePreExisting.onHardwareFrame(outsideUpNearButton)
        )
        assertTrue(
            "Multi tracker must NOT release held button when outside swipe lifts near button",
            multiPreExisting.onHardwareFrame(outsideUpNearButton).isEmpty()
        )
    }

    // -------------------------------------------------------------------------
    // RC-2: Multi-button concurrent Hold-to-Repeat + independent release
    // -------------------------------------------------------------------------

    @Test
    fun multiHoldTracker_andCoordinator_supportTwoConcurrentHoldButtonsAndIndependentRelease() =
        runBlocking {
            val macroADispatches = AtomicInteger(0)
            val macroBDispatches = AtomicInteger(0)
            val macroCDispatches = AtomicInteger(0)
            val dispatcher = object : GestureBatchDispatcher {
                override fun isConnected(): Boolean = true
                override fun maxStrokeCount(): Int = 10
                override fun maxBatchStrokeCount(): Int = 64
                override fun maxGestureDurationMs(): Long = 60_000L
                override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome =
                    dispatchBatch(batch, "")
                override suspend fun dispatchBatch(batch: DispatchBatch, gestureId: String): GestureDispatchOutcome {
                    when {
                        gestureId.startsWith("m1-") -> macroADispatches.incrementAndGet()
                        gestureId.startsWith("m2-") -> macroBDispatches.incrementAndGet()
                        gestureId.startsWith("m3-") -> macroCDispatches.incrementAndGet()
                    }
                    delay(15L)
                    return GestureDispatchOutcome.Completed
                }
            }

            val engine = PlaybackEngine(dispatcher = dispatcher, coroutineDispatcher = Dispatchers.Default)
            val coordinator = HoldPlaybackSessionCoordinator(engine)
            val tracker = DirectMultiHoldReleaseTracker(defaultMarginPx = 36f)
            val toggleController = FloatingMacroButtonToggleController(engine)

            val toggleMacroA = buildTapMacro(id = 1L, name = "Toggle A", repeatMode = RepeatMode.INFINITE)
            val holdMacroB = buildTapMacro(id = 2L, name = "Hold B", repeatMode = RepeatMode.HOLD_TO_REPEAT)
            val holdMacroC = buildTapMacro(id = 3L, name = "Hold C", repeatMode = RepeatMode.HOLD_TO_REPEAT)

            val btn1Toggle = 10L
            val btn2Hold = 20L
            val btn3Hold = 30L
            val bounds2 = DockScreenBounds(800, 1200, 900, 1300)
            val bounds3 = DockScreenBounds(800, 1500, 900, 1600)

            try {
                // 1. Toggle Macro A active on Button 1
                toggleController.onButtonPressDown(btn1Toggle, toggleMacroA.id)
                assertEquals(
                    FloatingButtonTapOutcome.STARTED,
                    toggleController.onButtonTapped(btn1Toggle, toggleMacroA, 1080, 2400, false)
                )

                // 2. Press Button 2 (Hold) + hardware pointer id=0
                tracker.registerTrigger(HoldTriggerKey.FloatingButton(btn2Hold), bounds2)
                assertTrue(
                    tracker.onHardwareFrame(
                        DirectTouchEventFrame(
                            actionMasked = MotionEvent.ACTION_DOWN,
                            actionIndex = 0,
                            pointers = listOf(DirectPointerPoint(0, 850f, 1250f)),
                            eventTimeMs = 100L
                        )
                    ).isEmpty()
                )
                assertTrue(
                    engine.startMacro(
                        holdMacroB, 1080, 2400,
                        buttonId = btn2Hold,
                        repeatModeOverride = RepeatMode.HOLD_TO_REPEAT,
                        fromScreenTouchHold = true,
                        allowConcurrentMacros = true
                    )
                )
                coordinator.onFloatingButtonHoldStarted(btn2Hold, holdMacroB.id)

                // 3. Simultaneously press Button 3 (Hold) + hardware pointer id=1 (capture already running)
                // Also verify Order B: hardware POINTER_DOWN arrives 1ms BEFORE registerTrigger!
                assertTrue(
                    tracker.onHardwareFrame(
                        DirectTouchEventFrame(
                            actionMasked = MotionEvent.ACTION_POINTER_DOWN,
                            actionIndex = 1,
                            pointers = listOf(
                                DirectPointerPoint(0, 850f, 1250f),
                                DirectPointerPoint(1, 850f, 1550f)
                            ),
                            eventTimeMs = 120L
                        )
                    ).isEmpty()
                )
                tracker.registerTrigger(HoldTriggerKey.FloatingButton(btn3Hold), bounds3)
                assertTrue(
                    engine.startMacro(
                        holdMacroC, 1080, 2400,
                        buttonId = btn3Hold,
                        repeatModeOverride = RepeatMode.HOLD_TO_REPEAT,
                        fromScreenTouchHold = true,
                        allowConcurrentMacros = true
                    )
                )
                coordinator.onFloatingButtonHoldStarted(btn3Hold, holdMacroC.id)

                delay(60L)
                assertTrue(engine.isPlayingMacro(toggleMacroA.id))
                assertTrue(engine.isPlayingMacro(holdMacroB.id))
                assertTrue(engine.isPlayingMacro(holdMacroC.id))

                // 4. Release Button 2 (pointer id=0 lifts while pointer id=1 stays pressed on Button 3)
                val releasedFirst = tracker.onHardwareFrame(
                    DirectTouchEventFrame(
                        actionMasked = MotionEvent.ACTION_POINTER_UP,
                        actionIndex = 0,
                        pointers = listOf(
                            DirectPointerPoint(0, 850f, 1250f),
                            DirectPointerPoint(1, 850f, 1550f)
                        ),
                        eventTimeMs = 180L
                    )
                )
                assertEquals(listOf(HoldTriggerKey.FloatingButton(btn2Hold)), releasedFirst)
                coordinator.onFloatingButtonHoldStopped(btn2Hold)

                assertFalse("Hold B must stop", engine.isPlayingMacro(holdMacroB.id))
                assertTrue("Hold C must keep running independently", engine.isPlayingMacro(holdMacroC.id))
                assertTrue("Toggle A must keep running independently", engine.isPlayingMacro(toggleMacroA.id))

                val cBefore = macroCDispatches.get()
                val deadline = System.currentTimeMillis() + 1_500L
                while (macroCDispatches.get() <= cBefore && System.currentTimeMillis() < deadline) {
                    delay(15L)
                }
                assertTrue("Hold C must keep repeating after Hold B stops", macroCDispatches.get() > cBefore)

                // 5. Release Button 3 (pointer id=1 lifts)
                val releasedSecond = tracker.onHardwareFrame(
                    DirectTouchEventFrame(
                        actionMasked = MotionEvent.ACTION_UP,
                        actionIndex = 0,
                        pointers = listOf(DirectPointerPoint(1, 850f, 1550f)),
                        eventTimeMs = 260L
                    )
                )
                assertEquals(listOf(HoldTriggerKey.FloatingButton(btn3Hold)), releasedSecond)
                coordinator.onFloatingButtonHoldStopped(btn3Hold)

                assertFalse("Hold C must stop", engine.isPlayingMacro(holdMacroC.id))
                assertTrue("Toggle A must still be running", engine.isPlayingMacro(toggleMacroA.id))

                // 6. Toggle Button 1 stops Toggle A
                toggleController.onButtonPressDown(btn1Toggle, toggleMacroA.id)
                assertEquals(
                    FloatingButtonTapOutcome.STOPPED,
                    toggleController.onButtonTapped(btn1Toggle, toggleMacroA, 1080, 2400, false)
                )
                assertFalse(engine.isPlayingMacro(toggleMacroA.id))
            } finally {
                engine.stopAll()
            }
        }

    // -------------------------------------------------------------------------
    // RC-5: Same-macro collision guard & RC-7: Engine-stop reconciliation
    // -------------------------------------------------------------------------

    @Test
    fun sameMacroCollisionOnSecondHoldButton_neverStopsOriginalOwner_andEngineInterruptionReconcilesHoldState() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val dispatchCalls = AtomicInteger(0)
            val failCancelNext = AtomicBoolean(false)
            val dispatcher = object : GestureBatchDispatcher {
                override fun isConnected(): Boolean = true
                override fun maxStrokeCount(): Int = 10
                override fun maxGestureDurationMs(): Long = 60_000L
                override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome {
                    dispatchCalls.incrementAndGet()
                    if (failCancelNext.get()) {
                        return GestureDispatchOutcome.Cancelled
                    }
                    delay(20L)
                    return GestureDispatchOutcome.Completed
                }
            }
            val engine = PlaybackEngine(dispatcher = dispatcher, coroutineDispatcher = Dispatchers.Default)
            val coordinator = HoldPlaybackSessionCoordinator(engine)
            val sharedMacro = buildTapMacro(id = 77L, name = "Shared Macro", repeatMode = RepeatMode.HOLD_TO_REPEAT)

            try {
                // Button 1 owns sharedMacro
                assertTrue(
                    engine.startMacro(
                        sharedMacro, 1080, 2400,
                        buttonId = 1L,
                        repeatModeOverride = RepeatMode.HOLD_TO_REPEAT,
                        fromScreenTouchHold = true,
                        allowConcurrentMacros = true
                    )
                )
                coordinator.onFloatingButtonHoldStarted(buttonId = 1L, macroId = sharedMacro.id)

                // Button 2 also targets sharedMacro -> startMacro returns false (duplicate guard)
                val startedSecond = engine.startMacro(
                    sharedMacro, 1080, 2400,
                    buttonId = 2L,
                    repeatModeOverride = RepeatMode.HOLD_TO_REPEAT,
                    fromScreenTouchHold = true,
                    allowConcurrentMacros = true
                )
                assertFalse("Duplicate instance of same macro must be rejected", startedSecond)

                // Stopping Button 2 without fallbackMacroId MUST NOT stop Button 1's active macro
                coordinator.onFloatingButtonHoldStopped(buttonId = 2L)
                assertTrue(
                    "Unowned Button 2 stop must NOT stop Button 1's macro",
                    engine.isPlayingMacro(sharedMacro.id)
                )

                // Now simulate Accessibility interruption stopping sharedMacro inside PlaybackEngine
                val controller1 = HoldTriggerTouchController(
                    scope = scope,
                    isDraggable = true,
                    touchSlopPx = 12,
                    holdStartDelayMs = 10L,
                    isHoldModeEnabled = { true },
                    onTap = {},
                    onHoldStart = {},
                    onHoldStop = { coordinator.onFloatingButtonHoldStopped(buttonId = 1L) }
                )
                controller1.onActionDown(100f, 100f)
                delay(30L)
                assertTrue(controller1.isHoldActive)

                failCancelNext.set(true)
                val deadline = System.currentTimeMillis() + 1_500L
                while (engine.isPlayingMacro(sharedMacro.id) && System.currentTimeMillis() < deadline) {
                    delay(15L)
                }
                assertFalse(engine.isPlayingMacro(sharedMacro.id))

                // Orphan reconciliation resets controller1 cleanly
                val orphaned = coordinator.findOrphanedHeldButtons(engine.activePlaybacks.value.keys)
                assertEquals(listOf(1L), orphaned)
                orphaned.forEach { btnId ->
                    coordinator.onFloatingButtonHoldStoppedByEngine(btnId)
                    controller1.onExternalCancel()
                }
                assertFalse("Orphaned hold controller must reset when engine ends playback", controller1.isHoldActive)
            } finally {
                engine.stopAll()
                scope.cancel()
            }
        }

    // -------------------------------------------------------------------------
    // RC-3 + End-to-End Direct Mode: Start-while-injecting + Rapid Hold Cycles
    // + Multitouch + Zero Stuck Pointers
    // -------------------------------------------------------------------------

    @Test
    fun directModeE2E_holdPressedWhileAnotherMacroInjects_andRepeatedHoldCyclesLeaveZeroStuckPointers() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val token = DirectIpcProtocol.generateSessionToken()
            val emitRawLine = Collections.synchronizedList(mutableListOf<(String) -> Unit>())
            var rawLineCallback: ((String) -> Unit)? = null

            val activeInjectedPointerIds = Collections.synchronizedSet(HashSet<Int>())
            val maxInjectedDowns = AtomicInteger(0)
            val holdMacroInjectedCount = AtomicInteger(0)
            val toggleMacroInjectedCount = AtomicInteger(0)
            val holdStartInjectedLatch = AtomicBoolean(false)
            var currentCycleLatch = CountDownLatch(1)

            val sink = object : DirectMotionEventSink {
                override val isAvailable: Boolean = true
                override val backendDescription: String = "ConflictE2ESink"
                override fun injectFrame(
                    downTimeMs: Long,
                    eventTimeMs: Long,
                    actionMasked: Int,
                    actionIndex: Int,
                    pointers: List<DirectPointerPoint>
                ): Boolean {
                    synchronized(activeInjectedPointerIds) {
                        when (actionMasked) {
                            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                                pointers.getOrNull(actionIndex)?.let { pt ->
                                    activeInjectedPointerIds.add(pt.pointerId)
                                }
                                maxInjectedDowns.incrementAndGet()
                                // Identify toggle vs hold strokes by coordinate region
                                val p0 = pointers.getOrNull(actionIndex)
                                if (p0 != null && p0.x < 150f) {
                                    toggleMacroInjectedCount.incrementAndGet()
                                } else {
                                    if (holdMacroInjectedCount.incrementAndGet() >= 2 && holdStartInjectedLatch.get()) {
                                        currentCycleLatch.countDown()
                                    }
                                }
                            }
                            MotionEvent.ACTION_POINTER_UP -> {
                                pointers.getOrNull(actionIndex)?.let { pt ->
                                    activeInjectedPointerIds.remove(pt.pointerId)
                                }
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                activeInjectedPointerIds.clear()
                            }
                        }
                    }
                    return true
                }
            }

            val rawSource = object : RawTouchStreamSource {
                override val calibration = TouchAxisCalibration("/dev/input/event5", 0, 1000, 0, 2000)
                override fun startReading(onLine: (String) -> Unit, onError: (String) -> Unit): Boolean {
                    rawLineCallback = onLine
                    emitRawLine.add(onLine)
                    return true
                }
                override fun stopReading() {
                    rawLineCallback = null
                }
            }

            val server = DirectHelperServer(
                port = 0,
                sessionToken = token,
                capabilitiesProvider = {
                    DirectCapabilities(
                        canCaptureRawTouch = true,
                        canInjectDirectTouch = true,
                        helperUid = 2000,
                        bootId = "conflict-e2e"
                    )
                },
                touchInjector = DirectTouchInjector(
                    sink = sink,
                    clockMs = { System.nanoTime() / 1_000_000L },
                    sleepMs = { if (it > 0L) Thread.sleep(minOf(it, 1L)) }
                ),
                rawTouchSource = rawSource
            )
            val port = server.start()
            val client = DirectEngineClient(heartbeatIntervalMs = 0L, bootIdProvider = { "conflict-e2e" })
            val router = PlaybackRouter(directEngine = client, directModeFeatureEnabled = true)
            val engine = PlaybackEngine(dispatcher = router, coroutineDispatcher = Dispatchers.Default)
            val coordinator = HoldPlaybackSessionCoordinator(engine)
            val tracker = DirectMultiHoldReleaseTracker(defaultMarginPx = 36f)

            val toggleMacro = buildTapMacro(id = 10L, name = "ToggleTap", x = 80f, y = 200f, repeatMode = RepeatMode.INFINITE)
            val holdMultitouchMacro = buildMultitouchMacro(id = 20L, name = "MultitouchHold")
            val holdButtonBounds = DockScreenBounds(900, 1600, 1020, 1720)
            val holdBtnKey = HoldTriggerKey.FloatingButton(200L)

            try {
                assertTrue(client.connect(port, token, DirectActivationChannel.USB_ADB) is DirectConnectResult.Connected)

                // Start Toggle macro FIRST so touches are ALREADY being injected when Hold button is pressed!
                assertTrue(
                    engine.toggleMacro(
                        toggleMacro, 1080, 2400,
                        buttonId = 100L,
                        turboZeroGap = true
                    )
                )
                val toggleDeadline = System.currentTimeMillis() + 2_000L
                while (toggleMacroInjectedCount.get() < 2 && System.currentTimeMillis() < toggleDeadline) {
                    delay(10L)
                }
                assertTrue("Toggle macro must already be injecting touches", toggleMacroInjectedCount.get() >= 2)

                // Open shared hardware capture (simulating active hold-capable session)
                val disconnects = AtomicInteger(0)
                val captureRes = client.startCapture(
                    displayWidth = 1080,
                    displayHeight = 2400,
                    displayRotation = Surface.ROTATION_0,
                    onFrame = { frame ->
                        val released = tracker.onHardwareFrame(frame)
                        if (released.contains(holdBtnKey)) {
                            coordinator.onFloatingButtonHoldStopped(200L)
                        }
                    },
                    onDisconnected = { disconnects.incrementAndGet() }
                )
                assertTrue(captureRes.isSuccess)

                // Run 4 consecutive press-hold-cancel-release cycles while toggle macro keeps injecting!
                for (cycle in 1..4) {
                    holdMacroInjectedCount.set(0)
                    currentCycleLatch = CountDownLatch(1)
                    holdStartInjectedLatch.set(true)

                    lateinit var controllerRef: HoldTriggerTouchController
                    controllerRef = HoldTriggerTouchController(
                        scope = scope,
                        isDraggable = true,
                        touchSlopPx = 12,
                        holdStartDelayMs = 45L,
                        isHoldModeEnabled = { true },
                        onTap = {},
                        onPressDown = {
                            tracker.registerTrigger(holdBtnKey, holdButtonBounds)
                        },
                        onHoldStart = {
                            val ok = engine.startMacro(
                                holdMultitouchMacro, 1080, 2400,
                                buttonId = 200L,
                                repeatModeOverride = RepeatMode.HOLD_TO_REPEAT,
                                turboZeroGap = true,
                                fromScreenTouchHold = true,
                                allowConcurrentMacros = true
                            )
                            if (ok) {
                                coordinator.onFloatingButtonHoldStarted(200L, holdMultitouchMacro.id)
                            }
                        },
                        onHoldStop = {
                            tracker.unregisterTrigger(holdBtnKey)
                            coordinator.onFloatingButtonHoldStopped(200L)
                        },
                        shouldIgnoreActionCancelWhileHolding = {
                            client.status.value.state == DirectConnectionState.ACTIVE
                        }
                    )

                    // Simulate user touching button while toggle macro is actively injecting
                    controllerRef.onActionDown(960f, 1660f)
                    // Hardware touch down arrives on /dev/input/event5 + synthetic ACTION_CANCEL arrives at t=10ms!
                    rawLineCallback?.invoke("[  ${cycle}0.000000] EV_ABS       ABS_MT_SLOT          00000000")
                    rawLineCallback?.invoke("[  ${cycle}0.000010] EV_ABS       ABS_MT_TRACKING_ID   0000000${cycle}")
                    rawLineCallback?.invoke("[  ${cycle}0.000020] EV_ABS       ABS_MT_POSITION_X    00000378") // ~888/1000 * 1080 = 959px
                    rawLineCallback?.invoke("[  ${cycle}0.000030] EV_ABS       ABS_MT_POSITION_Y    00000568") // ~1384/2000 * 2400 = 1660px
                    rawLineCallback?.invoke("[  ${cycle}0.000040] EV_SYN       SYN_REPORT           00000000")
                    delay(10L)
                    controllerRef.onActionCancel()

                    assertTrue(
                        "Cycle $cycle: Hold multitouch macro must survive ACTION_CANCEL during delay and inject >=2 strokes",
                        currentCycleLatch.await(3, TimeUnit.SECONDS)
                    )
                    assertTrue(controllerRef.isHoldActive)
                    assertTrue(engine.isPlayingMacro(toggleMacro.id))
                    assertTrue(engine.isPlayingMacro(holdMultitouchMacro.id))

                    // Physical release on /dev/input/event5 -> stops ONLY hold macro, NOT toggle macro
                    rawLineCallback?.invoke("[  ${cycle}5.000000] EV_ABS       ABS_MT_SLOT          00000000")
                    rawLineCallback?.invoke("[  ${cycle}5.000010] EV_ABS       ABS_MT_TRACKING_ID   ffffffff")
                    rawLineCallback?.invoke("[  ${cycle}5.000020] EV_SYN       SYN_REPORT           00000000")

                    val releaseDeadline = System.currentTimeMillis() + 2_000L
                    while (engine.isPlayingMacro(holdMultitouchMacro.id) && System.currentTimeMillis() < releaseDeadline) {
                        delay(10L)
                    }
                    controllerRef.onExternalCancel()
                    assertFalse("Cycle $cycle: Hold macro must stop after release", engine.isPlayingMacro(holdMultitouchMacro.id))
                    assertTrue("Cycle $cycle: Toggle macro must keep running", engine.isPlayingMacro(toggleMacro.id))

                    // Test concurrent stopCapture + startCapture race does not kill Direct Mode!
                    val jobStop = scope.async { client.stopCapture() }
                    val jobStart = scope.async {
                        client.startCapture(
                            displayWidth = 1080,
                            displayHeight = 2400,
                            displayRotation = Surface.ROTATION_0,
                            onFrame = { frame ->
                                val released = tracker.onHardwareFrame(frame)
                                if (released.contains(holdBtnKey)) {
                                    coordinator.onFloatingButtonHoldStopped(200L)
                                }
                            },
                            onDisconnected = { disconnects.incrementAndGet() }
                        )
                    }
                    awaitAll(jobStop, jobStart)
                    assertEquals(DirectConnectionState.ACTIVE, client.status.value.state)
                }

                // Final STOP ALL / teardown must leave ZERO stuck injected pointers
                engine.stopAll()
                runBlocking {
                    client.cancelPlayback()
                    client.stopCapture()
                }
                delay(40L)
                synchronized(activeInjectedPointerIds) {
                    assertTrue(
                        "Zero injected pointers may remain stuck down after STOP ALL, found $activeInjectedPointerIds",
                        activeInjectedPointerIds.isEmpty()
                    )
                }
                assertEquals(0, disconnects.get())
            } finally {
                engine.stopAll()
                client.close()
                server.stop()
                scope.cancel()
            }
        }

    // -------------------------------------------------------------------------
    // RC-6: Overlay LayoutParams FLAG_SPLIT_TOUCH & lifecycle sanity
    // -------------------------------------------------------------------------

    @Test
    fun floatingOverlayService_overlayLayoutParamsIncludeSplitTouchFlag() {
        val controller = Robolectric.buildService(FloatingOverlayService::class.java).create()
        val service = controller.get()
        try {
            val method = FloatingOverlayService::class.java.getDeclaredMethod(
                "createOverlayLayoutParams",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            method.isAccessible = true
            val params = method.invoke(service, 100, 200) as WindowManager.LayoutParams

            assertTrue(
                "Overlay params must include FLAG_NOT_FOCUSABLE",
                (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0
            )
            assertTrue(
                "Overlay params must include FLAG_SPLIT_TOUCH so simultaneous overlay & game/button touches stay independent",
                (params.flags and WindowManager.LayoutParams.FLAG_SPLIT_TOUCH) != 0
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun accessibilityVolumeUpHoldRelease_stopsOnlyVolumeUpHoldMacro_keepingUnrelatedToggleMacroRunning() =
        runBlocking {
            val dispatcher = object : GestureBatchDispatcher {
                override fun isConnected(): Boolean = true
                override fun maxStrokeCount(): Int = 10
                override fun maxGestureDurationMs(): Long = 60_000L
                override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome {
                    delay(15L)
                    return GestureDispatchOutcome.Completed
                }
            }
            val isolatedEngine = PlaybackEngine(dispatcher = dispatcher, coroutineDispatcher = Dispatchers.Default)
            val coordinator = HoldPlaybackSessionCoordinator(isolatedEngine)
            val toggleMacro = buildTapMacro(id = 401L, name = "BG Toggle", repeatMode = RepeatMode.INFINITE)
            val volUpMacro = buildTapMacro(id = 402L, name = "VolUp Hold", repeatMode = RepeatMode.ONCE)

            val prevOverlay = com.example.overlay.OverlayServiceState.isMacroOverlayActive.value
            val prevRec = com.example.overlay.OverlayServiceState.isRecordingOverlayActive.value
            val prevVolUpEnabled = com.example.accessibility.AccessibilityServiceBridge.volumeUpHoldEnabled
            val serviceController = Robolectric.buildService(com.example.accessibility.GameMacroAccessibilityService::class.java).create()
            val service = serviceController.get()
            try {
                com.example.overlay.OverlayServiceState.setMacroOverlayActive(true)
                com.example.overlay.OverlayServiceState.setRecordingOverlayActive(false)
                com.example.accessibility.AccessibilityServiceBridge.volumeUpHoldEnabled = true

                com.example.accessibility.AccessibilityServiceBridge.registerVolumeUpHoldListeners(
                    onStart = {
                        if (isolatedEngine.startMacro(
                                volUpMacro, 1080, 2400,
                                repeatModeOverride = RepeatMode.HOLD_TO_REPEAT,
                                allowConcurrentMacros = true
                            )
                        ) {
                            coordinator.onVolumeUpHoldStarted(volUpMacro.id)
                        }
                    },
                    onStop = {
                        coordinator.onVolumeUpHoldStopped()
                    }
                )

                assertTrue(isolatedEngine.startMacro(toggleMacro, 1080, 2400, buttonId = 99L, allowConcurrentMacros = true))
                assertTrue(isolatedEngine.isPlayingMacro(toggleMacro.id))

                val onKeyEvent = com.example.accessibility.GameMacroAccessibilityService::class.java.getDeclaredMethod(
                    "onKeyEvent",
                    android.view.KeyEvent::class.java
                ).apply { isAccessible = true }

                val downHandled = onKeyEvent.invoke(
                    service,
                    android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_VOLUME_UP)
                ) as Boolean
                assertTrue(downHandled)
                assertTrue("Volume Up macro must be running while held", isolatedEngine.isPlayingMacro(volUpMacro.id))
                assertTrue("Unrelated toggle macro must remain running", isolatedEngine.isPlayingMacro(toggleMacro.id))

                val upHandled = onKeyEvent.invoke(
                    service,
                    android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_VOLUME_UP)
                ) as Boolean
                assertTrue(upHandled)
                assertFalse("Volume Up release must stop Volume Up's held macro", isolatedEngine.isPlayingMacro(volUpMacro.id))
                assertTrue("Volume Up release must NOT stop unrelated toggle macro", isolatedEngine.isPlayingMacro(toggleMacro.id))
            } finally {
                com.example.accessibility.AccessibilityServiceBridge.registerVolumeUpHoldListeners(null, null)
                com.example.accessibility.AccessibilityServiceBridge.volumeUpHoldEnabled = prevVolUpEnabled
                com.example.overlay.OverlayServiceState.setMacroOverlayActive(prevOverlay)
                com.example.overlay.OverlayServiceState.setRecordingOverlayActive(prevRec)
                isolatedEngine.stopAll()
                serviceController.destroy()
            }
        }

    @Test
    fun directTouchInjector_concurrentCancelNeverEmitsActionDownAfterActionCancel() = runBlocking {
        val lock = Any()
        val downPointerIds = HashSet<Int>()
        var cancelledViolation = false
        var cancelSeenInCurrentRun = false

        val sink = object : DirectMotionEventSink {
            override val isAvailable: Boolean = true
            override val backendDescription: String = "AtomicitySink"
            override fun injectFrame(
                downTimeMs: Long,
                eventTimeMs: Long,
                actionMasked: Int,
                actionIndex: Int,
                pointers: List<DirectPointerPoint>
            ): Boolean {
                synchronized(lock) {
                    when (actionMasked) {
                        MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                            if (cancelSeenInCurrentRun) {
                                cancelledViolation = true
                            }
                            pointers.getOrNull(actionIndex)?.let { downPointerIds.add(it.pointerId) }
                        }
                        MotionEvent.ACTION_POINTER_UP -> {
                            pointers.getOrNull(actionIndex)?.let { downPointerIds.remove(it.pointerId) }
                        }
                        MotionEvent.ACTION_UP -> {
                            downPointerIds.clear()
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            cancelSeenInCurrentRun = true
                            downPointerIds.clear()
                        }
                    }
                }
                return true
            }
        }

        val injector = DirectTouchInjector(
            sink = sink,
            clockMs = { System.nanoTime() / 1_000_000L },
            sleepMs = { if (it > 0L) Thread.sleep(1L) }
        )

        val strokes = listOf(
            com.example.direct.protocol.DirectInjectStroke(
                fingerId = 0,
                relativeStartTimeMs = 0L,
                durationMs = 18L,
                points = listOf(
                    com.example.direct.protocol.DirectInjectPoint(200f, 300f, 0L),
                    com.example.direct.protocol.DirectInjectPoint(250f, 350f, 18L)
                )
            ),
            com.example.direct.protocol.DirectInjectStroke(
                fingerId = 1,
                relativeStartTimeMs = 4L,
                durationMs = 18L,
                points = listOf(
                    com.example.direct.protocol.DirectInjectPoint(500f, 700f, 0L),
                    com.example.direct.protocol.DirectInjectPoint(550f, 750f, 18L)
                )
            )
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            repeat(25) { round ->
                synchronized(lock) {
                    cancelSeenInCurrentRun = false
                    downPointerIds.clear()
                }
                val gestureId = "race-macro-s$round"
                val injectJob = scope.async {
                    injector.injectBatch(strokes, gestureId = gestureId)
                }
                delay(((round % 5) + 1).toLong())
                injector.cancelGesture("race-macro-s$round")
                injectJob.await()
                assertFalse(
                    "Round $round: ACTION_DOWN must never be emitted after ACTION_CANCEL",
                    cancelledViolation
                )
                assertEquals(
                    "Round $round: activePointerCount must return to 0 after cancel",
                    0,
                    injector.activePointerCount
                )
                synchronized(lock) {
                    assertTrue(
                        "Round $round: sink pointer set must be empty after cancel",
                        downPointerIds.isEmpty()
                    )
                }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun floatingOverlayService_hasAnyHoldCapableTrigger_detectsPerButtonHoldOverride() {
        val controller = Robolectric.buildService(FloatingOverlayService::class.java).create()
        val service = controller.get()
        try {
            val viewField = FloatingOverlayService::class.java.getDeclaredField("floatingButtonViews").apply {
                isAccessible = true
            }
            @Suppress("UNCHECKED_CAST")
            val viewsMap = viewField.get(service) as MutableMap<Long, Any>

            val managedCls = Class.forName("com.example.overlay.FloatingOverlayService\$ManagedButtonView")
            val ctor = managedCls.declaredConstructors.first().apply { isAccessible = true }

            val settingsField = FloatingOverlayService::class.java.getDeclaredField("currentSettings").apply {
                isAccessible = true
            }
            settingsField.set(service, com.example.model.AppSettings(defaultRepeatMode = RepeatMode.ONCE))

            val macrosField = FloatingOverlayService::class.java.getDeclaredField("cachedMacrosById").apply {
                isAccessible = true
            }
            val onceMacro = buildTapMacro(id = 900L, name = "OnceMacro", repeatMode = RepeatMode.ONCE)
            macrosField.set(service, mapOf(900L to onceMacro))

            val btnConfig = com.example.model.FloatingButtonConfig(
                id = 55L,
                macroId = 900L,
                label = "H",
                triggerMode = com.example.model.FloatingButtonTriggerMode.HOLD_TO_REPEAT
            )
            val touchCtrl = HoldTriggerTouchController(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
                isDraggable = true,
                touchSlopPx = 12,
                holdStartDelayMs = 80L,
                isHoldModeEnabled = { true },
                onTap = {},
                onHoldStart = {},
                onHoldStop = {}
            )
            val tv = android.widget.TextView(service)
            val lp = WindowManager.LayoutParams()
            val managed = ctor.newInstance(btnConfig, tv, lp, touchCtrl)
            viewsMap[55L] = managed

            val hasHoldMethod = FloatingOverlayService::class.java.getDeclaredMethod("hasAnyHoldCapableTrigger").apply {
                isAccessible = true
            }
            val result = hasHoldMethod.invoke(service) as Boolean
            assertTrue(
                "hasAnyHoldCapableTrigger must return true when floating button overrides an ONCE macro to HOLD_TO_REPEAT",
                result
            )
        } finally {
            controller.destroy()
        }
    }
}
