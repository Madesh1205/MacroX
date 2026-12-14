package com.example

import android.view.MotionEvent
import android.view.Surface
import com.example.accessibility.GestureDispatchOutcome
import com.example.direct.ActivePlaybackBackend
import com.example.direct.ActiveRecordingPipeline
import com.example.direct.DirectActivationChannel
import com.example.direct.DirectBinderProvider
import com.example.direct.DirectCapabilities
import com.example.direct.DirectConnectResult
import com.example.direct.DirectConnectionState
import com.example.direct.DirectEngine
import com.example.direct.DirectEngineClient
import com.example.direct.DirectEngineStatus
import com.example.direct.DirectPointerPoint
import com.example.direct.DirectTouchEventFrame
import com.example.direct.PlaybackRouter
import com.example.direct.RecordingRouter
import com.example.direct.capture.DisplayRotationMapper
import com.example.direct.capture.ProtocolBParser
import com.example.direct.capture.TouchAxisCalibration
import com.example.direct.capture.TouchscreenDeviceProber
import com.example.direct.helper.DirectHelperServer
import com.example.direct.helper.DirectInjectResult
import com.example.direct.helper.DirectMotionEventSink
import com.example.direct.helper.DirectTouchInjector
import com.example.direct.helper.RawTouchStreamSource
import com.example.direct.protocol.DirectInjectPoint
import com.example.direct.protocol.DirectInjectStroke
import com.example.direct.protocol.DirectIpcCommand
import com.example.direct.protocol.DirectIpcProtocol
import com.example.direct.protocol.DirectParseResult
import com.example.model.GestureStroke
import com.example.model.GestureType
import com.example.model.MacroData
import com.example.model.RecordingMode
import com.example.model.RepeatMode
import com.example.model.TouchPoint
import com.example.playback.DispatchBatch
import com.example.playback.GestureBatchDispatcher
import com.example.playback.PlaybackEngine
import com.example.playback.PlaybackState
import com.example.playback.ScaledStroke
import com.example.recording.RecordingEngine
import com.example.recording.RecordingStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DirectModeEngineTest {

    // -------------------------------------------------------------------------
    // 1. IPC Protocol Security, CSPRNG Token & Allowlist Tests
    // -------------------------------------------------------------------------

    @Test
    fun ipcProtocol_generatesUnique256BitTokensAndVerifiesConstantTime() {
        val t1 = DirectIpcProtocol.generateSessionToken()
        val t2 = DirectIpcProtocol.generateSessionToken()

        assertEquals(64, t1.length)
        assertEquals(64, t2.length)
        assertNotEquals(t1, t2)
        assertTrue(DirectIpcProtocol.isValidTokenFormat(t1))
        assertTrue(DirectIpcProtocol.verifyTokenConstantTime(t1, t1))
        assertFalse(DirectIpcProtocol.verifyTokenConstantTime(t1, t2))
        assertFalse(DirectIpcProtocol.verifyTokenConstantTime(t1, ""))
        assertFalse(DirectIpcProtocol.verifyTokenConstantTime(t1, t1.dropLast(1)))
    }

    @Test
    fun ipcProtocol_rejectsUnknownAndArbitraryShellCommands() {
        assertNull(DirectIpcCommand.parseOrNull("EXEC_SHELL"))
        assertNull(DirectIpcCommand.parseOrNull("sh -c id"))
        assertNull(DirectIpcCommand.parseOrNull(""))
        assertEquals(DirectIpcCommand.PING, DirectIpcCommand.parseOrNull("PING"))
        assertEquals(DirectIpcCommand.INJECT_GESTURE, DirectIpcCommand.parseOrNull("INJECT_GESTURE"))

        val badJson = """{"cmd":"EXEC_SHELL","token":"abc"}"""
        val parsed = DirectIpcProtocol.parseAndValidateRequest(badJson)
        assertTrue(parsed is DirectParseResult.Rejected)
        assertEquals("DISALLOWED_COMMAND", (parsed as DirectParseResult.Rejected).code)
    }

    @Test
    fun ipcProtocol_rejectsOversizedFrame() {
        val hugePayload = "x".repeat(DirectIpcProtocol.MAX_FRAME_BYTES + 128)
        val line = """{"cmd":"PING","token":"$hugePayload"}"""
        val parsed = DirectIpcProtocol.parseAndValidateRequest(line)
        assertTrue(parsed is DirectParseResult.Rejected)
        assertEquals("FRAME_TOO_LARGE", (parsed as DirectParseResult.Rejected).code)
    }

    // -------------------------------------------------------------------------
    // 2. Touchscreen Prober, Rotation Mapper & Protocol B Multi-Touch Parser
    // -------------------------------------------------------------------------

    @Test
    fun touchscreenProber_detectsDeviceAndCalibrationAxes() {
        val sampleOutput = """
            add device 1: /dev/input/event2
              name:     "gpio-keys"
              events:
                KEY (0001): 0072 0073
            add device 2: /dev/input/event4
              name:     "fts_ts"
              events:
                ABS (0003):
                  ABS_MT_SLOT           : value 0, min 0, max 9, fuzz 0, flat 0, resolution 0
                  ABS_MT_TRACKING_ID    : value 0, min 0, max 65535, fuzz 0, flat 0, resolution 0
                  ABS_MT_POSITION_X     : value 0, min 0, max 1079, fuzz 0, flat 0, resolution 0
                  ABS_MT_POSITION_Y     : value 0, min 0, max 2399, fuzz 0, flat 0, resolution 0
              input props:
                INPUT_PROP_DIRECT
        """.trimIndent()

        val cal = TouchscreenDeviceProber.parseGetEventDevices(sampleOutput)
        assertNotNull(cal)
        assertEquals("/dev/input/event4", cal!!.devicePath)
        assertEquals(0, cal.minX)
        assertEquals(1079, cal.maxX)
        assertEquals(0, cal.minY)
        assertEquals(2399, cal.maxY)
        assertTrue(cal.isValid)
    }

    @Test
    fun displayRotationMapper_mapsAllFourOrientationsCorrectly() {
        val cal = TouchAxisCalibration("/dev/input/event4", minX = 0, maxX = 1000, minY = 0, maxY = 2000)
        val nx = cal.normalizeX(250) // 0.25
        val ny = cal.normalizeY(500) // 0.25

        // Portrait ROTATION_0
        val (p0x, p0y) = DisplayRotationMapper.mapNormalizedToPixels(nx, ny, Surface.ROTATION_0, 1080, 2400)
        assertEquals(270f, p0x, 1.0f)
        assertEquals(600f, p0y, 1.0f)

        // Landscape ROTATION_90: rx=ny (0.25), ry=1-nx (0.75) on 2400x1080
        val (p90x, p90y) = DisplayRotationMapper.mapNormalizedToPixels(nx, ny, Surface.ROTATION_90, 2400, 1080)
        assertEquals(600f, p90x, 1.0f)
        assertEquals(810f, p90y, 1.0f)

        // Reverse Portrait ROTATION_180
        val (p180x, p180y) = DisplayRotationMapper.mapNormalizedToPixels(nx, ny, Surface.ROTATION_180, 1080, 2400)
        assertEquals(810f, p180x, 1.0f)
        assertEquals(1800f, p180y, 1.0f)

        // Reverse Landscape ROTATION_270
        val (p270x, p270y) = DisplayRotationMapper.mapNormalizedToPixels(nx, ny, Surface.ROTATION_270, 2400, 1080)
        assertEquals(1800f, p270x, 1.0f)
        assertEquals(270f, p270y, 1.0f)
    }

    @Test
    fun protocolBParser_decodesSimultaneousTwoFingerMultiTouchAndPreservesPointerIds() {
        val cal = TouchAxisCalibration("/dev/input/event4", minX = 0, maxX = 1000, minY = 0, maxY = 2000)
        val parser = ProtocolBParser(
            calibration = cal,
            displayWidthPx = 1000,
            displayHeightPx = 2000,
            displayRotation = Surface.ROTATION_0
        )

        val lines = listOf(
            // Finger 0 DOWN at (200, 400)
            "[    10.100000] EV_ABS       ABS_MT_SLOT          00000000",
            "[    10.100000] EV_ABS       ABS_MT_TRACKING_ID   0000000a",
            "[    10.100000] EV_ABS       ABS_MT_POSITION_X    000000c8",
            "[    10.100000] EV_ABS       ABS_MT_POSITION_Y    00000190",
            "[    10.100000] EV_SYN       SYN_REPORT           00000000",
            // Finger 1 POINTER_DOWN at (800, 1200)
            "[    10.120000] EV_ABS       ABS_MT_SLOT          00000001",
            "[    10.120000] EV_ABS       ABS_MT_TRACKING_ID   0000000b",
            "[    10.120000] EV_ABS       ABS_MT_POSITION_X    00000320",
            "[    10.120000] EV_ABS       ABS_MT_POSITION_Y    000004b0",
            "[    10.120000] EV_SYN       SYN_REPORT           00000000",
            // Finger 0 MOVE to (300, 500)
            "[    10.150000] EV_ABS       ABS_MT_SLOT          00000000",
            "[    10.150000] EV_ABS       ABS_MT_POSITION_X    0000012c",
            "[    10.150000] EV_ABS       ABS_MT_POSITION_Y    000001f4",
            "[    10.150000] EV_SYN       SYN_REPORT           00000000",
            // Finger 1 POINTER_UP
            "[    10.180000] EV_ABS       ABS_MT_SLOT          00000001",
            "[    10.180000] EV_ABS       ABS_MT_TRACKING_ID   ffffffff",
            "[    10.180000] EV_SYN       SYN_REPORT           00000000",
            // Finger 0 UP
            "[    10.200000] EV_ABS       ABS_MT_SLOT          00000000",
            "[    10.200000] EV_ABS       ABS_MT_TRACKING_ID   ffffffff",
            "[    10.200000] EV_SYN       SYN_REPORT           00000000"
        )

        val frames = mutableListOf<DirectTouchEventFrame>()
        lines.forEach { frames.addAll(parser.feedLine(it)) }

        assertEquals(5, frames.size)
        assertEquals(MotionEvent.ACTION_DOWN, frames[0].actionMasked)
        assertEquals(1, frames[0].pointers.size)
        assertEquals(0, frames[0].pointers[0].pointerId)

        assertEquals(MotionEvent.ACTION_POINTER_DOWN, frames[1].actionMasked)
        assertEquals(2, frames[1].pointers.size)
        assertEquals(1, frames[1].pointers[frames[1].actionIndex].pointerId)

        assertEquals(MotionEvent.ACTION_MOVE, frames[2].actionMasked)
        assertEquals(2, frames[2].pointers.size)
        assertEquals(300f, frames[2].pointers.first { it.pointerId == 0 }.x, 1.0f)

        assertEquals(MotionEvent.ACTION_POINTER_UP, frames[3].actionMasked)
        assertEquals(MotionEvent.ACTION_UP, frames[4].actionMasked)
    }

    // -------------------------------------------------------------------------
    // 3. DirectTouchInjector Pointer Lifecycle & Safe Cancellation Tests
    // -------------------------------------------------------------------------

    @Test
    fun directTouchInjector_dispatchesMultiPointerLifecycleWithoutStuckPointers() {
        val injectedEvents = CopyOnWriteArrayList<Pair<Int, List<DirectPointerPoint>>>()
        val fakeSink = object : DirectMotionEventSink {
            override val isAvailable: Boolean = true
            override val backendDescription: String = "FakeTestSink"
            override fun injectFrame(
                downTimeMs: Long,
                eventTimeMs: Long,
                actionMasked: Int,
                actionIndex: Int,
                pointers: List<DirectPointerPoint>
            ): Boolean {
                injectedEvents.add(actionMasked to pointers)
                return true
            }
        }

        val injector = DirectTouchInjector(
            sink = fakeSink,
            clockMs = { System.currentTimeMillis() },
            sleepMs = { /* instant deterministic test */ }
        )
        val strokes = listOf(
            DirectInjectStroke(
                fingerId = 0,
                relativeStartTimeMs = 0L,
                durationMs = 30L,
                points = listOf(DirectInjectPoint(100f, 100f, 0L), DirectInjectPoint(200f, 200f, 30L))
            ),
            DirectInjectStroke(
                fingerId = 1,
                relativeStartTimeMs = 5L,
                durationMs = 20L,
                points = listOf(DirectInjectPoint(400f, 400f, 0L), DirectInjectPoint(450f, 450f, 20L))
            )
        )

        val result = injector.injectBatch(strokes)
        assertTrue(result is DirectInjectResult.Completed)
        assertEquals(0, injector.activePointerCount)
        assertEquals(MotionEvent.ACTION_DOWN, injectedEvents.first().first)
        assertTrue(injectedEvents.any { it.first == MotionEvent.ACTION_POINTER_DOWN })
        assertTrue(injectedEvents.any { it.first == MotionEvent.ACTION_POINTER_UP })
        assertEquals(MotionEvent.ACTION_UP, injectedEvents.last().first)
    }

    @Test
    fun directTouchInjector_emitsActionCancelAndReleasesAllPointersOnInterrupt() = runBlocking {
        val injectedActions = CopyOnWriteArrayList<Int>()
        val downLatch = CountDownLatch(1)
        val fakeSink = object : DirectMotionEventSink {
            override val isAvailable: Boolean = true
            override val backendDescription: String = "FakeTestSink"
            override fun injectFrame(
                downTimeMs: Long,
                eventTimeMs: Long,
                actionMasked: Int,
                actionIndex: Int,
                pointers: List<DirectPointerPoint>
            ): Boolean {
                injectedActions.add(actionMasked)
                if (actionMasked == MotionEvent.ACTION_DOWN) {
                    downLatch.countDown()
                }
                return true
            }
        }

        val injector = DirectTouchInjector(
            sink = fakeSink,
            clockMs = { System.currentTimeMillis() }
        )
        val longStrokes = listOf(
            DirectInjectStroke(
                fingerId = 0,
                relativeStartTimeMs = 0L,
                durationMs = 800L,
                points = listOf(DirectInjectPoint(120f, 120f, 0L), DirectInjectPoint(600f, 600f, 800L))
            )
        )

        var outcome: DirectInjectResult? = null
        val job = launch(Dispatchers.IO) {
            outcome = injector.injectBatch(longStrokes)
        }

        assertTrue(downLatch.await(2, TimeUnit.SECONDS))
        injector.cancelAndReleaseAllPointers()
        job.join()

        assertTrue(outcome is DirectInjectResult.Cancelled)
        assertEquals(0, injector.activePointerCount)
        assertTrue(injectedActions.contains(MotionEvent.ACTION_CANCEL))
    }

    // -------------------------------------------------------------------------
    // 4. Loopback IPC Server + Client Handshake, Auth Rejection & Reboot Detection
    // -------------------------------------------------------------------------

    @Test
    fun helperServerAndClient_enforcesTokenAuthStreamsTouchAndDetectsReboot() = runBlocking {
        val token = DirectIpcProtocol.generateSessionToken()
        val injectedCount = AtomicInteger(0)
        var rawLineEmitter: ((String) -> Unit)? = null

        val fakeSink = object : DirectMotionEventSink {
            override val isAvailable: Boolean = true
            override val backendDescription: String = "FakeTestSink"
            override fun injectFrame(
                downTimeMs: Long,
                eventTimeMs: Long,
                actionMasked: Int,
                actionIndex: Int,
                pointers: List<DirectPointerPoint>
            ): Boolean {
                injectedCount.incrementAndGet()
                return true
            }
        }

        val fakeRawSource = object : RawTouchStreamSource {
            override val calibration = TouchAxisCalibration("/dev/input/event4", 0, 1000, 0, 2000)
            override fun startReading(onLine: (String) -> Unit, onError: (String) -> Unit): Boolean {
                rawLineEmitter = onLine
                return true
            }
            override fun stopReading() {
                rawLineEmitter = null
            }
        }

        val server = DirectHelperServer(
            port = 0, // ephemeral loopback port for test isolation
            sessionToken = token,
            capabilitiesProvider = {
                DirectCapabilities(
                    canCaptureRawTouch = true,
                    canInjectDirectTouch = true,
                    touchDevicePath = "/dev/input/event4",
                    axisMinX = 0,
                    axisMaxX = 1000,
                    axisMinY = 0,
                    axisMaxY = 2000,
                    helperUid = 2000,
                    helperPid = 12345,
                    bootId = "boot-uuid-1111"
                )
            },
            touchInjector = DirectTouchInjector(
                sink = fakeSink,
                clockMs = { System.currentTimeMillis() },
                sleepMs = {}
            ),
            rawTouchSource = fakeRawSource
        )

        val boundPort = server.start()
        assertTrue(boundPort > 0)

        try {
            // 1. Unauthorized token MUST be rejected
            Socket().use { rawSock ->
                rawSock.connect(InetSocketAddress("127.0.0.1", boundPort), 2000)
                val w = OutputStreamWriter(rawSock.getOutputStream(), Charsets.UTF_8)
                val r = BufferedReader(InputStreamReader(rawSock.getInputStream(), Charsets.UTF_8))
                val badReq = DirectIpcProtocol.encodeSimpleRequest(DirectIpcCommand.PING, "wrong-token")
                w.write(badReq + "\n")
                w.flush()
                val respLine = r.readLine()!!
                assertTrue(respLine.contains("\"status\":\"ERROR\""))
                assertTrue(respLine.contains("UNAUTHORIZED"))
            }

            // 2. Authorized client connects cleanly
            var clientBootId = "boot-uuid-1111"
            val client = DirectEngineClient(
                bootIdProvider = { clientBootId },
                heartbeatIntervalMs = 60_000L
            )
            val connectRes = client.connect(boundPort, token, DirectActivationChannel.USB_ADB)
            assertTrue(connectRes is DirectConnectResult.Connected)
            assertTrue(client.status.value.isActive)
            assertEquals(2000, client.status.value.capabilities.helperUid)
            assertEquals(12345, client.status.value.capabilities.helperPid)

            // 3. Direct gesture injection works over authenticated IPC
            val tapBatch = DispatchBatch(
                delayBeforeBatchMs = 0L,
                batchDurationMs = 15L,
                strokes = listOf(
                    ScaledStroke(
                        strokeId = "s1",
                        fingerId = 0,
                        relativeStartTimeMs = 0L,
                        durationMs = 15L,
                        points = listOf(TouchPoint(250f, 350f, 0L))
                    )
                )
            )
            val injectOutcome = client.injectGesture(tapBatch, "ipc_tap_1")
            assertTrue(injectOutcome is GestureDispatchOutcome.Completed)
            assertTrue(injectedCount.get() >= 2)

            // 4. Passive capture stream delivers frames back to client callback
            val receivedFrames = CopyOnWriteArrayList<DirectTouchEventFrame>()
            val frameLatch = CountDownLatch(1)
            val startRes = client.startCapture(
                displayWidth = 1000,
                displayHeight = 2000,
                displayRotation = Surface.ROTATION_0,
                onFrame = { frame ->
                    receivedFrames.add(frame)
                    frameLatch.countDown()
                }
            )
            assertTrue(startRes.isSuccess)
            rawLineEmitter?.invoke("[    12.100000] EV_ABS       ABS_MT_SLOT          00000000")
            rawLineEmitter?.invoke("[    12.100000] EV_ABS       ABS_MT_TRACKING_ID   00000001")
            rawLineEmitter?.invoke("[    12.100000] EV_ABS       ABS_MT_POSITION_X    000001f4") // 500
            rawLineEmitter?.invoke("[    12.100000] EV_ABS       ABS_MT_POSITION_Y    00000258") // 600
            rawLineEmitter?.invoke("[    12.100000] EV_SYN       SYN_REPORT           00000000")

            assertTrue(frameLatch.await(2, TimeUnit.SECONDS))
            assertEquals(1, receivedFrames.size)
            assertEquals(500f, receivedFrames[0].pointers[0].x, 1.0f)
            client.stopCapture()

            // 5. Reboot detection (boot_id mismatch) triggers automatic fallback
            clientBootId = "boot-uuid-AFTER-REBOOT"
            val statusAfterReboot = client.getStatus()
            assertEquals(DirectConnectionState.FALLBACK_DISCONNECTED, statusAfterReboot.state)
            assertFalse(statusAfterReboot.isActive)
        } finally {
            server.stop()
        }
    }

    // -------------------------------------------------------------------------
    // 5. Kernel-UID Binder Provider Access Control Test
    // -------------------------------------------------------------------------

    @Test
    fun binderProvider_onlyAuthorizesShellRootOrOwnUid() {
        assertTrue(DirectBinderProvider.isAuthorizedCallerUid(callingUid = 2000, ownUid = 10200))
        assertTrue(DirectBinderProvider.isAuthorizedCallerUid(callingUid = 0, ownUid = 10200))
        assertTrue(DirectBinderProvider.isAuthorizedCallerUid(callingUid = 10200, ownUid = 10200))
        assertFalse(DirectBinderProvider.isAuthorizedCallerUid(callingUid = 10234, ownUid = 10200))
        assertFalse(DirectBinderProvider.isAuthorizedCallerUid(callingUid = -1, ownUid = 10200))
    }

    // -------------------------------------------------------------------------
    // 6. RecordingRouter & PlaybackRouter Fallback + Stroke Preservation Tests
    // -------------------------------------------------------------------------

    @Test
    fun recordingRouter_routesDirectThenPreservesStrokesOnMidRecordingDisconnect() {
        val fakeEngine = FakeDirectEngine(
            initialStatus = DirectEngineStatus(
                state = DirectConnectionState.ACTIVE,
                channel = DirectActivationChannel.SHIZUKU,
                capabilities = DirectCapabilities(canCaptureRawTouch = true, canInjectDirectTouch = true)
            )
        )
        val router = RecordingRouter(directEngine = fakeEngine, directModeFeatureEnabled = true)

        // Explicit DIRECT_CAPTURE routes to DIRECT_PASSIVE when Direct Helper is active
        val directDecision = router.resolvePipeline(
            preferredMode = RecordingMode.DIRECT_CAPTURE,
            preferDirectMode = true,
            apiLevel = 31,
            accessibilityConnected = true
        )
        assertEquals(ActiveRecordingPipeline.DIRECT_PASSIVE, directDecision.pipeline)

        // Strict isolation: choosing OVERLAY_CAPTURE or ACCESSIBILITY_MOTION is NEVER hijacked into DIRECT_PASSIVE
        val explicitOverlayDecision = router.resolvePipeline(
            preferredMode = RecordingMode.OVERLAY_CAPTURE,
            preferDirectMode = true,
            apiLevel = 34,
            accessibilityConnected = true
        )
        assertEquals(ActiveRecordingPipeline.OVERLAY_TOUCH_PAD, explicitOverlayDecision.pipeline)

        val explicitA11yDecision = router.resolvePipeline(
            preferredMode = RecordingMode.ACCESSIBILITY_MOTION,
            preferDirectMode = true,
            apiLevel = 34,
            accessibilityConnected = true
        )
        assertEquals(ActiveRecordingPipeline.ACCESSIBILITY_MOTION, explicitA11yDecision.pipeline)

        // Record a stroke via Direct passive frames
        var nowMs = 100L
        val recordingEngine = RecordingEngine(clockProvider = { nowMs })
        recordingEngine.prepareSession(RecordingMode.DIRECT_CAPTURE, 1080, 2400, 1)
        recordingEngine.startRecording(1080, 2400, 1)
        router.forwardDirectFrame(
            recordingEngine,
            DirectTouchEventFrame(
                actionMasked = MotionEvent.ACTION_DOWN,
                actionIndex = 0,
                eventTimeMs = 100L,
                pointers = listOf(DirectPointerPoint(0, 300f, 500f))
            )
        )
        router.forwardDirectFrame(
            recordingEngine,
            DirectTouchEventFrame(
                actionMasked = MotionEvent.ACTION_UP,
                actionIndex = 0,
                eventTimeMs = 140L,
                pointers = listOf(DirectPointerPoint(0, 300f, 500f))
            )
        )
        assertEquals(1, recordingEngine.state.value.strokeCount)

        // Direct Mode drops unexpectedly -> pauses cleanly & preserves all strokes
        fakeEngine.mutableStatus.value = DirectEngineStatus(
            state = DirectConnectionState.FALLBACK_DISCONNECTED
        )
        val preserved = router.handleDirectDisconnectDuringRecording(recordingEngine)
        assertEquals(1, preserved)
        assertEquals(RecordingStatus.PAUSED, recordingEngine.state.value.status)

        // Explicit DIRECT_CAPTURE reports DIRECT_UNAVAILABLE honestly when disconnected
        val unavailableDirect = router.resolvePipeline(
            preferredMode = RecordingMode.DIRECT_CAPTURE,
            preferDirectMode = true,
            apiLevel = 34,
            accessibilityConnected = true
        )
        assertEquals(ActiveRecordingPipeline.DIRECT_UNAVAILABLE, unavailableDirect.pipeline)

        // Overlay Touch Pad works on Android 12 (API 31)
        val fallbackDecision = router.resolvePipeline(
            preferredMode = RecordingMode.OVERLAY_CAPTURE,
            preferDirectMode = true,
            apiLevel = 31,
            accessibilityConnected = true
        )
        assertEquals(ActiveRecordingPipeline.OVERLAY_TOUCH_PAD, fallbackDecision.pipeline)

        // Android 14+ (API 34) with ACCESSIBILITY_MOTION routes cleanly to Accessibility Motion
        val api34Decision = router.resolvePipeline(
            preferredMode = RecordingMode.ACCESSIBILITY_MOTION,
            preferDirectMode = true,
            apiLevel = 34,
            accessibilityConnected = true
        )
        assertEquals(ActiveRecordingPipeline.ACCESSIBILITY_MOTION, api34Decision.pipeline)
    }

    @Test
    fun playbackRouter_usesDirectInjectionWith20xTurboAndFallsBackOnFailure() = runBlocking {
        val fakeDirect = FakeDirectEngine(
            initialStatus = DirectEngineStatus(
                state = DirectConnectionState.ACTIVE,
                channel = DirectActivationChannel.SHIZUKU,
                capabilities = DirectCapabilities(canCaptureRawTouch = true, canInjectDirectTouch = true)
            )
        )
        val a11yDispatchCalls = AtomicInteger(0)
        val fakeA11y = object : GestureBatchDispatcher {
            override fun isConnected(): Boolean = true
            override fun canDispatchGestures(): Boolean = true
            override fun maxStrokeCount(): Int = 10
            override fun maxGestureDurationMs(): Long = 60_000L
            override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome {
                a11yDispatchCalls.incrementAndGet()
                return GestureDispatchOutcome.Completed
            }
        }

        val router = PlaybackRouter(
            directEngine = fakeDirect,
            accessibilityDispatcher = fakeA11y,
            preferDirectProvider = { true },
            autoFallbackProvider = { true }
        )

        assertEquals(ActivePlaybackBackend.DIRECT_INJECTION, router.activeBackend())

        // Run through real PlaybackEngine at 20x Turbo Zero-Gap
        val playbackEngine = PlaybackEngine(dispatcher = router)
        val macro = MacroData(
            id = 1L,
            name = "Turbo Combo",
            recordedWidth = 1080,
            recordedHeight = 2400,
            defaultSpeed = 20f,
            repeatMode = RepeatMode.ONCE,
            strokes = listOf(
                GestureStroke(
                    fingerId = 0,
                    startTimeMs = 0L,
                    durationMs = 20L,
                    gestureType = GestureType.TAP,
                    points = listOf(TouchPoint(200f, 300f, 0L))
                ),
                GestureStroke(
                    fingerId = 0,
                    startTimeMs = 40L,
                    durationMs = 20L,
                    gestureType = GestureType.TAP,
                    points = listOf(TouchPoint(400f, 500f, 0L))
                )
            )
        )
        playbackEngine.playMacro(
            macro = macro,
            targetWidth = 1080,
            targetHeight = 2400,
            speedOverride = 20f,
            turboZeroGap = true
        )
        delay(120L)
        assertTrue(fakeDirect.injectCalls.get() >= 1)
        assertEquals(0, a11yDispatchCalls.get())
        assertTrue(playbackEngine.state.value is PlaybackState.Idle)

        // Now simulate Direct Mode failure mid-session -> automatic fallback to Accessibility
        fakeDirect.failNextInject = true
        val fallbackOutcome = router.dispatchBatch(
            DispatchBatch(
                delayBeforeBatchMs = 0L,
                batchDurationMs = 10L,
                strokes = listOf(
                    ScaledStroke("s_fb", 0, 0L, 10L, listOf(TouchPoint(100f, 100f, 0L)))
                )
            ),
            gestureId = "fallback_1"
        )
        assertTrue(fallbackOutcome is GestureDispatchOutcome.Completed)
        assertEquals(1, a11yDispatchCalls.get())

        // STOP ALL forwards cancel to Direct Engine
        playbackEngine.stopAll()
        delay(50L)
        assertTrue(fakeDirect.cancelCalls.get() >= 1)
    }

    private class FakeDirectEngine(initialStatus: DirectEngineStatus) : DirectEngine {
        val mutableStatus = MutableStateFlow(initialStatus)
        override val status: StateFlow<DirectEngineStatus> = mutableStatus
        val injectCalls = AtomicInteger(0)
        val cancelCalls = AtomicInteger(0)
        var failNextInject: Boolean = false

        override suspend fun connect(
            port: Int,
            token: String,
            channel: DirectActivationChannel
        ): DirectConnectResult = DirectConnectResult.Connected(mutableStatus.value)

        override suspend fun disconnect(shutdownHelper: Boolean) {
            mutableStatus.value = DirectEngineStatus(state = DirectConnectionState.INACTIVE)
        }

        override suspend fun getStatus(): DirectEngineStatus = mutableStatus.value

        override suspend fun startCapture(
            displayWidth: Int,
            displayHeight: Int,
            displayRotation: Int,
            onFrame: (DirectTouchEventFrame) -> Unit,
            onDisconnected: (String) -> Unit
        ): Result<Unit> = if (mutableStatus.value.isActive) Result.success(Unit) else Result.failure(IllegalStateException("Inactive"))

        override suspend fun stopCapture(): Result<Unit> = Result.success(Unit)

        override suspend fun injectGesture(batch: DispatchBatch, gestureId: String): GestureDispatchOutcome {
            injectCalls.incrementAndGet()
            if (failNextInject) {
                failNextInject = false
                return GestureDispatchOutcome.Failed("Simulated Direct disconnect")
            }
            return GestureDispatchOutcome.Completed
        }

        override suspend fun cancelPlayback(): Result<Unit> {
            cancelCalls.incrementAndGet()
            return Result.success(Unit)
        }
    }
}
