package com.example.direct.activation

import android.content.Context
import android.os.Build
import com.example.direct.DirectActivationChannel
import com.example.direct.DirectConnectResult
import com.example.direct.DirectEngine
import com.example.direct.DirectEngineStatus
import com.example.direct.DirectSessionRegistry
import com.example.direct.adb.AdbKeyStore
import com.example.direct.adb.AdbLaunchResult
import com.example.direct.adb.AdbPairResult
import com.example.direct.adb.AdbTlsClient
import com.example.direct.protocol.DirectIpcProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Coordinates Android 11+ Wireless Debugging 6-digit pairing (`_adb-tls-pairing._tcp.`),
 * persistent RSA ADB identity management, mutual-TLS ADB connection (`_adb-tls-connect._tcp.`),
 * and automatic `DirectHelperMain` startup on the phone without requiring a PC.
 */
class WirelessAdbActivationManager(
    context: Context,
    private val discovery: WirelessAdbDiscoveryManager,
    private val directEngine: DirectEngine,
    private val notificationManager: WirelessPairingNotificationManager,
    private val onActivatedChannel: suspend (DirectActivationChannel) -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val keyStore = AdbKeyStore(File(appContext.noBackupFilesDir, "adb")).apply {
        runCatching { migrateFromLegacyDirIfNeeded(File(appContext.filesDir, "adb")) }
    }
    private val adbClient = AdbTlsClient()
    private val operationMutex = Mutex()

    @Volatile
    private var awaitingNotificationVisible: Boolean = false

    init {
        discovery.setPairedKeyReady(keyStore.hasPairedSuccessfully())
        discovery.onPairingEndpointDiscovered = { endpoint ->
            if (awaitingNotificationVisible && !discovery.state.value.isBusy) {
                notificationManager.showAwaitingCodeNotification(endpoint)
            }
        }
    }

    fun startDiscoveryAndRefresh(): WirelessAdbDiscoveryState {
        discovery.setPairedKeyReady(keyStore.hasPairedSuccessfully())
        discovery.startDiscovery()
        return discovery.state.value
    }

    fun showPairingShadeNotification(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            discovery.updatePhaseState(
                WirelessPairingPhase.FAILED,
                "Android 10 (API 29) does not support Wireless Debugging pairing. Use Shizuku or USB ADB."
            )
            return false
        }
        startDiscoveryAndRefresh()
        val shown = notificationManager.showAwaitingCodeNotification(discovery.state.value.pairingEndpoint)
        awaitingNotificationVisible = shown
        return shown
    }

    fun dismissPairingNotification() {
        awaitingNotificationVisible = false
        notificationManager.dismiss()
    }

    /**
     * Resets any in-flight busy pairing phase (PAIRING / CONNECTING_ADB / LAUNCHING_HELPER)
     * so timeouts, cancellations, or service stops never leave stale pairing UI state.
     */
    fun resetStalePairingState(
        phase: WirelessPairingPhase = WirelessPairingPhase.IDLE,
        note: String = "Wireless pairing stopped.",
        error: String? = null
    ) {
        awaitingNotificationVisible = false
        if (discovery.state.value.isBusy || phase == WirelessPairingPhase.FAILED) {
            discovery.updatePhaseState(phase, note, error)
        }
    }

    suspend fun pairAndActivate(
        pairingCode: String,
        manualPairingEndpoint: String? = null,
        manualConnectEndpoint: String? = null,
        updateNotification: Boolean = false
    ): DirectConnectResult = operationMutex.withLock {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            val msg = "Android 10 (API 29) does not support Wireless Debugging pairing. Use Shizuku or USB ADB."
            discovery.updatePhaseState(WirelessPairingPhase.FAILED, msg, msg)
            return@withLock DirectConnectResult.Failed(msg)
        }

        val cleanCode = pairingCode.filter { it.isDigit() }
        if (cleanCode.length != 6) {
            val msg = "Enter the 6-digit Wireless Debugging pairing code."
            discovery.updatePhaseState(WirelessPairingPhase.FAILED, msg, msg)
            if (updateNotification) {
                notificationManager.showResultNotification(
                    success = false,
                    message = msg,
                    allowInlineCodeRetry = true,
                    pairingEndpoint = discovery.state.value.pairingEndpoint
                )
            }
            return@withLock DirectConnectResult.Failed(msg)
        }

        withContext(Dispatchers.IO) {
            try {
                discovery.ensureDiscoveryRunning()

                val resolvedPairing = resolvePairingEndpoint(manualPairingEndpoint)
                if (resolvedPairing == null) {
                    val msg = "No Wireless Debugging pairing port found. Keep the 'Pair device with pairing code' dialog open or enter IP:Port manually."
                    discovery.updatePhaseState(WirelessPairingPhase.FAILED, msg, msg)
                    if (updateNotification) {
                        notificationManager.showResultNotification(
                            success = false,
                            message = msg,
                            allowInlineCodeRetry = true,
                            pairingEndpoint = null
                        )
                    }
                    return@withContext DirectConnectResult.Failed(msg)
                }

                val (pairHost, pairPort) = resolvedPairing
                discovery.updatePhaseState(
                    WirelessPairingPhase.PAIRING,
                    "Pairing with $pairHost:$pairPort using SPAKE2 + TLS 1.3..."
                )
                if (updateNotification) {
                    awaitingNotificationVisible = false
                    notificationManager.showProgressNotification("Pairing with $pairHost:$pairPort...")
                }

                val identity = runCatching { keyStore.getOrCreateIdentity() }.getOrElse { err ->
                    val msg = "Failed to prepare ADB RSA keypair: ${err.message ?: err.javaClass.simpleName}"
                    discovery.updatePhaseState(WirelessPairingPhase.FAILED, msg, msg)
                    return@withContext DirectConnectResult.Failed(msg)
                }

                when (val pairOutcome = adbClient.pair(pairHost, pairPort, cleanCode, identity)) {
                    is AdbPairResult.Failed -> {
                        discovery.updatePhaseState(WirelessPairingPhase.FAILED, pairOutcome.reason, pairOutcome.reason)
                        if (updateNotification) {
                            notificationManager.showResultNotification(
                                success = false,
                                message = pairOutcome.reason,
                                allowInlineCodeRetry = pairOutcome.isBadCode,
                                pairingEndpoint = discovery.state.value.pairingEndpoint
                            )
                        }
                        return@withContext DirectConnectResult.Failed(pairOutcome.reason)
                    }
                    is AdbPairResult.Paired -> {
                        keyStore.markPairedSuccessfully()
                        discovery.setPairedKeyReady(true)
                    }
                }

                // Paired! Immediately discover _adb-tls-connect._tcp. and start Direct Helper.
                launchAndConnectAfterTrust(
                    identity = identity,
                    manualConnectEndpoint = manualConnectEndpoint,
                    fallbackHost = pairHost,
                    updateNotification = updateNotification
                )
            } catch (tce: TimeoutCancellationException) {
                val msg = "Wireless pairing timed out before finishing. Keep Wireless Debugging open and retry."
                resetStalePairingState(WirelessPairingPhase.FAILED, msg, msg)
                throw tce
            } catch (ce: CancellationException) {
                resetStalePairingState(
                    phase = WirelessPairingPhase.IDLE,
                    note = "Wireless pairing was cancelled.",
                    error = null
                )
                throw ce
            }
        }
    }

    suspend fun reconnectAndActivate(
        manualConnectEndpoint: String? = null,
        updateNotification: Boolean = false
    ): DirectConnectResult = operationMutex.withLock {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            val msg = "Android 10 (API 29) does not support Wireless Debugging. Use Shizuku or USB ADB."
            discovery.updatePhaseState(WirelessPairingPhase.FAILED, msg, msg)
            return@withLock DirectConnectResult.Failed(msg)
        }
        if (!keyStore.hasPairedSuccessfully()) {
            val msg = "Device not paired yet. Pair once with a 6-digit Wireless Debugging code."
            discovery.updatePhaseState(WirelessPairingPhase.FAILED, msg, msg)
            return@withLock DirectConnectResult.Failed(msg)
        }

        withContext(Dispatchers.IO) {
            try {
                discovery.ensureDiscoveryRunning()
                val identity = runCatching { keyStore.getOrCreateIdentity() }.getOrElse { err ->
                    val msg = "Failed to load saved ADB identity: ${err.message ?: err.javaClass.simpleName}"
                    discovery.updatePhaseState(WirelessPairingPhase.FAILED, msg, msg)
                    return@withContext DirectConnectResult.Failed(msg)
                }

                launchAndConnectAfterTrust(
                    identity = identity,
                    manualConnectEndpoint = manualConnectEndpoint,
                    fallbackHost = null,
                    updateNotification = updateNotification
                )
            } catch (tce: TimeoutCancellationException) {
                val msg = "Wireless Debugging reconnect timed out. Keep Wireless Debugging enabled and retry."
                resetStalePairingState(WirelessPairingPhase.FAILED, msg, msg)
                throw tce
            } catch (ce: CancellationException) {
                resetStalePairingState(
                    phase = WirelessPairingPhase.IDLE,
                    note = "Wireless Debugging reconnect was cancelled.",
                    error = null
                )
                throw ce
            }
        }
    }

    private suspend fun launchAndConnectAfterTrust(
        identity: AdbKeyStore.AdbIdentity,
        manualConnectEndpoint: String?,
        fallbackHost: String?,
        updateNotification: Boolean
    ): DirectConnectResult {
        discovery.updatePhaseState(
            WirelessPairingPhase.CONNECTING_ADB,
            "Paired! Locating Wireless Debugging service to start Direct Helper..."
        )
        if (updateNotification) {
            notificationManager.showProgressNotification("Paired! Connecting to Wireless Debugging...")
        }

        val connectEndpoint = resolveConnectEndpoint(manualConnectEndpoint, fallbackHost)
        if (connectEndpoint == null) {
            val msg = "Paired successfully! Enable Wireless Debugging toggle (connect port not visible yet), then tap Reconnect Direct Helper."
            discovery.updatePhaseState(WirelessPairingPhase.FAILED, msg, msg)
            if (updateNotification) {
                notificationManager.showResultNotification(success = false, message = msg)
            }
            return DirectConnectResult.Failed(msg)
        }

        val (connectHost, connectPort) = connectEndpoint
        discovery.updatePhaseState(
            WirelessPairingPhase.LAUNCHING_HELPER,
            "Launching Direct Helper (UID 2000) via $connectHost:$connectPort..."
        )
        if (updateNotification) {
            notificationManager.showProgressNotification("Starting Direct Helper on device...")
        }

        if (directEngine.status.value.isActive) {
            runCatching { directEngine.disconnect(shutdownHelper = true) }
        }

        val token = DirectIpcProtocol.generateSessionToken()
        val ipcPort = DirectEngineStatus.DEFAULT_IPC_PORT

        var activeConnectHost = connectHost
        var activeConnectPort = connectPort
        val fallbackApkPath = runCatching { appContext.applicationInfo?.sourceDir }.getOrNull()

        var launchOutcome = adbClient.launchDirectHelper(
            host = activeConnectHost,
            port = activeConnectPort,
            identity = identity,
            appPackage = UsbAdbActivationHelper.APP_PACKAGE,
            helperClass = UsbAdbActivationHelper.HELPER_ENTRY_CLASS,
            processTag = UsbAdbActivationHelper.HELPER_PROCESS_TAG,
            ipcPort = ipcPort,
            sessionToken = token,
            timeoutMs = 15_000,
            fallbackApkPath = fallbackApkPath
        )

        // If auto-discovered Wireless Debugging port became stale (e.g. toggle rotated port),
        // force a fresh mDNS scan once and retry if a live endpoint is found.
        if (launchOutcome is AdbLaunchResult.Failed &&
            launchOutcome.isConnectError &&
            manualConnectEndpoint.isNullOrBlank()
        ) {
            discovery.updatePhaseState(
                WirelessPairingPhase.CONNECTING_ADB,
                "Refreshing Wireless Debugging port after $activeConnectHost:$activeConnectPort did not answer..."
            )
            discovery.startDiscovery()
            val refreshed = resolveConnectEndpoint(null, fallbackHost)
            if (refreshed != null && (refreshed.first != activeConnectHost || refreshed.second != activeConnectPort)) {
                activeConnectHost = refreshed.first
                activeConnectPort = refreshed.second
                discovery.updatePhaseState(
                    WirelessPairingPhase.LAUNCHING_HELPER,
                    "Launching Direct Helper (UID 2000) via refreshed $activeConnectHost:$activeConnectPort..."
                )
                launchOutcome = adbClient.launchDirectHelper(
                    host = activeConnectHost,
                    port = activeConnectPort,
                    identity = identity,
                    appPackage = UsbAdbActivationHelper.APP_PACKAGE,
                    helperClass = UsbAdbActivationHelper.HELPER_ENTRY_CLASS,
                    processTag = UsbAdbActivationHelper.HELPER_PROCESS_TAG,
                    ipcPort = ipcPort,
                    sessionToken = token,
                    timeoutMs = 15_000,
                    fallbackApkPath = fallbackApkPath
                )
            }
        }

        if (launchOutcome is AdbLaunchResult.Failed) {
            if (launchOutcome.authRejected) {
                keyStore.clearPairedState()
                discovery.setPairedKeyReady(false)
            }
            discovery.updatePhaseState(WirelessPairingPhase.FAILED, launchOutcome.reason, launchOutcome.reason)
            if (updateNotification) {
                notificationManager.showResultNotification(
                    success = false,
                    message = launchOutcome.reason,
                    allowInlineCodeRetry = launchOutcome.authRejected,
                    pairingEndpoint = discovery.state.value.pairingEndpoint
                )
            }
            return DirectConnectResult.Failed(launchOutcome.reason)
        }

        val launchedInfo = launchOutcome as? AdbLaunchResult.Launched
        val reportedBoundPort = launchedInfo?.boundPort
        val launchDiag = launchedInfo?.diagnostic
        val preferredIpcPort = reportedBoundPort ?: ipcPort

        // DirectHelperMain detaches asynchronously via app_process; poll loopback IPC until ready
        var lastAttemptedPort = preferredIpcPort
        var lastConnectRes: DirectConnectResult = DirectConnectResult.Failed("Timed out waiting for Direct Helper loopback IPC.")
        for (attempt in 1..32) {
            if (directEngine.status.value.isActive) {
                onActivatedChannel(DirectActivationChannel.WIRELESS_ADB)
                val msg = "Direct Mode active via Wireless ADB (UID ${directEngine.status.value.capabilities.helperUid})."
                discovery.updatePhaseState(WirelessPairingPhase.ACTIVE, msg, null)
                if (updateNotification) {
                    notificationManager.showResultNotification(success = true, message = msg)
                }
                return DirectConnectResult.Connected(directEngine.status.value)
            }
            val candidatePort = DirectSessionRegistry.latestSession.value
                ?.takeIf { it.token == token }
                ?.port
                ?: preferredIpcPort
            lastAttemptedPort = candidatePort
            val attemptRes = directEngine.connect(
                port = candidatePort,
                token = token,
                channel = DirectActivationChannel.WIRELESS_ADB
            )
            if (attemptRes is DirectConnectResult.Connected) {
                onActivatedChannel(DirectActivationChannel.WIRELESS_ADB)
                val msg = "Direct Mode active via Wireless ADB (UID ${attemptRes.status.capabilities.helperUid})."
                discovery.updatePhaseState(WirelessPairingPhase.ACTIVE, msg, null)
                if (updateNotification) {
                    notificationManager.showResultNotification(success = true, message = msg)
                }
                return attemptRes
            }
            lastConnectRes = attemptRes
            delay(250L)
        }

        val rawReason = (lastConnectRes as? DirectConnectResult.Failed)?.reason
        val failMsg = formatHelperIpcTimeoutMessage(
            connectHost = activeConnectHost,
            connectPort = activeConnectPort,
            helperIpcPort = lastAttemptedPort,
            rawEngineReason = rawReason,
            launchDiagnostic = launchDiag
        )
        discovery.updatePhaseState(WirelessPairingPhase.FAILED, failMsg, failMsg)
        if (updateNotification) {
            notificationManager.showResultNotification(success = false, message = failMsg)
        }
        return DirectConnectResult.Failed(failMsg)
    }

    private suspend fun resolvePairingEndpoint(manualEndpoint: String?): Pair<String, Int>? {
        WirelessAdbDiscoveryManager.parseHostPort(manualEndpoint)?.let { return it }
        for (i in 0 until 20) {
            WirelessAdbDiscoveryManager.parseHostPort(discovery.state.value.pairingEndpoint)?.let { return it }
            if (i < 19) delay(200L)
        }
        return null
    }

    private suspend fun resolveConnectEndpoint(
        manualEndpoint: String?,
        fallbackHost: String?
    ): Pair<String, Int>? {
        WirelessAdbDiscoveryManager.parseHostPort(manualEndpoint)?.let { return it }
        for (i in 0 until 32) {
            WirelessAdbDiscoveryManager.parseHostPort(discovery.state.value.connectEndpoint)?.let { resolved ->
                val host = if (resolved.first.isBlank() && !fallbackHost.isNullOrBlank()) fallbackHost else resolved.first
                return host to resolved.second
            }
            if (i < 31) delay(250L)
        }
        return null
    }

    companion object {
        internal fun formatHelperIpcTimeoutMessage(
            connectHost: String,
            connectPort: Int,
            helperIpcPort: Int,
            rawEngineReason: String?,
            launchDiagnostic: String? = null
        ): String {
            val parts = buildList {
                if (!launchDiagnostic.isNullOrBlank()) {
                    add("helper: $launchDiagnostic")
                }
                val cleanEngine = rawEngineReason?.trim().orEmpty()
                if (cleanEngine.isNotEmpty() && cleanEngine != "Direct Helper did not respond on 127.0.0.1:$helperIpcPort.") {
                    add("ipc: $cleanEngine")
                }
            }
            val detailSuffix = if (parts.isNotEmpty()) " [${parts.joinToString("; ")}]" else ""
            return "Wireless Debugging connected ($connectHost:$connectPort), but MacroX's internal Direct Helper " +
                "did not respond on local loopback 127.0.0.1:$helperIpcPort$detailSuffix. " +
                "Note: port $helperIpcPort is MacroX's internal helper IPC port (not Android's Wireless Debugging port). " +
                "Keep Wireless Debugging enabled and tap Reconnect Direct Helper to retry."
        }
    }
}
