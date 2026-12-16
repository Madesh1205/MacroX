package com.example

import android.content.Context
import android.view.MotionEvent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.example.accessibility.GestureDispatchOutcome
import com.example.direct.DirectCapabilities
import com.example.direct.DirectHoldReleaseTracker
import com.example.direct.DirectPointerPoint
import com.example.direct.DirectTouchEventFrame
import com.example.direct.DockScreenBounds
import com.example.direct.adb.AdbKeyStore
import com.example.direct.adb.AdbLaunchResult
import com.example.direct.adb.AdbTlsClient
import com.example.direct.activation.UsbAdbActivationHelper
import com.example.direct.helper.DirectHelperServer
import com.example.direct.helper.DirectInjectResult
import com.example.direct.helper.DirectMotionEventSink
import com.example.direct.helper.DirectTouchInjector
import com.example.direct.protocol.DirectInjectPoint
import com.example.direct.protocol.DirectInjectStroke
import com.example.direct.protocol.DirectIpcCommand
import com.example.direct.protocol.DirectIpcProtocol
import com.example.direct.protocol.DirectParseResult
import com.example.model.GestureStroke
import com.example.model.GestureType
import com.example.model.MacroData
import com.example.model.RepeatMode
import com.example.model.TouchPoint
import com.example.overlay.FloatingButtonTapOutcome
import com.example.overlay.FloatingMacroButtonToggleController
import com.example.overlay.HardwareHoldOwner
import com.example.overlay.HoldPlaybackSessionCoordinator
import com.example.permissions.AccessibilityDisclosurePolicy
import com.example.permissions.AccessibilitySettingsLaunchDecision
import com.example.playback.DispatchBatch
import com.example.playback.GestureBatchDispatcher
import com.example.playback.PlaybackEngine
import com.example.repository.SettingsRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase4RemediationTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    // -------------------------------------------------------------------------
    // DEFECT #1: DirectHelperServer shutdown concurrency & idempotency
    // -------------------------------------------------------------------------

    @Test
    fun directHelperServer_concurrentShutdownAndClientChurn_neverThrowsAndClosesSocketsAndExecutor() {
        val token = DirectIpcProtocol.generateSessionToken()
        val failures = CopyOnWriteArrayList<Throwable>()

        repeat(20) { round ->
            val server = createTestServer(token = token)
            val port = server.start()
            val workerPool = Executors.newFixedThreadPool(6)
            val connectedLatch = CountDownLatch(2)
            val stopLatch = CountDownLatch(1)
            val openSockets = CopyOnWriteArrayList<Socket>()

            try {
                // Spawn concurrent clients performing rapid connect -> PING -> disconnect churn
                repeat(4) { idx ->
                    workerPool.submit {
                        try {
                            val s = Socket()
                            s.connect(InetSocketAddress("127.0.0.1", port), 2_000)
                            s.soTimeout = 1_500
                            openSockets.add(s)
                            connectedLatch.countDown()

                            val writer = OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8)
                            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                            writer.write(DirectIpcProtocol.encodeSimpleRequest(DirectIpcCommand.PING, token) + "\n")
                            writer.flush()
                            runCatching { reader.readLine() }

                            // Half of clients disconnect immediately while server stops (reproducing the
                            // activeSockets.remove() vs stop() size==1 NoSuchElementException race).
                            if (idx % 2 == 0) {
                                runCatching { s.close() }
                            } else {
                                stopLatch.await(2, TimeUnit.SECONDS)
                                runCatching { reader.readLine() }
                            }
                        } catch (_: Throwable) {
                            // Connection reset/EOF during shutdown is expected for client threads
                        }
                    }
                }

                connectedLatch.await(2, TimeUnit.SECONDS)

                // Invoke stop() concurrently from two threads while clients are churning
                val stop1 = workerPool.submit {
                    try {
                        server.stop()
                    } catch (t: Throwable) {
                        failures.add(AssertionError("Round $round stop1 threw", t))
                    }
                }
                val stop2 = workerPool.submit {
                    try {
                        server.stop()
                    } catch (t: Throwable) {
                        failures.add(AssertionError("Round $round stop2 threw", t))
                    }
                }
                stopLatch.countDown()

                stop1.get(5, TimeUnit.SECONDS)
                stop2.get(5, TimeUnit.SECONDS)

                assertFalse("Server must not report running after stop()", server.isRunning)
                assertTrue("Executor must be shut down after stop()", server.isExecutorShutdown)
                assertEquals("Active sockets set must be empty after stop()", 0, server.activeSocketCount)

                // Idempotent repeated stop() must be a clean no-op
                server.stop()
            } finally {
                openSockets.forEach { runCatching { it.close() } }
                workerPool.shutdownNow()
                workerPool.awaitTermination(3, TimeUnit.SECONDS)
                runCatching { server.stop() }
            }
        }

        assertTrue(
            "Concurrent DirectHelperServer.stop() threw errors: ${failures.joinToString()}",
            failures.isEmpty()
        )
    }

    // -------------------------------------------------------------------------
    // DEFECT #2: ADB TLS pre-STLS zero read-ahead & coalesced TLS handshake bytes
    // -------------------------------------------------------------------------

    @Test
    fun adbTlsClient_readAdbPacket_doesNotConsumeBytesBeyondStlsBoundary() {
        // Construct a single coalesced buffer: 24-byte CMD_STLS packet immediately followed by
        // a 5-byte TLS 1.3 handshake record header (0x16 0x03 0x03 0x00 0x20).
        val combinedOut = ByteArrayOutputStream()
        AdbTlsClient.writeAdbPacket(
            combinedOut,
            AdbTlsClient.AdbPacket(AdbTlsClient.CMD_STLS, AdbTlsClient.A_VERSION, 0, ByteArray(0))
        )
        val tlsRecordPrefix = byteArrayOf(0x16, 0x03, 0x03, 0x00, 0x20)
        combinedOut.write(tlsRecordPrefix)

        val rawStream = ByteArrayInputStream(combinedOut.toByteArray())
        val stlsPacket = AdbTlsClient.readAdbPacket(rawStream)

        assertEquals(AdbTlsClient.CMD_STLS, stlsPacket.command)
        assertEquals(0, stlsPacket.data.size)

        val remaining = ByteArray(tlsRecordPrefix.size)
        val readCount = rawStream.read(remaining)
        assertEquals("All trailing TLS record bytes must remain unread on the raw stream", tlsRecordPrefix.size, readCount)
        assertArrayEquals(tlsRecordPrefix, remaining)
    }

    @Test
    fun adbTlsClient_immediateTlsHandshakeAroundStlsTransition_succeedsRepeatedlyWithStrictMtls() {
        val tempDir = Files.createTempDirectory("macrox_phase4_stls_coalesce").toFile()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val clientIdentity = AdbKeyStore(File(tempDir, "client"), "macrox@client").getOrCreateIdentity()
            val serverIdentity = AdbKeyStore(File(tempDir, "server"), "adbd@server").getOrCreateIdentity()
            val serverCtx = buildServerSslContext(serverIdentity)

            repeat(15) { iteration ->
                val serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
                    soTimeout = 5_000
                }
                val serverFuture = executor.submit<X509Certificate?> {
                    serverSocket.accept().use { raw ->
                        raw.tcpNoDelay = true
                        raw.soTimeout = 5_000
                        // Raw unbuffered stream before STLS guarantees zero pre-TLS read-ahead
                        val rawIn = raw.inputStream
                        val rawOut = raw.outputStream

                        val cnxn = AdbTlsClient.readAdbPacket(rawIn)
                        assertEquals(AdbTlsClient.CMD_CNXN, cnxn.command)

                        AdbTlsClient.writeAdbPacket(
                            rawOut,
                            AdbTlsClient.AdbPacket(AdbTlsClient.CMD_STLS, 1, 0, ByteArray(0))
                        )
                        val stlsAck = AdbTlsClient.readAdbPacket(rawIn)
                        assertEquals(AdbTlsClient.CMD_STLS, stlsAck.command)

                        val tls = (serverCtx.socketFactory.createSocket(
                            raw,
                            raw.inetAddress.hostAddress,
                            raw.port,
                            true
                        ) as SSLSocket).apply {
                            useClientMode = false
                            needClientAuth = true
                            enabledProtocols = arrayOf("TLSv1.3")
                            soTimeout = 5_000
                            startHandshake()
                        }
                        tls.use { tlsSock ->
                            val peerCert = tlsSock.session.peerCertificates.firstOrNull() as? X509Certificate
                            val tlsIn = BufferedInputStream(tlsSock.inputStream)
                            val tlsOut = tlsSock.outputStream
                            AdbTlsClient.writeAdbPacket(
                                tlsOut,
                                AdbTlsClient.AdbPacket(
                                    AdbTlsClient.CMD_CNXN,
                                    AdbTlsClient.A_VERSION,
                                    AdbTlsClient.MAX_PAYLOAD,
                                    "device::ro.product.name=phase4\u0000".toByteArray(Charsets.UTF_8)
                                )
                            )
                            val openPkt = AdbTlsClient.readAdbPacket(tlsIn)
                            assertEquals(AdbTlsClient.CMD_OPEN, openPkt.command)
                            val remoteId = 20 + iteration
                            AdbTlsClient.writeAdbPacket(
                                tlsOut,
                                AdbTlsClient.AdbPacket(AdbTlsClient.CMD_OKAY, remoteId, openPkt.arg0, ByteArray(0))
                            )
                            AdbTlsClient.readAdbPacket(tlsIn) // stdin token
                            val payload = "${AdbTlsClient.HELPER_BOUND_PREFIX}47821\n${AdbTlsClient.LAUNCH_OK_MARKER}\n"
                                .toByteArray(Charsets.UTF_8)
                            AdbTlsClient.writeAdbPacket(
                                tlsOut,
                                AdbTlsClient.AdbPacket(
                                    AdbTlsClient.CMD_WRTE,
                                    remoteId,
                                    openPkt.arg0,
                                    AdbTlsClient.encodeShellV2Frame(1, payload)
                                )
                            )
                            peerCert
                        }
                    }
                }

                val result = AdbTlsClient().launchDirectHelper(
                    host = "127.0.0.1",
                    port = serverSocket.localPort,
                    identity = clientIdentity,
                    appPackage = UsbAdbActivationHelper.APP_PACKAGE,
                    helperClass = UsbAdbActivationHelper.HELPER_ENTRY_CLASS,
                    processTag = UsbAdbActivationHelper.HELPER_PROCESS_TAG,
                    ipcPort = 47821,
                    sessionToken = "phase4-stls-token-$iteration",
                    timeoutMs = 5_000
                )
                val peerCert = serverFuture.get(5, TimeUnit.SECONDS)
                serverSocket.close()

                assertTrue("Iteration $iteration expected Launched, got $result", result is AdbLaunchResult.Launched)
                assertNotNull("Strict mTLS must preserve client cert authentication", peerCert)
                assertArrayEquals(clientIdentity.certificate.encoded, peerCert!!.encoded)
            }
        } finally {
            executor.shutdownNow()
            tempDir.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // DEFECT #3: Independent macro-button playback under hardware hold-release
    // -------------------------------------------------------------------------

    @Test
    fun holdCoordinator_hardwareReleaseOfHeldButtonStopsOnlyHeldMacroAndPreservesLoopingToggleMacro() = runBlocking {
        val macroADispatches = AtomicInteger(0)
        val macroBDispatches = AtomicInteger(0)
        val dispatcher = object : GestureBatchDispatcher {
            override fun isConnected(): Boolean = true
            override fun maxStrokeCount(): Int = 10
            override fun maxBatchStrokeCount(): Int = 64
            override fun maxGestureDurationMs(): Long = 60_000L
            override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome =
                dispatchBatch(batch, "")
            override suspend fun dispatchBatch(batch: DispatchBatch, gestureId: String): GestureDispatchOutcome {
                when {
                    gestureId.startsWith("m101-") -> macroADispatches.incrementAndGet()
                    gestureId.startsWith("m202-") -> macroBDispatches.incrementAndGet()
                }
                delay(20L)
                return GestureDispatchOutcome.Completed
            }
        }

        val engine = PlaybackEngine(dispatcher = dispatcher)
        val toggleController = FloatingMacroButtonToggleController(engine)
        val holdCoordinator = HoldPlaybackSessionCoordinator(engine)

        val loopingMacroA = buildTapMacro(id = 101L, name = "Loop Toggle A", repeatMode = RepeatMode.INFINITE)
        val heldMacroB = buildTapMacro(id = 202L, name = "Hold Burst B", repeatMode = RepeatMode.HOLD_TO_REPEAT)

        try {
            // 1. User taps Floating Button 1 -> starts Macro A in INFINITE toggle loop
            toggleController.onButtonPressDown(buttonId = 1L, macroId = loopingMacroA.id)
            val tapOutcome = toggleController.onButtonTapped(
                buttonId = 1L,
                macro = loopingMacroA,
                targetWidth = 1080,
                targetHeight = 2400,
                turboZeroGap = false
            )
            assertEquals(FloatingButtonTapOutcome.STARTED, tapOutcome)
            assertTrue("Looping Macro A must be active", engine.isPlayingMacro(loopingMacroA.id))

            // 2. While Macro A is looping, user holds Floating Button 2 with Direct hardware monitor
            val sessionSeq = 7L
            holdCoordinator.registerHardwareMonitorOwner(
                sessionSeq = sessionSeq,
                owner = HardwareHoldOwner.FloatingButton(buttonId = 2L, macroId = heldMacroB.id)
            )
            val heldStarted = engine.startMacro(
                macro = heldMacroB,
                targetWidth = 1080,
                targetHeight = 2400,
                buttonId = 2L,
                repeatModeOverride = RepeatMode.HOLD_TO_REPEAT,
                fromScreenTouchHold = true,
                allowConcurrentMacros = true
            )
            assertTrue("Held Macro B must start concurrently", heldStarted)
            holdCoordinator.onFloatingButtonHoldStarted(buttonId = 2L, macroId = heldMacroB.id)

            delay(70L)
            assertTrue("Both Macro A and Macro B must be running", engine.isPlayingMacro(loopingMacroA.id))
            assertTrue("Both Macro A and Macro B must be running", engine.isPlayingMacro(heldMacroB.id))

            // 3. Physical finger lifts off Button 2 -> DirectHoldReleaseTracker detects release
            val tracker = DirectHoldReleaseTracker(
                buttonBounds = DockScreenBounds(left = 800, top = 1200, right = 920, bottom = 1320),
                marginPx = 36f
            )
            assertFalse(
                tracker.onHardwareFrame(
                    DirectTouchEventFrame(
                        actionMasked = MotionEvent.ACTION_MOVE,
                        actionIndex = 0,
                        pointers = listOf(DirectPointerPoint(0, 860f, 1260f)),
                        eventTimeMs = 1_000L
                    )
                )
            )
            val released = tracker.onHardwareFrame(
                DirectTouchEventFrame(
                    actionMasked = MotionEvent.ACTION_UP,
                    actionIndex = 0,
                    pointers = listOf(DirectPointerPoint(0, 860f, 1260f)),
                    eventTimeMs = 1_050L
                )
            )
            assertTrue("Tracker must detect Button 2 physical finger lift", released)

            val cancelledButtons = mutableListOf<Long>()
            var cancelledDock = false
            val releasedOwner = holdCoordinator.onHardwareHoldReleased(
                sessionSeq = sessionSeq,
                onCancelButtonController = { cancelledButtons.add(it) },
                onCancelDockController = { cancelledDock = true }
            )

            assertEquals(HardwareHoldOwner.FloatingButton(2L, heldMacroB.id), releasedOwner)
            assertEquals("Only held Button 2's controller may be cancelled", listOf(2L), cancelledButtons)
            assertFalse("Dock controller must not be cancelled", cancelledDock)

            // 4. Verify Macro B stopped while Macro A continues looping uninterrupted!
            assertFalse("Held Macro B must stop immediately on hardware release", engine.isPlayingMacro(heldMacroB.id))
            assertTrue("Independent looping Macro A MUST keep running", engine.isPlayingMacro(loopingMacroA.id))

            val dispatchesAfterBStopped = macroADispatches.get()
            val deadlineMs = System.currentTimeMillis() + 1_500L
            while (macroADispatches.get() <= dispatchesAfterBStopped && System.currentTimeMillis() < deadlineMs) {
                delay(15L)
            }
            assertTrue(
                "Looping Macro A must keep dispatching batches after Macro B stops (before=$dispatchesAfterBStopped, after=${macroADispatches.get()})",
                macroADispatches.get() > dispatchesAfterBStopped
            )

            // 5. Verify stale hardware callback cannot affect active toggle Macro A
            assertNull(holdCoordinator.onHardwareHoldReleased(sessionSeq = sessionSeq))
            assertTrue(engine.isPlayingMacro(loopingMacroA.id))

            // 6. Tapping Button 1 independently stops Macro A
            toggleController.onButtonPressDown(buttonId = 1L, macroId = loopingMacroA.id)
            assertEquals(
                FloatingButtonTapOutcome.STOPPED,
                toggleController.onButtonTapped(1L, loopingMacroA, 1080, 2400, false)
            )
            assertFalse(engine.isPlayingMacro(loopingMacroA.id))
        } finally {
            engine.stopAll()
        }
    }

    @Test
    fun holdCoordinator_dockHoldAndVolumeUpHoldStopOnlyOwnedMacroAndPreserveToggleMacro() = runBlocking {
        val dispatcher = object : GestureBatchDispatcher {
            override fun isConnected(): Boolean = true
            override fun maxStrokeCount(): Int = 10
            override fun maxBatchStrokeCount(): Int = 64
            override fun maxGestureDurationMs(): Long = 60_000L
            override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome {
                delay(20L)
                return GestureDispatchOutcome.Completed
            }
        }
        val engine = PlaybackEngine(dispatcher = dispatcher)
        val holdCoordinator = HoldPlaybackSessionCoordinator(engine)
        val toggleMacro = buildTapMacro(id = 301L, name = "Toggle Macro", repeatMode = RepeatMode.INFINITE)
        val dockMacro = buildTapMacro(id = 302L, name = "Dock Hold Macro", repeatMode = RepeatMode.HOLD_TO_REPEAT)

        try {
            assertTrue(engine.toggleMacro(toggleMacro, 1080, 2400, buttonId = 10L))
            assertTrue(
                engine.startMacro(
                    macro = dockMacro,
                    targetWidth = 1080,
                    targetHeight = 2400,
                    repeatModeOverride = RepeatMode.HOLD_TO_REPEAT,
                    allowConcurrentMacros = true
                )
            )
            holdCoordinator.onDockHoldStarted(dockMacro.id)
            holdCoordinator.registerHardwareMonitorOwner(12L, HardwareHoldOwner.DockPlay(dockMacro.id))

            // Hardware release on dock hold stops ONLY dockMacro, leaving toggleMacro active
            var dockCancelled = false
            holdCoordinator.onHardwareHoldReleased(
                sessionSeq = 12L,
                onCancelDockController = { dockCancelled = true }
            )
            assertTrue(dockCancelled)
            assertFalse("Dock hold macro must stop", engine.isPlayingMacro(dockMacro.id))
            assertTrue("Independent toggle macro must survive dock hold release", engine.isPlayingMacro(toggleMacro.id))

            // Volume Up hold + release also stops ONLY its own macro
            assertTrue(
                engine.startMacro(
                    macro = dockMacro,
                    targetWidth = 1080,
                    targetHeight = 2400,
                    repeatModeOverride = RepeatMode.HOLD_TO_REPEAT,
                    allowConcurrentMacros = true
                )
            )
            holdCoordinator.onVolumeUpHoldStarted(dockMacro.id)
            holdCoordinator.onVolumeUpHoldStopped()
            assertFalse("Volume Up held macro must stop", engine.isPlayingMacro(dockMacro.id))
            assertTrue("Independent toggle macro must survive Volume Up hold release", engine.isPlayingMacro(toggleMacro.id))
        } finally {
            engine.stopAll()
        }
    }

    // -------------------------------------------------------------------------
    // DEFECT #4: Raw IPC same-finger overlap & pointer lifecycle validation
    // -------------------------------------------------------------------------

    @Test
    fun directIpcProtocol_rejectsOverlappingSameFingerStrokesAndMalformedPointerSequences() {
        val token = DirectIpcProtocol.generateSessionToken()

        // 1. Overlapping strokes on the SAME fingerId=0 ([0..100ms] and [50..150ms])
        val overlappingJson = """{"cmd":"INJECT_GESTURE","token":"$token","gid":"bad-overlap","strokes":[""" +
            """{"f":0,"s":0,"d":100,"p":[[100,200,0],[200,300,100]]},""" +
            """{"f":0,"s":50,"d":100,"p":[[300,400,0],[400,500,100]]}]}"""
        val overlapResult = DirectIpcProtocol.parseAndValidateRequest(overlappingJson)
        assertTrue("Overlapping same-finger strokes must be rejected, got $overlapResult", overlapResult is DirectParseResult.Rejected)
        assertEquals("OVERLAPPING_FINGER_STROKE", (overlapResult as DirectParseResult.Rejected).code)

        // 2. Duplicate simultaneous strokes on the SAME fingerId=3 ([20..70ms] and [20..70ms])
        val duplicateJson = """{"cmd":"INJECT_GESTURE","token":"$token","gid":"bad-dup","strokes":[""" +
            """{"f":3,"s":20,"d":50,"p":[[100,100,0]]},""" +
            """{"f":3,"s":20,"d":50,"p":[[200,200,0]]}]}"""
        val dupResult = DirectIpcProtocol.parseAndValidateRequest(duplicateJson)
        assertTrue(dupResult is DirectParseResult.Rejected)
        assertEquals("OVERLAPPING_FINGER_STROKE", (dupResult as DirectParseResult.Rejected).code)

        // 3. Out-of-range fingerId (-1 and 10) must be rejected instead of silently clamped
        val negFingerJson = """{"cmd":"INJECT_GESTURE","token":"$token","gid":"bad-f-neg","strokes":[{"f":-1,"s":0,"d":50,"p":[[100,100,0]]}]}"""
        val highFingerJson = """{"cmd":"INJECT_GESTURE","token":"$token","gid":"bad-f-10","strokes":[{"f":10,"s":0,"d":50,"p":[[100,100,0]]}]}"""
        assertEquals("INVALID_FINGER_ID", (DirectIpcProtocol.parseAndValidateRequest(negFingerJson) as DirectParseResult.Rejected).code)
        assertEquals("INVALID_FINGER_ID", (DirectIpcProtocol.parseAndValidateRequest(highFingerJson) as DirectParseResult.Rejected).code)

        // 4. Negative start offset & non-monotonic point timestamps must be rejected
        val negStartJson = """{"cmd":"INJECT_GESTURE","token":"$token","gid":"bad-s","strokes":[{"f":0,"s":-10,"d":50,"p":[[100,100,0]]}]}"""
        val nonMonotonicJson = """{"cmd":"INJECT_GESTURE","token":"$token","gid":"bad-pt","strokes":[{"f":0,"s":0,"d":100,"p":[[100,100,0],[200,200,80],[300,300,40]]}]}"""
        val negPtTimeJson = """{"cmd":"INJECT_GESTURE","token":"$token","gid":"bad-pt-neg","strokes":[{"f":0,"s":0,"d":100,"p":[[100,100,-5]]}]}"""
        assertEquals("INVALID_TIMING", (DirectIpcProtocol.parseAndValidateRequest(negStartJson) as DirectParseResult.Rejected).code)
        assertEquals("INVALID_TIMING", (DirectIpcProtocol.parseAndValidateRequest(nonMonotonicJson) as DirectParseResult.Rejected).code)
        assertEquals("INVALID_TIMING", (DirectIpcProtocol.parseAndValidateRequest(negPtTimeJson) as DirectParseResult.Rejected).code)
    }

    @Test
    fun directHelperServer_andInjector_rejectOverlappingSameFingerOverLoopbackAndPreserveValidMultitouch() {
        val token = DirectIpcProtocol.generateSessionToken()
        val emittedFrames = Collections.synchronizedList(mutableListOf<Pair<Int, List<DirectPointerPoint>>>())
        val sink = object : DirectMotionEventSink {
            override val isAvailable: Boolean = true
            override val backendDescription: String = "Phase4RecordingSink"
            override fun injectFrame(
                downTimeMs: Long,
                eventTimeMs: Long,
                actionMasked: Int,
                actionIndex: Int,
                pointers: List<DirectPointerPoint>
            ): Boolean {
                emittedFrames.add(actionMasked to pointers.toList())
                return true
            }
        }
        val injector = DirectTouchInjector(sink = sink, frameStepMs = 10L)
        val server = createTestServer(token = token, injector = injector)
        val port = server.start()

        try {
            // 1. Raw loopback IPC request with overlapping same-finger strokes is rejected with ZERO frames emitted
            Socket().use { sock ->
                sock.connect(InetSocketAddress("127.0.0.1", port), 2_000)
                sock.soTimeout = 2_000
                val writer = OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8)
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))

                val badOverlap = """{"cmd":"INJECT_GESTURE","token":"$token","gid":"ipc-bad","strokes":[""" +
                    """{"f":1,"s":0,"d":60,"p":[[100,100,0]]},""" +
                    """{"f":1,"s":30,"d":60,"p":[[200,200,0]]}]}"""
                writer.write(badOverlap + "\n")
                writer.flush()
                val resp = DirectIpcProtocol.parseResponse(reader.readLine())
                assertNotNull(resp)
                assertTrue(resp!!.isError)
                assertEquals("OVERLAPPING_FINGER_STROKE", resp.code)
                assertTrue("No MotionEvents may be emitted for rejected overlap", emittedFrames.isEmpty())
                assertEquals(0, injector.activePointerCount)
            }

            // 2. Valid simultaneous 4-finger multitouch + valid sequential same-finger reuse succeeds cleanly
            Socket().use { sock ->
                sock.connect(InetSocketAddress("127.0.0.1", port), 2_000)
                sock.soTimeout = 2_000
                val writer = OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8)
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))

                val validMultitouch = """{"cmd":"INJECT_GESTURE","token":"$token","gid":"ipc-good","strokes":[""" +
                    """{"f":0,"s":0,"d":30,"p":[[100,100,0],[150,150,30]]},""" +
                    """{"f":1,"s":0,"d":30,"p":[[300,100,0],[350,150,30]]},""" +
                    """{"f":2,"s":10,"d":20,"p":[[500,100,0]]},""" +
                    """{"f":3,"s":10,"d":20,"p":[[700,100,0]]},""" +
                    """{"f":0,"s":30,"d":25,"p":[[180,180,0]]}]}"""
                writer.write(validMultitouch + "\n")
                writer.flush()
                val okResp = DirectIpcProtocol.parseResponse(reader.readLine())
                assertNotNull(okResp)
                assertTrue("Valid multitouch + sequential reuse must succeed, got $okResp", okResp!!.isOk)
                assertEquals(0, injector.activePointerCount)
                assertEquals(MotionEvent.ACTION_DOWN, emittedFrames.first().first)
                assertEquals(MotionEvent.ACTION_UP, emittedFrames.last().first)
                assertTrue(
                    "Peak simultaneous pointers in emitted frames must reach 4",
                    emittedFrames.maxOf { it.second.size } == 4
                )
            }

            // 3. Defense-in-depth: direct call to DirectTouchInjector with overlapping same finger also fails safely
            emittedFrames.clear()
            val directOverlapResult = injector.injectBatch(
                strokes = listOf(
                    DirectInjectStroke(0, 0L, 50L, listOf(DirectInjectPoint(100f, 100f, 0L))),
                    DirectInjectStroke(0, 25L, 50L, listOf(DirectInjectPoint(200f, 200f, 0L)))
                ),
                gestureId = "direct-bad-overlap"
            )
            assertTrue("DirectTouchInjector must reject overlapping same-finger strokes", directOverlapResult is DirectInjectResult.Failed)
            assertTrue("Rejected direct call must not emit any frames", emittedFrames.isEmpty())
            assertEquals(0, injector.activePointerCount)
        } finally {
            server.stop()
        }
    }

    // -------------------------------------------------------------------------
    // DEFECT #5: Prominent Accessibility disclosure, versioned consent & re-prompt
    // -------------------------------------------------------------------------

    @Test
    fun accessibilityDisclosurePolicy_gatesSettingsLaunchAndRepromptsOnVersionBump() {
        val current = AccessibilityDisclosurePolicy.CURRENT_DISCLOSURE_VERSION
        assertTrue(current >= 1)

        // Fresh install (version 0): must show disclosure, must NOT launch settings directly
        assertTrue(AccessibilityDisclosurePolicy.requiresDisclosure(consentedVersion = 0, currentVersion = current))
        assertEquals(
            AccessibilitySettingsLaunchDecision.SHOW_DISCLOSURE,
            AccessibilityDisclosurePolicy.evaluateLaunchRequest(consentedVersion = 0, currentVersion = current)
        )

        // After affirmative consent to current version: allowed to open Accessibility Settings
        assertFalse(AccessibilityDisclosurePolicy.requiresDisclosure(consentedVersion = current, currentVersion = current))
        assertEquals(
            AccessibilitySettingsLaunchDecision.OPEN_SYSTEM_SETTINGS,
            AccessibilityDisclosurePolicy.evaluateLaunchRequest(consentedVersion = current, currentVersion = current)
        )

        // When a future release bumps disclosure version (v1 -> v2): automatically re-prompts
        assertTrue(AccessibilityDisclosurePolicy.requiresDisclosure(consentedVersion = current, currentVersion = current + 1))
        assertEquals(
            AccessibilitySettingsLaunchDecision.SHOW_DISCLOSURE,
            AccessibilityDisclosurePolicy.evaluateLaunchRequest(consentedVersion = current, currentVersion = current + 1)
        )
    }

    @Test
    fun settingsRepository_persistsVersionedAccessibilityConsentAndResetsCleanly() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = SettingsRepository(context)

        repo.resetAccessibilityDisclosureConsent()
        val initial = repo.settingsFlow.first()
        assertEquals(0, initial.accessibilityDisclosureVersion)
        assertEquals(0L, initial.accessibilityDisclosureAcceptedAtMs)

        // Record explicit user consent for disclosure v1
        val acceptedAt = 1_760_000_000_000L
        repo.recordAccessibilityDisclosureConsent(
            version = AccessibilityDisclosurePolicy.CURRENT_DISCLOSURE_VERSION,
            acceptedAtMs = acceptedAt
        )
        val afterConsent = repo.settingsFlow.first()
        assertEquals(AccessibilityDisclosurePolicy.CURRENT_DISCLOSURE_VERSION, afterConsent.accessibilityDisclosureVersion)
        assertEquals(acceptedAt, afterConsent.accessibilityDisclosureAcceptedAtMs)

        // Reset restores unconsented state
        repo.resetAccessibilityDisclosureConsent()
        val afterReset = repo.settingsFlow.first()
        assertEquals(0, afterReset.accessibilityDisclosureVersion)
        assertEquals(0L, afterReset.accessibilityDisclosureAcceptedAtMs)
    }

    @Test
    fun accessibilityDisclosureStrings_includeRequiredPlayDisclosuresAndAvoidDisabilityToolClaim() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val serviceDesc = context.getString(R.string.accessibility_service_description)
        val whyBody = context.getString(R.string.a11y_disclosure_why_body)
        val privacyBody = context.getString(R.string.a11y_disclosure_privacy_body)
        val scopeBody = context.getString(R.string.a11y_disclosure_scope_body)
        val declineBody = context.getString(R.string.a11y_disclosure_decline_body)

        assertTrue("Service description must clarify MacroX is not a disability accessibility tool", serviceDesc.contains("not a disability accessibility tool", ignoreCase = true))
        assertTrue("Disclosure must explain dispatchGesture usage", whyBody.contains("dispatchGesture", ignoreCase = true))
        assertTrue("Disclosure must explain canRetrieveWindowContent=false", privacyBody.contains("canRetrieveWindowContent", ignoreCase = true))
        assertTrue("Disclosure must confirm data never leaves device", privacyBody.contains("never leave your device", ignoreCase = true))
        assertTrue("Disclosure must explicitly disclaim disability tool status", scopeBody.contains("not designed for or declared as a disability accessibility aid", ignoreCase = true))
        assertTrue("Disclosure must explain Decline path and feature limitations", declineBody.contains("Decline", ignoreCase = true))
    }

    @Test
    fun accessibilityDisclosureDialog_declineDoesNotGrantConsent_andAgreeTriggersConsentCallback() {
        var agreeCount = 0
        var declineCount = 0
        composeTestRule.setContent {
            com.example.ui.theme.GameMacroTheme {
                com.example.ui.components.AccessibilityDisclosureDialog(
                    disclosureVersion = AccessibilityDisclosurePolicy.CURRENT_DISCLOSURE_VERSION,
                    alreadyConsentedVersion = 0,
                    onAgreeAndContinue = { agreeCount++ },
                    onDecline = { declineCount++ }
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("a11y_disclosure_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithTag("a11y_disclosure_decline_btn").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()
        assertEquals(1, declineCount)
        assertEquals(0, agreeCount)

        composeTestRule.onNodeWithTag("a11y_disclosure_accept_btn").assertIsDisplayed().performClick()
        composeTestRule.waitForIdle()
        assertEquals(1, agreeCount)
        assertEquals(1, declineCount)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun createTestServer(
        token: String,
        injector: DirectTouchInjector = DirectTouchInjector(
            sink = object : DirectMotionEventSink {
                override val isAvailable: Boolean = true
                override val backendDescription: String = "NoopSink"
                override fun injectFrame(
                    downTimeMs: Long,
                    eventTimeMs: Long,
                    actionMasked: Int,
                    actionIndex: Int,
                    pointers: List<DirectPointerPoint>
                ): Boolean = true
            }
        )
    ): DirectHelperServer = DirectHelperServer(
        port = 0,
        sessionToken = token,
        capabilitiesProvider = {
            DirectCapabilities(
                canCaptureRawTouch = true,
                canInjectDirectTouch = true,
                touchDevicePath = "/dev/input/event4",
                axisMinX = 0,
                axisMaxX = 1079,
                axisMinY = 0,
                axisMaxY = 2399,
                helperUid = 2000,
                helperPid = 12345,
                bootId = "phase4-boot",
                protocolVersion = 1,
                macroxRegistered = true
            )
        },
        touchInjector = injector
    )

    private fun buildTapMacro(id: Long, name: String, repeatMode: RepeatMode): MacroData = MacroData(
        id = id,
        name = name,
        recordedWidth = 1080,
        recordedHeight = 2400,
        defaultSpeed = 1.0f,
        repeatMode = repeatMode,
        repeatCount = 1,
        strokes = listOf(
            GestureStroke(
                id = "$name-tap",
                fingerId = 0,
                startTimeMs = 0L,
                durationMs = 25L,
                points = listOf(TouchPoint(540f, 1200f, 0L)),
                gestureType = GestureType.TAP
            )
        )
    )

    private fun buildServerSslContext(identity: AdbKeyStore.AdbIdentity): SSLContext {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("server", identity.keyPair.private, charArrayOf(), arrayOf(identity.certificate))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, charArrayOf())
        }
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance("TLSv1.3").apply {
            init(kmf.keyManagers, arrayOf<TrustManager>(tm), SecureRandom())
        }
    }
}
