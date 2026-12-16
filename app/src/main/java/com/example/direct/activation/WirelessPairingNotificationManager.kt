package com.example.direct.activation

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R

/**
 * Shows an interactive inline-reply notification (`RemoteInput`) so users can type the
 * 6-digit Android Wireless Debugging pairing code directly from the notification shade
 * without leaving Developer Options (which would dismiss the popup and rotate the code).
 */
class WirelessPairingNotificationManager(private val context: Context) {

    private val appContext = context.applicationContext

    fun canPostNotifications(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun showAwaitingCodeNotification(pairingEndpoint: String?): Boolean {
        if (!canPostNotifications()) return false
        ensureChannel()

        val subtitle = if (!pairingEndpoint.isNullOrBlank()) {
            "Pairing service ready ($pairingEndpoint). Tap Enter Code below while viewing Developer Options."
        } else {
            "Open Developer Options > Wireless debugging > Pair with pairing code, then tap Enter Code below."
        }

        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_macrox_logo_small)
            .setContentTitle("MacroX Wireless Pairing")
            .setContentText(subtitle)
            .setStyle(NotificationCompat.BigTextStyle().bigText(subtitle))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(buildOpenActivationIntent())
            .addAction(buildInlineCodeReplyAction())
            .addAction(
                R.drawable.ic_macrox_logo_small,
                "Dismiss",
                buildDismissIntent()
            )
            .build()

        return postNotification(notification)
    }

    fun buildProgressNotification(message: String): Notification {
        ensureChannel()
        return NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_macrox_logo_small)
            .setContentTitle("MacroX Wireless Pairing")
            .setContentText(message)
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(buildOpenActivationIntent())
            .addAction(
                R.drawable.ic_macrox_logo_small,
                "Cancel",
                buildDismissIntent()
            )
            .build()
    }

    fun showProgressNotification(message: String) {
        if (!canPostNotifications()) return
        postNotification(buildProgressNotification(message))
    }

    fun showResultNotification(
        success: Boolean,
        message: String,
        allowInlineCodeRetry: Boolean = false,
        pairingEndpoint: String? = null
    ) {
        if (!canPostNotifications()) return
        ensureChannel()

        val builder = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_macrox_logo_small)
            .setContentTitle(if (success) "Direct Mode Active (Wireless ADB)" else "Wireless Pairing Issue")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(buildOpenActivationIntent())

        if (!success && allowInlineCodeRetry) {
            builder.addAction(buildInlineCodeReplyAction(
                label = if (pairingEndpoint != null) "Retry 6-digit Code" else "Enter 6-digit Code"
            ))
        }

        postNotification(builder.build())
    }

    private fun postNotification(notification: Notification): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return try {
            NotificationManagerCompat.from(appContext).notify(NOTIFICATION_ID, notification)
            true
        } catch (_: SecurityException) {
            false
        } catch (_: Throwable) {
            false
        }
    }

    fun dismiss() {
        runCatching {
            NotificationManagerCompat.from(appContext).cancel(NOTIFICATION_ID)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "MacroX Wireless Pairing",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Enter the 6-digit Wireless Debugging pairing code without leaving Android Settings."
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun buildInlineCodeReplyAction(label: String = "Enter 6-digit Code"): NotificationCompat.Action {
        val remoteInput = RemoteInput.Builder(KEY_PAIRING_CODE)
            .setLabel("6-digit Wireless Debugging code")
            .build()

        val replyIntent = Intent(appContext, WirelessPairingActionReceiver::class.java).apply {
            action = WirelessPairingActionReceiver.ACTION_SUBMIT_PAIRING_CODE
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        val replyPendingIntent = PendingIntent.getBroadcast(
            appContext,
            REQ_CODE_SUBMIT,
            replyIntent,
            flags
        )
        return NotificationCompat.Action.Builder(
            R.drawable.ic_macrox_logo_small,
            label,
            replyPendingIntent
        )
            .addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(false)
            .build()
    }

    private fun buildDismissIntent(): PendingIntent {
        val intent = Intent(appContext, WirelessPairingActionReceiver::class.java).apply {
            action = WirelessPairingActionReceiver.ACTION_DISMISS_PAIRING
        }
        return PendingIntent.getBroadcast(
            appContext,
            REQ_CODE_DISMISS,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildOpenActivationIntent(): PendingIntent {
        val intent = Intent(appContext, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_ACTIVATION_CENTER, true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            appContext,
            REQ_CODE_OPEN_APP,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        const val CHANNEL_ID = "macrox_wireless_pairing"
        const val NOTIFICATION_ID = 47822
        const val KEY_PAIRING_CODE = "key_wireless_pairing_code"
        private const val REQ_CODE_SUBMIT = 47823
        private const val REQ_CODE_DISMISS = 47824
        private const val REQ_CODE_OPEN_APP = 47825
    }
}
