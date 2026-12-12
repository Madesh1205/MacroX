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
    fun startReading(onLine: (String) -> Unit, onError: (String) -> Unit): Boolean
    fun stopReading()
}

/**
 * Authenticated loopback-only IPC server for the MacroX Direct Helper daemon.
 *
 * Security guarantees:
 * 1. Binds strictly to 127.0.0.1 (loopback) and rejects non-loopback peer addresses.
 * 2. Requires constant-time 256-bit session token verification on every request.
 * 3. Enforces [DirectIpcCommand] strict allowlist — zero shell execution endpoints.
 * 4. Drops unauthorized clients immediately without leaking internal state.
 * 5. Releases all active injected pointers automatically on CANCEL_INJECTION, SHUTDOWN, or disconnect.
 */
class DirectHelperServer(
    private val port: Int,
    private val sessionToken: String,
    private val capabilitiesProvider: () -> DirectCapabilities,
    private val touchInjector: DirectTouchInjector,
    private val rawTouchSource: RawTouchStreamSource? = null,
    private val onShutdownRequested: () -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    private val capturing = AtomicBoolean(false)
    private val serverSocketRef = AtomicReference<ServerSocket?>(null)
    private val captureWriterRef = AtomicReference<BufferedWriter?>(null)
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
        val server = ServerSocket(port, 8, loopback)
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
                        // Drop malformed or disallowed command connections immediately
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
                                            "activePointers" to touchInjector.activePointerCount.toString()
                                        )
                                    )
                                )
                            }

                            DirectIpcCommand.START_CAPTURE -> {
                                val source = rawTouchSource
                                val cal = source?.calibration
                                if (source == null || cal == null || !cal.isValid) {
                                    writeLineLocked(
                                        writer,
                                        DirectIpcProtocol.encodeErrorResponse(
                                            "CAPTURE_UNAVAILABLE",
                                            "Raw touchscreen device not accessible on this device."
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
                                            capturing.set(false)
                                            captureWriterRef.get()?.let { w ->
                                                runCatching {
                                                    writeLineLocked(
                                                        w,
                                                        DirectIpcProtocol.encodeErrorResponse("CAPTURE_ERROR", err)
                                                    )
                                                }
                                            }
                                        }
                                    )
                                    if (started) {
                                        capturing.set(true)
                                        writeLineLocked(writer, DirectIpcProtocol.encodeOkResponse("capture_started"))
                                    } else {
                                        captureWriterRef.set(null)
                                        activeParserRef.set(null)
                                        writeLineLocked(
                                            writer,
                                            DirectIpcProtocol.encodeErrorResponse(
                                                "CAPTURE_START_FAILED",
                                                "Failed to open passive touchscreen stream."
                                            )
                                        )
                                    }
                                }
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
                                    when (val res = touchInjector.injectBatch(payload.strokes)) {
                                        DirectInjectResult.Completed -> {
                                            writeLineLocked(writer, DirectIpcProtocol.encodeOkResponse("completed"))
                                        }
                                        DirectInjectResult.Cancelled -> {
                                            writeLineLocked(
                                                writer,
                                                DirectIpcProtocol.encodeErrorResponse("CANCELLED", "Direct injection cancelled.")
                                            )
                                        }
                                        is DirectInjectResult.Failed -> {
                                            writeLineLocked(
                                                writer,
                                                DirectIpcProtocol.encodeErrorResponse("INJECT_FAILED", res.reason)
                                            )
                                        }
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
            if (touchInjector.activePointerCount > 0) {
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
        activeParserRef.getAndSet(null)?.reset()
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
