package com.example.direct.activation

import android.content.Context
import android.content.Intent
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

enum class WirelessPairingPhase(val label: String) {
    IDLE("Ready"),
    DISCOVERING("Scanning Wi-Fi"),
    PAIRING("Pairing with Code"),
    CONNECTING_ADB("Connecting ADB TLS"),
    LAUNCHING_HELPER("Starting Direct Helper"),
    ACTIVE("Direct Helper Active"),
    FAILED("Failed")
}

data class WirelessAdbDiscoveryState(
    val isSupportedOnDevice: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
    val isScanning: Boolean = false,
    val pairingEndpoint: String? = null,
    val connectEndpoint: String? = null,
    val isPairedKeyReady: Boolean = false,
    val phase: WirelessPairingPhase = WirelessPairingPhase.IDLE,
    val lastError: String? = null,
    val statusNote: String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        "Enable Wireless Debugging in Developer Options to auto-discover or pair by 6-digit code."
    } else {
        "Android 10 (API 29) does not support Wireless Debugging pairing. Use Shizuku or USB ADB."
    }
) {
    val isBusy: Boolean
        get() = phase == WirelessPairingPhase.PAIRING ||
            phase == WirelessPairingPhase.CONNECTING_ADB ||
            phase == WirelessPairingPhase.LAUNCHING_HELPER
}

/**
 * Discovers local Android 11+ Wireless Debugging mDNS endpoints (`_adb-tls-pairing._tcp.` and
 * `_adb-tls-connect._tcp.`) via Android's built-in [NsdManager].
 *
 * Prioritizes local-device IPv4 addresses when resolving so pairing/connecting targets
 * the local phone reliably even when multiple Android devices share the same Wi-Fi network.
 */
class WirelessAdbDiscoveryManager(private val context: Context) {

    private val _state = MutableStateFlow(WirelessAdbDiscoveryState())
    val state: StateFlow<WirelessAdbDiscoveryState> = _state.asStateFlow()

    private val nsdManager: NsdManager? by lazy {
        runCatching { context.getSystemService(Context.NSD_SERVICE) as? NsdManager }.getOrNull()
    }

    private val resolveExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "macrox-nsd-resolve").apply { isDaemon = true }
    }
    private val legacyQueueLock = Any()
    private val legacyResolveQueue = ArrayDeque<PendingLegacyResolve>()
    private var legacyResolveActive: Boolean = false
    private var legacyResolveGeneration: Long = 0L
    private var legacyWatchdogFuture: ScheduledFuture<*>? = null
    private val activeInfoCallbacks = CopyOnWriteArrayList<NsdManager.ServiceInfoCallback>()

    @Volatile
    var onPairingEndpointDiscovered: ((String) -> Unit)? = null

    @Volatile
    private var activePairingServiceName: String? = null

    @Volatile
    private var activeConnectServiceName: String? = null

    private var pairingListener: NsdManager.DiscoveryListener? = null
    private var connectListener: NsdManager.DiscoveryListener? = null

    private data class PendingLegacyResolve(
        val manager: NsdManager,
        val serviceInfo: NsdServiceInfo,
        val isPairing: Boolean
    )

    fun setPairedKeyReady(ready: Boolean) {
        _state.update { it.copy(isPairedKeyReady = ready) }
    }

    fun updatePhaseState(
        phase: WirelessPairingPhase,
        note: String,
        error: String? = null
    ) {
        _state.update {
            it.copy(
                phase = phase,
                statusNote = note,
                lastError = error
            )
        }
    }

    fun startDiscovery() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            _state.update {
                it.copy(
                    isSupportedOnDevice = false,
                    isScanning = false,
                    phase = WirelessPairingPhase.IDLE,
                    statusNote = "Android 10 (API 29) does not support Wireless Debugging. Use Shizuku or USB ADB."
                )
            }
            return
        }
        val manager = nsdManager ?: return
        stopDiscovery()
        activePairingServiceName = null
        activeConnectServiceName = null

        _state.update {
            it.copy(
                isScanning = true,
                pairingEndpoint = null,
                connectEndpoint = null,
                phase = if (it.isBusy) it.phase else WirelessPairingPhase.DISCOVERING,
                lastError = null,
                statusNote = "Scanning Wi-Fi for Android Wireless Debugging pairing & connect endpoints..."
            )
        }

        val pListener = buildDiscoveryListener(isPairing = true)
        val cListener = buildDiscoveryListener(isPairing = false)
        pairingListener = pListener
        connectListener = cListener

        runCatching {
            manager.discoverServices(SERVICE_TYPE_PAIRING, NsdManager.PROTOCOL_DNS_SD, pListener)
        }
        runCatching {
            manager.discoverServices(SERVICE_TYPE_CONNECT, NsdManager.PROTOCOL_DNS_SD, cListener)
        }
    }

    fun ensureDiscoveryRunning() {
        val current = _state.value
        if (current.isScanning && pairingListener != null && connectListener != null) {
            return
        }
        startDiscovery()
    }

    fun stopDiscovery() {
        val manager = nsdManager
        pairingListener?.let { listener ->
            runCatching { manager?.stopServiceDiscovery(listener) }
        }
        connectListener?.let { listener ->
            runCatching { manager?.stopServiceDiscovery(listener) }
        }
        pairingListener = null
        connectListener = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && manager != null) {
            for (cb in activeInfoCallbacks) {
                runCatching { manager.unregisterServiceInfoCallback(cb) }
            }
            activeInfoCallbacks.clear()
        }
        synchronized(legacyQueueLock) {
            legacyResolveQueue.clear()
            legacyResolveActive = false
            legacyResolveGeneration++
            legacyWatchdogFuture?.cancel(false)
            legacyWatchdogFuture = null
        }
        _state.update {
            it.copy(
                isScanning = false,
                phase = if (it.phase == WirelessPairingPhase.DISCOVERING) WirelessPairingPhase.IDLE else it.phase
            )
        }
    }

    fun openDeveloperOptions(): Boolean {
        val devIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(devIntent)
            true
        }.getOrElse {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                true
            }.getOrDefault(false)
        }
    }

    private fun buildDiscoveryListener(isPairing: Boolean): NsdManager.DiscoveryListener {
        return object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String?) = Unit
            override fun onDiscoveryStopped(serviceType: String?) = Unit
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                _state.update {
                    it.copy(
                        isScanning = false,
                        statusNote = "Local mDNS scan could not start (code $errorCode). Ensure Wi-Fi is connected or enter IP:port manually."
                    )
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val manager = nsdManager ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val cb = object : NsdManager.ServiceInfoCallback {
                        @Volatile
                        var lastResolvedEndpoint: String? = null

                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit
                        override fun onServiceUpdated(resolved: NsdServiceInfo) {
                            val chosen = selectBestAddress(resolved.hostAddresses) ?: return
                            val port = resolved.port
                            if (port > 0) {
                                val ep = formatEndpoint(chosen, port)
                                lastResolvedEndpoint = ep
                                recordEndpoint(isPairing, ep, resolved.serviceName)
                            }
                        }

                        override fun onServiceLost() {
                            clearEndpoint(isPairing, serviceInfo.serviceName, lastResolvedEndpoint)
                        }

                        override fun onServiceInfoCallbackUnregistered() = Unit
                    }
                    activeInfoCallbacks.add(cb)
                    runCatching {
                        manager.registerServiceInfoCallback(serviceInfo, resolveExecutor, cb)
                    }
                } else {
                    enqueueLegacyResolve(manager, serviceInfo, isPairing)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                clearEndpoint(isPairing, serviceInfo.serviceName)
            }
        }
    }

    private fun enqueueLegacyResolve(
        manager: NsdManager,
        serviceInfo: NsdServiceInfo,
        isPairing: Boolean
    ) {
        val shouldStart = synchronized(legacyQueueLock) {
            if (legacyResolveQueue.size >= MAX_LEGACY_QUEUE) {
                legacyResolveQueue.removeFirst()
            }
            legacyResolveQueue.addLast(PendingLegacyResolve(manager, serviceInfo, isPairing))
            if (!legacyResolveActive) {
                legacyResolveActive = true
                true
            } else {
                false
            }
        }
        if (shouldStart) {
            drainNextLegacyResolve()
        }
    }

    @Suppress("DEPRECATION")
    private fun drainNextLegacyResolve() {
        var gen = 0L
        val next: PendingLegacyResolve = synchronized(legacyQueueLock) {
            val polled = legacyResolveQueue.pollFirst()
            if (polled == null) {
                legacyResolveActive = false
                legacyWatchdogFuture?.cancel(false)
                legacyWatchdogFuture = null
                return
            }
            gen = ++legacyResolveGeneration
            legacyWatchdogFuture?.cancel(false)
            legacyWatchdogFuture = resolveExecutor.schedule({
                onLegacyResolveFinished(gen)
            }, LEGACY_RESOLVE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            polled
        }

        resolveExecutor.execute {
            val outcome = runCatching {
                next.manager.resolveService(
                    next.serviceInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {
                            onLegacyResolveFinished(gen)
                        }

                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            val addr = resolved.host
                            val port = resolved.port
                            if (addr != null && port > 0) {
                                recordEndpoint(next.isPairing, formatEndpoint(addr, port), resolved.serviceName)
                            }
                            onLegacyResolveFinished(gen)
                        }
                    }
                )
            }
            if (outcome.isFailure) {
                onLegacyResolveFinished(gen)
            }
        }
    }

    private fun onLegacyResolveFinished(generation: Long) {
        val advance = synchronized(legacyQueueLock) {
            if (generation != legacyResolveGeneration) {
                false
            } else {
                legacyWatchdogFuture?.cancel(false)
                legacyWatchdogFuture = null
                true
            }
        }
        if (advance) {
            drainNextLegacyResolve()
        }
    }

    private fun recordEndpoint(isPairing: Boolean, endpoint: String, serviceName: String? = null) {
        val localIps = getLocalDeviceAddresses()
        val parsedHost = parseHostPort(endpoint)?.first
        val isLocal = parsedHost != null && (parsedHost in localIps || parsedHost == "127.0.0.1")

        var notifiedPairingEndpoint: String? = null
        _state.update { current ->
            val existing = if (isPairing) current.pairingEndpoint else current.connectEndpoint
            val existingHost = existing?.let { parseHostPort(it)?.first }
            val existingIsLocal = existingHost != null && existingHost in localIps
            // Never let another device on the LAN overwrite a confirmed local endpoint
            if (existing != null && existingIsLocal && !isLocal) {
                return@update current
            }

            if (isPairing) {
                if (!serviceName.isNullOrBlank()) activePairingServiceName = serviceName
                if (endpoint != current.pairingEndpoint) {
                    notifiedPairingEndpoint = endpoint
                }
                current.copy(
                    pairingEndpoint = endpoint,
                    statusNote = if (current.isBusy) {
                        current.statusNote
                    } else {
                        "Pairing popup detected at $endpoint. Enter the 6-digit pairing code to activate."
                    }
                )
            } else {
                if (!serviceName.isNullOrBlank()) activeConnectServiceName = serviceName
                current.copy(
                    connectEndpoint = endpoint,
                    statusNote = if (current.isBusy) {
                        current.statusNote
                    } else if (current.isPairedKeyReady) {
                        "Wireless Debugging ready at $endpoint. Tap Reconnect Direct Helper or pair a new code."
                    } else {
                        "Connect endpoint detected ($endpoint). Pair once with a 6-digit code to activate."
                    }
                )
            }
        }
        notifiedPairingEndpoint?.let { ep ->
            runCatching { onPairingEndpointDiscovered?.invoke(ep) }
        }
    }

    private fun clearEndpoint(
        isPairing: Boolean,
        lostServiceName: String? = null,
        lostEndpoint: String? = null
    ) {
        _state.update { current ->
            if (isPairing) {
                if (lostEndpoint != null && current.pairingEndpoint != null && current.pairingEndpoint != lostEndpoint) {
                    return@update current
                }
                val activeName = activePairingServiceName
                if (activeName != null && lostServiceName != null && activeName != lostServiceName) {
                    return@update current
                }
                activePairingServiceName = null
                current.copy(pairingEndpoint = null)
            } else {
                if (lostEndpoint != null && current.connectEndpoint != null && current.connectEndpoint != lostEndpoint) {
                    return@update current
                }
                val activeName = activeConnectServiceName
                if (activeName != null && lostServiceName != null && activeName != lostServiceName) {
                    return@update current
                }
                activeConnectServiceName = null
                current.copy(connectEndpoint = null)
            }
        }
    }

    companion object {
        const val SERVICE_TYPE_PAIRING = "_adb-tls-pairing._tcp."
        const val SERVICE_TYPE_CONNECT = "_adb-tls-connect._tcp."
        private const val MAX_LEGACY_QUEUE = 12
        private const val LEGACY_RESOLVE_TIMEOUT_MS = 2_500L

        internal fun selectBestAddress(addresses: List<InetAddress>): InetAddress? {
            if (addresses.isEmpty()) return null
            val localIps = getLocalDeviceAddresses()
            return addresses.firstOrNull { it is Inet4Address && it.hostAddress in localIps }
                ?: addresses.firstOrNull { it is Inet4Address }
                ?: addresses.firstOrNull { !it.isLinkLocalAddress }
                ?: addresses.firstOrNull()
        }

        internal fun formatEndpoint(address: InetAddress, port: Int): String {
            val rawHost = address.hostAddress?.substringBefore('%') ?: return "127.0.0.1:$port"
            return if (rawHost.contains(':') && !rawHost.startsWith('[')) {
                "[$rawHost]:$port"
            } else {
                "$rawHost:$port"
            }
        }

        fun parseHostPort(endpoint: String?): Pair<String, Int>? {
            val trimmed = endpoint?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (trimmed.startsWith('[')) {
                val closeIdx = trimmed.indexOf(']')
                if (closeIdx <= 1) return null
                val host = trimmed.substring(1, closeIdx)
                val colonIdx = trimmed.indexOf(':', startIndex = closeIdx + 1)
                if (colonIdx != closeIdx + 1) return null
                val port = trimmed.substring(colonIdx + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                return host to port
            }
            val colonIdx = trimmed.lastIndexOf(':')
            if (colonIdx <= 0 || colonIdx >= trimmed.length - 1) return null
            val host = trimmed.substring(0, colonIdx).trim()
            val port = trimmed.substring(colonIdx + 1).trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            if (host.isEmpty()) return null
            return host to port
        }

        fun getLocalDeviceAddresses(): Set<String> {
            return runCatching {
                val out = HashSet<String>()
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptySet()
                while (interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    val addrs = nif.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        addr.hostAddress?.substringBefore('%')?.let { out.add(it) }
                    }
                }
                out
            }.getOrDefault(emptySet())
        }
    }
}
