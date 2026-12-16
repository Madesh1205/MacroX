package com.example.direct.activation

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import com.example.GameMacroApplication

/**
 * Lightweight receiver for inline 6-digit pairing code submissions (`RemoteInput`) and dismissal
 * actions from [WirelessPairingNotificationManager].
 *
 * Security & Lifecycle (HIGH-03): Never calls `goAsync()` or performs blocking network/TLS/ADB
 * work inside `onReceive()`. Immediately delegates long-running pairing to
 * [WirelessPairingService] and returns to the system within milliseconds.
 */
class WirelessPairingActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return

        when (action) {
            ACTION_SUBMIT_PAIRING_CODE -> {
                val results = RemoteInput.getResultsFromIntent(intent)
                val code = results?.getCharSequence(WirelessPairingNotificationManager.KEY_PAIRING_CODE)
                    ?.toString()
                    ?.trim()
                    .orEmpty()

                WirelessPairingService.enqueuePairing(context, code)
            }

            ACTION_DISMISS_PAIRING -> {
                WirelessPairingService.cancelPairing(context)
                val app = context.applicationContext as? GameMacroApplication
                if (app != null && app.isContainerInitialized) {
                    app.container.directCoordinator.dismissWirelessPairingNotification()
                } else {
                    WirelessPairingNotificationManager(context).dismiss()
                }
            }
        }
    }

    companion object {
        const val ACTION_SUBMIT_PAIRING_CODE = "com.aistudio.gamemacro.kqvnpx.ACTION_SUBMIT_WIRELESS_PAIRING_CODE"
        const val ACTION_DISMISS_PAIRING = "com.aistudio.gamemacro.kqvnpx.ACTION_DISMISS_WIRELESS_PAIRING"
    }
}
