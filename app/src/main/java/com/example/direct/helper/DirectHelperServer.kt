package com.example.direct.helper

import com.example.direct.DirectCapabilities
import com.example.direct.DirectTouchEventFrame
import com.example.direct.capture.ProtocolBParser
import com.example.direct.capture.TouchAxisCalibration
import com.example.direct.protocol.DirectIpcCommand
import com.example.direct.protocol.DirectIpcProtocol
import com.example.direct.protocol.DirectParseResult
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Abstraction over the raw touchscreen line stream (e.g. `getevent -lt /dev/input/eventX`)
 * so [DirectHelperServer] works against real Linux evdev on Android and fakes in JVM unit tests.
 */
interface RawTouchStreamSource {
    val calibration: TouchAxisCalibration?
    val lastDiagnostic: String
        get() = calibration?.let { "Touch device ${it.devicePath}" } ?: "Touch device unavailable."

    fun reprobeCalibration(): TouchAxisCalibration? = calibration
    fun startReading(onLine: (String) -> Unit, onError: (String) -> Unit): Boolean
    fun stopReading()
}

/**
 * Authenticated loopback-only IPC server for the MacroX Direct Helper daemon.
 *
 * Security & reliability guarantees:
 * 1. Binds strictly to 127.0.0.1 (loopback) with SO_REUSEADDR and rejects non-loopback peers.
 * 2. Requires constant-time 256-bit session token verification on every request.
 * 3. Enforces [DirectIpcCommand] strict allowlist — zero shell execution endpoints.
 * 4. Only the client actively performing an INJECT_GESTURE cancels active pointers on disconnect
 *    (read-only PING / GET_STATUS / heartbeat clients NEVER abort in-flight gestures).
 * 5. Supports live UPDATE_DISPLAY synchronization for mid-recording orientation/size changes.
 */
class DirectHelperServer(
    private val port: Int,
    private val sessionToken: String,
    private val capabilitiesProvider: () -> DirectCapabilities,
    private val touchInjector: DirectTouchInjector,
    private val rawTouchSource: RawTouchStreamSource? = null,
    private val macroxRegisteredProvider: () -> Boolean = { true },
    private val onShutdownRequested: () -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    private val capturing = AtomicBoolean(false)
    private val serverSocketRef = AtomicReference<ServerSocket?>(null)
    private val captureWriterRef = AtomicReference<BufferedWriter?>(null)
    private val captureSocketRef = AtomicReference<Socket?>(null)
    private val activeParserRef = AtomicReference<ProtocolBParser?>(null)
    private val clientExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "macrox-direct-ipc").apply { isDaemon = true }
    }

    val boundPort: Int
        get() = serverSocketRef.get()?.localPort ?: port

    val isRunning: Boolean
        get() = running.get()

    fun start(): Int {
        if (!running.compareAndSet(false, true)) return boundPort
        val loopback = InetAddress.getLoopbackAddress()
        val server = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(loopback, port), 16)
        }
        serverSocketRef.set(server)

        Thread({
            while (running.get()) {
                try {
                    val client = server.accept()
                    if (!client.inetAddress.isLoopbackAddress) {
                        runCatching { client.close() }
                        continue
                    }
                    clientExecutor.execute { handleClient(client) }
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

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        stopCaptureInternal()
        touchInjector.cancelAndReleaseAllPointers()
        runCatching { serverSocketRef.getAndSet(null)?.close() }
        clientExecutor.shutdownNow()
    }

    private fun handleClient(socket: Socket) {
        var isCaptureClient = false
        var isInjectingClient = false
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 10_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))

            while (running.get() && !socket.isClosed) {
                val rawLine = reader.readLine() ?: break
                when (val parsed = DirectIpcProtocol.parseAndValidateRequest(rawLine)) {
                    is DirectParseResult.Rejected -> {
                        writeLineLocked(
                            writer,
                            DirectIpcProtocol.encodeErrorResponse(parsed.code, parsed.reason)
                        )
                        break
                    }
                    is DirectParseResult.Valid -> {
                        val req = parsed.request
                        if (!DirectIpcProtocol.verifyTokenConstantTime(sessionToken, req.token)) {
                            writeLineLocked(
                                writer,
                                DirectIpcProtocol.encodeErrorResponse("UNAUTHORIZED", "Invalid session token.")
                            )
                            break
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
                                val cal = source?.calibration?.takeIf { it.isValid }
                                    ?: source?.reprobeCalibration()?.takeIf { it.isValid }
                                if (source == null || cal == null || !cal.isValid) {
                                    writeLineLocked(
                                        writer,
                                        DirectIpcProtocol.encodeErrorResponse(
                                            "CAPTURE_UNAVAILABLE",
                                            source?.lastDiagnostic
                                                ?: "Raw touchscreen device not accessible on this device."
                                        )
                                    )
                                } else {
                                    stopCaptureInternal()
                                    val parser = ProtocolBParser(
                                        calibration = cal,
                                        displayWidthPx = req.displayWidth,
                                        displayHeightPx = req.displayHeight,
                                        displayRotation = req.displayRotation
                                    )
                                    activeParserRef.set(parser)
                                    captureWriterRef.set(writer)
                                    captureSocketRef.set(socket)
                                    isCaptureClient = true
                                    socket.soTimeout = 0 // Long-lived streaming socket

                                    val started = source.startReading(
                                        onLine = { line ->
                                            val frames = parser.feedLine(line)
                                            for (frame in frames) {
                                                sendTouchFrame(frame)
                                            }
                                        },
                                        onError = { err ->
                                            val wasCapturing = capturing.getAndSet(false)
                                            val activeWriter = captureWriterRef.getAndSet(null)
                                            activeParserRef.set(null)
                                            val activeSock = captureSocketRef.getAndSet(null)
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
                                    )
                                    if (started) {
                                        capturing.set(true)
                                        writeLineLocked(writer, DirectIpcProtocol.encodeOkResponse("capture_started"))
                                    } else {
                                        isCaptureClient = false
                                        captureWriterRef.set(null)
                                        captureSocketRef.set(null)
                                        activeParserRef.set(null)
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

                            DirectIpcCommand.UPDATE_DISPLAY -> {
                                activeParserRef.get()?.updateDisplay(
                                    widthPx = req.displayWidth,
                                    heightPx = req.displayHeight,
                                    rotation = req.displayRotation
                                )
                                writeLineLocked(writer, DirectIpcProtocol.encodeOkResponse("display_updated"))
                            }

                            DirectIpcCommand.STOP_CAPTURE -> {
                                stopCaptureInternal()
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
                                    try {
                                        when (val res = touchInjector.injectBatch(payload.strokes)) {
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
                                    }
                                }
                            }

                            DirectIpcCommand.CANCEL_INJECTION -> {
                                touchInjector.cancelAndReleaseAllPointers()
                                writeLineLocked(writer, DirectIpcProtocol.encodeOkResponse("cancelled"))
                            }

                            DirectIpcCommand.SHUTDOWN -> {
                                stopCaptureInternal()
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
                stopCaptureInternal()
            }
            // C1 FIX: ONLY cancel pointers if THIS socket was mid-injection when it dropped!
            // Read-only clients (PING / GET_STATUS / heartbeat / UPDATE_DISPLAY) must NEVER
            // interrupt an active gesture belonging to another client connection.
            if (isInjectingClient && touchInjector.activePointerCount > 0) {
                touchInjector.cancelAndReleaseAllPointers()
            }
            runCatching { socket.close() }
        }
    }

    private fun sendTouchFrame(frame: DirectTouchEventFrame) {
        val writer = captureWriterRef.get() ?: return
        val encoded = DirectIpcProtocol.encodeTouchFrameEvent(frame)
        runCatching {
            writeLineLocked(writer, encoded)
        }.onFailure {
            stopCaptureInternal()
        }
    }

    private fun stopCaptureInternal() {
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
}
