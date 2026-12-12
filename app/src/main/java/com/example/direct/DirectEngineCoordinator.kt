package com.example.direct

import android.content.Context
import com.example.BuildConfig
import com.example.direct.activation.ShizukuActivationManager
import com.example.direct.activation.ShizukuStatusSnapshot
import com.example.direct.activation.WirelessAdbDiscoveryManager
import com.example.direct.activation.WirelessAdbDiscoveryState
import com.example.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Coordinates all three Direct Mode activation channels (Shizuku, Wireless ADB, USB ADB),
 * automatically connects when `DirectHelperMain` registers over kernel-UID Binder,
 * and keeps Direct Mode status synchronized across ViewModels and FloatingOverlayService.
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
        shizukuManager.close()
        directEngine.close()
    }
}
