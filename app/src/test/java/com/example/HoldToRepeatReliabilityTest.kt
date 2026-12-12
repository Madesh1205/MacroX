package com.example

import android.view.MotionEvent
import android.view.Surface
import com.example.accessibility.GestureDispatchOutcome
import com.example.direct.DirectActivationChannel
import com.example.direct.DirectCapabilities
import com.example.direct.DirectConnectResult
import com.example.direct.DirectEngineClient
import com.example.direct.DirectHoldReleaseTracker
import com.example.direct.DirectPointerPoint
import com.example.direct.DirectTouchEventFrame
import com.example.direct.DockScreenBounds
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
import com.example.overlay.HoldTriggerTouchController
import com.example.playback.DispatchBatch
import com.example.playback.GestureBatchDispatcher
import com.example.playback.PlaybackEngine
import com.example.playback.PlaybackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class HoldToRepeatReliabilityTest {

    @Test
    fun protocolBParser_detectsPreExistingMotionlessFingerLiftViaOrphanTrackingIdAndBtnTouchUp() {
        val cal = TouchAxisCalibration("/dev/input/event3", 0, 1000, 0, 2000)
        val parser = ProtocolBParser(cal, 1080, 2400, Surface.ROTATION_0)

        // Finger was already pressed before getevent started -> lifts motionless (orphan TRACKING_ID -1)
        assertTrue(parser.feedLine("[  10.000000] EV_ABS       ABS_MT_TRACKING_ID   ffffffff").isEmpty())
        val frames1 = parser.feedLine("[  10.000100] EV_SYN       SYN_REPORT           00000000")
        assertEquals(1, frames1.size)
        assertEquals(MotionEvent.ACTION_UP, frames1[0].actionMasked)
        assertEquals(-1f, frames1[0].pointers[0].x, 0.01f)
        assertEquals(-1f, frames1[0].pointers[0].y, 0.01f)

        // Driver reporting only EV_KEY BTN_TOUCH UP (without TRACKING_ID)
        assertTrue(parser.feedLine("[  11.000000] EV_KEY       BTN_TOUCH            UP").isEmpty())
        val frames2 = parser.feedLine("[  11.000100] EV_SYN       SYN_REPORT           00000000")
        assertEquals(1, frames2.size)
        assertEquals(MotionEvent.ACTION_UP, frames2[0].actionMasked)
        assertEquals(ProtocolBParser.ALL_TOUCH_RELEASED_POINTER_ID, frames2[0].pointers[0].pointerId)
    }

    @Test
    fun directHoldReleaseTracker_keepsRepeatingWhenSecondGameFingerLifts_andStopsWhenHeldButtonFingerLifts() {
        val buttonBounds = DockScreenBounds(left = 900, top = 1600, right = 1020, bottom = 1720)
        val tracker = DirectHoldReleaseTracker(buttonBounds = buttonBounds, marginPx = 60f)

        // Left thumb touches game joystick far away from held button -> keep holding
        assertFalse(
            tracker.onHardwareFrame(
                DirectTouchEventFrame(
                    actionMasked = MotionEvent.ACTION_DOWN,
                    actionIndex = 0,
                    pointers = listOf(DirectPointerPoint(pointerId = 1, x = 180f, y = 1800f)),
                    eventTimeMs = 100L
                )
            )
        )

        // Left thumb lifts from game joystick while right thumb still motionless on button -> keep holding!
        assertFalse(
            tracker.onHardwareFrame(
                DirectTouchEventFrame(
                    actionMasked = MotionEvent.ACTION_UP,
                    actionIndex = 0,
                    pointers = listOf(DirectPointerPoint(pointerId = 1, x = 180f, y = 1800f)),
                    eventTimeMs = 150L
                )
            )
        )

        // Right thumb (pre-existing motionless slot 0) physically lifts -> MUST stop immediately!
        assertTrue(
            tracker.onHardwareFrame(
                DirectTouchEventFrame(
                    actionMasked = MotionEvent.ACTION_UP,
                    actionIndex = 0,
                    pointers = listOf(DirectPointerPoint(pointerId = 0, x = -1f, y = -1f)),
                    eventTimeMs = 220L
                )
            )
        )
    }

    @Test
    fun holdTriggerController_ignoresSyntheticActionCancelWhenHardwareMonitorActive_andStopsOnHardwareRelease() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val holdStarts = AtomicInteger(0)
                val holdStops = AtomicInteger(0)
                val hwMonitorActive = AtomicBoolean(true)

                val controller = HoldTriggerTouchController(
                    scope = scope,
                    isDraggable = true,
                    touchSlopPx = 12,
                    holdStartDelayMs = 40L,
                    isHoldModeEnabled = { true },
                    onTap = {},
                    onHoldStart = { holdStarts.incrementAndGet() },
                    onHoldStop = { holdStops.incrementAndGet() },
                    shouldIgnoreActionCancelWhileHolding = { hwMonitorActive.get() }
                )

                // Hold activates
                controller.onActionDown(950f, 1650f)
                delay(70L)
                assertEquals(1, holdStarts.get())
                assertTrue(controller.isHoldActive)

                // Synthetic ACTION_CANCEL caused by injected gesture -> MUST NOT stop hold while hw monitor is live
                controller.onActionCancel()
                assertTrue("Hold must stay active across synthetic ACTION_CANCEL", controller.isHoldActive)
                assertEquals(0, holdStops.get())

                // Physical finger lifts -> hardware monitor triggers onExternalCancel() -> stops immediately
                controller.onExternalCancel()
                assertFalse(controller.isHoldActive)
                assertEquals(1, holdStops.get())

                // When hardware monitor is NOT active (e.g. Accessibility mode), ACTION_CANCEL MUST still stop immediately
                hwMonitorActive.set(false)
                controller.onActionDown(950f, 1650f)
                delay(70L)
                assertEquals(2, holdStarts.get())
                controller.onActionCancel()
                assertFalse(controller.isHoldActive)
                assertEquals(2, holdStops.get())
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun holdTriggerController_toleratesSmallThumbJitterWhileActiveHold_butStillStopsOnDeliberateDragAway() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val holdStarts = AtomicInteger(0)
                val holdStops = AtomicInteger(0)
                val controller = HoldTriggerTouchController(
                    scope = scope,
                    isDraggable = true,
                    touchSlopPx = 12,
                    holdStartDelayMs = 30L,
                    isHoldModeEnabled = { true },
                    onTap = {},
                    onHoldStart = { holdStarts.incrementAndGet() },
                    onHoldStop = { holdStops.incrementAndGet() }
                )

                controller.onActionDown(500f, 500f)
                delay(60L)
                assertEquals(1, holdStarts.get())
                assertTrue(controller.isHoldActive)

                // Small 20px thumb shift while holding (> 12px slop, <= 36px active-hold slop) -> keeps holding!
                controller.onActionMove(520f, 515f)
                assertTrue("Small thumb shift during active hold must not cancel playback", controller.isHoldActive)
                assertEquals(0, holdStops.get())

                // Deliberate 50px drag away (> 36px) -> stops hold cleanly
                controller.onActionMove(550f, 500f)
                assertFalse(controller.isHoldActive)
                assertEquals(1, holdStops.get())
                controller.onActionUp()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun endToEndDirectModeHoldToRepeat_survivesActionCancel_repeatsContinuously_andStopsImmediatelyOnPhysicalFingerLift() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val token = DirectIpcProtocol.generateSessionToken()
            var emitRawLine: ((String) -> Unit)? = null
            val injectedDowns = AtomicInteger(0)
            val reachedFiveIterations = CountDownLatch(1)
            val syntheticCancelFired = AtomicBoolean(false)

            var controllerRef: HoldTriggerTouchController? = null

            val sink = object : DirectMotionEventSink {
                override val isAvailable: Boolean = true
                override val backendDescription: String = "TestHoldSink"
                override fun injectFrame(
                    downTimeMs: Long,
                    eventTimeMs: Long,
                    actionMasked: Int,
                    actionIndex: Int,
                    pointers: List<DirectPointerPoint>
                ): Boolean {
                    if (actionMasked == MotionEvent.ACTION_DOWN) {
                        val count = injectedDowns.incrementAndGet()
                        // Simulate Android InputDispatcher cancelling the overlay button touch on Iteration 1!
                        if (syntheticCancelFired.compareAndSet(false, true)) {
                            controllerRef?.onActionCancel()
                        }
                        if (count >= 5) {
                            reachedFiveIterations.countDown()
                        }
                    }
                    return true
                }
            }

            val rawSource = object : RawTouchStreamSource {
                override val calibration = TouchAxisCalibration("/dev/input/event5", 0, 1000, 0, 2000)
                override fun startReading(onLine: (String) -> Unit, onError: (String) -> Unit): Boolean {
                    emitRawLine = onLine
                    return true
                }
                override fun stopReading() {
                    emitRawLine = null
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
                        bootId = "hold-e2e"
                    )
                },
                touchInjector = DirectTouchInjector(
                    sink = sink,
                    clockMs = { System.nanoTime() / 1_000_000L },
                    sleepMs = { if (it > 0L) Thread.sleep(minOf(it, 2L)) }
                ),
                rawTouchSource = rawSource
            )
            val port = server.start()
            val client = DirectEngineClient(heartbeatIntervalMs = 0L, bootIdProvider = { "hold-e2e" })
            val router = PlaybackRouter(directEngine = client, directModeFeatureEnabled = true)
            val playbackEngine = PlaybackEngine(dispatcher = router, coroutineDispatcher = Dispatchers.Default)

            try {
                assertTrue(client.connect(port, token, DirectActivationChannel.USB_ADB) is DirectConnectResult.Connected)

                val hwMonitorActive = AtomicBoolean(false)
                val buttonBounds = DockScreenBounds(900, 1600, 1020, 1720)
                val tracker = DirectHoldReleaseTracker(buttonBounds = buttonBounds)
                val macro = MacroData(
                    id = 42L,
                    name = "Rapid Fire",
                    strokes = listOf(
                        GestureStroke(
                            fingerId = 0,
                            gestureType = GestureType.TAP,
                            startTimeMs = 0L,
                            durationMs = 5L,
                            points = listOf(TouchPoint(400f, 700f, 0L))
                        )
                    ),
                    recordedWidth = 1080,
                    recordedHeight = 2400,
                    repeatMode = RepeatMode.HOLD_TO_REPEAT
                )

                val controller = HoldTriggerTouchController(
                    scope = scope,
                    isDraggable = false,
                    touchSlopPx = 12,
                    holdStartDelayMs = 0L,
                    isHoldModeEnabled = { true },
                    onTap = {},
                    onHoldStart = {
                        // Start hardware release monitor first (exact FloatingOverlayService flow)
                        val started = runBlocking {
                            client.startCapture(
                                displayWidth = 1080,
                                displayHeight = 2400,
                                displayRotation = Surface.ROTATION_0,
                                onFrame = { frame ->
                                    if (tracker.onHardwareFrame(frame)) {
                                        hwMonitorActive.set(false)
                                        controllerRef?.onExternalCancel()
                                        playbackEngine.stopAll()
                                    }
                                },
                                onDisconnected = {
                                    hwMonitorActive.set(false)
                                    controllerRef?.onExternalCancel()
                                    playbackEngine.stopAll()
                                }
                            ).isSuccess
                        }
                        hwMonitorActive.set(started)
                        playbackEngine.playMacro(
                            macro = macro,
                            targetWidth = 1080,
                            targetHeight = 2400,
                            repeatModeOverride = RepeatMode.HOLD_TO_REPEAT,
                            turboZeroGap = true,
                            fromScreenTouchHold = true
                        )
                    },
                    onHoldStop = {
                        hwMonitorActive.set(false)
                        playbackEngine.stopAll()
                    },
                    shouldIgnoreActionCancelWhileHolding = { hwMonitorActive.get() }
                )
                controllerRef = controller

                // 1. User holds button -> synthetic ACTION_CANCEL happens on Iteration 1 -> MUST keep repeating!
                controller.onActionDown(950f, 1650f)
                assertTrue(
                    "Hold-to-Repeat must survive synthetic ACTION_CANCEL and repeat >= 5 times while held",
                    reachedFiveIterations.await(3, TimeUnit.SECONDS)
                )
                assertTrue(syntheticCancelFired.get())
                assertTrue(controller.isHoldActive)

                // 2. User physically lifts motionless finger on /dev/input/event5 -> MUST stop immediately!
                emitRawLine?.invoke("[  50.000000] EV_ABS       ABS_MT_TRACKING_ID   ffffffff")
                emitRawLine?.invoke("[  50.000100] EV_KEY       BTN_TOUCH            UP")
                emitRawLine?.invoke("[  50.000200] EV_SYN       SYN_REPORT           00000000")

                var waited = 0
                while ((controller.isHoldActive || playbackEngine.state.value is PlaybackState.Playing) && waited < 40) {
                    delay(25L)
                    waited++
                }
                assertFalse("Hold controller must stop immediately on physical lift", controller.isHoldActive)
                assertEquals(PlaybackState.Idle, playbackEngine.state.value)

                val countAtRelease = injectedDowns.get()
                delay(150L)
                assertEquals(
                    "No extra iterations should run after physical release",
                    countAtRelease,
                    injectedDowns.get()
                )
            } finally {
                playbackEngine.stopAll()
                client.close()
                server.stop()
                scope.cancel()
            }
        }

    @Test
    fun volumeUpHoldToRepeat_survivesTransientBatchCancel_andContinuesRepeatingUntilReleased() =
        runBlocking {
            val calls = AtomicInteger(0)
            val completedAfterCancel = CountDownLatch(3)

            val fakeDispatcher = object : GestureBatchDispatcher {
                override fun isConnected(): Boolean = true
                override fun maxStrokeCount(): Int = 10
                override fun maxGestureDurationMs(): Long = 60_000L
                override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome {
                    val n = calls.incrementAndGet()
                    // Simulate a transient thumb touch cancelling iteration 2 in Accessibility mode
                    if (n == 2) return GestureDispatchOutcome.Cancelled
                    if (n >= 3) completedAfterCancel.countDown()
                    delay(5L)
                    return GestureDispatchOutcome.Completed
                }
            }

            val engine = PlaybackEngine(dispatcher = fakeDispatcher, coroutineDispatcher = Dispatchers.Default)
            val macro = MacroData(
                id = 7L,
                name = "VolUp Hold",
                strokes = listOf(
                    GestureStroke(
                        fingerId = 0,
                        gestureType = GestureType.TAP,
                        startTimeMs = 0L,
                        durationMs = 10L,
                        points = listOf(TouchPoint(300f, 400f, 0L))
                    )
                ),
                recordedWidth = 1080,
                recordedHeight = 2400,
                repeatMode = RepeatMode.HOLD_TO_REPEAT
            )

            engine.playMacro(
                macro = macro,
                targetWidth = 1080,
                targetHeight = 2400,
                repeatModeOverride = RepeatMode.HOLD_TO_REPEAT,
                turboZeroGap = true,
                fromScreenTouchHold = false
            )

            assertTrue(
                "Volume Up Hold must survive transient Cancelled and continue repeating until released",
                completedAfterCancel.await(2, TimeUnit.SECONDS)
            )
            assertTrue(engine.state.value is PlaybackState.Playing)

            engine.stopAll()
            assertEquals(PlaybackState.Idle, engine.state.value)
        }
}
