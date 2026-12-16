package com.example.direct.helper

import com.example.direct.DirectCapabilities
import com.example.direct.DirectTouchEventFrame
import com.example.direct.capture.MultiDeviceTouchParser
import com.example.direct.capture.TouchAxisCalibration
import com.example.direct.protocol.BoundedLineResult
import com.example.direct.protocol.DirectIpcCommand
import com.example.direct.protocol.DirectIpcProtocol
import com.example.direct.protocol.DirectParseResult
import java.io.BufferedInputStream
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Collections
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Abstraction over the raw touchscreen line stream (e.g. `getevent -lt /dev/input/eventX`)
 * so [DirectHelperServer] works against real Linux evdev on Android and fakes in JVM unit tests.
 */
interface RawTouchStreamSource {
    val calibration: TouchAxisCalibration?
    val allCalibrations: List<TouchAxisCalibration>
        get() = listOfNotNull(calibration)
    val lastDiagnostic: String
        get() = calibration?.let { "Touch device ${it.devicePath}" } ?: "Touch device unavailable."

    fun reprobeCalibration(): TouchAxisCalibration? = calibration
    fun startReading(onLine: (String) -> Unit, onError: (String) -> Unit): Boolean
    fun startReadingEvents(
        onBinaryEvent: (devicePath: String, type: Int, code: Int, value: Int, eventTimeMs: Long) -> Unit,
        onLine: (String) -> Unit,
        onError: (String) -> Unit
    ): Boolean = startReading(onLine = onLine, onError = onError)
    fun stopReading()
}

/**
 * Authenticated loopback-only IPC server for the MacroX Direct Helper daemon.
 *
 * Security & reliability guarantees:
 * 1. Binds strictly to 127.0.0.1 (loopback) with SO_REUSEADDR and rejects non-loopback peers.
 * 2. Requires constant-time 256-bit session token verification on every request with bounded
 *    pre-auth read timeouts and auth-failure rate limiting.
 * 3. Uses a bounded worker pool & queue with safe `SERVER_BUSY` overload rejection (never
 *    spawns unbounded threads via `newCachedThreadPool`).
 * 4. Reads frames through [DirectIpcProtocol.readBoundedLine] so unauthenticated peers cannot
 *    exhaust memory with unbounded newline-less streams.
 * 5. Enforces [DirectIpcCommand] strict allowlist — zero shell execution endpoints.
 * 6. Only the client actively performing an INJECT_GESTURE cancels active pointers on disconnect
 *    (read-only PING / GET_STATUS / heartbeat clients NEVER abort in-flight gestures).
 * 7. Supports live UPDATE_DISPLAY synchronization for mid-recording orientation/size changes.
 * 8. Strictly writes and flushes `capture_started` ACK BEFORE forwarding any `TOUCH_FRAME` events
 *    and guards capture teardown by socket ownership so a closing previous capture socket can
 *    never tear down a newly started capture stream.
 */
class DirectHelperServer(
    private val port: Int,
    private val sessionToken: String,
    private val capabilitiesProvider: () -> DirectCapabilities,
    private val touchInjector: DirectTouchInjector,
    private val rawTouchSource: RawTouchStreamSource? = null,
    private val macroxRegisteredProvider: () -> Boolean = { true },
    private val onShutdownRequested: () -> Unit = {},
    private val maxConcurrentClients: Int = DEFAULT_MAX_CONCURRENT_CLIENTS,
    private val maxQueuedClients: Int = DEFAULT_MAX_QUEUED_CLIENTS,
    private val preAuthTimeoutMs: Int = DEFAULT_PRE_AUTH_TIMEOUT_MS,
    private val maxAuthFailuresPerWindow: Int = DEFAULT_MAX_AUTH_FAILURES_PER_WINDOW,
    private val authFailureWindowMs: Long = DEFAULT_AUTH_FAILURE_WINDOW_MS
) {
    private val running = AtomicBoolean(false)
    private val capturing = AtomicBoolean(false)
    private val captureLifecycleLock = Any()
    private val stopLock = Any()
    private val serverSocketRef = AtomicReference<ServerSocket?>(null)
    private val captureWriterRef = AtomicReference<BufferedWriter?>(null)
    private val captureSocketRef = AtomicReference<Socket?>(null)
    private val activeParserRef = AtomicReference<MultiDeviceTouchParser?>(null)
    private val activeSockets = Collections.newSetFromMap(ConcurrentHashMap<Socket, Boolean>())
    private val workerSeq = AtomicInteger(0)
    private val authFailureLock = Any()
    private val authFailureTimestamps = ArrayDeque<Long>()

    private val boundedWorkers = maxConcurrentClients.coerceIn(1, 32)
    private val boundedQueue = maxQueuedClients.coerceIn(1, 64)
    private val clientExecutor = ThreadPoolExecutor(
        minOf(4, boundedWorkers),
        boundedWorkers,
        30L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(boundedQueue),
        ThreadFactory { r ->
            Thread(r, "macrox-direct-ipc-${workerSeq.incrementAndGet()}").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    val boundPort: Int
        get() = serverSocketRef.get()?.localPort ?: port

    val isRunning: Boolean
        get() = running.get()

    internal val isExecutorShutdown: Boolean
        get() = clientExecutor.isShutdown

    internal val activeSocketCount: Int
        get() = activeSockets.size

    fun start(): Int {
        if (!running.compareAndSet(false, true)) return boundPort
        // Explicitly bind IPv4 127.0.0.1 (never ::1-only) to match DirectEngineClient's 127.0.0.1 socket.
        val loopback = InetAddress.getByAddress("127.0.0.1", byteArrayOf(127, 0, 0, 1))
        val server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(loopback, port), 16)
        }
        serverSocketRef.set(server)

        Thread({
            while (running.get()) {
                try {
                    val client = server.accept()
                    if (!running.get() || !client.inetAddress.isLoopbackAddress) {
                        runCatching { client.close() }
                        if (!running.get()) break
                        continue
                    }
                    try {
                        clientExecutor.execute { handleClient(client) }
                    } catch (_: RejectedExecutionException) {
                        if (!running.get()) {
                            runCatching { client.close() }
                            break
                        }
                        rejectBusyClient(client)
                    }
                } catch (_: SocketException) {
                    break
                } catch (_: Throwable) {
                    if (!running.get()) break
                }
            }
        }, "macrox-direct-accept").apply {
            isDaemon = false
            start()
        }

        return server.localPort
    }

    /**
     * Thread-safe, idempotent server shutdown.
     *
     * Drains [activeSockets] via its weakly-consistent [ConcurrentHashMap] iterator rather than
     * `toList()` (which relies on `size == 1 -> iterator().next()` and throws
     * [NoSuchElementException] when a client worker concurrently removes its socket), and ensures
     * socket closure and [clientExecutor] termination always execute.
     */
    fun stop() {
        synchronized(stopLock) {
            val wasRunning = running.compareAndSet(true, false)
            if (!wasRunning && serverSocketRef.get() == null && activeSockets.isEmpty() && clientExecutor.isShutdown) {
                return
            }
            try {
                runCatching { stopCaptureInternal(expectedSocket = null) }
                runCatching { touchInjector.cancelAndReleaseAllPointers() }
                runCatching { serverSocketRef.getAndSet(null)?.close() }
                drainAndCloseActiveSockets()
            } finally {
                runCatching { clientExecutor.shutdownNow() }
                // Second drain pass catches any socket inserted right as running transitioned to false.
                drainAndCloseActiveSockets()
            }
        }
    }

    private fun drainAndCloseActiveSockets() {
        val iterator = activeSockets.iterator()
        while (iterator.hasNext()) {
            val sock = iterator.next()
            activeSockets.remove(sock)
            runCatching { sock.close() }
        }
    }

    private fun rejectBusyClient(socket: Socket) {
        runCatching {
            socket.soTimeout = 500
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
            writeLineLocked(
                writer,
                DirectIpcProtocol.encodeErrorResponse("SERVER_BUSY", "Direct Helper is busy; retry shortly.")
            )
        }
        runCatching { socket.close() }
    }

    private fun isAuthRateLimited(nowMs: Long): Boolean = synchronized(authFailureLock) {
        val cutoff = nowMs - authFailureWindowMs
        while (authFailureTimestamps.isNotEmpty() && authFailureTimestamps.first() < cutoff) {
            authFailureTimestamps.removeFirst()
        }
        authFailureTimestamps.size >= maxAuthFailuresPerWindow
    }

    private fun recordAuthFailure(nowMs: Long) = synchronized(authFailureLock) {
        val cutoff = nowMs - authFailureWindowMs
        while (authFailureTimestamps.isNotEmpty() && authFailureTimestamps.first() < cutoff) {
            authFailureTimestamps.removeFirst()
        }
        authFailureTimestamps.addLast(nowMs)
    }

    private fun handleClient(socket: Socket) {
        var isCaptureClient = false
        var isInjectingClient = false
        var activeClientGestureId: String? = null
        var authenticated = false
        activeSockets.add(socket)
        if (!running.get()) {
            activeSockets.remove(socket)
            runCatching { socket.close() }
            return
        }
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = preAuthTimeoutMs.coerceIn(250, 10_000)
            val input = BufferedInputStream(socket.getInputStream(), 4096)
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))

            while (running.get() && !socket.isClosed) {
                val rawLine = when (val lineRes = DirectIpcProtocol.readBoundedLine(input, DirectIpcProtocol.MAX_FRAME_BYTES)) {
                    BoundedLineResult.Eof -> break
                    BoundedLineResult.TooLarge -> {
                        writeLineLocked(
                            writer,
                            DirectIpcProtocol.encodeErrorResponse("FRAME_TOO_LARGE", "IPC frame exceeds 64 KB safety bound.")
                        )
                        break
                    }
                    is BoundedLineResult.Line -> lineRes.text
                }
                if (!authenticated && isAuthRateLimited(System.currentTimeMillis())) {
                    writeLineLocked(
                        writer,
                        DirectIpcProtocol.encodeErrorResponse("RATE_LIMITED", "Too many failed authentication attempts; retry shortly.")
                    )
                    break
                }
                when (val parsed = DirectIpcProtocol.parseAndValidateRequest(rawLine)) {
                    is DirectParseResult.Rejected -> {
                        if (!authenticated) {
                            recordAuthFailure(System.currentTimeMillis())
                        }
                        writeLineLocked(
                            writer,
                            DirectIpcProtocol.encodeErrorResponse(parsed.code, parsed.reason)
                        )
                        break
                    }
                    is DirectParseResult.Valid -> {
                        val req = parsed.request
                        if (!DirectIpcProtocol.verifyTokenConstantTime(sessionToken, req.token)) {
                            recordAuthFailure(System.currentTimeMillis())
                            writeLineLocked(
                                writer,
                                DirectIpcProtocol.encodeErrorResponse("UNAUTHORIZED", "Invalid session token.")
                            )
                            break
                        }
                        if (!authenticated) {
                            authenticated = true
                            socket.soTimeout = POST_AUTH_SO_TIMEOUT_MS
                        }

                        when (req.command) {
                            DirectIpcCommand.PING,
                            DirectIpcCommand.GET_STATUS -> {
                                val caps = capabilitiesProvider()
                                writeLineLocked(
                                    writer,
                                    DirectIpcProtocol.encodeOkResponse(
                                        message = "ready",
                                        extraFields = mapOf(
                                            "pid" to caps.helperPid.toString(),
                                            "uid" to caps.helperUid.toString(),
                                            "bootId" to "\"${DirectIpcProtocol.escapeJson(caps.bootId)}\"",
                                            "protocolVersion" to caps.protocolVersion.toString(),
                                            "canCapture" to caps.canCaptureRawTouch.toString(),
                                            "canInject" to caps.canInjectDirectTouch.toString(),
                                            "touchDevice" to "\"${DirectIpcProtocol.escapeJson(caps.touchDevicePath ?: "")}\"",
                                            "minX" to caps.axisMinX.toString(),
                                            "maxX" to caps.axisMaxX.toString(),
                                            "minY" to caps.axisMinY.toString(),
                                            "maxY" to caps.axisMaxY.toString(),
                                            "capturing" to capturing.get().toString(),
                                            "activePointers" to touchInjector.activePointerCount.toString(),
                                            "macroxRegistered" to macroxRegisteredProvider().toString(),
                                            "captureDiag" to "\"${DirectIpcProtocol.escapeJson(rawTouchSource?.lastDiagnostic.orEmpty())}\"",
                                            "injectDiag" to "\"${DirectIpcProtocol.escapeJson(touchInjector.diagnosticNote)}\""
                                        )
                                    )
                                )
                            }

                            DirectIpcCommand.START_CAPTURE -> {
                                val source = rawTouchSource
                                var validCals = source?.allCalibrations?.filter { it.isValid }.orEmpty()
                                if (validCals.isEmpty() && source != null) {
                                    source.reprobeCalibration()
                                    validCals = source.allCalibrations.filter { it.isValid }
                                }
                                if (source == null || validCals.isEmpty()) {
                                    writeLineLocked(
                                        writer,
                                        DirectIpcProtocol.encodeErrorResponse(
                                            "CAPTURE_UNAVAILABLE",
                                            source?.lastDiagnostic
                                                ?: "Raw touchscreen device not accessible on this device."
                                        )
                                    )
                                } else {
                                    synchronized(captureLifecycleLock) {
                                        stopCaptureInternalLocked(expectedSocket = null)
                                        val parser = MultiDeviceTouchParser(
                                            calibrations = validCals,
                                            displayWidthPx = req.displayWidth,
                                            displayHeightPx = req.displayHeight,
                                            displayRotation = req.displayRotation
                                        )
                                        // Keep capturing=false and captureWriterRef=null until AFTER
                                        // capture_started ACK is written so early touch events during
                                        // getevent startup NEVER corrupt the client's ACK handshake.
                                        val started = source.startReadingEvents(
                                            onBinaryEvent = { devicePath, type, code, value, eventTimeMs ->
                                                val frames = parser.feedBinaryEvent(
                                                    devicePath = devicePath,
                                                    type = type,
                                                    code = code,
                                                    value = value,
                                                    eventTimeMs = eventTimeMs
                                                )
                                                if (capturing.get()) {
                                                    for (frame in frames) {
                                                        sendTouchFrame(frame, expectedSocket = socket)
                                                    }
                                                }
                                            },
                                            onLine = { line ->
                                                val frames = parser.feedLine(line)
                                                if (capturing.get()) {
                                                    for (frame in frames) {
                                                        sendTouchFrame(frame, expectedSocket = socket)
                                                    }
                                                }
                                            },
                                            onError = { err ->
                                                handleCaptureStreamError(socket, err)
                                            }
                                        )
                                        if (started) {
                                            socket.soTimeout = 0 // Long-lived streaming socket
                                            synchronized(writer) {
                                                activeParserRef.set(parser)
                                                captureSocketRef.set(socket)
                                                captureWriterRef.set(writer)
                                                capturing.set(true)
                                                isCaptureClient = true
                                                writer.write(DirectIpcProtocol.encodeOkResponse("capture_started"))
                                                writer.newLine()
                                                writer.flush()
                                            }
                                        } else {
                                            isCaptureClient = false
                                            writeLineLocked(
                                                writer,
                                                DirectIpcProtocol.encodeErrorResponse(
                                                    "CAPTURE_START_FAILED",
                                                    source.lastDiagnostic.ifBlank {
                                                        "Failed to open passive touchscreen stream."
                                                    }
                                                )
                                            )
                                        }
                                    }
                                }
                            }

                            DirectIpcCommand.UPDATE_DISPLAY -> {
                                activeParserRef.get()?.updateDisplay(
                                    widthPx = req.displayWidth,
                                    heightPx = req.displayHeight,
                                    rotation = req.displayRotation
                                )
                                writeLineLocked(writer, DirectIpcProtocol.encodeOkResponse("display_updated"))
                            }

                            DirectIpcCommand.STOP_CAPTURE -> {
                                stopCaptureInternal(expectedSocket = null)
                                writeLineLocked(writer, DirectIpcProtocol.encodeOkResponse("capture_stopped"))
                            }

                            DirectIpcCommand.INJECT_GESTURE -> {
                                val payload = req.injectPayload
                                if (payload == null) {
                                    writeLineLocked(
                                        writer,
                                        DirectIpcProtocol.encodeErrorResponse("INVALID_PAYLOAD", "Missing gesture payload.")
                                    )
                                } else {
                                    socket.soTimeout = 65_000
                                    isInjectingClient = true
                                    activeClientGestureId = payload.gestureId.takeIf { it.isNotBlank() }
                                    try {
                                        when (val res = touchInjector.injectBatch(payload.strokes, payload.gestureId)) {
                                            DirectInjectResult.Completed -> {
                                                writeLineLocked(writer, DirectIpcProtocol.encodeOkResponse("completed"))
                                            }
                                            is DirectInjectResult.Cancelled -> {
                                                writeLineLocked(
                                                    writer,
                                                    DirectIpcProtocol.encodeErrorResponse(
                                                        "CANCELLED",
                                                        "Direct injection cancelled."
                                                    )
                                                )
                                            }
                                            is DirectInjectResult.Failed -> {
                                                val errCode = if (res.dispatchedAnyPointer) {
                                                    "INJECT_FAILED_AFTER_DOWN"
                                                } else {
                                                    "INJECT_FAILED_BEFORE_DOWN"
                                                }
                                                writeLineLocked(
                                                    writer,
                                                    DirectIpcProtocol.encodeErrorResponse(errCode, res.reason)
                                                )
                                            }
                                        }
                                    } finally {
                                        isInjectingClient = false
                                        activeClientGestureId = null
                                    }
                                }
                            }

                            DirectIpcCommand.CANCEL_INJECTION -> {
                                val gid = req.cancelGestureId
                                if (gid != null) {
                                    touchInjector.cancelGesture(gid)
                                } else {
                                    touchInjector.cancelAndReleaseAllPointers()
                                }
                                writeLineLocked(writer, DirectIpcProtocol.encodeOkResponse("cancelled"))
                            }

                            DirectIpcCommand.SHUTDOWN -> {
                                stopCaptureInternal(expectedSocket = null)
                                touchInjector.cancelAndReleaseAllPointers()
                                writeLineLocked(writer, DirectIpcProtocol.encodeOkResponse("shutting_down"))
                                runCatching { socket.close() }
                                stop()
                                onShutdownRequested()
                                return
                            }
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // Client dropped or timed out
        } finally {
            if (isCaptureClient) {
                // Only tear down capture if THIS socket is still the active capture owner.
                stopCaptureInternal(expectedSocket = socket)
            }
            // C1 FIX: ONLY cancel pointers if THIS socket was mid-injection when it dropped!
            // Read-only clients (PING / GET_STATUS / heartbeat / UPDATE_DISPLAY) must NEVER
            // interrupt an active gesture belonging to another client connection.
            if (isInjectingClient && touchInjector.activePointerCount > 0) {
                val droppedGid = activeClientGestureId
                if (!droppedGid.isNullOrBlank()) {
                    touchInjector.cancelGesture(droppedGid)
                } else {
                    touchInjector.cancelAndReleaseAllPointers()
                }
            }
            activeSockets.remove(socket)
            runCatching { socket.close() }
        }
    }

    private fun handleCaptureStreamError(ownerSocket: Socket, err: String) {
        val activeWriter: BufferedWriter?
        val activeSock: Socket?
        val wasCapturing: Boolean
        synchronized(captureLifecycleLock) {
            if (captureSocketRef.get() !== ownerSocket) return
            wasCapturing = capturing.getAndSet(false)
            activeWriter = captureWriterRef.getAndSet(null)
            activeParserRef.set(null)
            activeSock = captureSocketRef.getAndSet(null)
        }
        if (wasCapturing && activeWriter != null) {
            runCatching {
                writeLineLocked(
                    activeWriter,
                    DirectIpcProtocol.encodeErrorResponse("CAPTURE_ERROR", err)
                )
            }
        }
        runCatching { activeSock?.close() }
    }

    private fun sendTouchFrame(frame: DirectTouchEventFrame, expectedSocket: Socket) {
        if (!capturing.get()) return
        if (captureSocketRef.get() !== expectedSocket) return
        val writer = captureWriterRef.get() ?: return
        val encoded = DirectIpcProtocol.encodeTouchFrameEvent(frame)
        runCatching {
            writeLineLocked(writer, encoded)
        }.onFailure {
            stopCaptureInternal(expectedSocket = expectedSocket)
        }
    }

    private fun stopCaptureInternal(expectedSocket: Socket?) {
        synchronized(captureLifecycleLock) {
            stopCaptureInternalLocked(expectedSocket)
        }
    }

    private fun stopCaptureInternalLocked(expectedSocket: Socket?) {
        if (expectedSocket != null && captureSocketRef.get() !== expectedSocket) {
            return
        }
        capturing.set(false)
        captureWriterRef.set(null)
        activeParserRef.set(null)
        captureSocketRef.getAndSet(null)?.let { runCatching { it.close() } }
        runCatching { rawTouchSource?.stopReading() }
    }

    private fun writeLineLocked(writer: BufferedWriter, line: String) {
        synchronized(writer) {
            writer.write(line)
            writer.newLine()
            writer.flush()
        }
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT_CLIENTS = 8
        const val DEFAULT_MAX_QUEUED_CLIENTS = 8
        const val DEFAULT_PRE_AUTH_TIMEOUT_MS = 2_000
        const val POST_AUTH_SO_TIMEOUT_MS = 10_000
        const val DEFAULT_MAX_AUTH_FAILURES_PER_WINDOW = 30
        const val DEFAULT_AUTH_FAILURE_WINDOW_MS = 10_000L
    }
}
