package com.example

import android.view.MotionEvent
import com.example.accessibility.GestureDispatchOutcome
import com.example.direct.DirectActivationChannel
import com.example.direct.DirectCapabilities
import com.example.direct.DirectConnectResult
import com.example.direct.DirectEngineClient
import com.example.direct.helper.DirectHelperServer
import com.example.direct.helper.DirectMotionEventSink
import com.example.direct.helper.DirectTouchInjector
import com.example.direct.protocol.DirectIpcCommand
import com.example.direct.protocol.DirectIpcProtocol
import com.example.direct.protocol.DirectParseResult
import com.example.model.RecordingMode
import com.example.model.TouchPoint
import com.example.playback.DispatchBatch
import com.example.playback.GesturePointBudget
import com.example.playback.GestureScheduler
import com.example.playback.PlaybackPlanResult
import com.example.playback.ScaledStroke
import com.example.recording.RecordingEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
import kotlin.math.cos
import kotlin.math.sin

class Phase1IpcAndGestureTest {

    // -------------------------------------------------------------------------
    // HIGH-02: StrictJsonParser Hardening & DirectHelperServer Bounded Execution
    // -------------------------------------------------------------------------

    @Test
    fun strictJsonParser_rejectsDeeplyNestedObjectsAndArraysWithoutStackOverflow() {
        val deepObjects = "{".repeat(10_000) + "}".repeat(10_000)
        val deepArrays = """{"cmd":"PING","token":"${DirectIpcProtocol.generateSessionToken()}","a":""" +
            "[".repeat(10_000) + "]".repeat(10_000) + "}"

        val r1 = DirectIpcProtocol.parseAndValidateRequest(deepObjects)
        val r2 = DirectIpcProtocol.parseAndValidateRequest(deepArrays)

        assertTrue("Deep objects must be rejected cleanly", r1 is DirectParseResult.Rejected)
        assertTrue("Deep arrays must be rejected cleanly", r2 is DirectParseResult.Rejected)
        assertNull(DirectIpcProtocol.parseResponse(deepObjects))
        assertNull(DirectIpcProtocol.decodeTouchFrameEvent(deepObjects))
    }

    @Test
    fun strictJsonParser_rejectsOversizedStringsAndHugeCollections() {
        val token = DirectIpcProtocol.generateSessionToken()
        val longStringPayload = """{"cmd":"PING","token":"$token","pad":"${"x".repeat(9_000)}"}"""
        val hugeArrayPayload = """{"cmd":"PING","token":"$token","arr":[${(1..1_200).joinToString(",")}]}"""

        val r1 = DirectIpcProtocol.parseAndValidateRequest(longStringPayload)
        val r2 = DirectIpcProtocol.parseAndValidateRequest(hugeArrayPayload)

        assertTrue(r1 is DirectParseResult.Rejected)
        assertTrue(r2 is DirectParseResult.Rejected)
    }

    @Test
    fun directHelperServer_rejectsOversizedNewlineLessStreamWithoutOom() {
        val token = DirectIpcProtocol.generateSessionToken()
        val server = createTestServer(token = token)
        val port = server.start()
        try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress("127.0.0.1", port), 2_000)
                sock.soTimeout = 3_000
                val out = sock.getOutputStream()
                // Send 80 KB with NO newline — exceeds 64 KB MAX_FRAME_BYTES
                val chunk = ByteArray(4_096) { 'A'.code.toByte() }
                repeat(20) {
                    runCatching { out.write(chunk) }
                }
                runCatching { out.flush() }

                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                val respLine = reader.readLine()
                val resp = DirectIpcProtocol.parseResponse(respLine)
                assertNotNull("Server should return FRAME_TOO_LARGE error response", resp)
                assertEquals("FRAME_TOO_LARGE", resp?.code)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun directHelperServer_rejectsExcessConcurrentClientsWithServerBusy() {
        val token = DirectIpcProtocol.generateSessionToken()
        val server = createTestServer(
            token = token,
            maxConcurrentClients = 1,
            maxQueuedClients = 1,
            preAuthTimeoutMs = 2_000
        )
        val port = server.start()
        val openSockets = mutableListOf<Socket>()
        try {
            // Occupy the single worker + single queue slot with idle sockets
            repeat(2) {
                val s = Socket()
                s.connect(InetSocketAddress("127.0.0.1", port), 2_000)
                openSockets.add(s)
            }
            // Give accept thread a moment to dispatch socket #1 to worker and socket #2 into queue
            Thread.sleep(150)

            var sawBusy = false
            repeat(4) {
                Socket().use { extra ->
                    extra.connect(InetSocketAddress("127.0.0.1", port), 2_000)
                    extra.soTimeout = 2_000
                    val reader = BufferedReader(InputStreamReader(extra.getInputStream(), Charsets.UTF_8))
                    val line = runCatching { reader.readLine() }.getOrNull()
                    val resp = DirectIpcProtocol.parseResponse(line)
                    if (resp?.code == "SERVER_BUSY") {
                        sawBusy = true
                    }
                }
            }
            assertTrue("Overloaded bounded server must return SERVER_BUSY", sawBusy)
        } finally {
            openSockets.forEach { runCatching { it.close() } }
            server.stop()
        }
    }

    @Test
    fun directHelperServer_rateLimitsAuthFailuresAndClosesIdlePreAuthSocket() {
        val token = DirectIpcProtocol.generateSessionToken()
        val wrongToken = DirectIpcProtocol.generateSessionToken()
        val server = createTestServer(
            token = token,
            preAuthTimeoutMs = 300,
            maxAuthFailuresPerWindow = 3,
            authFailureWindowMs = 10_000L
        )
        val port = server.start()
        try {
            // 1. Pre-auth idle socket closes promptly on preAuthTimeoutMs
            Socket().use { idle ->
                idle.connect(InetSocketAddress("127.0.0.1", port), 2_000)
                idle.soTimeout = 2_000
                val startMs = System.currentTimeMillis()
                val eof = idle.getInputStream().read()
                val elapsed = System.currentTimeMillis() - startMs
                assertEquals("Idle pre-auth socket should be closed by server", -1, eof)
                assertTrue("Idle timeout should trigger promptly (<1800ms), was ${elapsed}ms", elapsed < 1_800L)
            }

            // 2. Burst of 3 failed auth requests triggers RATE_LIMITED on 4th
            val codes = mutableListOf<String?>()
            repeat(4) {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress("127.0.0.1", port), 2_000)
                    sock.soTimeout = 2_000
                    val writer = OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8)
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                    writer.write(DirectIpcProtocol.encodeSimpleRequest(DirectIpcCommand.PING, wrongToken) + "\n")
                    writer.flush()
                    codes.add(DirectIpcProtocol.parseResponse(reader.readLine())?.code)
                }
            }
            assertEquals("UNAUTHORIZED", codes[0])
            assertEquals("UNAUTHORIZED", codes[1])
            assertEquals("UNAUTHORIZED", codes[2])
            assertEquals("RATE_LIMITED", codes[3])
        } finally {
            server.stop()
        }
    }

    // -------------------------------------------------------------------------
    // HIGH-05: Consistent Gesture-Point & IPC Frame-Size Limits
    // -------------------------------------------------------------------------

    @Test
    fun recordingEngine_long15SecondDragStaysWithinDirectModePointBudgetAndPlaysEndToEnd() = runBlocking {
        var nowMs = 1_000L
        val recorder = RecordingEngine(clockProvider = { nowMs })
        recorder.prepareSession(RecordingMode.DIRECT_CAPTURE, 1080, 2400, 1)
        recorder.startRecording()

        // Simulate a 15-second continuous drag with 750 move samples (every 20ms) tracing a sharp zigzag
        recorder.recordPointerDown(pointerId = 0, rawX = 100f, rawY = 200f, eventTimeMs = nowMs)
        for (i in 1..750) {
            nowMs += 20L
            val t = i / 750.0
            val x = (100.0 + 800.0 * t).toFloat()
            val y = (200.0 + 900.0 * sin(t * Math.PI * 6.0) + 500.0 * cos(t * Math.PI * 2.0)).coerceIn(50.0, 2300.0).toFloat()
            recorder.recordPointerMove(pointerId = 0, rawX = x, rawY = y, eventTimeMs = nowMs)
        }
        nowMs += 20L
        recorder.recordPointerUp(pointerId = 0, rawX = 950f, rawY = 1800f, eventTimeMs = nowMs)

        val macro = recorder.stopAndBuildMacro("Long Drag")
        assertNotNull(macro)
        val stroke = macro!!.strokes.single()
        assertTrue(
            "Recorded stroke points (${stroke.points.size}) must be <= ${GesturePointBudget.MAX_POINTS_PER_STROKE}",
            stroke.points.size <= GesturePointBudget.MAX_POINTS_PER_STROKE
        )
        assertEquals(100f, stroke.points.first().x, 0.01f)
        assertEquals(200f, stroke.points.first().y, 0.01f)
        assertEquals(950f, stroke.points.last().x, 0.01f)
        assertEquals(1800f, stroke.points.last().y, 0.01f)
        // Strictly non-decreasing timestamps
        for (i in 1 until stroke.points.size) {
            assertTrue(stroke.points[i].relativeTimeMs >= stroke.points[i - 1].relativeTimeMs)
        }

        // Play the long drag at 20x speed end-to-end through DirectEngineClient -> DirectHelperServer
        val planResult = GestureScheduler.planPlayback(macro, speedMultiplier = 20.0f)
        assertTrue(planResult is PlaybackPlanResult.Valid)
        val batch = (planResult as PlaybackPlanResult.Valid).plan.batches.single()

        val token = DirectIpcProtocol.generateSessionToken()
        val dispatchedActions = CopyOnWriteArrayList<Int>()
        val server = createTestServer(token = token, sink = recordingSink(dispatchedActions))
        val port = server.start()
        val client = DirectEngineClient(
            ioDispatcher = Dispatchers.IO,
            heartbeatIntervalMs = 0L,
            bootIdProvider = { "test-boot" }
        )
        try {
            val connected = client.connect(port, token, DirectActivationChannel.WIRELESS_ADB)
            assertTrue(connected is DirectConnectResult.Connected)

            val outcome = client.injectGesture(batch, "long-drag-1")
            assertEquals(GestureDispatchOutcome.Completed, outcome)
            assertEquals(MotionEvent.ACTION_DOWN, dispatchedActions.first())
            assertEquals(MotionEvent.ACTION_UP, dispatchedActions.last())
        } finally {
            client.close()
            server.stop()
        }
    }

    @Test
    fun directEngineClient_autoFits10SimultaneousDenseDragsAndLegacy1500PointStrokesUnder64Kb() = runBlocking {
        val token = DirectIpcProtocol.generateSessionToken()
        val dispatchedActions = CopyOnWriteArrayList<Int>()
        val server = createTestServer(token = token, sink = recordingSink(dispatchedActions))
        val port = server.start()
        val client = DirectEngineClient(
            ioDispatcher = Dispatchers.IO,
            heartbeatIntervalMs = 0L,
            bootIdProvider = { "test-boot" }
        )
        try {
            assertTrue(client.connect(port, token, DirectActivationChannel.SHIZUKU) is DirectConnectResult.Connected)

            // Case 1: 10 simultaneous dense multi-touch strokes (each 500 points = 5,000 points raw, >150 KB raw JSON)
            val denseStrokes = (0 until 10).map { finger ->
                val pts = (0 until 500).map { idx ->
                    TouchPoint(
                        x = 100f + finger * 80f + idx * 0.5f,
                        y = 300f + idx * 2.0f,
                        relativeTimeMs = (idx * 2L)
                    )
                }
                ScaledStroke(
                    strokeId = "f-$finger",
                    fingerId = finger,
                    relativeStartTimeMs = 0L,
                    durationMs = 120L,
                    points = pts
                )
            }
            val tenFingerBatch = DispatchBatch(
                delayBeforeBatchMs = 0L,
                batchDurationMs = 120L,
                strokes = denseStrokes
            )

            // Verify budget helper shrinks UTF-8 payload safely below 64 KB
            val fitted = GesturePointBudget.fitBatchToIpcBudget(tenFingerBatch, token, "ten-finger")
            val encodedBytes = DirectIpcProtocol.encodeInjectRequest(token, fitted, "ten-finger")
                .toByteArray(Charsets.UTF_8).size
            assertTrue("Fitted frame ($encodedBytes bytes) must be <= 64 KB", encodedBytes <= DirectIpcProtocol.MAX_FRAME_BYTES)

            // And live Direct Mode injection completes cleanly without FRAME_TOO_LARGE
            val res1 = client.injectGesture(tenFingerBatch, "ten-finger")
            assertEquals(GestureDispatchOutcome.Completed, res1)

            // Case 2: Legacy/imported single stroke with 1,500 points
            val legacyPoints = (0 until 1_500).map { idx ->
                TouchPoint(x = 120f + idx * 0.4f, y = 500f + (idx % 40) * 5f, relativeTimeMs = idx.toLong())
            }
            val legacyBatch = DispatchBatch(
                delayBeforeBatchMs = 0L,
                batchDurationMs = 100L,
                strokes = listOf(
                    ScaledStroke(
                        strokeId = "legacy-long",
                        fingerId = 0,
                        relativeStartTimeMs = 0L,
                        durationMs = 100L,
                        points = legacyPoints
                    )
                )
            )
            val res2 = client.injectGesture(legacyBatch, "legacy-long")
            assertEquals(GestureDispatchOutcome.Completed, res2)
        } finally {
            client.close()
            server.stop()
        }
    }

    private fun recordingSink(actions: CopyOnWriteArrayList<Int>): DirectMotionEventSink {
        return object : DirectMotionEventSink {
            override val isAvailable: Boolean = true
            override val backendDescription: String = "TestSink"
            override fun injectFrame(
                downTimeMs: Long,
                eventTimeMs: Long,
                actionMasked: Int,
                actionIndex: Int,
                pointers: List<com.example.direct.DirectPointerPoint>
            ): Boolean {
                actions.add(actionMasked and MotionEvent.ACTION_MASK)
                return true
            }
        }
    }

    private fun createTestServer(
        token: String,
        sink: DirectMotionEventSink = recordingSink(CopyOnWriteArrayList()),
        maxConcurrentClients: Int = DirectHelperServer.DEFAULT_MAX_CONCURRENT_CLIENTS,
        maxQueuedClients: Int = DirectHelperServer.DEFAULT_MAX_QUEUED_CLIENTS,
        preAuthTimeoutMs: Int = DirectHelperServer.DEFAULT_PRE_AUTH_TIMEOUT_MS,
        maxAuthFailuresPerWindow: Int = DirectHelperServer.DEFAULT_MAX_AUTH_FAILURES_PER_WINDOW,
        authFailureWindowMs: Long = DirectHelperServer.DEFAULT_AUTH_FAILURE_WINDOW_MS
    ): DirectHelperServer {
        val injector = DirectTouchInjector(
            sink = sink,
            clockMs = { System.nanoTime() / 1_000_000L },
            sleepMs = { ms -> if (ms > 0L) Thread.sleep(minOf(ms, 2L)) }
        )
        return DirectHelperServer(
            port = 0,
            sessionToken = token,
            capabilitiesProvider = {
                DirectCapabilities(
                    canCaptureRawTouch = true,
                    canInjectDirectTouch = true,
                    helperUid = 2000,
                    helperPid = 1234,
                    bootId = "test-boot"
                )
            },
            touchInjector = injector,
            maxConcurrentClients = maxConcurrentClients,
            maxQueuedClients = maxQueuedClients,
            preAuthTimeoutMs = preAuthTimeoutMs,
            maxAuthFailuresPerWindow = maxAuthFailuresPerWindow,
            authFailureWindowMs = authFailureWindowMs
        )
    }
}
