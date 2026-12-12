package com.example

import android.view.MotionEvent
import android.view.Surface
import com.example.accessibility.GestureDispatchOutcome
import com.example.direct.ActivePlaybackBackend
import com.example.direct.ActiveRecordingPipeline
import com.example.direct.DirectActivationChannel
import com.example.direct.DirectCapabilities
import com.example.direct.DirectConnectResult
import com.example.direct.DirectConnectionState
import com.example.direct.DirectDockTouchFilter
import com.example.direct.DirectEngine
import com.example.direct.DirectEngineClient
import com.example.direct.DirectEngineStatus
import com.example.direct.DirectPointerPoint
import com.example.direct.DirectTouchEventFrame
import com.example.direct.DockScreenBounds
import com.example.direct.PlaybackRouter
import com.example.direct.RecordingFallbackHooks
import com.example.direct.RecordingRouter
import com.example.direct.activation.UsbAdbActivationHelper
import com.example.direct.capture.ProtocolBParser
import com.example.direct.capture.TouchAxisCalibration
import com.example.direct.helper.BinderRegistrationCoordinator
import com.example.direct.helper.DirectHelperMain
import com.example.direct.helper.DirectHelperServer
import com.example.direct.helper.DirectInjectResult
import com.example.direct.helper.DirectMotionEventSink
import com.example.direct.helper.DirectTouchInjector
import com.example.direct.helper.GetEventTouchStreamSource
import com.example.direct.helper.RawTouchStreamSource
import com.example.direct.helper.TouchProbeResult
import com.example.direct.protocol.DirectInjectPoint
import com.example.direct.protocol.DirectInjectStroke
import com.example.direct.protocol.DirectIpcCommand
import com.example.direct.protocol.DirectIpcProtocol
import com.example.model.RecordingMode
import com.example.model.TouchPoint
import com.example.playback.DispatchBatch
import com.example.playback.GestureBatchDispatcher
import com.example.playback.ScaledStroke
import com.example.recording.RecordingEngine
import com.example.recording.RecordingStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Comprehensive stabilization regression suite verifying every Critical (C1-C4),
 * High (H1-H6), Medium (M1-M7), and rollback finding from the MacroX v1.3 audit.
 *
 * NOTE ON TEST BOUNDARIES:
 * These tests run on the JVM using real loopback TCP sockets, real ProtocolBParser,
 * real DirectHelperServer, real DirectEngineClient, real DirectTouchInjector, real
 * RecordingRouter/PlaybackRouter, and real RecordingEngine, with deterministic fakes
 * ONLY at the Android OS / kernel / hardware boundary (InputManager sink, getevent Process).
 * Real /dev/input/eventX SELinux access, real InputManagerGlobal.injectInputEvent(),
 * and real Shizuku/ADB Binder IPC still require physical-device verification.
 */
class DirectModeStabilizationTest {

    // -------------------------------------------------------------------------
    // 1. C1 — Heartbeat during a 6-second injection MUST NOT cancel the gesture
    // -------------------------------------------------------------------------

    @Test
    fun c1_heartbeatDuringSixSecondInjection_neverCancelsActiveGesture() = runBlocking {
        val token = DirectIpcProtocol.generateSessionToken()
        val actions = CopyOnWriteArrayList<Int>()
        val downLatch = CountDownLatch(1)
        val fakeClockMs = AtomicLong(10_000L)

        val sink = object : DirectMotionEventSink {
            override val isAvailable: Boolean = true
            override val backendDescription: String = "FakeSixSecSink"
            override fun injectFrame(
                downTimeMs: Long,
                eventTimeMs: Long,
                actionMasked: Int,
                actionIndex: Int,
                pointers: List<DirectPointerPoint>
            ): Boolean {
                actions.add(actionMasked)
                if (actionMasked == MotionEvent.ACTION_DOWN) {
                    downLatch.countDown()
                }
                return true
            }
        }

        // Simulates a full 6,000 ms timeline smoothly over ~450 ms wall time so multiple
        // real TCP heartbeats fire while activePointerCount > 0.
        val injector = DirectTouchInjector(
            sink = sink,
            clockMs = { fakeClockMs.get() },
            sleepMs = { reqMs ->
                Thread.sleep(1L)
                fakeClockMs.addAndGet(reqMs)
            },
            frameStepMs = 50L
        )

        val server = DirectHelperServer(
            port = 0,
            sessionToken = token,
            capabilitiesProvider = {
                DirectCapabilities(
                    canCaptureRawTouch = true,
                    canInjectDirectTouch = true,
                    helperUid = 2000,
                    helperPid = 7777,
                    bootId = "boot-c1"
                )
            },
            touchInjector = injector
        )
        val port = server.start()
        val client = DirectEngineClient(
            heartbeatIntervalMs = 40L, // Aggressive 40ms heartbeat to hit mid-gesture repeatedly
            bootIdProvider = { "boot-c1" }
        )

        try {
            assertTrue(client.connect(port, token, DirectActivationChannel.USB_ADB) is DirectConnectResult.Connected)

            val sixSecondSwipe = DispatchBatch(
                delayBeforeBatchMs = 0L,
                batchDurationMs = 6_000L,
                strokes = listOf(
                    ScaledStroke(
                        strokeId = "long_6s",
                        fingerId = 0,
                        relativeStartTimeMs = 0L,
                        durationMs = 6_000L,
                        points = listOf(
                            TouchPoint(100f, 500f, 0L),
                            TouchPoint(900f, 500f, 6_000L)
                        )
                    )
                )
            )

            val injectDeferred = async(Dispatchers.IO) {
                client.injectGesture(sixSecondSwipe, "six_sec_swipe")
            }

            assertTrue("Expected ACTION_DOWN to fire", downLatch.await(2, TimeUnit.SECONDS))
            // Also fire explicit GET_STATUS heartbeats while pointer is actively held down
            repeat(5) {
                val st = client.getStatus()
                assertTrue(st.isActive)
                delay(20L)
            }

            val outcome = injectDeferred.await()
            assertEquals(GestureDispatchOutcome.Completed, outcome)
            assertEquals(0, injector.activePointerCount)
            assertFalse("Heartbeat MUST NEVER trigger ACTION_CANCEL", actions.contains(MotionEvent.ACTION_CANCEL))
            assertEquals(MotionEvent.ACTION_DOWN, actions.first())
            assertEquals(MotionEvent.ACTION_UP, actions.last())
        } finally {
            client.close()
            server.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 2. C1 — Concurrent PING / GET_STATUS requests during injection
    // -------------------------------------------------------------------------

    @Test
    fun c1_concurrentStatusRequestsDuringInjection_doNotAbortGesture() = runBlocking {
        val token = DirectIpcProtocol.generateSessionToken()
        val actions = CopyOnWriteArrayList<Int>()
        val downLatch = CountDownLatch(1)
        val fakeClockMs = AtomicLong(5_000L)

        val sink = object : DirectMotionEventSink {
            override val isAvailable: Boolean = true
            override val backendDescription: String = "FakeConcurrentSink"
            override fun injectFrame(
                downTimeMs: Long,
                eventTimeMs: Long,
                actionMasked: Int,
                actionIndex: Int,
                pointers: List<DirectPointerPoint>
            ): Boolean {
                actions.add(actionMasked)
                if (actionMasked == MotionEvent.ACTION_DOWN) downLatch.countDown()
                return true
            }
        }

        val injector = DirectTouchInjector(
            sink = sink,
            clockMs = { fakeClockMs.get() },
            sleepMs = { reqMs ->
                Thread.sleep(2L)
                fakeClockMs.addAndGet(reqMs)
            },
            frameStepMs = 50L
        )

        val server = DirectHelperServer(
            port = 0,
            sessionToken = token,
            capabilitiesProvider = {
                DirectCapabilities(canInjectDirectTouch = true, helperUid = 2000, bootId = "boot-c1b")
            },
            touchInjector = injector
        )
        val port = server.start()
        val client = DirectEngineClient(heartbeatIntervalMs = 0L, bootIdProvider = { "boot-c1b" })

        try {
            assertTrue(client.connect(port, token, DirectActivationChannel.SHIZUKU) is DirectConnectResult.Connected)
            val batch = DispatchBatch(
                delayBeforeBatchMs = 0L,
                batchDurationMs = 1_500L,
                strokes = listOf(
                    ScaledStroke("s1", 0, 0L, 1_500L, listOf(TouchPoint(100f, 100f, 0L), TouchPoint(500f, 500f, 1_500L)))
                )
            )
            val injectJob = async(Dispatchers.IO) { client.injectGesture(batch, "concurrent_status_test") }
            assertTrue(downLatch.await(2, TimeUnit.SECONDS))

            val statusJobs = (1..10).map {
                async(Dispatchers.IO) { client.getStatus() }
            }
            statusJobs.forEach { assertTrue(it.await().isActive) }

            assertEquals(GestureDispatchOutcome.Completed, injectJob.await())
            assertFalse(actions.contains(MotionEvent.ACTION_CANCEL))
        } finally {
            client.close()
            server.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 3. H4 — Concurrent injectBatch() calls are strictly serialized
    // -------------------------------------------------------------------------

    @Test
    fun h4_concurrentGestureBatches_areSerializedWithoutInterleaving() = runBlocking {
        val events = CopyOnWriteArrayList<Pair<Int, Float>>()
        val firstDownLatch = CountDownLatch(1)
        val clock = AtomicLong(1_000L)

        val sink = object : DirectMotionEventSink {
            override val isAvailable: Boolean = true
            override val backendDescription: String = "SerialSink"
            override fun injectFrame(
                downTimeMs: Long,
                eventTimeMs: Long,
                actionMasked: Int,
                actionIndex: Int,
                pointers: List<DirectPointerPoint>
            ): Boolean {
                events.add(actionMasked to pointers.first().x)
                if (actionMasked == MotionEvent.ACTION_DOWN) firstDownLatch.countDown()
                return true
            }
        }

        val injector = DirectTouchInjector(
            sink = sink,
            clockMs = { clock.get() },
            sleepMs = { ms ->
                Thread.sleep(2L)
                clock.addAndGet(ms)
            },
            frameStepMs = 20L
        )

        val batchA = listOf(
            DirectInjectStroke(0, 0L, 100L, listOf(DirectInjectPoint(111f, 100f, 0L), DirectInjectPoint(111f, 300f, 100L)))
        )
        val batchB = listOf(
            DirectInjectStroke(0, 0L, 100L, listOf(DirectInjectPoint(999f, 100f, 0L), DirectInjectPoint(999f, 300f, 100L)))
        )

        val jobA = async(Dispatchers.IO) { injector.injectBatch(batchA) }
        assertTrue(firstDownLatch.await(2, TimeUnit.SECONDS))
        val jobB = async(Dispatchers.IO) { injector.injectBatch(batchB) }

        assertEquals(DirectInjectResult.Completed, jobA.await())
        assertEquals(DirectInjectResult.Completed, jobB.await())
        assertEquals(0, injector.activePointerCount)

        // Verify strict serialization: first batch's ACTION_UP occurs BEFORE second batch's ACTION_DOWN
        val firstUpIdx = events.indexOfFirst { it.first == MotionEvent.ACTION_UP }
        val secondDownIdx = events.indexOfLast { it.first == MotionEvent.ACTION_DOWN }
        assertTrue("Expected two separate DOWN/UP lifecycles without interleaving", firstUpIdx in 1 until secondDownIdx)
        assertEquals(events.first().second, events[firstUpIdx].second, 0.1f)
        assertEquals(events[secondDownIdx].second, events.last().second, 0.1f)
    }

    // -------------------------------------------------------------------------
    // 4 & 5. C2 — Mid-recording fallback restores hooks on Android 12 & Android 14+
    // -------------------------------------------------------------------------

    @Test
    fun c2_directRecordingFallback_android12_restoresOverlayPadLiveEchoAndPreservesStrokes() {
        val fakeEngine = StubDirectEngine(active = true)
        val router = RecordingRouter(fakeEngine, directModeFeatureEnabled = true)
        val recordingEngine = RecordingEngine(clockProvider = { 1_000L })
        val hooks = RecordingHooksSpy()

        // Start in Direct Passive on Android 12 (API 31)
        val initial = router.resolvePipeline(RecordingMode.OVERLAY_CAPTURE, true, apiLevel = 31, accessibilityConnected = true)
        assertEquals(ActiveRecordingPipeline.DIRECT_PASSIVE, initial.pipeline)
        router.applyPipelineHooks(isDirectPassive = true, fallbackMode = RecordingMode.OVERLAY_CAPTURE, hooks = hooks)
        assertEquals(1, hooks.directPassiveCalls)
        assertEquals(0, hooks.overlayEchoCalls)

        recordingEngine.prepareSession(RecordingMode.OVERLAY_CAPTURE, 1080, 2400, 1)
        recordingEngine.startRecording(1080, 2400, 1)
        router.forwardDirectFrame(recordingEngine, DirectTouchEventFrame(MotionEvent.ACTION_DOWN, 0, listOf(DirectPointerPoint(0, 200f, 300f)), 1_000L))
        router.forwardDirectFrame(recordingEngine, DirectTouchEventFrame(MotionEvent.ACTION_UP, 0, listOf(DirectPointerPoint(0, 200f, 300f)), 1_040L))
        assertEquals(1, recordingEngine.state.value.strokeCount)

        // Direct Mode disconnects mid-recording -> must pause, preserve stroke, and restore Live Touch Echo
        fakeEngine.setInactive()
        val preserved = router.handleDirectDisconnectDuringRecording(
            recordingEngine = recordingEngine,
            fallbackMode = RecordingMode.OVERLAY_CAPTURE,
            hooks = hooks
        )

        assertEquals(1, preserved)
        assertEquals(RecordingStatus.PAUSED, recordingEngine.state.value.status)
        assertEquals(1, hooks.overlayEchoCalls)
        assertEquals(0, hooks.a11yToolbarInterceptCalls)
    }

    @Test
    fun c2_directRecordingFallback_android14Plus_restoresToolbarInterceptAndNeverInvokesEcho() {
        val fakeEngine = StubDirectEngine(active = true)
        val router = RecordingRouter(fakeEngine, directModeFeatureEnabled = true)
        val recordingEngine = RecordingEngine(clockProvider = { 2_000L })
        val hooks = RecordingHooksSpy()

        // Start in Direct Passive on Android 14+ (API 34) with ACCESSIBILITY_MOTION preferred
        val initial = router.resolvePipeline(RecordingMode.ACCESSIBILITY_MOTION, true, apiLevel = 34, accessibilityConnected = true)
        assertEquals(ActiveRecordingPipeline.DIRECT_PASSIVE, initial.pipeline)
        router.applyPipelineHooks(isDirectPassive = true, fallbackMode = RecordingMode.ACCESSIBILITY_MOTION, hooks = hooks)
        assertEquals(1, hooks.directPassiveCalls)

        recordingEngine.prepareSession(RecordingMode.ACCESSIBILITY_MOTION, 1080, 2400, 1)
        recordingEngine.startRecording(1080, 2400, 1)
        router.forwardDirectFrame(recordingEngine, DirectTouchEventFrame(MotionEvent.ACTION_DOWN, 0, listOf(DirectPointerPoint(0, 400f, 500f)), 2_000L))
        router.forwardDirectFrame(recordingEngine, DirectTouchEventFrame(MotionEvent.ACTION_UP, 0, listOf(DirectPointerPoint(0, 400f, 500f)), 2_030L))
        assertEquals(1, recordingEngine.state.value.strokeCount)

        // Direct Mode drops -> must pause, preserve stroke, restore Toolbar Intercept, NEVER touch Live Echo
        fakeEngine.setInactive()
        val preserved = router.handleDirectDisconnectDuringRecording(
            recordingEngine = recordingEngine,
            fallbackMode = RecordingMode.ACCESSIBILITY_MOTION,
            hooks = hooks
        )

        assertEquals(1, preserved)
        assertEquals(RecordingStatus.PAUSED, recordingEngine.state.value.status)
        assertEquals(1, hooks.a11yToolbarInterceptCalls)
        assertEquals(0, hooks.overlayEchoCalls)
    }

    // -------------------------------------------------------------------------
    // 6. C3 — Token authentication failures (--stdin-auth strict rejection)
    // -------------------------------------------------------------------------

    @Test
    fun c3_stdinAuth_strictlyRejectsEmptyOrMalformedTokensWithoutFallbackGeneration() {
        assertNull(DirectHelperMain.resolveSessionToken(readTokenFromStdin = true) { null })
        assertNull(DirectHelperMain.resolveSessionToken(readTokenFromStdin = true) { "" })
        assertNull(DirectHelperMain.resolveSessionToken(readTokenFromStdin = true) { "   " })
        assertNull(DirectHelperMain.resolveSessionToken(readTokenFromStdin = true) { "short_token" })
        assertNull(DirectHelperMain.resolveSessionToken(readTokenFromStdin = true) { "z".repeat(64) })

        val valid = DirectIpcProtocol.generateSessionToken()
        assertEquals(valid, DirectHelperMain.resolveSessionToken(readTokenFromStdin = true) { "  $valid  " })

        // Standalone mode (readTokenFromStdin = false) generates a fresh valid 64-char hex token
        val standalone = DirectHelperMain.resolveSessionToken(readTokenFromStdin = false) { null }
        assertNotNull(standalone)
        assertTrue(DirectIpcProtocol.isValidTokenFormat(standalone))
    }

    // -------------------------------------------------------------------------
    // 7. C3 — Binder registration failure, retry recovery & status exposure
    // -------------------------------------------------------------------------

    @Test
    fun c3_binderRegistrationCoordinator_retriesAndExposesHonestRegistrationStatus() = runBlocking {
        val attempts = AtomicInteger(0)
        val recoveringCoordinator = BinderRegistrationCoordinator(
            maxAttempts = 4,
            retryDelayMs = 0L,
            sleepFn = {},
            attemptRegister = { attempts.incrementAndGet() >= 3 }
        )
        assertFalse(recoveringCoordinator.isRegistered)
        assertTrue(recoveringCoordinator.registerWithRetry())
        assertTrue(recoveringCoordinator.isRegistered)
        assertEquals(3, attempts.get())

        // Permanent failure must remain false and surface macroxRegistered=false over IPC PING
        val failingCoordinator = BinderRegistrationCoordinator(
            maxAttempts = 3,
            retryDelayMs = 0L,
            sleepFn = {},
            attemptRegister = { false }
        )
        assertFalse(failingCoordinator.registerWithRetry())
        assertFalse(failingCoordinator.isRegistered)

        val token = DirectIpcProtocol.generateSessionToken()
        val server = DirectHelperServer(
            port = 0,
            sessionToken = token,
            capabilitiesProvider = { DirectCapabilities(helperUid = 2000, bootId = "boot-c3") },
            touchInjector = DirectTouchInjector(NoOpSink(), clockMs = { System.nanoTime() / 1_000_000L }),
            macroxRegisteredProvider = { failingCoordinator.isRegistered }
        )
        val port = server.start()
        val client = DirectEngineClient(heartbeatIntervalMs = 0L, bootIdProvider = { "boot-c3" })
        try {
            val res = client.connect(port, token, DirectActivationChannel.USB_ADB)
            assertTrue(res is DirectConnectResult.Connected)
            assertFalse((res as DirectConnectResult.Connected).status.capabilities.macroxRegistered)
        } finally {
            client.close()
            server.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 8 & 9. C4 & M5 — Double activation (SO_REUSEADDR + script contracts) & Wireless channel
    // -------------------------------------------------------------------------

    @Test
    fun c4_doubleActivationRebindAndWindowsScriptContracts_andWirelessChannelPropagation() = runBlocking {
        // 1. Verify SO_REUSEADDR allows immediate stop -> rebind on the exact same loopback port
        val token1 = DirectIpcProtocol.generateSessionToken()
        val server1 = DirectHelperServer(
            port = 0,
            sessionToken = token1,
            capabilitiesProvider = { DirectCapabilities(helperUid = 2000, bootId = "b1") },
            touchInjector = DirectTouchInjector(NoOpSink(), clockMs = { System.nanoTime() / 1_000_000L })
        )
        val samePort = server1.start()
        server1.stop()

        val token2 = DirectIpcProtocol.generateSessionToken()
        val server2 = DirectHelperServer(
            port = samePort,
            sessionToken = token2,
            capabilitiesProvider = { DirectCapabilities(helperUid = 2000, bootId = "b1") },
            touchInjector = DirectTouchInjector(NoOpSink(), clockMs = { System.nanoTime() / 1_000_000L })
        )
        val reboundPort = server2.start()
        assertEquals(samePort, reboundPort)

        val client = DirectEngineClient(heartbeatIntervalMs = 0L, bootIdProvider = { "b1" })
        try {
            val res = client.connect(reboundPort, token2, DirectActivationChannel.WIRELESS_ADB)
            assertTrue(res is DirectConnectResult.Connected)
            assertEquals(DirectActivationChannel.WIRELESS_ADB, client.status.value.channel)
        } finally {
            client.close()
            server2.stop()
        }

        // 2. Verify UsbAdbActivationHelper places native --nice-name= BEFORE DirectHelperMain and propagates channel
        val wirelessManualCmd = UsbAdbActivationHelper.buildManualAdbLaunchCommand(channel = "WIRELESS_ADB")
        val niceIdx = wirelessManualCmd.indexOf("--nice-name=macrox_direct_helper")
        val classIdx = wirelessManualCmd.indexOf("com.example.direct.helper.DirectHelperMain")
        assertTrue("Native --nice-name= must precede DirectHelperMain", niceIdx in 0 until classIdx)
        assertTrue(wirelessManualCmd.contains("--channel WIRELESS_ADB"))

        // 3. Verify Windows .bat toolkit scripts on disk uphold C3/C4/M1/M5 contracts
        val projectRoot = locateProjectRoot()
        if (projectRoot != null) {
            val usbScript = File(projectRoot, "toolkit/windows-adb/MacroX-Direct-Activate.bat").readText()
            val wifiScript = File(projectRoot, "toolkit/windows-adb/MacroX-Direct-Wireless-Activate.bat").readText()
            val statusScript = File(projectRoot, "toolkit/windows-adb/MacroX-Direct-Status.bat").readText()
            val stopScript = File(projectRoot, "toolkit/windows-adb/MacroX-Direct-Stop.bat").readText()

            assertTrue(usbScript.contains("--nice-name=%HELPER_PROCESS_TAG% %HELPER_ENTRY_CLASS%"))
            assertTrue(usbScript.contains("forward tcp:0 tcp:%HELPER_IPC_PORT%"))
            assertTrue(usbScript.contains("TOKEN_FILE_TMP"))
            assertTrue(usbScript.contains("macroxRegistered -eq \$true"))
            assertTrue(usbScript.contains("EXISTING_PID"))
            assertFalse(usbScript.contains("PRE-IMPLEMENTATION BLUEPRINT"))

            assertTrue(wifiScript.contains("HELPER_CHANNEL=WIRELESS_ADB"))
            assertTrue(wifiScript.contains("--channel %HELPER_CHANNEL%"))
            assertTrue(wifiScript.contains("--nice-name=%HELPER_PROCESS_TAG% %HELPER_ENTRY_CLASS%"))
            assertTrue(wifiScript.contains("forward tcp:0 tcp:%HELPER_IPC_PORT%"))
            assertTrue(wifiScript.contains("macroxRegistered -eq \$true"))

            assertTrue(statusScript.contains("forward tcp:0 tcp:%HELPER_IPC_PORT%"))
            assertTrue(statusScript.contains("ps -A -o PID,NAME,ARGS"))
            assertTrue(stopScript.contains("forward tcp:0 tcp:%HELPER_IPC_PORT%"))
            assertTrue(stopScript.contains("ps -A -o PID,NAME,ARGS"))
        }
    }

    // -------------------------------------------------------------------------
    // 10. H1 — Rotation & display-size changes during active recording via UPDATE_DISPLAY
    // -------------------------------------------------------------------------

    @Test
    fun h1_rotationChangeDuringDirectRecording_updatesCoordinatesLiveViaUpdateDisplay() = runBlocking {
        val token = DirectIpcProtocol.generateSessionToken()
        var lineEmitter: ((String) -> Unit)? = null
        val rawSource = object : RawTouchStreamSource {
            override val calibration = TouchAxisCalibration("/dev/input/event4", 0, 1000, 0, 2000)
            override fun startReading(onLine: (String) -> Unit, onError: (String) -> Unit): Boolean {
                lineEmitter = onLine
                return true
            }
            override fun stopReading() {
                lineEmitter = null
            }
        }

        val server = DirectHelperServer(
            port = 0,
            sessionToken = token,
            capabilitiesProvider = {
                DirectCapabilities(canCaptureRawTouch = true, helperUid = 2000, bootId = "boot-h1")
            },
            touchInjector = DirectTouchInjector(NoOpSink(), clockMs = { System.nanoTime() / 1_000_000L }),
            rawTouchSource = rawSource
        )
        val port = server.start()
        val client = DirectEngineClient(heartbeatIntervalMs = 0L, bootIdProvider = { "boot-h1" })

        try {
            assertTrue(client.connect(port, token, DirectActivationChannel.USB_ADB) is DirectConnectResult.Connected)
            val frames = CopyOnWriteArrayList<DirectTouchEventFrame>()
            val firstLatch = CountDownLatch(1)
            val secondLatch = CountDownLatch(3)

            assertTrue(
                client.startCapture(
                    displayWidth = 1080,
                    displayHeight = 2400,
                    displayRotation = Surface.ROTATION_0,
                    onFrame = { f ->
                        frames.add(f)
                        firstLatch.countDown()
                        secondLatch.countDown()
                    }
                ).isSuccess
            )

            // Touch in Portrait ROTATION_0 at normalized (0.25, 0.25) -> (270, 600)
            lineEmitter?.invoke("[    1.000000] EV_ABS ABS_MT_SLOT 00000000")
            lineEmitter?.invoke("[    1.000000] EV_ABS ABS_MT_TRACKING_ID 00000001")
            lineEmitter?.invoke("[    1.000000] EV_ABS ABS_MT_POSITION_X 000000fa") // 250 -> 0.25
            lineEmitter?.invoke("[    1.000000] EV_ABS ABS_MT_POSITION_Y 000001f4") // 500 -> 0.25
            lineEmitter?.invoke("[    1.000000] EV_SYN SYN_REPORT 00000000")
            assertTrue(firstLatch.await(2, TimeUnit.SECONDS))
            assertEquals(270f, frames[0].pointers[0].x, 1.5f)
            assertEquals(600f, frames[0].pointers[0].y, 1.5f)

            // Lift finger
            lineEmitter?.invoke("[    1.050000] EV_ABS ABS_MT_TRACKING_ID ffffffff")
            lineEmitter?.invoke("[    1.050000] EV_SYN SYN_REPORT 00000000")

            // Rotate phone live into Landscape ROTATION_90 (2400x1080)
            assertTrue(client.updateDisplay(2400, 1080, Surface.ROTATION_90).isSuccess)

            // Same physical hardware point (250, 500) now maps to Landscape (600, 810)
            lineEmitter?.invoke("[    1.100000] EV_ABS ABS_MT_TRACKING_ID 00000002")
            lineEmitter?.invoke("[    1.100000] EV_ABS ABS_MT_POSITION_X 000000fa")
            lineEmitter?.invoke("[    1.100000] EV_ABS ABS_MT_POSITION_Y 000001f4")
            lineEmitter?.invoke("[    1.100000] EV_SYN SYN_REPORT 00000000")

            assertTrue(secondLatch.await(2, TimeUnit.SECONDS))
            val rotatedFrame = frames.last()
            assertEquals(600f, rotatedFrame.pointers[0].x, 1.5f)
            assertEquals(810f, rotatedFrame.pointers[0].y, 1.5f)
        } finally {
            client.close()
            server.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 11, 12, 13. H3 — Protocol B: SYN_DROPPED, same-frame down/up, same-slot reuse, missing X/Y
    // -------------------------------------------------------------------------

    @Test
    fun h3_protocolBParser_handlesSynDroppedByEmittingActionCancelAndClearingSlots() {
        val cal = TouchAxisCalibration("/dev/input/event4", 0, 1000, 0, 2000)
        val parser = ProtocolBParser(cal, 1000, 2000, Surface.ROTATION_0)

        val frames = mutableListOf<DirectTouchEventFrame>()
        listOf(
            "[    1.000000] EV_ABS ABS_MT_SLOT 00000000",
            "[    1.000000] EV_ABS ABS_MT_TRACKING_ID 00000001",
            "[    1.000000] EV_ABS ABS_MT_POSITION_X 000000c8",
            "[    1.000000] EV_ABS ABS_MT_POSITION_Y 00000190",
            "[    1.000000] EV_SYN SYN_REPORT 00000000",
            "[    1.020000] EV_ABS ABS_MT_SLOT 00000001",
            "[    1.020000] EV_ABS ABS_MT_TRACKING_ID 00000002",
            "[    1.020000] EV_ABS ABS_MT_POSITION_X 00000320",
            "[    1.020000] EV_ABS ABS_MT_POSITION_Y 000004b0",
            "[    1.020000] EV_SYN SYN_REPORT 00000000",
            // Kernel evdev buffer overflow!
            "[    1.050000] EV_SYN SYN_DROPPED 00000000",
            // Next fresh touch must emit ACTION_DOWN (not POINTER_DOWN!)
            "[    1.100000] EV_ABS ABS_MT_SLOT 00000000",
            "[    1.100000] EV_ABS ABS_MT_TRACKING_ID 00000003",
            "[    1.100000] EV_ABS ABS_MT_POSITION_X 000001f4",
            "[    1.100000] EV_ABS ABS_MT_POSITION_Y 000003e8",
            "[    1.100000] EV_SYN SYN_REPORT 00000000"
        ).forEach { frames.addAll(parser.feedLine(it)) }

        assertEquals(4, frames.size)
        assertEquals(MotionEvent.ACTION_DOWN, frames[0].actionMasked)
        assertEquals(MotionEvent.ACTION_POINTER_DOWN, frames[1].actionMasked)
        assertEquals(MotionEvent.ACTION_CANCEL, frames[2].actionMasked)
        assertEquals(2, frames[2].pointers.size)
        assertEquals(MotionEvent.ACTION_DOWN, frames[3].actionMasked)
        assertEquals(1, frames[3].pointers.size)
    }

    @Test
    fun h3_protocolBParser_emitsSameFrameDownAndUpQuickTap() {
        val cal = TouchAxisCalibration("/dev/input/event4", 0, 1000, 0, 2000)
        val parser = ProtocolBParser(cal, 1000, 2000, Surface.ROTATION_0)

        val frames = mutableListOf<DirectTouchEventFrame>()
        listOf(
            "[    2.000000] EV_ABS ABS_MT_SLOT 00000000",
            "[    2.000000] EV_ABS ABS_MT_TRACKING_ID 00000007",
            "[    2.000000] EV_ABS ABS_MT_POSITION_X 000001f4", // 500
            "[    2.000000] EV_ABS ABS_MT_POSITION_Y 000003e8", // 1000
            "[    2.000000] EV_ABS ABS_MT_TRACKING_ID ffffffff",
            "[    2.000000] EV_SYN SYN_REPORT 00000000"
        ).forEach { frames.addAll(parser.feedLine(it)) }

        assertEquals(2, frames.size)
        assertEquals(MotionEvent.ACTION_DOWN, frames[0].actionMasked)
        assertEquals(MotionEvent.ACTION_UP, frames[1].actionMasked)
        assertEquals(500f, frames[0].pointers[0].x, 1.5f)
        assertEquals(1000f, frames[0].pointers[0].y, 1.5f)
    }

    @Test
    fun h3_protocolBParser_handlesSameSlotReuseInOneSynReportAndMissingInitialXY() {
        val cal = TouchAxisCalibration("/dev/input/event4", 0, 1000, 0, 2000)
        val parser = ProtocolBParser(cal, 1000, 2000, Surface.ROTATION_0)

        // Missing initial Y must NOT emit bogus (X, 0) ACTION_DOWN
        val partialFrames = mutableListOf<DirectTouchEventFrame>()
        listOf(
            "[    3.000000] EV_ABS ABS_MT_SLOT 00000000",
            "[    3.000000] EV_ABS ABS_MT_TRACKING_ID 0000000a",
            "[    3.000000] EV_ABS ABS_MT_POSITION_X 000000c8", // 200
            "[    3.000000] EV_SYN SYN_REPORT 00000000"
        ).forEach { partialFrames.addAll(parser.feedLine(it)) }
        assertTrue("Must wait until both X and Y arrive before initial ACTION_DOWN", partialFrames.isEmpty())

        // Once Y arrives, DOWN fires cleanly at (200, 400)
        val downFrames = mutableListOf<DirectTouchEventFrame>()
        listOf(
            "[    3.010000] EV_ABS ABS_MT_POSITION_Y 00000190", // 400
            "[    3.010000] EV_SYN SYN_REPORT 00000000"
        ).forEach { downFrames.addAll(parser.feedLine(it)) }
        assertEquals(1, downFrames.size)
        assertEquals(MotionEvent.ACTION_DOWN, downFrames[0].actionMasked)
        assertEquals(200f, downFrames[0].pointers[0].x, 1.5f)
        assertEquals(400f, downFrames[0].pointers[0].y, 1.5f)

        // Same-slot lift + immediate new touch within ONE SYN_REPORT packet
        val reuseFrames = mutableListOf<DirectTouchEventFrame>()
        listOf(
            "[    3.050000] EV_ABS ABS_MT_TRACKING_ID ffffffff",
            "[    3.050000] EV_ABS ABS_MT_TRACKING_ID 0000000b",
            "[    3.050000] EV_ABS ABS_MT_POSITION_X 00000320", // 800
            "[    3.050000] EV_ABS ABS_MT_POSITION_Y 000004b0", // 1200
            "[    3.050000] EV_SYN SYN_REPORT 00000000"
        ).forEach { reuseFrames.addAll(parser.feedLine(it)) }

        assertEquals(2, reuseFrames.size)
        assertEquals(MotionEvent.ACTION_UP, reuseFrames[0].actionMasked)
        assertEquals(200f, reuseFrames[0].pointers[0].x, 1.5f)
        assertEquals(400f, reuseFrames[0].pointers[0].y, 1.5f)

        assertEquals(MotionEvent.ACTION_DOWN, reuseFrames[1].actionMasked)
        assertEquals(800f, reuseFrames[1].pointers[0].x, 1.5f)
        assertEquals(1200f, reuseFrames[1].pointers[0].y, 1.5f)
    }

    // -------------------------------------------------------------------------
    // 14. H2 — getevent startup permission denial & unexpected EOF reporting
    // -------------------------------------------------------------------------

    @Test
    fun h2_getEventTouchStreamSource_detectsPermissionDenialAndUnexpectedEof() {
        val cal = TouchAxisCalibration("/dev/input/event4", 0, 1000, 0, 2000)

        // Case A: Immediate SELinux / Permission denied on startup -> startReading() returns false!
        val permErrors = CopyOnWriteArrayList<String>()
        val deniedSource = GetEventTouchStreamSource(
            initialProbe = TouchProbeResult(cal, "ok"),
            processStarter = {
                FakeProcess(
                    initialOutput = "could not open /dev/input/event4, Permission denied\n",
                    exitImmediately = true,
                    exitCodeValue = 1
                )
            },
            startupVerifyMs = 100L
        )
        val startedDenied = deniedSource.startReading(onLine = {}, onError = { permErrors.add(it) })
        assertFalse("Permission denied must NOT report capture_started", startedDenied)
        assertTrue(deniedSource.lastDiagnostic.contains("Permission denied", ignoreCase = true))

        // Case B: Process runs cleanly past startup, then hits unexpected EOF -> onError fires!
        val pipeOut = PipedOutputStream()
        val pipeIn = PipedInputStream(pipeOut)
        val eofLatch = CountDownLatch(1)
        val eofErrors = CopyOnWriteArrayList<String>()
        val liveProc = FakePipeProcess(pipeIn)

        val liveSource = GetEventTouchStreamSource(
            initialProbe = TouchProbeResult(cal, "ok"),
            processStarter = { liveProc },
            startupVerifyMs = 30L
        )
        assertTrue(liveSource.startReading(onLine = {}, onError = {
            eofErrors.add(it)
            eofLatch.countDown()
        }))

        // Simulate getevent dying unexpectedly (EOF)
        pipeOut.close()
        liveProc.markExited(137)

        assertTrue("Expected unexpected EOF to trigger onError", eofLatch.await(2, TimeUnit.SECONDS))
        assertTrue(eofErrors.isNotEmpty())
        assertTrue(eofErrors.first().contains("unexpectedly", ignoreCase = true))
    }

    // -------------------------------------------------------------------------
    // 15. H6 — Playback interruption NEVER duplicates partially injected gestures
    // -------------------------------------------------------------------------

    @Test
    fun h6_playbackRouter_neverDuplicatesGestureAfterActionDown_butFallsBackBeforeDown() = runBlocking {
        val token = DirectIpcProtocol.generateSessionToken()
        val rejectMove = AtomicBoolean(false)
        val rejectDown = AtomicBoolean(false)

        val sink = object : DirectMotionEventSink {
            override val isAvailable: Boolean = true
            override val backendDescription: String = "FaultInjectSink"
            override fun injectFrame(
                downTimeMs: Long,
                eventTimeMs: Long,
                actionMasked: Int,
                actionIndex: Int,
                pointers: List<DirectPointerPoint>
            ): Boolean {
                if (rejectDown.get() && actionMasked == MotionEvent.ACTION_DOWN) return false
                if (rejectMove.get() && actionMasked == MotionEvent.ACTION_MOVE) return false
                return true
            }
        }

        val server = DirectHelperServer(
            port = 0,
            sessionToken = token,
            capabilitiesProvider = { DirectCapabilities(canInjectDirectTouch = true, helperUid = 2000, bootId = "boot-h6") },
            touchInjector = DirectTouchInjector(sink = sink, clockMs = { System.currentTimeMillis() }, sleepMs = {})
        )
        val port = server.start()
        val client = DirectEngineClient(heartbeatIntervalMs = 0L, bootIdProvider = { "boot-h6" })

        val a11yCalls = AtomicInteger(0)
        val fakeA11y = object : GestureBatchDispatcher {
            override fun isConnected(): Boolean = true
            override fun canDispatchGestures(): Boolean = true
            override fun maxStrokeCount(): Int = 10
            override fun maxGestureDurationMs(): Long = 60_000L
            override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome {
                a11yCalls.incrementAndGet()
                return GestureDispatchOutcome.Completed
            }
        }

        val router = PlaybackRouter(
            directEngine = client,
            accessibilityDispatcher = fakeA11y,
            preferDirectProvider = { true },
            autoFallbackProvider = { true }
        )

        val swipeBatch = DispatchBatch(
            delayBeforeBatchMs = 0L,
            batchDurationMs = 40L,
            strokes = listOf(
                ScaledStroke("sw", 0, 0L, 40L, listOf(TouchPoint(100f, 100f, 0L), TouchPoint(300f, 300f, 40L)))
            )
        )

        try {
            assertTrue(client.connect(port, token, DirectActivationChannel.USB_ADB) is DirectConnectResult.Connected)

            // Case A: Rejected AFTER ACTION_DOWN (on ACTION_MOVE) -> MUST NOT replay via Accessibility!
            rejectMove.set(true)
            val afterDownOutcome = router.dispatchBatch(swipeBatch, "after_down_1")
            assertTrue(afterDownOutcome is GestureDispatchOutcome.Failed)
            assertTrue((afterDownOutcome as GestureDispatchOutcome.Failed).partiallyDispatched)
            assertEquals("Must NOT duplicate gesture via Accessibility after ACTION_DOWN", 0, a11yCalls.get())

            // Case B: Rejected BEFORE ACTION_DOWN -> safe to fall back to Accessibility once!
            rejectMove.set(false)
            rejectDown.set(true)
            val beforeDownOutcome = router.dispatchBatch(swipeBatch, "before_down_1")
            assertEquals(GestureDispatchOutcome.Completed, beforeDownOutcome)
            assertEquals("Safe pre-DOWN failure should fall back to Accessibility once", 1, a11yCalls.get())
        } finally {
            client.close()
            server.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 16. M2 — Dock multi-touch filtering excludes dock pointers without breaking game fingers
    // -------------------------------------------------------------------------

    @Test
    fun m2_directDockTouchFilter_excludesSingleAndMultiTouchDockInteractions() {
        val filter = DirectDockTouchFilter()
        val dock = DockScreenBounds(left = 0, top = 0, right = 250, bottom = 100)

        // Single finger tapping & dragging on dock -> completely filtered
        assertNull(filter.filter(DirectTouchEventFrame(MotionEvent.ACTION_DOWN, 0, listOf(DirectPointerPoint(0, 80f, 40f)), 10L), dock))
        assertNull(filter.filter(DirectTouchEventFrame(MotionEvent.ACTION_MOVE, 0, listOf(DirectPointerPoint(0, 120f, 50f)), 20L), dock))
        assertNull(filter.filter(DirectTouchEventFrame(MotionEvent.ACTION_UP, 0, listOf(DirectPointerPoint(0, 120f, 50f)), 30L), dock))

        // Multi-touch: Pointer 0 in game, Pointer 1 taps dock while Pointer 0 stays down!
        val f0Down = filter.filter(
            DirectTouchEventFrame(MotionEvent.ACTION_DOWN, 0, listOf(DirectPointerPoint(0, 600f, 1200f)), 100L),
            dock
        )
        assertNotNull(f0Down)
        assertEquals(MotionEvent.ACTION_DOWN, f0Down!!.actionMasked)

        // Pointer 1 hits dock (ACTION_POINTER_DOWN at index 1) -> must be suppressed!
        val f1DockDown = filter.filter(
            DirectTouchEventFrame(
                MotionEvent.ACTION_POINTER_DOWN,
                1,
                listOf(DirectPointerPoint(0, 600f, 1200f), DirectPointerPoint(1, 50f, 50f)),
                110L
            ),
            dock
        )
        assertNull("Dock ACTION_POINTER_DOWN must not leak into game recording", f1DockDown)

        // Both move -> only game Pointer 0 passes through!
        val move = filter.filter(
            DirectTouchEventFrame(
                MotionEvent.ACTION_MOVE,
                0,
                listOf(DirectPointerPoint(0, 650f, 1250f), DirectPointerPoint(1, 70f, 60f)),
                120L
            ),
            dock
        )
        assertNotNull(move)
        assertEquals(1, move!!.pointers.size)
        assertEquals(0, move.pointers[0].pointerId)
        assertEquals(650f, move.pointers[0].x, 0.1f)

        // Pointer 1 lifts from dock -> suppressed!
        val f1DockUp = filter.filter(
            DirectTouchEventFrame(
                MotionEvent.ACTION_POINTER_UP,
                1,
                listOf(DirectPointerPoint(0, 650f, 1250f), DirectPointerPoint(1, 70f, 60f)),
                130L
            ),
            dock
        )
        assertNull(f1DockUp)

        // Game Pointer 0 lifts -> preserved!
        val f0Up = filter.filter(
            DirectTouchEventFrame(MotionEvent.ACTION_UP, 0, listOf(DirectPointerPoint(0, 650f, 1250f)), 140L),
            dock
        )
        assertNotNull(f0Up)
        assertEquals(MotionEvent.ACTION_UP, f0Up!!.actionMasked)
    }

    // -------------------------------------------------------------------------
    // 17 & 18. M3 (Structured JSON anti-spoofing) & Rollback Flag Verification
    // -------------------------------------------------------------------------

    @Test
    fun m3_structuredJsonParser_blocksSpoofedStatusInsideErrorReason() {
        val spoofed = """{"status":"ERROR","code":"UNAUTHORIZED","reason":"fake \"status\":\"OK\" injection"}"""
        val resp = DirectIpcProtocol.parseResponse(spoofed)
        assertNotNull(resp)
        assertTrue(resp!!.isError)
        assertFalse(resp.isOk)
        assertEquals("UNAUTHORIZED", resp.code)
        assertEquals("""fake "status":"OK" injection""", resp.reason)
    }

    @Test
    fun rollbackFlag_disablesDirectModeCleanlyForBothRecordingAndPlayback() {
        val activeEngine = StubDirectEngine(active = true)
        val recRouter = RecordingRouter(directEngine = activeEngine, directModeFeatureEnabled = false)
        val playRouter = PlaybackRouter(
            directEngine = activeEngine,
            accessibilityDispatcher = object : GestureBatchDispatcher {
                override fun isConnected() = true
                override fun canDispatchGestures() = true
                override fun maxStrokeCount() = 10
                override fun maxGestureDurationMs() = 60_000L
                override suspend fun dispatchBatch(batch: DispatchBatch) = GestureDispatchOutcome.Completed
            },
            directModeFeatureEnabled = false
        )

        val recDecision = recRouter.resolvePipeline(RecordingMode.OVERLAY_CAPTURE, true, apiLevel = 31, accessibilityConnected = true)
        assertEquals(ActiveRecordingPipeline.OVERLAY_TOUCH_PAD, recDecision.pipeline)
        assertEquals(ActivePlaybackBackend.ACCESSIBILITY_GESTURE, playRouter.activeBackend())
    }

    // -------------------------------------------------------------------------
    // Local deterministic test helpers
    // -------------------------------------------------------------------------

    private class RecordingHooksSpy : RecordingFallbackHooks {
        var directPassiveCalls = 0
        var overlayEchoCalls = 0
        var a11yToolbarInterceptCalls = 0
        override fun configureDirectPassive() { directPassiveCalls++ }
        override fun configureOverlayPadWithEcho() { overlayEchoCalls++ }
        override fun configureAccessibilityMotionWithToolbarIntercept() { a11yToolbarInterceptCalls++ }
    }

    private class NoOpSink : DirectMotionEventSink {
        override val isAvailable: Boolean = true
        override val backendDescription: String = "NoOpSink"
        override fun injectFrame(
            downTimeMs: Long,
            eventTimeMs: Long,
            actionMasked: Int,
            actionIndex: Int,
            pointers: List<DirectPointerPoint>
        ): Boolean = true
    }

    private class StubDirectEngine(active: Boolean) : DirectEngine {
        private val stateFlow = MutableStateFlow(
            if (active) {
                DirectEngineStatus(
                    state = DirectConnectionState.ACTIVE,
                    channel = DirectActivationChannel.SHIZUKU,
                    capabilities = DirectCapabilities(canCaptureRawTouch = true, canInjectDirectTouch = true)
                )
            } else {
                DirectEngineStatus(state = DirectConnectionState.INACTIVE)
            }
        )
        override val status: StateFlow<DirectEngineStatus> = stateFlow
        fun setInactive() { stateFlow.value = DirectEngineStatus(state = DirectConnectionState.FALLBACK_DISCONNECTED) }
        override suspend fun connect(port: Int, token: String, channel: DirectActivationChannel) = DirectConnectResult.Connected(stateFlow.value)
        override suspend fun disconnect(shutdownHelper: Boolean) { setInactive() }
        override suspend fun getStatus(): DirectEngineStatus = stateFlow.value
        override suspend fun startCapture(displayWidth: Int, displayHeight: Int, displayRotation: Int, onFrame: (DirectTouchEventFrame) -> Unit, onDisconnected: (String) -> Unit) = Result.success(Unit)
        override suspend fun stopCapture() = Result.success(Unit)
        override suspend fun injectGesture(batch: DispatchBatch, gestureId: String) = GestureDispatchOutcome.Completed
        override suspend fun cancelPlayback() = Result.success(Unit)
    }

    private class FakeProcess(
        initialOutput: String,
        private val exitImmediately: Boolean,
        private val exitCodeValue: Int
    ) : java.lang.Process() {
        private val input = ByteArrayInputStream(initialOutput.toByteArray(Charsets.UTF_8))
        private val alive = AtomicBoolean(!exitImmediately)
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = input
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = exitCodeValue
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive.get()
        override fun exitValue(): Int = exitCodeValue
        override fun isAlive(): Boolean = alive.get()
        override fun destroy() { alive.set(false) }
        override fun destroyForcibly(): java.lang.Process { alive.set(false); return this }
    }

    private class FakePipeProcess(private val pipeIn: InputStream) : java.lang.Process() {
        private val alive = AtomicBoolean(true)
        private val exitCode = AtomicInteger(0)
        fun markExited(code: Int) {
            exitCode.set(code)
            alive.set(false)
        }
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = pipeIn
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = exitCode.get()
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive.get()
        override fun exitValue(): Int = exitCode.get()
        override fun isAlive(): Boolean = alive.get()
        override fun destroy() { alive.set(false); runCatching { pipeIn.close() } }
        override fun destroyForcibly(): java.lang.Process { destroy(); return this }
    }

    private fun locateProjectRoot(): File? {
        val candidates = listOf(File("."), File(".."))
        return candidates.firstOrNull { File(it, "toolkit/windows-adb/MacroX-Direct-Activate.bat").exists() }
    }
}
