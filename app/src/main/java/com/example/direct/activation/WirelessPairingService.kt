package com.example.direct.activation

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.GameMacroApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Lifecycle-safe short-lived foreground service that performs Android 11+ Wireless Debugging
 * pairing and Direct Helper activation off the BroadcastReceiver ANR clock (HIGH-03).
 *
 * Uses `foregroundServiceType="shortService"` on Android 14+ (API 34+), enforces a strict
 * bounded timeout (`PAIRING_TIMEOUT_MS`), distinguishes [TimeoutCancellationException] from
 * cooperative [CancellationException], implements `onTimeout()`, resets stale pairing state on
 * timeout/cancellation/failure, and detaches the foreground notification on completion
 * (`STOP_FOREGROUND_DETACH`) so the final success/failure status notification remains visible.
 */
class WirelessPairingService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var activePairingJob: Job? = null

    @Volatile
    private var latestStartId: Int = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val action = intent?.action
        val notificationManager = WirelessPairingNotificationManager(applicationContext)

        if (action == ACTION_CANCEL_PAIRING) {
            activePairingJob?.cancel()
            activePairingJob = null
            resetCoordinatorPairingState(
                phase = WirelessPairingPhase.IDLE,
                note = "Wireless pairing cancelled.",
                error = null
            )
            notificationManager.dismiss()
            detachForegroundAndStop(startId)
            return START_NOT_STICKY
        }

        if (action != ACTION_PAIR_AND_ACTIVATE) {
            promoteToForeground(
                notificationManager.buildProgressNotification("Stopping Wireless Debugging pairing...")
            )
            detachForegroundAndStop(startId)
            return START_NOT_STICKY
        }

        // Always promote immediately when started via startForegroundService() so Android 12–16
        // never throws ForegroundServiceDidNotStartInTimeException even if initialization exits early.
        promoteToForeground(
            notificationManager.buildProgressNotification("Pairing with Wireless Debugging...")
        )

        val app = application as? GameMacroApplication
        if (app == null || !app.isContainerInitialized) {
            notificationManager.dismiss()
            detachForegroundAndStop(startId)
            return START_NOT_STICKY
        }

        val pairingCode = intent.getStringExtra(EXTRA_PAIRING_CODE).orEmpty().trim()
        val timeoutMs = pairingTimeoutOverrideMs ?: PAIRING_TIMEOUT_MS

        activePairingJob?.cancel()
        activePairingJob = serviceScope.launch {
            try {
                executeBoundedPairing(
                    app = app,
                    pairingCode = pairingCode,
                    timeoutMs = timeoutMs,
                    notificationManager = notificationManager,
                    isCurrentAttempt = { latestStartId == startId }
                )
            } finally {
                if (latestStartId == startId) {
                    activePairingJob = null
                    detachForegroundAndStop(startId)
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        activePairingJob?.cancel()
        activePairingJob = null
        val timeoutMessage =
            "Wireless pairing timed out before finishing. Keep Wireless Debugging open and retry."
        resetCoordinatorPairingState(
            phase = WirelessPairingPhase.FAILED,
            note = timeoutMessage,
            error = timeoutMessage
        )
        runCatching {
            WirelessPairingNotificationManager(applicationContext).showResultNotification(
                success = false,
                message = timeoutMessage,
                allowInlineCodeRetry = true,
                pairingEndpoint = currentPairingEndpoint()
            )
        }
        detachForegroundAndStop(startId)
    }

    override fun onDestroy() {
        activePairingJob?.cancel()
        activePairingJob = null
        resetCoordinatorPairingState(
            phase = WirelessPairingPhase.IDLE,
            note = "Wireless pairing stopped.",
            error = null
        )
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun currentPairingEndpoint(): String? {
        val app = application as? GameMacroApplication ?: return null
        if (!app.isContainerInitialized) return null
        return app.container.directCoordinator.wirelessDiscoveryState.value.pairingEndpoint
    }

    private fun resetCoordinatorPairingState(
        phase: WirelessPairingPhase,
        note: String,
        error: String?
    ) {
        val app = application as? GameMacroApplication ?: return
        if (!app.isContainerInitialized) return
        runCatching {
            app.container.directCoordinator.wirelessActivation.resetStalePairingState(
                phase = phase,
                note = note,
                error = error
            )
        }
    }

    private fun promoteToForeground(notification: android.app.Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(
                this,
                WirelessPairingNotificationManager.NOTIFICATION_ID,
                notification,
                fgsType
            )
        }
    }

    private fun detachForegroundAndStop(startId: Int) {
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
        }
        stopSelf(startId)
    }

    companion object {
        const val ACTION_PAIR_AND_ACTIVATE = "com.aistudio.gamemacro.kqvnpx.ACTION_SERVICE_PAIR_AND_ACTIVATE"
        const val ACTION_CANCEL_PAIRING = "com.aistudio.gamemacro.kqvnpx.ACTION_SERVICE_CANCEL_PAIRING"
        const val EXTRA_PAIRING_CODE = "extra_wireless_pairing_code"

        /** Well below Android 14+ shortService 3-minute system ceiling. */
        const val PAIRING_TIMEOUT_MS = 90_000L

        /** Test-only hooks allowing deterministic timeout/cancellation verification without 90s sleeps. */
        @Volatile
        internal var pairingTimeoutOverrideMs: Long? = null

        @Volatile
        internal var pairingActionOverride: (suspend (String) -> Unit)? = null

        internal suspend fun executeBoundedPairing(
            app: GameMacroApplication,
            pairingCode: String,
            timeoutMs: Long,
            notificationManager: WirelessPairingNotificationManager,
            isCurrentAttempt: () -> Boolean = { true }
        ) {
            val coordinator = app.container.directCoordinator
            try {
                withTimeout(timeoutMs) {
                    val override = pairingActionOverride
                    if (override != null) {
                        override(pairingCode)
                    } else {
                        coordinator.pairWirelessAndActivate(
                            pairingCode = pairingCode,
                            updateNotification = true
                        )
                    }
                }
            } catch (_: TimeoutCancellationException) {
                val timeoutMsg =
                    "Wireless pairing timed out after ${timeoutMs / 1000L}s. Keep Wireless Debugging open and retry."
                coordinator.wirelessActivation.resetStalePairingState(
                    phase = WirelessPairingPhase.FAILED,
                    note = timeoutMsg,
                    error = timeoutMsg
                )
                notificationManager.showResultNotification(
                    success = false,
                    message = timeoutMsg,
                    allowInlineCodeRetry = true,
                    pairingEndpoint = coordinator.wirelessDiscoveryState.value.pairingEndpoint
                )
            } catch (ce: CancellationException) {
                // Guarantee stale busy state is cleared unless a newer pairing attempt superseded us,
                // and NEVER swallow coroutine cancellation.
                if (isCurrentAttempt()) {
                    coordinator.wirelessActivation.resetStalePairingState(
                        phase = WirelessPairingPhase.IDLE,
                        note = "Wireless pairing cancelled.",
                        error = null
                    )
                    notificationManager.dismiss()
                }
                throw ce
            } catch (t: Throwable) {
                val errMsg = "Wireless pairing failed: ${t.message ?: t.javaClass.simpleName}"
                coordinator.wirelessActivation.resetStalePairingState(
                    phase = WirelessPairingPhase.FAILED,
                    note = errMsg,
                    error = errMsg
                )
                notificationManager.showResultNotification(
                    success = false,
                    message = errMsg,
                    allowInlineCodeRetry = true,
                    pairingEndpoint = coordinator.wirelessDiscoveryState.value.pairingEndpoint
                )
            }
        }

        /**
         * Starts [WirelessPairingService] to perform pairing safely outside BroadcastReceiver
         * `goAsync()`. If Android background start restrictions reject foreground service launch,
         * falls back to the process-scoped [AppContainer.applicationScope] with the same bounded
         * timeout, state cleanup, and cancellation semantics.
         */
        fun enqueuePairing(context: Context, pairingCode: String) {
            val appContext = context.applicationContext
            val serviceIntent = Intent(appContext, WirelessPairingService::class.java).apply {
                action = ACTION_PAIR_AND_ACTIVATE
                putExtra(EXTRA_PAIRING_CODE, pairingCode)
            }
            val started = runCatching {
                ContextCompat.startForegroundService(appContext, serviceIntent)
                true
            }.getOrDefault(false)

            if (!started) {
                val app = appContext as? GameMacroApplication ?: return
                if (!app.isContainerInitialized) return
                val notificationManager = WirelessPairingNotificationManager(appContext)
                val timeoutMs = pairingTimeoutOverrideMs ?: PAIRING_TIMEOUT_MS
                app.container.applicationScope.launch {
                    executeBoundedPairing(
                        app = app,
                        pairingCode = pairingCode,
                        timeoutMs = timeoutMs,
                        notificationManager = notificationManager
                    )
                }
            }
        }

        fun cancelPairing(context: Context) {
            val appContext = context.applicationContext
            val cancelIntent = Intent(appContext, WirelessPairingService::class.java).apply {
                action = ACTION_CANCEL_PAIRING
            }
            val app = appContext as? GameMacroApplication
            if (app != null && app.isContainerInitialized) {
                runCatching {
                    app.container.directCoordinator.wirelessActivation.resetStalePairingState(
                        phase = WirelessPairingPhase.IDLE,
                        note = "Wireless pairing cancelled.",
                        error = null
                    )
                }
            }
            runCatching { appContext.stopService(cancelIntent) }
        }
    }
}

