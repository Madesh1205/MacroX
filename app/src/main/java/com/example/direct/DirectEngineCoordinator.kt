package com.example.direct

import android.content.Context
import com.example.BuildConfig
import com.example.direct.activation.ShizukuActivationManager
import com.example.direct.activation.ShizukuStatusSnapshot
import com.example.direct.activation.WirelessAdbActivationManager
import com.example.direct.activation.WirelessAdbDiscoveryManager
import com.example.direct.activation.WirelessAdbDiscoveryState
import com.example.direct.activation.WirelessPairingNotificationManager
import com.example.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Coordinates all three Direct Mode activation channels (Shizuku, Wireless ADB, USB ADB),
 * automatically connects when `DirectHelperMain` registers over kernel-UID Binder,
 * and manages on-device Android 11+ Wireless Debugging pairing & helper auto-start.
 */
class DirectEngineCoordinator(
    context: Context,
    private val settingsRepository: SettingsRepository,
    val directEngine: DirectEngineClient = DirectEngineClient()
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val shizukuManager = ShizukuActivationManager(appContext, directEngine)
    val wirelessDiscovery = WirelessAdbDiscoveryManager(appContext)
    val wirelessNotificationManager = WirelessPairingNotificationManager(appContext)
    val wirelessActivation = WirelessAdbActivationManager(
        context = appContext,
        discovery = wirelessDiscovery,
        directEngine = directEngine,
        notificationManager = wirelessNotificationManager,
        onActivatedChannel = { channel ->
            runCatching { settingsRepository.updateLastDirectActivationChannel(channel) }
        }
    )

    val engineStatus: StateFlow<DirectEngineStatus> = directEngine.status
    val shizukuStatus: StateFlow<ShizukuStatusSnapshot> = shizukuManager.shizukuStatus
    val wirelessDiscoveryState: StateFlow<WirelessAdbDiscoveryState> = wirelessDiscovery.state

    init {
        if (BuildConfig.DIRECT_MODE_ENABLED) {
            scope.launch {
                DirectSessionRegistry.latestSession.collect { session ->
                    if (session != null) {
                        val res = directEngine.connect(
                            port = session.port,
                            token = session.token,
                            channel = session.channel
                        )
                        if (res is DirectConnectResult.Connected) {
                            runCatching {
                                settingsRepository.updateLastDirectActivationChannel(session.channel)
                            }
                        }
                    }
                }
            }
        }
    }

    suspend fun activateWithShizuku(): DirectConnectResult {
        if (!BuildConfig.DIRECT_MODE_ENABLED) {
            return DirectConnectResult.Failed("Direct Mode is disabled in this build.")
        }
        val result = shizukuManager.activateDirectHelper()
        if (result is DirectConnectResult.Connected) {
            runCatching {
                settingsRepository.updateLastDirectActivationChannel(DirectActivationChannel.SHIZUKU)
            }
        }
        return result
    }

    fun showWirelessPairingNotification(): Boolean {
        if (!BuildConfig.DIRECT_MODE_ENABLED) return false
        return wirelessActivation.showPairingShadeNotification()
    }

    fun dismissWirelessPairingNotification() {
        wirelessActivation.dismissPairingNotification()
    }

    suspend fun pairWirelessAndActivate(
        pairingCode: String,
        manualPairingEndpoint: String? = null,
        manualConnectEndpoint: String? = null,
        updateNotification: Boolean = false
    ): DirectConnectResult {
        if (!BuildConfig.DIRECT_MODE_ENABLED) {
            return DirectConnectResult.Failed("Direct Mode is disabled in this build.")
        }
        return wirelessActivation.pairAndActivate(
            pairingCode = pairingCode,
            manualPairingEndpoint = manualPairingEndpoint,
            manualConnectEndpoint = manualConnectEndpoint,
            updateNotification = updateNotification
        )
    }

    suspend fun reconnectWirelessAndActivate(
        manualConnectEndpoint: String? = null,
        updateNotification: Boolean = false
    ): DirectConnectResult {
        if (!BuildConfig.DIRECT_MODE_ENABLED) {
            return DirectConnectResult.Failed("Direct Mode is disabled in this build.")
        }
        return wirelessActivation.reconnectAndActivate(
            manualConnectEndpoint = manualConnectEndpoint,
            updateNotification = updateNotification
        )
    }

    suspend fun testConnection(): DirectEngineStatus {
        shizukuManager.refreshStatus()
        return directEngine.getStatus()
    }

    suspend fun stopDirectHelper() {
        val wasShizuku = directEngine.status.value.channel == DirectActivationChannel.SHIZUKU
        directEngine.disconnect(shutdownHelper = true)
        if (wasShizuku) {
            shizukuManager.unbindUserService(destroy = true)
        }
    }

    fun close() {
        wirelessDiscovery.stopDiscovery()
        wirelessNotificationManager.dismiss()
        shizukuManager.close()
        directEngine.close()
    }
}
