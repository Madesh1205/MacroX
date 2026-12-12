package com.example.direct

import android.util.Log
import com.example.accessibility.GestureDispatchOutcome
import com.example.direct.protocol.DirectIpcCommand
import com.example.direct.protocol.DirectIpcProtocol
import com.example.playback.DispatchBatch
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference

/**
 * Authenticated loopback-IPC client implementing [DirectEngine].
 * Communicates strictly with `127.0.0.1` using the session's 256-bit token,
 * tracks helper heartbeats & kernel boot-id to detect disconnects or reboots,
 * and ensures all capture/playback handles close cleanly on failure.
 */
class DirectEngineClient(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val heartbeatIntervalMs: Long = DEFAULT_HEARTBEAT_INTERVAL_MS,
    private val bootIdProvider: () -> String = { readDeviceBootId() }
) : DirectEngine {

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private val _status = MutableStateFlow(DirectEngineStatus())
    override val status: StateFlow<DirectEngineStatus> = _status.asStateFlow()

    @Volatile
    private var activeToken: String? = null

    @Volatile
    private var activePort: Int = DirectEngineStatus.DEFAULT_IPC_PORT

    @Volatile
    private var activeChannel: DirectActivationChannel = DirectActivationChannel.NONE

    @Volatile
    private var lastKnownBootId: String = ""

    private val captureSocketRef = AtomicReference<Socket?>(null)
    private var captureReaderJob: Job? = null
    private var heartbeatJob: Job? = null

    @Volatile
    private var onUnexpectedDisconnectListener: ((String) -> Unit)? = null

    fun setOnUnexpectedDisconnectListener(listener: ((String) -> Unit)?) {
        onUnexpectedDisconnectListener = listener
    }

    override suspend fun connect(
        port: Int,
        token: String,
        channel: DirectActivationChannel
    ): DirectConnectResult = withContext(ioDispatcher) {
        if (port !in 1024..65535 || !DirectIpcProtocol.isValidTokenFormat(token)) {
            val msg = "Invalid Direct Helper port or session token format."
            _status.value = DirectEngineStatus(
                state = DirectConnectionState.INACTIVE,
                lastError = msg,
                statusSummary = msg
            )
            return@withContext DirectConnectResult.Failed(msg)
        }

        _status.update {
            it.copy(
                state = DirectConnectionState.ACTIVATING,
                channel = channel,
                port = port,
                lastError = null,
                statusSummary = "Verifying Direct Helper over loopback IPC..."
            )
        }

        val response = sendOneShotRequest(
            port = port,
            payload = DirectIpcProtocol.encodeSimpleRequest(DirectIpcCommand.PING, token),
            timeoutMs = 3_000
        )

        if (response == null || !response.contains("\"status\":\"OK\"")) {
            val errReason = response?.let { DirectIpcProtocol.extractString(it, "reason") }
                ?: "Direct Helper did not respond on 127.0.0.1:$port."
            _status.value = DirectEngineStatus(
                state = DirectConnectionState.INACTIVE,
                channel = DirectActivationChannel.NONE,
                port = port,
                lastError = errReason,
                statusSummary = "Direct Mode inactive — using standard Overlay Pad / Accessibility fallback."
            )
            return@withContext DirectConnectResult.Failed(errReason)
        }

        val caps = parseCapabilitiesFromResponse(response)
        val deviceBootId = bootIdProvider()
        if (deviceBootId.isNotEmpty() && caps.bootId.isNotEmpty() && deviceBootId != caps.bootId) {
            val errReason = "Stale session detected from a previous device boot. Please reactivate."
            _status.value = DirectEngineStatus(
                state = DirectConnectionState.FALLBACK_DISCONNECTED,
                channel = DirectActivationChannel.NONE,
                port = port,
                lastError = errReason,
                statusSummary = errReason
            )
            return@withContext DirectConnectResult.Failed(errReason)
        }

        activeToken = token
        activePort = port
        activeChannel = channel
        lastKnownBootId = caps.bootId.ifEmpty { deviceBootId }

        val connectedStatus = DirectEngineStatus(
            state = DirectConnectionState.ACTIVE,
            channel = channel,
            capabilities = caps,
            port = port,
            lastHeartbeatMs = System.currentTimeMillis(),
            lastError = null,
            statusSummary = buildActiveSummary(channel, caps)
        )
        _status.value = connectedStatus
        startHeartbeatMonitor()
        DirectConnectResult.Connected(connectedStatus)
    }

    override suspend fun disconnect(shutdownHelper: Boolean) {
        withContext(ioDispatcher) {
            heartbeatJob?.cancel()
            heartbeatJob = null
            stopCaptureInternal(notifyHelper = true)

            val token = activeToken
            val port = activePort
            if (shutdownHelper && token != null) {
                runCatching {
                    sendOneShotRequest(
                        port = port,
                        payload = DirectIpcProtocol.encodeSimpleRequest(DirectIpcCommand.CANCEL_INJECTION, token),
                        timeoutMs = 1_500
                    )
                    sendOneShotRequest(
                        port = port,
                        payload = DirectIpcProtocol.encodeSimpleRequest(DirectIpcCommand.SHUTDOWN, token),
                        timeoutMs = 1_500
                    )
                }
            }

            activeToken = null
            activeChannel = DirectActivationChannel.NONE
            lastKnownBootId = ""
            DirectSessionRegistry.clear()

            _status.value = DirectEngineStatus(
                state = DirectConnectionState.INACTIVE,
                channel = DirectActivationChannel.NONE,
                port = port,
                lastError = null,
                statusSummary = if (shutdownHelper) {
                    "Direct Helper stopped cleanly — using standard Overlay Pad / Accessibility fallback."
                } else {
                    "Direct Mode disconnected — using standard Overlay Pad / Accessibility fallback."
                }
            )
        }
    }

    override suspend fun getStatus(): DirectEngineStatus = withContext(ioDispatcher) {
        val token = activeToken
        val port = activePort
        if (token == null || !_status.value.isActive) {
            return@withContext _status.value
        }

        val resp = sendOneShotRequest(
            port = port,
            payload = DirectIpcProtocol.encodeSimpleRequest(DirectIpcCommand.GET_STATUS, token),
            timeoutMs = 2_500
        )
        if (resp == null || !resp.contains("\"status\":\"OK\"")) {
            handleUnexpectedDisconnect("Direct Helper heartbeat lost — reverted to standard fallback.")
            return@withContext _status.value
        }

        val caps = parseCapabilitiesFromResponse(resp)
        val deviceBootId = bootIdProvider()
        if (lastKnownBootId.isNotEmpty() && caps.bootId.isNotEmpty() && lastKnownBootId != caps.bootId) {
            handleUnexpectedDisconnect("Device reboot detected — Direct Mode requires reactivation.")
            return@withContext _status.value
        }
        if (deviceBootId.isNotEmpty() && caps.bootId.isNotEmpty() && deviceBootId != caps.bootId) {
            handleUnexpectedDisconnect("Device reboot detected — Direct Mode requires reactivation.")
            return@withContext _status.value
        }

        val updated = _status.value.copy(
            state = DirectConnectionState.ACTIVE,
            capabilities = caps,
            lastHeartbeatMs = System.currentTimeMillis(),
            lastError = null,
            statusSummary = buildActiveSummary(activeChannel, caps),
            isCapturing = DirectIpcProtocol.extractBoolean(resp, "capturing") ?: _status.value.isCapturing
        )
        _status.value = updated
        updated
    }

    override suspend fun startCapture(
        displayWidth: Int,
        displayHeight: Int,
        displayRotation: Int,
        onFrame: (DirectTouchEventFrame) -> Unit,
        onDisconnected: (String) -> Unit
    ): Result<Unit> = withContext(ioDispatcher) {
        val token = activeToken
        if (token == null || !_status.value.isActive) {
            return@withContext Result.failure(IllegalStateException("Direct Helper is not active."))
        }

        stopCaptureInternal(notifyHelper = true)

        try {
            val socket = Socket()
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress("127.0.0.1", activePort), 3_000)
            socket.soTimeout = 3_000

            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val req = DirectIpcProtocol.encodeStartCaptureRequest(
                token = token,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                displayRotation = displayRotation
            )
            writer.write(req)
            writer.newLine()
            writer.flush()

            val ack = reader.readLine()
            if (ack == null || !ack.contains("\"status\":\"OK\"")) {
                runCatching { socket.close() }
                val reason = ack?.let { DirectIpcProtocol.extractString(it, "reason") }
                    ?: "Direct Helper rejected START_CAPTURE."
                return@withContext Result.failure(IllegalStateException(reason))
            }

            socket.soTimeout = 0 // Streaming mode
            captureSocketRef.set(socket)
            _status.update { it.copy(isCapturing = true) }

            captureReaderJob = scope.launch {
                try {
                    while (isActive && !socket.isClosed) {
                        val line = reader.readLine() ?: break
                        val frame = DirectIpcProtocol.decodeTouchFrameEvent(line)
                        if (frame != null) {
                            onFrame(frame)
                        } else if (line.contains("\"status\":\"ERROR\"")) {
                            val err = DirectIpcProtocol.extractString(line, "reason")
                                ?: "Passive capture stream error."
                            onDisconnected(err)
                            break
                        }
                    }
                } catch (_: Throwable) {
                    if (captureSocketRef.get() === socket) {
                        onDisconnected("Direct passive capture connection lost.")
                        handleUnexpectedDisconnect("Direct Helper disconnected during recording.")
                    }
                } finally {
                    if (captureSocketRef.compareAndSet(socket, null)) {
                        _status.update { it.copy(isCapturing = false) }
                    }
                    runCatching { socket.close() }
                }
            }

            Result.success(Unit)
        } catch (e: Throwable) {
            handleUnexpectedDisconnect("Failed to open Direct passive capture stream.")
            Result.failure(e)
        }
    }

    override suspend fun stopCapture(): Result<Unit> = withContext(ioDispatcher) {
        stopCaptureInternal(notifyHelper = true)
        Result.success(Unit)
    }

    override suspend fun injectGesture(
        batch: DispatchBatch,
        gestureId: String
    ): GestureDispatchOutcome = withContext(ioDispatcher) {
        val token = activeToken
        if (token == null || !_status.value.isActive) {
            return@withContext GestureDispatchOutcome.Failed("Direct Helper is not active.")
        }

        _status.update { it.copy(isInjecting = true) }
        try {
            val payload = DirectIpcProtocol.encodeInjectRequest(
                token = token,
                batch = batch,
                gestureId = gestureId
            )
            val timeoutMs = (batch.batchDurationMs + 4_000L).coerceIn(4_000L, 65_000L).toInt()
            val resp = sendOneShotRequest(
                port = activePort,
                payload = payload,
                timeoutMs = timeoutMs
            )
            if (resp == null) {
                handleUnexpectedDisconnect("Direct Helper connection lost during playback.")
                return@withContext GestureDispatchOutcome.Failed("Direct Helper disconnected during playback.")
            }
            if (resp.contains("\"status\":\"OK\"")) {
                GestureDispatchOutcome.Completed
            } else {
                val code = DirectIpcProtocol.extractString(resp, "code").orEmpty()
                val reason = DirectIpcProtocol.extractString(resp, "reason") ?: "Direct injection failed."
                if (code == "CANCELLED") {
                    GestureDispatchOutcome.Cancelled
                } else {
                    GestureDispatchOutcome.Failed(reason, rejectedBySystem = code == "INJECT_FAILED")
                }
            }
        } catch (e: Throwable) {
            handleUnexpectedDisconnect("Direct injection error: ${e.message}")
            GestureDispatchOutcome.Failed(e.message ?: "Direct injection failed.")
        } finally {
            _status.update { it.copy(isInjecting = false) }
        }
    }

    override suspend fun cancelPlayback(): Result<Unit> = withContext(ioDispatcher) {
        val token = activeToken ?: return@withContext Result.success(Unit)
        val resp = sendOneShotRequest(
            port = activePort,
            payload = DirectIpcProtocol.encodeSimpleRequest(DirectIpcCommand.CANCEL_INJECTION, token),
            timeoutMs = 1_500
        )
        _status.update { it.copy(isInjecting = false) }
        if (resp != null && resp.contains("\"status\":\"OK\"")) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("Cancel playback not acknowledged by Direct Helper."))
        }
    }

    private fun startHeartbeatMonitor() {
        heartbeatJob?.cancel()
        if (heartbeatIntervalMs <= 0L) return
        heartbeatJob = scope.launch {
            while (isActive && activeToken != null) {
                delay(heartbeatIntervalMs)
                if (activeToken == null) break
                getStatus()
            }
        }
    }

    private fun stopCaptureInternal(notifyHelper: Boolean) {
        captureReaderJob?.cancel()
        captureReaderJob = null
        captureSocketRef.getAndSet(null)?.let { sock ->
            runCatching { sock.close() }
        }
        val token = activeToken
        if (notifyHelper && token != null && _status.value.isActive) {
            runCatching {
                sendOneShotRequest(
                    port = activePort,
                    payload = DirectIpcProtocol.encodeSimpleRequest(DirectIpcCommand.STOP_CAPTURE, token),
                    timeoutMs = 1_500
                )
            }
        }
        _status.update { it.copy(isCapturing = false) }
    }

    private fun handleUnexpectedDisconnect(reason: String) {
        val wasActive = _status.value.isActive
        heartbeatJob?.cancel()
        heartbeatJob = null
        captureReaderJob?.cancel()
        captureReaderJob = null
        captureSocketRef.getAndSet(null)?.let { runCatching { it.close() } }
        activeToken = null
        activeChannel = DirectActivationChannel.NONE
        lastKnownBootId = ""
        DirectSessionRegistry.clear()

        _status.value = DirectEngineStatus(
            state = DirectConnectionState.FALLBACK_DISCONNECTED,
            channel = DirectActivationChannel.NONE,
            port = activePort,
            lastError = reason,
            statusSummary = reason,
            isCapturing = false,
            isInjecting = false
        )
        if (wasActive) {
            safeLogWarn(reason)
            onUnexpectedDisconnectListener?.invoke(reason)
        }
    }

    private fun sendOneShotRequest(port: Int, payload: String, timeoutMs: Int): String? {
        return try {
            Socket().use { socket ->
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress("127.0.0.1", port), minOf(timeoutMs, 3_000))
                socket.soTimeout = timeoutMs
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                writer.write(payload)
                writer.newLine()
                writer.flush()
                reader.readLine()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseCapabilitiesFromResponse(json: String): DirectCapabilities {
        return DirectCapabilities(
            canCaptureRawTouch = DirectIpcProtocol.extractBoolean(json, "canCapture") ?: false,
            canInjectDirectTouch = DirectIpcProtocol.extractBoolean(json, "canInject") ?: false,
            touchDevicePath = DirectIpcProtocol.extractString(json, "touchDevice")?.ifBlank { null },
            axisMinX = DirectIpcProtocol.extractInt(json, "minX") ?: 0,
            axisMaxX = DirectIpcProtocol.extractInt(json, "maxX") ?: 0,
            axisMinY = DirectIpcProtocol.extractInt(json, "minY") ?: 0,
            axisMaxY = DirectIpcProtocol.extractInt(json, "maxY") ?: 0,
            helperUid = DirectIpcProtocol.extractInt(json, "uid") ?: -1,
            helperPid = DirectIpcProtocol.extractInt(json, "pid") ?: -1,
            bootId = DirectIpcProtocol.extractString(json, "bootId").orEmpty(),
            protocolVersion = DirectIpcProtocol.extractInt(json, "protocolVersion") ?: 1
        )
    }

    private fun buildActiveSummary(
        channel: DirectActivationChannel,
        caps: DirectCapabilities
    ): String {
        val features = buildList {
            if (caps.canCaptureRawTouch) add("Passive Capture")
            if (caps.canInjectDirectTouch) add("Direct Playback")
        }.joinToString(" + ").ifEmpty { "Connected (limited privileges)" }
        return "${channel.label} active (UID ${caps.helperUid}) · $features"
    }

    private fun safeLogWarn(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }

    companion object {
        private const val TAG = "DirectEngineClient"
        const val DEFAULT_HEARTBEAT_INTERVAL_MS = 3_000L

        fun readDeviceBootId(): String {
            return runCatching {
                File("/proc/sys/kernel/random/boot_id").readText(Charsets.UTF_8).trim()
            }.getOrDefault("")
        }
    }
}
