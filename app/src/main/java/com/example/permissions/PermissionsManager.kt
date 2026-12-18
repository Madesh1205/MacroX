package com.example.permissions

import android.Manifest
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import androidx.core.content.ContextCompat
import com.example.accessibility.AccessibilityServiceBridge
import com.example.accessibility.GameMacroAccessibilityService

data class PermissionStatus(
    val accessibilityEnabledInSettings: Boolean,
    val accessibilityServiceConnected: Boolean,
    val overlayGranted: Boolean,
    val notificationsGranted: Boolean
) {
    val isPlaybackReady: Boolean
        get() = accessibilityEnabledInSettings && accessibilityServiceConnected

    val isFloatingOverlayReady: Boolean
        get() = overlayGranted
}

data class DeviceCompatibilityReport(
    val androidVersionLabel: String,
    val apiLevel: Int,
    val deviceModel: String,
    val supportsGestureDispatch: Boolean,
    val maxSimultaneousStrokes: Int,
    val maxGestureDurationMs: Long,
    val supportsAccessibilityMotionCapture: Boolean,
    val supportsPassiveGlobalCapture: Boolean,
    val recommendedRecordingModeTitle: String,
    val recordingCapabilitySummary: String,
    val recordingLimitationDetails: String
)

object PermissionsManager {

    fun getPermissionStatus(context: Context): PermissionStatus {
        val accessibilityInSettings = isAccessibilityServiceEnabled(context)
        val serviceConnected = AccessibilityServiceBridge.isConnected.value
        val overlayGranted = Settings.canDrawOverlays(context)
        val notificationsGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

        return PermissionStatus(
            accessibilityEnabledInSettings = accessibilityInSettings,
            accessibilityServiceConnected = serviceConnected,
            overlayGranted = overlayGranted,
            notificationsGranted = notificationsGranted
        )
    }

    fun isAccessibilityServiceEnabled(context: Context): Boolean {
        val expectedComponent = ComponentName(context, GameMacroAccessibilityService::class.java)
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        while (splitter.hasNext()) {
            val componentStr = splitter.next()
            val enabledComponent = ComponentName.unflattenFromString(componentStr)
            if (enabledComponent != null && enabledComponent == expectedComponent) {
                return true
            }
        }
        return false
    }

    fun getCompatibilityReport(): DeviceCompatibilityReport {
        val sdk = Build.VERSION.SDK_INT
        val versionLabel = "Android ${Build.VERSION.RELEASE} (API $sdk)"
        val model = com.example.util.MacroFormatters.formatDeviceModel(Build.MANUFACTURER, Build.MODEL)
        val maxStrokes = runCatching { GestureDescription.getMaxStrokeCount() }.getOrDefault(10)
        val maxDuration = runCatching { GestureDescription.getMaxGestureDuration() }.getOrDefault(60_000L)
        val supportsMotionApi = sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

        val summary = if (supportsMotionApi) {
            "Full Playback + Android 14+ Accessibility Motion Capture & Overlay Touch Pad"
        } else {
            "Full Playback + Overlay Touch Pad Capture (Android 10–13 restriction applies)"
        }

        val limitationDetails = if (supportsMotionApi) {
            "Android 14+ exposes AccessibilityService.onMotionEvent() with setMotionEventSources(SOURCE_TOUCHSCREEN) for OS-level multi-touch capture. By Android OS design, active motion capture intercepts touches rather than passively snooping underneath; switch to Pause or Overlay Touch Pad with Passthrough toggle whenever you need to navigate the game."
        } else {
            "Android 10–13 (API 29–33) does not allow non-root apps to passively read touchscreen coordinates from other apps. MacroX uses an interactive translucent Overlay Touch Pad positioned over your game so you can record accurate multi-touch coordinates and timing, then toggle Passthrough to control the game directly. Accessibility gesture playback works fully on this device."
        }

        return DeviceCompatibilityReport(
            androidVersionLabel = versionLabel,
            apiLevel = sdk,
            deviceModel = model,
            supportsGestureDispatch = sdk >= Build.VERSION_CODES.N,
            maxSimultaneousStrokes = maxStrokes,
            maxGestureDurationMs = maxDuration,
            supportsAccessibilityMotionCapture = supportsMotionApi,
            supportsPassiveGlobalCapture = false,
            recommendedRecordingModeTitle = if (supportsMotionApi) {
                "Accessibility Motion Capture (API 34+) or Overlay Pad"
            } else {
                "Overlay Touch Pad Capture (API 29–33)"
            },
            recordingCapabilitySummary = summary,
            recordingLimitationDetails = limitationDetails
        )
    }

    fun openAccessibilitySettings(context: Context) {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openOverlaySettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun openAppNotificationSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }
}
