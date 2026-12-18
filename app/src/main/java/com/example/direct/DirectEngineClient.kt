package com.example.direct

import android.util.Log
import com.example.accessibility.GestureDispatchOutcome
import com.example.direct.protocol.BoundedLineResult
import com.example.direct.protocol.DirectIpcCommand
import com.example.direct.protocol.DirectIpcProtocol
import com.example.direct.protocol.DirectIpcResponse
import com.example.playback.DispatchBatch
import com.example.playback.GesturePointBudget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Authenticated loopback-IPC client implementing [DirectEngine].
 * Communicates strictly with `127.0.0.1` using the session's 256-bit token,
 * uses strict structured JSON response parsing (M3), detects unexpected capture EOF (H2),
 * supports live UPDATE_DISPLAY synchronization (H1), and distinguishes pre-DOWN vs post-DOWN
 * injection failures so callers never duplicate gestures on fallback (H6).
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

    private class ActiveInjectCall(
        val gestureId: String,
        val socket: Socket,
        val cancelledByClient: AtomicBoolean = AtomicBoolean(false)
    )

    private val captureSocketRef = AtomicReference<Socket?>(null)
    private val captureMutex = Mutex()
    private val captureGeneration = AtomicLong(0L)
    private val activeInjectCalls = ConcurrentHashMap<Long, ActiveInjectCall>()
    private val injectCallSeq = AtomicLong(0L)
    private val activeInjectCount = AtomicInteger(0)
    private var captureReaderJob: Job? = null
    private var heartbeatJob: Job? = null

    @Volatile
    private var onUnexpectedDisconnectListener: ((String) -> Unit)? = null

    fun setOnUnexpectedDisconnectListener(listener: ((String) -> Unit)?) {
        onUnexpectedDisconnectListener = listener
    }

    fun close() {
        heartbeatJob?.cancel()
        captureReaderJob?.cancel()
        captureSocketRef.getAndSet(null)?.let { runCatching { it.close() } }
        abortActiveInjectSockets(gestureIdPrefix = null)
        scope.cancel()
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

        val outcome = sendOneShotRequest(
            port = port,
            payload = DirectIpcProtocol.encodeSimpleRequest(DirectIpcCommand.PING, token),
            timeoutMs = 3_000
        )
        val parsed = DirectIpcProtocol.parseResponse(outcome.responseLine)

        if (parsed == null || !parsed.isOk) {
            val sockDetail = outcome.errorDetail?.let { " ($it)" }.orEmpty()
            val errReason = parsed?.reason
                ?: "Direct Helper did not respond on 127.0.0.1:$port$sockDetail."
            _status.value = DirectEngineStatus(
                state = DirectConnectionState.INACTIVE,
                channel = DirectActivationChannel.NONE,
                port = port,
                lastError = errReason,
                statusSummary = "Direct Mode inactive — using standard Overlay Pad / Accessibility fallback."
            )
            return@withContext DirectConnectResult.Failed(errReason)
        }

        val caps = parseCapabilitiesFromResponse(parsed)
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
            captureMutex.withLock {
                stopCaptureInternalLocked(notifyHelper = true)
            }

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

        val outcome = sendOneShotRequest(
            port = port,
            payload = DirectIpcProtocol.encodeSimpleRequest(DirectIpcCommand.GET_STATUS, token),
            timeoutMs = 2_500
        )
        val parsed = DirectIpcProtocol.parseResponse(outcome.responseLine)
        if (parsed == null || !parsed.isOk) {
            handleUnexpectedDisconnect("Direct Helper heartbeat lost — reverted to standard fallback.")
            return@withContext _status.value
        }

        val caps = parseCapabilitiesFromResponse(parsed)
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
            isCapturing = parsed.booleanField("capturing") ?: _status.value.isCapturing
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
        captureMutex.withLock {
            val token = activeToken
            if (token == null || !_status.value.isActive) {
                return@withLock Result.failure(IllegalStateException("Direct Helper is not active."))
            }

            stopCaptureInternalLocked(notifyHelper = true)
            val myGen = captureGeneration.incrementAndGet()
            var socket: Socket? = null

            try {
                val createdSocket = Socket()
                socket = createdSocket
                createdSocket.tcpNoDelay = true
                createdSocket.connect(InetSocketAddress("127.0.0.1", activePort), 3_000)
                createdSocket.soTimeout = 3_000

                val writer = BufferedWriter(OutputStreamWriter(createdSocket.getOutputStream(), Charsets.UTF_8))
                val input = BufferedInputStream(createdSocket.getInputStream(), 4096)
                val req = DirectIpcProtocol.encodeStartCaptureRequest(
                    token = token,
                    displayWidth = displayWidth,
                    displayHeight = displayHeight,
                    displayRotation = displayRotation
                )
                writer.write(req)
                writer.newLine()
                writer.flush()

                val ackLine = when (val res = DirectIpcProtocol.readBoundedLine(input, DirectIpcProtocol.MAX_FRAME_BYTES)) {
                    is BoundedLineResult.Line -> res.text
                    else -> null
                }
                val ack = DirectIpcProtocol.parseResponse(ackLine)
                if (ack == null || !ack.isOk) {
                    runCatching { createdSocket.close() }
                    val reason = ack?.reason ?: "Direct Helper rejected START_CAPTURE."
                    return@withLock Result.failure(IllegalStateException(reason))
                }

                createdSocket.soTimeout = 0 // Streaming mode
                captureSocketRef.set(createdSocket)
                _status.update { it.copy(isCapturing = true) }

                captureReaderJob = scope.launch {
                    var streamEndedCleanlyByError = false
                    try {
                        while (isActive && !createdSocket.isClosed && captureGeneration.get() == myGen) {
                            val line = when (val res = DirectIpcProtocol.readBoundedLine(input, DirectIpcProtocol.MAX_FRAME_BYTES)) {
                                is BoundedLineResult.Line -> res.text
                                BoundedLineResult.TooLarge -> {
                                    streamEndedCleanlyByError = true
                                    if (captureGeneration.get() == myGen && captureSocketRef.get() === createdSocket) {
                                        onDisconnected("Oversized frame received on Direct capture stream.")
                                    }
                                    break
                                }
                                BoundedLineResult.Eof -> null
                            }
                            if (line == null) {
                                // H2 FIX: Unexpected EOF while socket is still registered as active capture
                                if (captureGeneration.get() == myGen && captureSocketRef.get() === createdSocket) {
                                    val reason = "Direct passive capture stream closed unexpectedly."
                                    onDisconnected(reason)
                                    handleUnexpectedDisconnect(reason)
                                }
                                break
                            }
                            val frame = DirectIpcProtocol.decodeTouchFrameEvent(line)
                            if (frame != null) {
                                onFrame(frame)
                            } else {
                                val resp = DirectIpcProtocol.parseResponse(line)
                                if (resp != null && resp.isError) {
                                    streamEndedCleanlyByError = true
                                    val err = resp.reason ?: "Passive capture stream error."
                                    if (captureGeneration.get() == myGen && captureSocketRef.get() === createdSocket) {
                                        onDisconnected(err)
                                    }
                                    break
                                }
                            }
                        }
                    } catch (_: Throwable) {
                        if (!streamEndedCleanlyByError &&
                            captureGeneration.get() == myGen &&
                            captureSocketRef.get() === createdSocket
                        ) {
                            onDisconnected("Direct passive capture connection lost.")
                            handleUnexpectedDisconnect("Direct Helper disconnected during recording.")
                        }
                    } finally {
                        if (captureSocketRef.compareAndSet(createdSocket, null)) {
                            _status.update { it.copy(isCapturing = false) }
                        }
                        runCatching { createdSocket.close() }
                    }
                }

                Result.success(Unit)
            } catch (ce: CancellationException) {
                runCatching { socket?.close() }
                throw ce
            } catch (e: Throwable) {
                runCatching { socket?.close() }
                handleUnexpectedDisconnect("Failed to open Direct passive capture stream.")
                Result.failure(e)
            }
        }
    }

    override suspend fun updateDisplay(
        displayWidth: Int,
        displayHeight: Int,
        displayRotation: Int
    ): Result<Unit> = withContext(ioDispatcher) {
        val token = activeToken
        if (token == null || !_status.value.isActive) {
            return@withContext Result.failure(IllegalStateException("Direct Helper is not active."))
        }
        val outcome = sendOneShotRequest(
            port = activePort,
            payload = DirectIpcProtocol.encodeUpdateDisplayRequest(
                token = token,
                displayWidth = displayWidth,
                displayHeight = displayHeight,
                displayRotation = displayRotation
            ),
            timeoutMs = 1_500
        )
        val parsed = DirectIpcProtocol.parseResponse(outcome.responseLine)
        if (parsed != null && parsed.isOk) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException(parsed?.reason ?: "Failed to sync display geometry to Direct Helper."))
        }
    }

    override suspend fun stopCapture(): Result<Unit> = withContext(ioDispatcher) {
        captureMutex.withLock {
            stopCaptureInternalLocked(notifyHelper = true)
        }
        Result.success(Unit)
    }

    override suspend fun injectGesture(
        batch: DispatchBatch,
        gestureId: String
    ): GestureDispatchOutcome = withContext(ioDispatcher) {
        val token = activeToken
        if (token == null || !_status.value.isActive) {
            return@withContext GestureDispatchOutcome.Failed(
                reason = "Direct Helper is not active.",
                partiallyDispatched = false
            )
        }

        val callId = injectCallSeq.incrementAndGet()
        val socket = Socket()
        val callEntry = ActiveInjectCall(gestureId = gestureId, socket = socket)
        activeInjectCalls[callId] = callEntry
        val cancelHook = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                callEntry.cancelledByClient.set(true)
                runCatching { socket.close() }
            }
        }
        activeInjectCount.incrementAndGet()
        _status.update { it.copy(isInjecting = true) }
        try {
            val safeBatch = GesturePointBudget.fitBatchToIpcBudget(
                batch = batch,
                token = token,
                gestureId = gestureId
            )
            val payload = DirectIpcProtocol.encodeInjectRequest(
                token = token,
                batch = safeBatch,
                gestureId = gestureId
            )
            val timeoutMs = (safeBatch.batchDurationMs + 4_000L).coerceIn(4_000L, 65_000L).toInt()
            val outcome = sendOneShotRequest(
                port = activePort,
                payload = payload,
                timeoutMs = timeoutMs,
                providedSocket = socket
            )
            if (callEntry.cancelledByClient.get() || !isActive) {
                return@withContext GestureDispatchOutcome.Cancelled
            }
            if (outcome.responseLine == null) {
                // H6: If payload was already transmitted over loopback before the socket dropped,
                // the helper may have already dispatched ACTION_DOWN -> mark partiallyDispatched=true
                // so PlaybackRouter NEVER replays the same gesture twice through Accessibility.
                handleUnexpectedDisconnect("Direct Helper connection lost during playback.")
                return@withContext GestureDispatchOutcome.Failed(
                    reason = "Direct Helper disconnected during playback.",
                    partiallyDispatched = outcome.requestSent
                )
            }
            val parsed = DirectIpcProtocol.parseResponse(outcome.responseLine)
            if (parsed == null) {
                return@withContext GestureDispatchOutcome.Failed(
                    reason = "Malformed response from Direct Helper.",
                    partiallyDispatched = true
                )
            }
            if (parsed.isOk) {
                GestureDispatchOutcome.Completed
            } else {
                val code = parsed.code.orEmpty()
                val reason = parsed.reason ?: "Direct injection failed."
                when (code) {
                    "CANCELLED" -> GestureDispatchOutcome.Cancelled
                    "INJECT_FAILED_AFTER_DOWN" -> GestureDispatchOutcome.Failed(
                        reason = reason,
                        rejectedBySystem = true,
                        partiallyDispatched = true
                    )
                    "INJECT_FAILED_BEFORE_DOWN",
                    "INJECT_FAILED" -> GestureDispatchOutcome.Failed(
                        reason = reason,
                        rejectedBySystem = true,
                        partiallyDispatched = false
                    )
                    else -> GestureDispatchOutcome.Failed(
                        reason = reason,
                        rejectedBySystem = false,
                        partiallyDispatched = false
                    )
                }
            }
        } catch (ce: CancellationException) {
            callEntry.cancelledByClient.set(true)
            runCatching { socket.close() }
            throw ce
        } catch (e: Throwable) {
            if (callEntry.cancelledByClient.get() || !isActive) {
                return@withContext GestureDispatchOutcome.Cancelled
            }
            val safeDetail = com.example.util.MacroFormatters.scrubDiagnosticsText(e.message)
                ?: "Direct injection failed."
            handleUnexpectedDisconnect("Direct injection error: $safeDetail")
            GestureDispatchOutcome.Failed(
                reason = safeDetail,
                partiallyDispatched = true
            )
        } finally {
            cancelHook?.dispose()
            activeInjectCalls.remove(callId)
            runCatching { socket.close() }
            val remaining = activeInjectCount.decrementAndGet().coerceAtLeast(0)
            if (remaining == 0) {
                _status.update { it.copy(isInjecting = false) }
            }
        }
    }

    override suspend fun cancelPlayback(): Result<Unit> = cancelPlayback(gestureIdPrefix = null)

    override suspend fun cancelPlayback(gestureIdPrefix: String?): Result<Unit> = withContext(ioDispatcher) {
        val normalizedPrefix = gestureIdPrefix?.trim()?.takeIf { it.isNotEmpty() }
        abortActiveInjectSockets(normalizedPrefix)
        val token = activeToken ?: return@withContext Result.success(Unit)
        val outcome = sendOneShotRequest(
            port = activePort,
            payload = DirectIpcProtocol.encodeCancelInjectionRequest(token, normalizedPrefix),
            timeoutMs = 1_500
        )
        if (normalizedPrefix == null || activeInjectCount.get() <= 0) {
            _status.update { it.copy(isInjecting = false) }
        }
        val parsed = DirectIpcProtocol.parseResponse(outcome.responseLine)
        if (parsed != null && parsed.isOk) {
            Result.success(Unit)
        } else {
            Result.failure(IllegalStateException("Cancel playback not acknowledged by Direct Helper."))
        }
    }

    private fun abortActiveInjectSockets(gestureIdPrefix: String?) {
        for (entry in activeInjectCalls.values) {
            val matches = gestureIdPrefix == null ||
                entry.gestureId == gestureIdPrefix ||
                entry.gestureId.startsWith(gestureIdPrefix)
            if (matches) {
                entry.cancelledByClient.set(true)
                runCatching { entry.socket.close() }
            }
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

    private fun stopCaptureInternalLocked(notifyHelper: Boolean) {
        captureGeneration.incrementAndGet()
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
        captureGeneration.incrementAndGet()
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

    private data class OneShotResult(
        val requestSent: Boolean,
        val responseLine: String?,
        val errorDetail: String? = null
    )

    private fun sendOneShotRequest(
        port: Int,
        payload: String,
        timeoutMs: Int,
        providedSocket: Socket? = null
    ): OneShotResult {
        var requestSent = false
        return try {
            val socket = providedSocket ?: Socket()
            socket.use { s ->
                s.tcpNoDelay = true
                s.connect(InetSocketAddress("127.0.0.1", port), minOf(timeoutMs, 3_000))
                s.soTimeout = timeoutMs
                val writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
                val input = BufferedInputStream(s.getInputStream(), 4096)
                writer.write(payload)
                writer.newLine()
                writer.flush()
                requestSent = true
                val responseLine = when (val res = DirectIpcProtocol.readBoundedLine(input, DirectIpcProtocol.MAX_FRAME_BYTES)) {
                    is BoundedLineResult.Line -> res.text
                    else -> null
                }
                OneShotResult(requestSent = true, responseLine = responseLine)
            }
        } catch (t: Throwable) {
            val msg = t.message?.takeIf { it.isNotBlank() }?.let { "${t.javaClass.simpleName}: $it" }
                ?: t.javaClass.simpleName
            OneShotResult(requestSent = requestSent, responseLine = null, errorDetail = msg)
        }
    }

    private fun parseCapabilitiesFromResponse(resp: DirectIpcResponse): DirectCapabilities {
        return DirectCapabilities(
            canCaptureRawTouch = resp.booleanField("canCapture") ?: false,
            canInjectDirectTouch = resp.booleanField("canInject") ?: false,
            touchDevicePath = resp.stringField("touchDevice")?.ifBlank { null },
            axisMinX = resp.intField("minX") ?: 0,
            axisMaxX = resp.intField("maxX") ?: 0,
            axisMinY = resp.intField("minY") ?: 0,
            axisMaxY = resp.intField("maxY") ?: 0,
            helperUid = resp.intField("uid") ?: -1,
            helperPid = resp.intField("pid") ?: -1,
            bootId = resp.stringField("bootId").orEmpty(),
            protocolVersion = resp.intField("protocolVersion") ?: 1,
            macroxRegistered = resp.booleanField("macroxRegistered") ?: true,
            captureDiagnostic = resp.stringField("captureDiag").orEmpty(),
            injectDiagnostic = resp.stringField("injectDiag").orEmpty()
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
        val clean = com.example.util.MacroFormatters.scrubDiagnosticsText(msg) ?: "Direct engine warning"
        runCatching { Log.w(TAG, clean) }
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
