package com.example

import android.view.MotionEvent
import com.example.accessibility.GestureDispatchOutcome
import com.example.direct.ActivePlaybackBackend
import com.example.direct.DirectActivationChannel
import com.example.direct.DirectCapabilities
import com.example.direct.DirectConnectResult
import com.example.direct.DirectEngineClient
import com.example.direct.DirectHoldReleaseTracker
import com.example.direct.DirectPointerPoint
import com.example.direct.DirectTouchEventFrame
import com.example.direct.PlaybackRouter
import com.example.direct.capture.ProtocolBParser
import com.example.direct.capture.TouchAxisCalibration
import com.example.direct.helper.DirectHelperServer
import com.example.direct.helper.DirectInjectResult
import com.example.direct.helper.DirectMotionEventSink
import com.example.direct.helper.DirectTouchInjector
import com.example.direct.protocol.DirectInjectPoint
import com.example.direct.protocol.DirectInjectStroke
import com.example.direct.protocol.DirectIpcProtocol
import com.example.direct.protocol.DirectParseResult
import com.example.model.GestureStroke
import com.example.model.GestureType
import com.example.model.MacroData
import com.example.model.RepeatMode
import com.example.model.TouchPoint
import com.example.direct.DockScreenBounds
import com.example.overlay.FloatingButtonTapOutcome
import com.example.overlay.FloatingMacroButtonToggleController
import com.example.playback.AccessibilityGestureBatchDispatcher
import com.example.playback.DispatchBatch
import com.example.playback.GestureBatchDispatcher
import com.example.playback.GestureScheduler
import com.example.playback.PlaybackEngine
import com.example.playback.PlaybackPlanResult
import com.example.playback.PlaybackState
import com.example.recording.RecordingEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MultitouchAndPlaybackInteractionTest {

    private data class RecordedInjectedFrame(
        val downTimeMs: Long,
        val eventTimeMs: Long,
        val actionMasked: Int,
        val actionIndex: Int,
        val pointers: List<DirectPointerPoint>
    )

    private class RecordingMotionSink : DirectMotionEventSink {
        override val isAvailable: Boolean = true
        override val backendDescription: String = "TestRecordingSink"
        val frames: MutableList<RecordedInjectedFrame> =
            Collections.synchronizedList(mutableListOf())

        override fun injectFrame(
            downTimeMs: Long,
            eventTimeMs: Long,
            actionMasked: Int,
            actionIndex: Int,
            pointers: List<DirectPointerPoint>
        ): Boolean {
            frames.add(
                RecordedInjectedFrame(
                    downTimeMs = downTimeMs,
                    eventTimeMs = eventTimeMs,
                    actionMasked = actionMasked,
                    actionIndex = actionIndex,
                    pointers = pointers.toList()
                )
            )
            return true
        }
    }

    private fun testCapabilities(channel: DirectActivationChannel): DirectCapabilities =
        DirectCapabilities(
            canCaptureRawTouch = true,
            canInjectDirectTouch = true,
            touchDevicePath = "/dev/input/event4",
            axisMinX = 0,
            axisMaxX = 1079,
            axisMinY = 0,
            axisMaxY = 2399,
            helperUid = 2000,
            helperPid = 54321,
            bootId = "boot-${channel.name}",
            protocolVersion = 1,
            macroxRegistered = true
        )

    private fun buildMixedMultitouchMacro(
        id: Long,
        name: String,
        repeatMode: RepeatMode = RepeatMode.ONCE,
        repeatCount: Int = 1,
        holdDurationMs: Long = 120L
    ): MacroData = MacroData(
        id = id,
        name = name,
        recordedWidth = 1080,
        recordedHeight = 2400,
        defaultSpeed = 1.0f,
        repeatMode = repeatMode,
        repeatCount = repeatCount,
        strokes = listOf(
            // Finger 0: HOLD
            GestureStroke(
                id = "$name-hold",
                fingerId = 0,
                startTimeMs = 0L,
                durationMs = holdDurationMs,
                points = listOf(TouchPoint(200f, 1800f, 0L)),
                gestureType = GestureType.LONG_PRESS
            ),
            // Finger 1: SWIPE concurrent with hold
            GestureStroke(
                id = "$name-swipe",
                fingerId = 1,
                startTimeMs = 10L,
                durationMs = 80L,
                points = listOf(
                    TouchPoint(500f, 1200f, 0L),
                    TouchPoint(700f, 1000f, 40L),
                    TouchPoint(900f, 800f, 80L)
                ),
                gestureType = GestureType.SWIPE
            ),
            // Finger 2: TAP concurrent with hold + swipe
            GestureStroke(
                id = "$name-tap",
                fingerId = 2,
                startTimeMs = 30L,
                durationMs = 30L,
                points = listOf(TouchPoint(950f, 1900f, 0L)),
                gestureType = GestureType.TAP
            )
        )
    )

    // -------------------------------------------------------------------------
    // REQ 1 & REQ 2: Simultaneous Multitouch Recording & Mixed Gesture Playback
    // -------------------------------------------------------------------------

    @Test
    fun recordingEngine_preservesIndependentPointerIdsCoordinatesAndTimingForSimultaneousTapHoldAndSwipe() {
        var fakeClock = 1_000L
        val recorder = RecordingEngine(clockProvider = { fakeClock })
        recorder.startRecording(1080, 2400, 1)

        // t=1000: Finger 0 (pointerId=10) goes down for a HOLD
        recorder.recordMotionFrame(
            actionMasked = MotionEvent.ACTION_DOWN,
            actionIndex = 0,
            pointers = listOf(RecordingEngine.PointerSample(10, 200f, 1800f)),
            eventTimeMs = 1_000L
        )
        // t=1050: Finger 1 (pointerId=21) goes down to start a SWIPE
        recorder.recordMotionFrame(
            actionMasked = MotionEvent.ACTION_POINTER_DOWN,
            actionIndex = 1,
            pointers = listOf(
                RecordingEngine.PointerSample(10, 200f, 1800f),
                RecordingEngine.PointerSample(21, 500f, 1200f)
            ),
            eventTimeMs = 1_050L
        )
        // t=1200: Finger 2 (pointerId=33) goes down for a TAP while Finger 1 has already moved to (650,1050)
        recorder.recordMotionFrame(
            actionMasked = MotionEvent.ACTION_POINTER_DOWN,
            actionIndex = 2,
            pointers = listOf(
                RecordingEngine.PointerSample(10, 200f, 1800f),
                RecordingEngine.PointerSample(21, 650f, 1050f),
                RecordingEngine.PointerSample(33, 950f, 1900f)
            ),
            eventTimeMs = 1_200L
        )
        // t=1260: Finger 2 lifts (60ms TAP) while Finger 1 moves to (750, 950)
        recorder.recordMotionFrame(
            actionMasked = MotionEvent.ACTION_POINTER_UP,
            actionIndex = 2,
            pointers = listOf(
                RecordingEngine.PointerSample(10, 200f, 1800f),
                RecordingEngine.PointerSample(21, 750f, 950f),
                RecordingEngine.PointerSample(33, 950f, 1900f)
            ),
            eventTimeMs = 1_260L
        )
        // t=1450: Finger 1 lifts at (900, 800) (400ms SWIPE)
        recorder.recordMotionFrame(
            actionMasked = MotionEvent.ACTION_POINTER_UP,
            actionIndex = 1,
            pointers = listOf(
                RecordingEngine.PointerSample(10, 200f, 1800f),
                RecordingEngine.PointerSample(21, 900f, 800f)
            ),
            eventTimeMs = 1_450L
        )
        // t=1800: Finger 0 lifts at (200, 1800) (800ms HOLD)
        fakeClock = 1_800L
        recorder.recordMotionFrame(
            actionMasked = MotionEvent.ACTION_UP,
            actionIndex = 0,
            pointers = listOf(RecordingEngine.PointerSample(10, 200f, 1800f)),
            eventTimeMs = 1_800L
        )

        val macro = recorder.stopAndBuildMacro("Mixed 3-Finger Combo")
        assertNotNull(macro)
        val strokesByFinger = macro!!.strokes.associateBy { it.fingerId }
        assertEquals(3, strokesByFinger.size)

        val hold = strokesByFinger.getValue(0)
        assertEquals(GestureType.LONG_PRESS, hold.gestureType)
        assertEquals(0L, hold.startTimeMs)
        assertEquals(800L, hold.durationMs)
        assertEquals(200f, hold.points.first().x, 0.5f)
        assertEquals(1800f, hold.points.first().y, 0.5f)

        val swipe = strokesByFinger.getValue(1)
        assertEquals(GestureType.SWIPE, swipe.gestureType)
        assertEquals(50L, swipe.startTimeMs)
        assertEquals(400L, swipe.durationMs)
        assertTrue(
            "Swipe must preserve intermediate movement captured during POINTER_DOWN/POINTER_UP frames",
            swipe.points.size >= 4
        )
        assertEquals(500f, swipe.points.first().x, 0.5f)
        assertEquals(900f, swipe.points.last().x, 0.5f)
        assertEquals(800f, swipe.points.last().y, 0.5f)

        val tap = strokesByFinger.getValue(2)
        assertEquals(GestureType.TAP, tap.gestureType)
        assertEquals(200L, tap.startTimeMs)
        assertEquals(60L, tap.durationMs)
        assertEquals(950f, tap.points.first().x, 0.5f)
        assertEquals(1900f, tap.points.first().y, 0.5f)
    }

    @Test
    fun recordingEngine_preservesSwipeThenHoldAnchorAndGuards11thSimultaneousPointer() {
        var clock = 2_000L
        val recorder = RecordingEngine(clockProvider = { clock })
        recorder.startRecording(1080, 2400, 1)

        // Swipe from (100,100) to (400,100) over 100ms, then hold stationary for 400ms
        recorder.recordPointerDown(0, 100f, 100f, 2_000L)
        recorder.recordPointerMove(0, 250f, 100f, 2_050L)
        recorder.recordPointerMove(0, 400f, 100f, 2_100L)
        clock = 2_500L
        recorder.recordPointerUp(0, 400f, 100f, 2_500L)

        // Press 11 simultaneous pointers; first 10 get unique tracks 0..9 and 11th must not corrupt track 9
        for (pid in 1..11) {
            recorder.recordPointerDown(pid, pid * 50f, 500f, 3_000L + pid)
        }
        for (pid in 1..11) {
            recorder.recordPointerUp(pid, pid * 50f, 500f, 3_100L + pid)
        }

        val macro = recorder.stopAndBuildMacro("SwipeHold+Cap")!!
        val swipeHold = macro.strokes.first()
        assertEquals(500L, swipeHold.durationMs)
        assertEquals(
            "Final hold anchor must preserve full 500ms timing after 100ms swipe",
            500L,
            swipeHold.points.last().relativeTimeMs
        )
        assertEquals(400f, swipeHold.points.last().x, 0.5f)

        val concurrentStrokes = macro.strokes.drop(1)
        assertEquals(10, concurrentStrokes.size)
        assertEquals((0..9).toSet(), concurrentStrokes.map { it.fingerId }.toSet())
    }

    @Test
    fun directProtocolBAndTouchInjector_replaysSimultaneousMixedTapHoldSwipeWithExactPointerIdsAndTiming() {
        val calibration = TouchAxisCalibration(
            devicePath = "/dev/input/event4",
            minX = 0,
            maxX = 1079,
            minY = 0,
            maxY = 2399
        )
        val parser = ProtocolBParser(calibration, displayWidthPx = 1080, displayHeightPx = 2400)
        val recorder = RecordingEngine(clockProvider = { 5_000L })
        recorder.startRecording(1080, 2400, 1)

        fun feed(vararg lines: String) {
            for (line in lines) {
                for (frame in parser.feedLine(line)) {
                    recorder.recordMotionFrame(
                        actionMasked = frame.actionMasked,
                        actionIndex = frame.actionIndex,
                        pointers = frame.pointers.map { RecordingEngine.PointerSample(it.pointerId, it.x, it.y) },
                        eventTimeMs = frame.eventTimeMs
                    )
                }
            }
        }

        // Slot 0 holds at (200,1800); Slot 1 swipes (500,1200)->(900,800); Slot 2 taps (950,1900)
        feed(
            "[    1.000000] EV_ABS       ABS_MT_SLOT          00000000",
            "[    1.000000] EV_ABS       ABS_MT_TRACKING_ID   00000001",
            "[    1.000000] EV_ABS       ABS_MT_POSITION_X    000000c8", // 200
            "[    1.000000] EV_ABS       ABS_MT_POSITION_Y    00000708", // 1800
            "[    1.000000] EV_SYN       SYN_REPORT           00000000",

            "[    1.020000] EV_ABS       ABS_MT_SLOT          00000001",
            "[    1.020000] EV_ABS       ABS_MT_TRACKING_ID   00000002",
            "[    1.020000] EV_ABS       ABS_MT_POSITION_X    000001f4", // 500
            "[    1.020000] EV_ABS       ABS_MT_POSITION_Y    000004b0", // 1200
            "[    1.020000] EV_SYN       SYN_REPORT           00000000",

            "[    1.050000] EV_ABS       ABS_MT_SLOT          00000002",
            "[    1.050000] EV_ABS       ABS_MT_TRACKING_ID   00000003",
            "[    1.050000] EV_ABS       ABS_MT_POSITION_X    000003b6", // 950
            "[    1.050000] EV_ABS       ABS_MT_POSITION_Y    0000076c", // 1900
            "[    1.050000] EV_SYN       SYN_REPORT           00000000",

            "[    1.080000] EV_ABS       ABS_MT_SLOT          00000001",
            "[    1.080000] EV_ABS       ABS_MT_POSITION_X    00000384", // 900
            "[    1.080000] EV_ABS       ABS_MT_POSITION_Y    00000320", // 800
            "[    1.080000] EV_ABS       ABS_MT_SLOT          00000002",
            "[    1.080000] EV_ABS       ABS_MT_TRACKING_ID   ffffffff",
            "[    1.080000] EV_SYN       SYN_REPORT           00000000",

            "[    1.120000] EV_ABS       ABS_MT_SLOT          00000001",
            "[    1.120000] EV_ABS       ABS_MT_TRACKING_ID   ffffffff",
            "[    1.120000] EV_SYN       SYN_REPORT           00000000",

            "[    1.500000] EV_ABS       ABS_MT_SLOT          00000000",
            "[    1.500000] EV_ABS       ABS_MT_TRACKING_ID   ffffffff",
            "[    1.500000] EV_SYN       SYN_REPORT           00000000"
        )

        val macro = recorder.stopAndBuildMacro("ProtocolB Mixed")!!
        assertEquals(3, macro.strokes.size)

        val plan = (GestureScheduler.planPlayback(macro, speedMultiplier = 1.0f) as PlaybackPlanResult.Valid).plan
        assertEquals(1, plan.batches.size)
        val batch = plan.batches.single()

        val fakeClock = AtomicLong(10_000L)
        val sink = RecordingMotionSink()
        val injector = DirectTouchInjector(
            sink = sink,
            clockMs = { fakeClock.get() },
            sleepMs = { ms -> fakeClock.addAndGet(ms) },
            frameStepMs = 10L
        )
        val directStrokes = batch.strokes.map { s ->
            DirectInjectStroke(
                fingerId = s.fingerId,
                relativeStartTimeMs = s.relativeStartTimeMs,
                durationMs = s.durationMs,
                points = s.points.map { DirectInjectPoint(it.x, it.y, it.relativeTimeMs) }
            )
        }

        val result = injector.injectBatch(directStrokes, gestureId = "m1-s1-i1-b1")
        assertEquals(DirectInjectResult.Completed, result)
        assertEquals(0, injector.activePointerCount)

        val maxSimultaneous = sink.frames.maxOf { it.pointers.size }
        assertEquals("All 3 fingers must be pressed simultaneously", 3, maxSimultaneous)
        assertEquals(MotionEvent.ACTION_DOWN, sink.frames.first().actionMasked)
        assertEquals(MotionEvent.ACTION_UP, sink.frames.last().actionMasked)
        assertTrue(
            "Swipe finger must hit endpoint (900, 800)",
            sink.frames.any { f -> f.pointers.any { p -> p.pointerId == 1 && p.x >= 895f && p.y <= 805f } }
        )
    }

    @Test
    fun directMode_supportsHoldPlus12OverlappingTapsWhileRejecting11SimultaneousPointers() {
        val strokes = mutableListOf<GestureStroke>()
        // Finger 0 held for 1000ms while Finger 1 taps 12 times during the hold (peak concurrency = 2)
        strokes.add(
            GestureStroke("hold", fingerId = 0, startTimeMs = 0L, durationMs = 1000L, points = listOf(TouchPoint(200f, 1800f, 0L)))
        )
        for (i in 0 until 12) {
            strokes.add(
                GestureStroke(
                    id = "tap-$i",
                    fingerId = 1,
                    startTimeMs = 50L + i * 70L,
                    durationMs = 30L,
                    points = listOf(TouchPoint(800f, 1600f, 0L))
                )
            )
        }
        val holdAndMultiTap = MacroData(id = 7L, name = "Hold+12Taps", strokes = strokes)

        val directPlan = GestureScheduler.planPlayback(
            macro = holdAndMultiTap,
            maxSimultaneousStrokes = DirectIpcProtocol.MAX_SIMULTANEOUS_POINTERS,
            maxBatchStrokes = DirectIpcProtocol.MAX_BATCH_STROKES
        )
        assertTrue("Direct Mode must accept 13 overlapping strokes with peak concurrency 2", directPlan is PlaybackPlanResult.Valid)

        val batch = (directPlan as PlaybackPlanResult.Valid).plan.batches.single()
        val token = DirectIpcProtocol.generateSessionToken()
        val encoded = DirectIpcProtocol.encodeInjectRequest(token, batch, "m7-s1-i1-b1")
        val parsed = DirectIpcProtocol.parseAndValidateRequest(encoded)
        assertTrue("DirectIpcProtocol must accept 13 strokes with <=10 concurrent pointers", parsed is DirectParseResult.Valid)

        // Meanwhile, 11 truly simultaneous touches MUST still be rejected by both scheduler and IPC protocol
        val elevenSimultaneous = (0..10).map { f ->
            GestureStroke("sim-$f", fingerId = f, startTimeMs = 0L, durationMs = 100L, points = listOf(TouchPoint(100f + f * 40f, 500f, 0L)))
        }
        val invalidPlan = GestureScheduler.planPlayback(
            macro = MacroData(id = 8L, name = "11Sim", strokes = elevenSimultaneous),
            maxSimultaneousStrokes = DirectIpcProtocol.MAX_SIMULTANEOUS_POINTERS,
            maxBatchStrokes = DirectIpcProtocol.MAX_BATCH_STROKES
        )
        assertTrue("11 simultaneous touches must be rejected", invalidPlan is PlaybackPlanResult.Invalid)
    }

    @Test
    fun accessibilityGestureDescription_buildsSimultaneousMultiStrokeBatchPreservingTimingAndPaths() {
        val macro = buildMixedMultitouchMacro(id = 11L, name = "A11y Mixed")
        val plan = (GestureScheduler.planPlayback(macro) as PlaybackPlanResult.Valid).plan
        assertEquals(1, plan.batches.size)
        val gestureDesc = AccessibilityGestureBatchDispatcher.buildGestureDescription(plan.batches.single())
        assertEquals(3, gestureDesc.strokeCount)
        assertEquals(0L, gestureDesc.getStroke(0).startTime)
        assertEquals(120L, gestureDesc.getStroke(0).duration)
        assertEquals(10L, gestureDesc.getStroke(1).startTime)
        assertEquals(80L, gestureDesc.getStroke(1).duration)
        assertEquals(30L, gestureDesc.getStroke(2).startTime)
        assertEquals(30L, gestureDesc.getStroke(2).duration)
    }

    // -------------------------------------------------------------------------
    // REQ 3 & CHANNEL INDEPENDENCE: Shizuku, Wireless ADB, USB ADB, Accessibility
    // -------------------------------------------------------------------------

    @Test
    fun channelMatrix_shizukuWirelessAdbAndUsbAdb_eachExecuteMultitouchAndCancelSafely() = runBlocking {
        val channels = listOf(
            DirectActivationChannel.SHIZUKU,
            DirectActivationChannel.WIRELESS_ADB,
            DirectActivationChannel.USB_ADB
        )

        for (channel in channels) {
            val token = DirectIpcProtocol.generateSessionToken()
            val sink = RecordingMotionSink()
            val injector = DirectTouchInjector(sink = sink, frameStepMs = 10L)
            val server = DirectHelperServer(
                port = 0,
                sessionToken = token,
                capabilitiesProvider = { testCapabilities(channel) },
                touchInjector = injector
            )
            val port = server.start()
            val client = DirectEngineClient(
                ioDispatcher = Dispatchers.IO,
                heartbeatIntervalMs = 0L,
                bootIdProvider = { "boot-${channel.name}" }
            )
            try {
                val conn = client.connect(port = port, token = token, channel = channel)
                assertTrue("$channel must connect cleanly", conn is DirectConnectResult.Connected)
                assertEquals(channel, client.status.value.channel)

                val router = PlaybackRouter(
                    directEngine = client,
                    preferDirectProvider = { true },
                    autoFallbackProvider = { true }
                )
                assertEquals(ActivePlaybackBackend.DIRECT_INJECTION, router.activeBackend())

                val engine = PlaybackEngine(dispatcher = router, coroutineDispatcher = Dispatchers.Default)
                val macro = buildMixedMultitouchMacro(
                    id = 50L + channel.ordinal,
                    name = "${channel.label} Mixed",
                    repeatMode = RepeatMode.ONCE,
                    holdDurationMs = 60L
                )

                assertTrue(engine.startMacro(macro, 1080, 2400))
                waitUntil(timeoutMs = 2_000L) { !engine.isPlayingMacro(macro.id) }

                assertEquals(PlaybackState.Idle, engine.state.value)
                assertEquals("$channel must leave 0 active pointers", 0, injector.activePointerCount)
                assertEquals(3, sink.frames.maxOf { it.pointers.size })
                assertTrue("$channel Direct Helper must remain active", client.status.value.isActive)

                // Now start a long infinite hold on this channel and stop immediately
                val longMacro = buildMixedMultitouchMacro(
                    id = 80L + channel.ordinal,
                    name = "${channel.label} Infinite Hold",
                    repeatMode = RepeatMode.INFINITE,
                    holdDurationMs = 4_000L
                )
                assertTrue(engine.startMacro(longMacro, 1080, 2400))
                waitUntil(timeoutMs = 1_500L) { injector.activePointerCount > 0 }
                assertTrue(engine.stopMacro(longMacro.id))
                waitUntil(timeoutMs = 1_500L) { injector.activePointerCount == 0 }

                assertEquals(PlaybackState.Idle, engine.state.value)
                assertEquals(0, injector.activePointerCount)
                assertTrue(
                    "$channel must remain connected after intentional stopMacro()",
                    client.status.value.isActive
                )
            } finally {
                client.close()
                server.stop()
            }
        }
    }

    @Test
    fun channelAccessibility_serializesConcurrentMacrosAndSurfacesPhysicalTouchInterrupt() = runBlocking {
        val activeDispatches = AtomicInteger(0)
        val maxConcurrentDispatches = AtomicInteger(0)
        val mutex = Mutex()
        val macro1Count = AtomicInteger(0)
        val macro2Count = AtomicInteger(0)
        val simulatePhysicalInterrupt = AtomicBoolean(false)

        val a11yFake = object : GestureBatchDispatcher {
            override fun isConnected(): Boolean = true
            override fun maxStrokeCount(): Int = 10
            override fun maxGestureDurationMs(): Long = 60_000L
            override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome =
                dispatchBatch(batch, "")

            override suspend fun dispatchBatch(batch: DispatchBatch, gestureId: String): GestureDispatchOutcome {
                return mutex.withLock {
                    val cur = activeDispatches.incrementAndGet()
                    maxConcurrentDispatches.updateAndGet { maxOf(it, cur) }
                    try {
                        delay(15L)
                        if (simulatePhysicalInterrupt.get()) {
                            return@withLock GestureDispatchOutcome.Cancelled
                        }
                        if (gestureId.startsWith("m101-")) macro1Count.incrementAndGet()
                        if (gestureId.startsWith("m202-")) macro2Count.incrementAndGet()
                        GestureDispatchOutcome.Completed
                    } finally {
                        activeDispatches.decrementAndGet()
                    }
                }
            }
        }

        val inactiveDirect = DirectEngineClient(heartbeatIntervalMs = 0L)
        try {
            val router = PlaybackRouter(
                directEngine = inactiveDirect,
                accessibilityDispatcher = a11yFake,
                preferDirectProvider = { false }
            )
            assertEquals(ActivePlaybackBackend.ACCESSIBILITY_GESTURE, router.activeBackend())

            val engine = PlaybackEngine(dispatcher = router, coroutineDispatcher = Dispatchers.Default)
            val m1 = buildMixedMultitouchMacro(101L, "A11y-1", RepeatMode.INFINITE, holdDurationMs = 20L)
            val m2 = buildMixedMultitouchMacro(202L, "A11y-2", RepeatMode.INFINITE, holdDurationMs = 20L)

            assertTrue(engine.toggleMacro(m1, 1080, 2400, buttonId = 1L, turboZeroGap = true))
            assertTrue(engine.toggleMacro(m2, 1080, 2400, buttonId = 2L, turboZeroGap = true))

            waitUntil(timeoutMs = 2_000L) { macro1Count.get() >= 2 && macro2Count.get() >= 2 }
            assertEquals("Accessibility batches must never overlap", 1, maxConcurrentDispatches.get())
            assertTrue(engine.isPlayingMacro(101L))
            assertTrue(engine.isPlayingMacro(202L))

            // Stop macro 1 only; macro 2 keeps running
            assertTrue(engine.stopMacro(101L))
            val m1AtStop = macro1Count.get()
            val m2AtStop = macro2Count.get()
            waitUntil(timeoutMs = 1_500L) { macro2Count.get() >= m2AtStop + 2 }
            assertFalse(engine.isPlayingMacro(101L))
            assertTrue(engine.isPlayingMacro(202L))
            assertTrue(macro1Count.get() <= m1AtStop + 1)

            // Simulate Android OS cancelling active Accessibility dispatch on physical screen touch
            simulatePhysicalInterrupt.set(true)
            waitUntil(timeoutMs = 1_500L) { engine.state.value is PlaybackState.Interrupted }
            assertTrue(engine.state.value is PlaybackState.Interrupted)
            assertFalse(engine.isPlayingAny())
        } finally {
            inactiveDirect.close()
        }
    }

    @Test
    fun channelDirectMode_physicalTouchOutsideButtonDoesNotAbortHoldReleaseTracker() {
        val tracker = DirectHoldReleaseTracker(
            buttonBounds = DockScreenBounds(left = 50, top = 500, right = 170, bottom = 620),
            marginPx = 36f
        )
        // Physical finger 0 holds the button; physical finger 1 taps elsewhere in the game
        val downOnBtn = DirectTouchEventFrame(
            actionMasked = MotionEvent.ACTION_DOWN,
            actionIndex = 0,
            pointers = listOf(DirectPointerPoint(0, 100f, 560f)),
            eventTimeMs = 1_000L
        )
        assertFalse(tracker.onHardwareFrame(downOnBtn))

        val otherFingerDown = DirectTouchEventFrame(
            actionMasked = MotionEvent.ACTION_POINTER_DOWN,
            actionIndex = 1,
            pointers = listOf(
                DirectPointerPoint(0, 100f, 560f),
                DirectPointerPoint(1, 800f, 1500f)
            ),
            eventTimeMs = 1_050L
        )
        assertFalse(tracker.onHardwareFrame(otherFingerDown))

        val otherFingerUp = DirectTouchEventFrame(
            actionMasked = MotionEvent.ACTION_POINTER_UP,
            actionIndex = 1,
            pointers = listOf(
                DirectPointerPoint(0, 100f, 560f),
                DirectPointerPoint(1, 800f, 1500f)
            ),
            eventTimeMs = 1_100L
        )
        assertFalse("Lifting a normal game finger must not release button hold", tracker.onHardwareFrame(otherFingerUp))

        val buttonFingerUp = DirectTouchEventFrame(
            actionMasked = MotionEvent.ACTION_UP,
            actionIndex = 0,
            pointers = listOf(DirectPointerPoint(0, 100f, 560f)),
            eventTimeMs = 1_200L
        )
        assertTrue("Lifting the held button finger must stop hold cleanly", tracker.onHardwareFrame(buttonFingerUp))
    }

    // -------------------------------------------------------------------------
    // REQ 4, 5, 6, 7, 8, 9, 10: Floating Button Toggle, Stop, Restart,
    // Duplicate Prevention, Independent Multi-Button States & Shutdown Safety
    // -------------------------------------------------------------------------

    @Test
    fun floatingButton_tapStartsTapStopsImmediatelyAndNextTapRestartsCleanly() = runBlocking {
        val token = DirectIpcProtocol.generateSessionToken()
        val sink = RecordingMotionSink()
        val injector = DirectTouchInjector(sink = sink, frameStepMs = 10L)
        val server = DirectHelperServer(
            port = 0,
            sessionToken = token,
            capabilitiesProvider = { testCapabilities(DirectActivationChannel.SHIZUKU) },
            touchInjector = injector
        )
        val port = server.start()
        val client = DirectEngineClient(
            ioDispatcher = Dispatchers.IO,
            heartbeatIntervalMs = 0L,
            bootIdProvider = { "boot-${DirectActivationChannel.SHIZUKU.name}" }
        )
        try {
            assertTrue(client.connect(port, token, DirectActivationChannel.SHIZUKU) is DirectConnectResult.Connected)
            val router = PlaybackRouter(directEngine = client, preferDirectProvider = { true })
            val engine = PlaybackEngine(dispatcher = router, coroutineDispatcher = Dispatchers.Default)
            val controller = FloatingMacroButtonToggleController(engine)

            val macro = buildMixedMultitouchMacro(
                id = 10L,
                name = "Toggle Combo",
                repeatMode = RepeatMode.INFINITE,
                holdDurationMs = 3_000L
            )

            // 1. Tap starts playback
            controller.onButtonPressDown(buttonId = 1L, macroId = macro.id)
            assertEquals(
                FloatingButtonTapOutcome.STARTED,
                controller.onButtonTapped(1L, macro, 1080, 2400, turboZeroGap = true)
            )
            assertTrue(engine.isPlayingMacro(macro.id))
            waitUntil(timeoutMs = 1_500L) { injector.activePointerCount > 0 }

            // 2. Tap same button while active stops immediately & releases all pressed pointers
            controller.onButtonPressDown(buttonId = 1L, macroId = macro.id)
            assertEquals(
                FloatingButtonTapOutcome.STOPPED,
                controller.onButtonTapped(1L, macro, 1080, 2400, turboZeroGap = true)
            )
            assertFalse(engine.isPlayingMacro(macro.id))
            waitUntil(timeoutMs = 1_500L) { injector.activePointerCount == 0 }
            assertEquals(PlaybackState.Idle, engine.state.value)
            assertTrue(sink.frames.any { it.actionMasked == MotionEvent.ACTION_CANCEL })

            val frameCountAfterStop = sink.frames.size
            delay(80L)
            assertEquals("Stopped macro must not emit further frames", frameCountAfterStop, sink.frames.size)

            // 3. Tap again restarts playback cleanly
            controller.onButtonPressDown(buttonId = 1L, macroId = macro.id)
            assertEquals(
                FloatingButtonTapOutcome.STARTED,
                controller.onButtonTapped(1L, macro, 1080, 2400, turboZeroGap = true)
            )
            assertTrue(engine.isPlayingMacro(macro.id))
            waitUntil(timeoutMs = 1_500L) { sink.frames.size > frameCountAfterStop }

            // Clean stop
            engine.stopAll()
            waitUntil(timeoutMs = 1_500L) { injector.activePointerCount == 0 }
            assertEquals(0, injector.activePointerCount)
        } finally {
            client.close()
            server.stop()
        }
    }

    @Test
    fun floatingButton_accessibilityInterruptDuringStopTapNeverAccidentallyRestarts() = runBlocking {
        val batchEntered = CompletableDeferred<Unit>()
        val releaseAsCancelled = CompletableDeferred<Unit>()
        val dispatchCount = AtomicInteger(0)

        val a11yFake = object : GestureBatchDispatcher {
            override fun isConnected(): Boolean = true
            override fun maxStrokeCount(): Int = 10
            override fun maxGestureDurationMs(): Long = 60_000L
            override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome {
                val n = dispatchCount.incrementAndGet()
                if (n == 1) {
                    batchEntered.complete(Unit)
                    releaseAsCancelled.await()
                    return GestureDispatchOutcome.Cancelled
                }
                delay(20L)
                return GestureDispatchOutcome.Completed
            }
        }

        val engine = PlaybackEngine(dispatcher = a11yFake, coroutineDispatcher = Dispatchers.Default)
        val controller = FloatingMacroButtonToggleController(engine)
        val macro = buildMixedMultitouchMacro(33L, "A11y StopTap", RepeatMode.INFINITE)

        // Tap 1: start
        controller.onButtonPressDown(buttonId = 9L, macroId = macro.id)
        assertEquals(FloatingButtonTapOutcome.STARTED, controller.onButtonTapped(9L, macro, 1080, 2400, false))
        batchEntered.await()

        // Tap 2: ACTION_DOWN lands while playing; Android Accessibility cancels batch BEFORE ACTION_UP
        controller.onButtonPressDown(buttonId = 9L, macroId = macro.id)
        releaseAsCancelled.complete(Unit)
        waitUntil(timeoutMs = 1_000L) { !engine.isPlayingMacro(macro.id) }

        // ACTION_UP completes the tap — must STILL be STOPPED (never restart!) and clear Interrupted
        assertEquals(FloatingButtonTapOutcome.STOPPED, controller.onButtonTapped(9L, macro, 1080, 2400, false))
        assertFalse(engine.isPlayingMacro(macro.id))
        assertEquals(PlaybackState.Idle, engine.state.value)
        assertEquals(1, dispatchCount.get())

        // Tap 3: cleanly restarts playback
        controller.onButtonPressDown(buttonId = 9L, macroId = macro.id)
        assertEquals(FloatingButtonTapOutcome.STARTED, controller.onButtonTapped(9L, macro, 1080, 2400, false))
        waitUntil(timeoutMs = 1_000L) { dispatchCount.get() >= 2 }
        engine.stopAll()
    }

    @Test
    fun sameMacro_neverRunsDuplicateInstancesEvenUnderRapidConcurrentStarts() = runBlocking {
        val activeForMacro = AtomicInteger(0)
        val peakActiveForMacro = AtomicInteger(0)

        val dispatcher = object : GestureBatchDispatcher {
            override fun isConnected(): Boolean = true
            override fun maxStrokeCount(): Int = 10
            override fun maxGestureDurationMs(): Long = 60_000L
            override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome {
                val cur = activeForMacro.incrementAndGet()
                peakActiveForMacro.updateAndGet { maxOf(it, cur) }
                try {
                    delay(20L)
                    return GestureDispatchOutcome.Completed
                } finally {
                    activeForMacro.decrementAndGet()
                }
            }
        }

        val engine = PlaybackEngine(dispatcher = dispatcher, coroutineDispatcher = Dispatchers.Default)
        val macro = buildMixedMultitouchMacro(77L, "NoDup", RepeatMode.INFINITE)

        val startResults = (1..25).map {
            async(Dispatchers.Default) {
                engine.startMacro(macro, 1080, 2400, buttonId = 1L, allowConcurrentMacros = true)
            }
        }.awaitAll()

        assertEquals("Exactly one concurrent startMacro() call may succeed", 1, startResults.count { it })
        assertEquals(1, engine.activePlaybacks.value.size)
        delay(80L)
        assertEquals("Same macro must never execute duplicate concurrent batches", 1, peakActiveForMacro.get())

        engine.stopAll()
        assertFalse(engine.isPlayingAny())
    }

    @Test
    fun multipleFloatingButtons_maintainIndependentPlaybackStatesAndTargetedCancellation() = runBlocking {
        val token = DirectIpcProtocol.generateSessionToken()
        val sink = RecordingMotionSink()
        val injector = DirectTouchInjector(sink = sink, frameStepMs = 10L)
        val server = DirectHelperServer(
            port = 0,
            sessionToken = token,
            capabilitiesProvider = { testCapabilities(DirectActivationChannel.WIRELESS_ADB) },
            touchInjector = injector
        )
        val port = server.start()
        val client = DirectEngineClient(
            ioDispatcher = Dispatchers.IO,
            heartbeatIntervalMs = 0L,
            bootIdProvider = { "boot-${DirectActivationChannel.WIRELESS_ADB.name}" }
        )
        try {
            assertTrue(client.connect(port, token, DirectActivationChannel.WIRELESS_ADB) is DirectConnectResult.Connected)
            val router = PlaybackRouter(directEngine = client, preferDirectProvider = { true })

            val dispatchCountsByMacro = ConcurrentHashMap<Long, AtomicInteger>()
            val countingDispatcher = object : GestureBatchDispatcher by router {
                override suspend fun dispatchBatch(batch: DispatchBatch, gestureId: String): GestureDispatchOutcome {
                    val mId = gestureId.substringAfter("m", "").substringBefore("-").toLongOrNull() ?: -1L
                    val outcome = router.dispatchBatch(batch, gestureId)
                    if (outcome == GestureDispatchOutcome.Completed && mId > 0L) {
                        dispatchCountsByMacro.computeIfAbsent(mId) { AtomicInteger(0) }.incrementAndGet()
                    }
                    return outcome
                }
            }

            val engine = PlaybackEngine(dispatcher = countingDispatcher, coroutineDispatcher = Dispatchers.Default)
            val controller = FloatingMacroButtonToggleController(engine)

            val macroA = buildMixedMultitouchMacro(101L, "Button A", RepeatMode.INFINITE, holdDurationMs = 20L)
            val macroB = buildMixedMultitouchMacro(202L, "Button B", RepeatMode.INFINITE, holdDurationMs = 20L)

            // Start A and B independently
            controller.onButtonPressDown(1L, macroA.id)
            assertEquals(FloatingButtonTapOutcome.STARTED, controller.onButtonTapped(1L, macroA, 1080, 2400, true))

            controller.onButtonPressDown(2L, macroB.id)
            assertEquals(FloatingButtonTapOutcome.STARTED, controller.onButtonTapped(2L, macroB, 1080, 2400, true))

            assertEquals(setOf(101L, 202L), engine.activeMacroIds())
            waitUntil(timeoutMs = 3_000L) {
                (dispatchCountsByMacro[101L]?.get() ?: 0) >= 2 &&
                    (dispatchCountsByMacro[202L]?.get() ?: 0) >= 2
            }

            // Stop ONLY Button A -> Button B must remain active and keep completing batches!
            controller.onButtonPressDown(1L, macroA.id)
            assertEquals(FloatingButtonTapOutcome.STOPPED, controller.onButtonTapped(1L, macroA, 1080, 2400, true))
            assertFalse(engine.isPlayingMacro(101L))
            assertTrue(engine.isPlayingMacro(202L))
            assertEquals(setOf(202L), engine.activeMacroIds())

            val bBefore = dispatchCountsByMacro[202L]?.get() ?: 0
            waitUntil(timeoutMs = 2_000L) { (dispatchCountsByMacro[202L]?.get() ?: 0) >= bBefore + 2 }
            assertTrue("Button B must keep playing independently after Button A stops", engine.isPlayingMacro(202L))
            assertTrue("Direct Helper must stay connected", client.status.value.isActive)

            // Restart Button A while Button B is still active
            controller.onButtonPressDown(1L, macroA.id)
            assertEquals(FloatingButtonTapOutcome.STARTED, controller.onButtonTapped(1L, macroA, 1080, 2400, true))
            assertEquals(setOf(101L, 202L), engine.activeMacroIds())

            // Stop Button B, then Button A -> Idle & zero active pointers
            controller.onButtonPressDown(2L, macroB.id)
            assertEquals(FloatingButtonTapOutcome.STOPPED, controller.onButtonTapped(2L, macroB, 1080, 2400, true))
            assertEquals(setOf(101L), engine.activeMacroIds())

            controller.onButtonPressDown(1L, macroA.id)
            assertEquals(FloatingButtonTapOutcome.STOPPED, controller.onButtonTapped(1L, macroA, 1080, 2400, true))
            assertFalse(engine.isPlayingAny())
            assertEquals(PlaybackState.Idle, engine.state.value)
            waitUntil(timeoutMs = 1_500L) { injector.activePointerCount == 0 }
            assertEquals(0, injector.activePointerCount)
        } finally {
            client.close()
            server.stop()
        }
    }

    @Test
    fun rapidButtonTapsAndServiceShutdown_neverLeaveStuckPointersOrCorruptedState() = runBlocking {
        val token = DirectIpcProtocol.generateSessionToken()
        val sink = RecordingMotionSink()
        val injector = DirectTouchInjector(sink = sink, frameStepMs = 10L)
        val server = DirectHelperServer(
            port = 0,
            sessionToken = token,
            capabilitiesProvider = { testCapabilities(DirectActivationChannel.USB_ADB) },
            touchInjector = injector
        )
        val port = server.start()
        val client = DirectEngineClient(
            ioDispatcher = Dispatchers.IO,
            heartbeatIntervalMs = 0L,
            bootIdProvider = { "boot-${DirectActivationChannel.USB_ADB.name}" }
        )
        try {
            assertTrue(client.connect(port, token, DirectActivationChannel.USB_ADB) is DirectConnectResult.Connected)
            val router = PlaybackRouter(directEngine = client, preferDirectProvider = { true })
            val engine = PlaybackEngine(dispatcher = router, coroutineDispatcher = Dispatchers.Default)
            val controller = FloatingMacroButtonToggleController(engine)

            val macros = listOf(
                buildMixedMultitouchMacro(301L, "Rapid-1", RepeatMode.INFINITE, holdDurationMs = 2_000L),
                buildMixedMultitouchMacro(302L, "Rapid-2", RepeatMode.INFINITE, holdDurationMs = 2_000L),
                buildMixedMultitouchMacro(303L, "Rapid-3", RepeatMode.INFINITE, holdDurationMs = 2_000L)
            )

            // 30 rapid interleaved taps across 3 floating buttons
            repeat(30) { idx ->
                val btnIdx = idx % macros.size
                val btnId = (btnIdx + 1).toLong()
                val macro = macros[btnIdx]
                controller.onButtonPressDown(btnId, macro.id)
                controller.onButtonTapped(btnId, macro, 1080, 2400, turboZeroGap = true)
                if (idx % 5 == 0) delay(12L)
            }

            // Ensure at least one macro is actively pressing pointers, then simulate abrupt service shutdown
            engine.startMacro(macros[0], 1080, 2400, buttonId = 1L, allowConcurrentMacros = true)
            waitUntil(timeoutMs = 1_500L) { injector.activePointerCount > 0 }

            // Service shutdown sequence (matches FloatingOverlayService.onDestroy)
            controller.clearAll()
            engine.stopAll()
            client.cancelPlayback(null)

            waitUntil(timeoutMs = 1_500L) { injector.activePointerCount == 0 }
            assertEquals(0, injector.activePointerCount)
            assertFalse(engine.isPlayingAny())
            assertTrue(engine.activePlaybacks.value.isEmpty())
            assertEquals(PlaybackState.Idle, engine.state.value)

            // Verify Direct Helper stays healthy after shutdown cancellation
            val statusAfter = client.getStatus()
            assertTrue("Direct Helper must remain healthy and responsive", statusAfter.isActive)
        } finally {
            client.close()
            server.stop()
        }
    }

    private suspend fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) {
            delay(10L)
        }
    }
}
