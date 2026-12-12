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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class WirelessAdbDiscoveryState(
    val isSupportedOnDevice: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
    val isScanning: Boolean = false,
    val pairingEndpoint: String? = null,
    val connectEndpoint: String? = null,
    val statusNote: String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        "Enable Wireless Debugging in Developer Options to auto-discover local ADB endpoints."
    } else {
        "Android 10 (API 29) does not support Wireless Debugging pairing. Use Shizuku or USB ADB."
    }
)

/**
 * Discovers local Android 11+ Wireless Debugging mDNS endpoints (`_adb-tls-pairing._tcp.` and
 * `_adb-tls-connect._tcp.`) via Android's built-in [NsdManager].
 *
 * Uses `registerServiceInfoCallback` on Android 14+ (API 34+) and serializes legacy
 * `resolveService` calls on Android 11–13 to avoid `FAILURE_ALREADY_ACTIVE` races (L3).
 *
 * Important technical transparency:
 * Discovering an mDNS port does NOT authenticate an ADB shell by itself. Actual Wireless ADB
 * activation requires Android's TLS 1.3 + SPAKE2 pairing (`adb pair`) and `adb connect`,
 * supported via MacroX's Windows `MacroX-Direct-Wireless-Activate.bat` toolkit (or Shizuku).
 */
class WirelessAdbDiscoveryManager(private val context: Context) {

    private val _state = MutableStateFlow(WirelessAdbDiscoveryState())
    val state: StateFlow<WirelessAdbDiscoveryState> = _state.asStateFlow()

    private val nsdManager: NsdManager? by lazy {
        runCatching { context.getSystemService(Context.NSD_SERVICE) as? NsdManager }.getOrNull()
    }

    private val resolveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "macrox-nsd-resolve").apply { isDaemon = true }
    }
    private val legacyResolveInFlight = AtomicBoolean(false)
    private val activeInfoCallbacks = CopyOnWriteArrayList<NsdManager.ServiceInfoCallback>()

    private var pairingListener: NsdManager.DiscoveryListener? = null
    private var connectListener: NsdManager.DiscoveryListener? = null

    fun startDiscovery() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            _state.update {
                it.copy(
                    isSupportedOnDevice = false,
                    isScanning = false,
                    statusNote = "Android 10 (API 29) does not support Wireless Debugging. Use Shizuku or USB ADB."
                )
            }
            return
        }
        val manager = nsdManager ?: return
        stopDiscovery()

        _state.update {
            it.copy(
                isScanning = true,
                statusNote = "Scanning local Wi-Fi for Android Wireless Debugging services..."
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
        legacyResolveInFlight.set(false)
        _state.update { it.copy(isScanning = false) }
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
                        statusNote = "Local mDNS scan could not start (code $errorCode). Ensure Wi-Fi is connected."
                    )
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val manager = nsdManager ?: return
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val cb = object : NsdManager.ServiceInfoCallback {
                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit
                        override fun onServiceUpdated(resolved: NsdServiceInfo) {
                            val host = resolved.hostAddresses.firstOrNull()?.hostAddress ?: return
                            val port = resolved.port
                            if (port > 0) recordEndpoint(isPairing, "$host:$port")
                        }

                        override fun onServiceLost() {
                            clearEndpoint(isPairing)
                        }

                        override fun onServiceInfoCallbackUnregistered() = Unit
                    }
                    activeInfoCallbacks.add(cb)
                    runCatching {
                        manager.registerServiceInfoCallback(serviceInfo, resolveExecutor, cb)
                    }
                } else {
                    resolveLegacySerialized(manager, serviceInfo, isPairing)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                clearEndpoint(isPairing)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveLegacySerialized(
        manager: NsdManager,
        serviceInfo: NsdServiceInfo,
        isPairing: Boolean
    ) {
        if (!legacyResolveInFlight.compareAndSet(false, true)) return
        resolveExecutor.execute {
            runCatching {
                manager.resolveService(
                    serviceInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {
                            legacyResolveInFlight.set(false)
                        }

                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            legacyResolveInFlight.set(false)
                            val host = resolved.host?.hostAddress ?: return
                            val port = resolved.port
                            if (port > 0) recordEndpoint(isPairing, "$host:$port")
                        }
                    }
                )
            }.onFailure {
                legacyResolveInFlight.set(false)
            }
        }
    }

    private fun recordEndpoint(isPairing: Boolean, endpoint: String) {
        _state.update { current ->
            if (isPairing) {
                current.copy(
                    pairingEndpoint = endpoint,
                    statusNote = "Detected Wireless Debugging pairing endpoint ($endpoint). Pair using official adb pair."
                )
            } else {
                current.copy(
                    connectEndpoint = endpoint,
                    statusNote = "Detected Wireless Debugging connect endpoint ($endpoint). Run MacroX-Direct-Wireless-Activate.bat to activate."
                )
            }
        }
    }

    private fun clearEndpoint(isPairing: Boolean) {
        _state.update { current ->
            if (isPairing) current.copy(pairingEndpoint = null)
            else current.copy(connectEndpoint = null)
        }
    }

    companion object {
        const val SERVICE_TYPE_PAIRING = "_adb-tls-pairing._tcp."
        const val SERVICE_TYPE_CONNECT = "_adb-tls-connect._tcp."
    }
}
