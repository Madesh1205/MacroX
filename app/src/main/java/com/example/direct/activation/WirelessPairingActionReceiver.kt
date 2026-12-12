package com.example.direct.activation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import com.example.GameMacroApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Handles inline 6-digit pairing code submissions (`RemoteInput`) and dismissal actions from
 * [WirelessPairingNotificationManager] while the user remains inside Android's Developer Options.
 */
class WirelessPairingActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = context.applicationContext as? GameMacroApplication ?: return
        if (!app.isContainerInitialized) return
        val coordinator = app.container.directCoordinator

        when (action) {
            ACTION_SUBMIT_PAIRING_CODE -> {
                val results = RemoteInput.getResultsFromIntent(intent)
                val code = results?.getCharSequence(WirelessPairingNotificationManager.KEY_PAIRING_CODE)
                    ?.toString()
                    ?.trim()
                    .orEmpty()

                val pendingResult = goAsync()
                CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                    try {
                        coordinator.pairWirelessAndActivate(
                            pairingCode = code,
                            updateNotification = true
                        )
                    } finally {
                        pendingResult.finish()
                    }
                }
            }

            ACTION_DISMISS_PAIRING -> {
                coordinator.dismissWirelessPairingNotification()
            }
        }
    }

    companion object {
        const val ACTION_SUBMIT_PAIRING_CODE = "com.aistudio.gamemacro.kqvnpx.ACTION_SUBMIT_WIRELESS_PAIRING_CODE"
        const val ACTION_DISMISS_PAIRING = "com.aistudio.gamemacro.kqvnpx.ACTION_DISMISS_WIRELESS_PAIRING"
    }
}
