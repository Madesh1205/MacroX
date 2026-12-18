package com.example.repository

import android.content.Context
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.BuildConfig
import com.example.direct.DirectActivationChannel
import com.example.model.AppSettings
import com.example.model.DockEdge
import com.example.model.RecordingMode
import com.example.model.RepeatMode
import com.example.overlay.OverlayLayoutSafety
import com.example.playback.GestureScheduler
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "game_macro_settings"
)

data class ProcessRecoveryNotice(
    val kind: String,
    val label: String,
    val startedAtMs: Long
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val DEFAULT_SPEED = floatPreferencesKey("default_playback_speed")
        val TURBO_ZERO_GAP = booleanPreferencesKey("turbo_zero_gap_enabled")
        val DEFAULT_REPEAT_MODE = stringPreferencesKey("default_repeat_mode")
        val DEFAULT_REPEAT_COUNT = intPreferencesKey("default_repeat_count")
        val RECORDING_MODE = stringPreferencesKey("preferred_recording_mode")
        val RECORDING_COUNTDOWN = intPreferencesKey("recording_countdown_sec")
        val SHOW_TOUCH_TRAILS = booleanPreferencesKey("show_touch_trails")
        val LIVE_TOUCH_ECHO = booleanPreferencesKey("live_touch_echo_enabled")
        val VOLUME_DOWN_STOP = booleanPreferencesKey("volume_down_emergency_stop")
        val VOLUME_UP_HOLD_REPEAT = booleanPreferencesKey("volume_up_hold_to_repeat")
        val DEFAULT_BTN_COLOR = longPreferencesKey("default_button_color_argb")
        val DEFAULT_BTN_SIZE = intPreferencesKey("default_button_size_dp")
        val DEFAULT_BTN_ALPHA = floatPreferencesKey("default_button_alpha")
        val PANEL_COLLAPSED = booleanPreferencesKey("floating_panel_collapsed")
        val DOCK_AUTO_HIDE_DELAY = intPreferencesKey("dock_auto_hide_delay_sec")
        val AUTO_CREATE_BTN_ON_SAVE = booleanPreferencesKey("auto_create_button_on_quick_save")
        val ACTIVE_DOCK_MACRO_ID = longPreferencesKey("active_dock_macro_id")
        val DOCK_EDGE = stringPreferencesKey("dock_edge")
        val DOCK_POS_X = intPreferencesKey("dock_pos_x")
        val DOCK_POS_Y = intPreferencesKey("dock_pos_y")
        val PREFER_DIRECT_MODE = booleanPreferencesKey("prefer_direct_mode")
        val AUTO_FALLBACK_ON_DISCONNECT = booleanPreferencesKey("auto_fallback_on_disconnect")
        val LAST_DIRECT_CHANNEL = stringPreferencesKey("last_direct_activation_channel")
        val A11Y_DISCLOSURE_VERSION = intPreferencesKey("accessibility_disclosure_version")
        val A11Y_DISCLOSURE_ACCEPTED_AT = longPreferencesKey("accessibility_disclosure_accepted_at_ms")
        val RUNTIME_ACTIVE_KIND = stringPreferencesKey("runtime_active_kind")
        val RUNTIME_ACTIVE_LABEL = stringPreferencesKey("runtime_active_label")
        val RUNTIME_ACTIVE_STARTED_AT = longPreferencesKey("runtime_active_started_at_ms")
    }

    val settingsFlow: Flow<AppSettings> = context.settingsDataStore.data.map { prefs ->
        val rawRecMode = prefs[Keys.RECORDING_MODE]?.let {
            runCatching { RecordingMode.valueOf(it) }.getOrNull()
        }
        // Validate persisted recording mode against platform & feature support
        val safeRecMode = when (rawRecMode) {
            RecordingMode.DIRECT_CAPTURE -> if (BuildConfig.DIRECT_MODE_ENABLED) {
                RecordingMode.DIRECT_CAPTURE
            } else {
                RecordingMode.OVERLAY_CAPTURE
            }
            RecordingMode.ACCESSIBILITY_MOTION -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                RecordingMode.ACCESSIBILITY_MOTION
            } else {
                RecordingMode.OVERLAY_CAPTURE
            }
            RecordingMode.OVERLAY_CAPTURE, null -> RecordingMode.OVERLAY_CAPTURE
        }

        val savedDockMacroId = prefs[Keys.ACTIVE_DOCK_MACRO_ID]?.takeIf { it > 0L }
        val savedDockEdge = prefs[Keys.DOCK_EDGE]?.let {
            runCatching { DockEdge.valueOf(it) }.getOrNull()
        } ?: DockEdge.LEFT

        AppSettings(
            defaultPlaybackSpeed = (prefs[Keys.DEFAULT_SPEED] ?: 1.0f)
                .coerceIn(GestureScheduler.MIN_SPEED, GestureScheduler.MAX_SPEED),
            turboZeroGapEnabled = prefs[Keys.TURBO_ZERO_GAP] ?: false,
            defaultRepeatMode = prefs[Keys.DEFAULT_REPEAT_MODE]?.let {
                runCatching { RepeatMode.valueOf(it) }.getOrDefault(RepeatMode.ONCE)
            } ?: RepeatMode.ONCE,
            defaultRepeatCount = (prefs[Keys.DEFAULT_REPEAT_COUNT] ?: 1).coerceIn(1, 999),
            preferredRecordingMode = safeRecMode,
            recordingCountdownSec = (prefs[Keys.RECORDING_COUNTDOWN] ?: 3).coerceIn(0, 10),
            showTouchTrails = prefs[Keys.SHOW_TOUCH_TRAILS] ?: true,
            liveTouchEchoEnabled = prefs[Keys.LIVE_TOUCH_ECHO] ?: true,
            volumeDownEmergencyStop = prefs[Keys.VOLUME_DOWN_STOP] ?: true,
            volumeUpHoldToRepeat = prefs[Keys.VOLUME_UP_HOLD_REPEAT] ?: true,
            defaultButtonColorArgb = prefs[Keys.DEFAULT_BTN_COLOR] ?: 0xFF9B5CFFL,
            defaultButtonSizeDp = (prefs[Keys.DEFAULT_BTN_SIZE] ?: 60).coerceIn(48, 88),
            defaultButtonAlpha = (prefs[Keys.DEFAULT_BTN_ALPHA] ?: 0.90f).coerceIn(0.30f, 1.0f),
            floatingPanelCollapsedByDefault = prefs[Keys.PANEL_COLLAPSED] ?: false,
            dockAutoHideDelaySec = (prefs[Keys.DOCK_AUTO_HIDE_DELAY] ?: 3).coerceIn(0, 60),
            autoCreateButtonOnQuickSave = prefs[Keys.AUTO_CREATE_BTN_ON_SAVE] ?: true,
            activeDockMacroId = savedDockMacroId,
            dockEdge = savedDockEdge,
            dockPosX = (prefs[Keys.DOCK_POS_X] ?: 16).coerceAtLeast(0),
            dockPosY = prefs[Keys.DOCK_POS_Y]?.coerceAtLeast(0)
                ?: OverlayLayoutSafety.UNINITIALIZED_DOCK_POS_Y,
            preferDirectMode = prefs[Keys.PREFER_DIRECT_MODE] ?: true,
            autoFallbackOnDisconnect = prefs[Keys.AUTO_FALLBACK_ON_DISCONNECT] ?: true,
            lastDirectActivationChannel = prefs[Keys.LAST_DIRECT_CHANNEL]?.let {
                runCatching { DirectActivationChannel.valueOf(it) }.getOrNull()
            } ?: DirectActivationChannel.NONE,
            accessibilityDisclosureVersion = (prefs[Keys.A11Y_DISCLOSURE_VERSION] ?: 0).coerceAtLeast(0),
            accessibilityDisclosureAcceptedAtMs = (prefs[Keys.A11Y_DISCLOSURE_ACCEPTED_AT] ?: 0L).coerceAtLeast(0L)
        )
    }

    suspend fun updateDefaultSpeed(speed: Float) {
        context.settingsDataStore.edit {
            it[Keys.DEFAULT_SPEED] = speed.coerceIn(GestureScheduler.MIN_SPEED, GestureScheduler.MAX_SPEED)
        }
    }

    suspend fun updateTurboZeroGapEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.TURBO_ZERO_GAP] = enabled }
    }

    suspend fun updateDefaultRepeatMode(mode: RepeatMode) {
        context.settingsDataStore.edit { it[Keys.DEFAULT_REPEAT_MODE] = mode.name }
    }

    suspend fun updateDefaultRepeatCount(count: Int) {
        context.settingsDataStore.edit { it[Keys.DEFAULT_REPEAT_COUNT] = count.coerceIn(1, 999) }
    }

    suspend fun updatePreferredRecordingMode(mode: RecordingMode) {
        val safeMode = when (mode) {
            RecordingMode.DIRECT_CAPTURE -> if (BuildConfig.DIRECT_MODE_ENABLED) {
                RecordingMode.DIRECT_CAPTURE
            } else {
                RecordingMode.OVERLAY_CAPTURE
            }
            RecordingMode.ACCESSIBILITY_MOTION -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                RecordingMode.ACCESSIBILITY_MOTION
            } else {
                RecordingMode.OVERLAY_CAPTURE
            }
            RecordingMode.OVERLAY_CAPTURE -> RecordingMode.OVERLAY_CAPTURE
        }
        context.settingsDataStore.edit { it[Keys.RECORDING_MODE] = safeMode.name }
    }

    suspend fun updateRecordingCountdown(seconds: Int) {
        context.settingsDataStore.edit { it[Keys.RECORDING_COUNTDOWN] = seconds.coerceIn(0, 10) }
    }

    suspend fun updateShowTouchTrails(show: Boolean) {
        context.settingsDataStore.edit { it[Keys.SHOW_TOUCH_TRAILS] = show }
    }

    suspend fun updateLiveTouchEchoEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.LIVE_TOUCH_ECHO] = enabled }
    }

    suspend fun updateVolumeDownEmergencyStop(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.VOLUME_DOWN_STOP] = enabled }
    }

    suspend fun updateVolumeUpHoldToRepeat(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.VOLUME_UP_HOLD_REPEAT] = enabled }
    }

    suspend fun updateDefaultButtonAppearance(colorArgb: Long, sizeDp: Int, alpha: Float) {
        context.settingsDataStore.edit {
            it[Keys.DEFAULT_BTN_COLOR] = colorArgb
            it[Keys.DEFAULT_BTN_SIZE] = sizeDp.coerceIn(48, 88)
            it[Keys.DEFAULT_BTN_ALPHA] = alpha.coerceIn(0.30f, 1.0f)
        }
    }

    suspend fun updatePanelCollapsedByDefault(collapsed: Boolean) {
        context.settingsDataStore.edit { it[Keys.PANEL_COLLAPSED] = collapsed }
    }

    suspend fun updateDockAutoHideDelaySec(seconds: Int) {
        context.settingsDataStore.edit { it[Keys.DOCK_AUTO_HIDE_DELAY] = seconds.coerceIn(0, 60) }
    }

    suspend fun updateAutoCreateButtonOnQuickSave(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.AUTO_CREATE_BTN_ON_SAVE] = enabled }
    }

    suspend fun updateActiveDockMacroId(macroId: Long?) {
        context.settingsDataStore.edit {
            if (macroId != null && macroId > 0L) {
                it[Keys.ACTIVE_DOCK_MACRO_ID] = macroId
            } else {
                it.remove(Keys.ACTIVE_DOCK_MACRO_ID)
            }
        }
    }

    suspend fun updateDockPosition(edge: DockEdge, posX: Int, posY: Int) {
        context.settingsDataStore.edit {
            it[Keys.DOCK_EDGE] = edge.name
            it[Keys.DOCK_POS_X] = posX.coerceAtLeast(0)
            it[Keys.DOCK_POS_Y] = posY.coerceAtLeast(0)
        }
    }

    suspend fun updatePreferDirectMode(prefer: Boolean) {
        context.settingsDataStore.edit { it[Keys.PREFER_DIRECT_MODE] = prefer }
    }

    suspend fun updateAutoFallbackOnDisconnect(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.AUTO_FALLBACK_ON_DISCONNECT] = enabled }
    }

    suspend fun updateLastDirectActivationChannel(channel: DirectActivationChannel) {
        context.settingsDataStore.edit { it[Keys.LAST_DIRECT_CHANNEL] = channel.name }
    }

    suspend fun recordAccessibilityDisclosureConsent(
        version: Int,
        acceptedAtMs: Long = System.currentTimeMillis()
    ) {
        context.settingsDataStore.edit {
            it[Keys.A11Y_DISCLOSURE_VERSION] = version.coerceAtLeast(0)
            it[Keys.A11Y_DISCLOSURE_ACCEPTED_AT] = acceptedAtMs.coerceAtLeast(0L)
        }
    }

    suspend fun resetDockPosition() {
        context.settingsDataStore.edit {
            it.remove(Keys.DOCK_POS_X)
            it.remove(Keys.DOCK_POS_Y)
        }
    }

    suspend fun applyProfileRuntimeSettings(
        speed: Float,
        repeatMode: RepeatMode,
        repeatCount: Int,
        turboZeroGap: Boolean
    ) {
        context.settingsDataStore.edit {
            it[Keys.DEFAULT_SPEED] = speed.coerceIn(GestureScheduler.MIN_SPEED, GestureScheduler.MAX_SPEED)
            it[Keys.DEFAULT_REPEAT_MODE] = repeatMode.name
            it[Keys.DEFAULT_REPEAT_COUNT] = repeatCount.coerceIn(1, 999)
            it[Keys.TURBO_ZERO_GAP] = turboZeroGap
        }
    }

    suspend fun markRuntimeSessionActive(kind: String, label: String) {
        context.settingsDataStore.edit {
            it[Keys.RUNTIME_ACTIVE_KIND] = kind.take(32)
            it[Keys.RUNTIME_ACTIVE_LABEL] = label.take(64)
            it[Keys.RUNTIME_ACTIVE_STARTED_AT] = System.currentTimeMillis()
        }
    }

    suspend fun clearRuntimeSessionActive() {
        context.settingsDataStore.edit {
            it.remove(Keys.RUNTIME_ACTIVE_KIND)
            it.remove(Keys.RUNTIME_ACTIVE_LABEL)
            it.remove(Keys.RUNTIME_ACTIVE_STARTED_AT)
        }
    }

    suspend fun consumeInterruptedRuntimeRecovery(): ProcessRecoveryNotice? {
        var found: ProcessRecoveryNotice? = null
        context.settingsDataStore.edit { prefs ->
            val kind = prefs[Keys.RUNTIME_ACTIVE_KIND]
            val label = prefs[Keys.RUNTIME_ACTIVE_LABEL]
            val started = prefs[Keys.RUNTIME_ACTIVE_STARTED_AT] ?: 0L
            if (!kind.isNullOrBlank()) {
                found = ProcessRecoveryNotice(
                    kind = kind,
                    label = label.orEmpty().ifBlank { "Macro session" },
                    startedAtMs = started
                )
            }
            prefs.remove(Keys.RUNTIME_ACTIVE_KIND)
            prefs.remove(Keys.RUNTIME_ACTIVE_LABEL)
            prefs.remove(Keys.RUNTIME_ACTIVE_STARTED_AT)
        }
        return found
    }

    suspend fun resetAccessibilityDisclosureConsent() {
        context.settingsDataStore.edit {
            it.remove(Keys.A11Y_DISCLOSURE_VERSION)
            it.remove(Keys.A11Y_DISCLOSURE_ACCEPTED_AT)
        }
    }
}
