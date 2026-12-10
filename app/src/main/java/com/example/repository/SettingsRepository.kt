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
import com.example.model.AppSettings
import com.example.model.RecordingMode
import com.example.model.RepeatMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "game_macro_settings"
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val DEFAULT_SPEED = floatPreferencesKey("default_playback_speed")
        val DEFAULT_REPEAT_MODE = stringPreferencesKey("default_repeat_mode")
        val DEFAULT_REPEAT_COUNT = intPreferencesKey("default_repeat_count")
        val RECORDING_MODE = stringPreferencesKey("preferred_recording_mode")
        val RECORDING_COUNTDOWN = intPreferencesKey("recording_countdown_sec")
        val SHOW_TOUCH_TRAILS = booleanPreferencesKey("show_touch_trails")
        val VOLUME_DOWN_STOP = booleanPreferencesKey("volume_down_emergency_stop")
        val DEFAULT_BTN_COLOR = longPreferencesKey("default_button_color_argb")
        val DEFAULT_BTN_SIZE = intPreferencesKey("default_button_size_dp")
        val DEFAULT_BTN_ALPHA = floatPreferencesKey("default_button_alpha")
        val PANEL_COLLAPSED = booleanPreferencesKey("floating_panel_collapsed")
    }

    val settingsFlow: Flow<AppSettings> = context.settingsDataStore.data.map { prefs ->
        val rawRecMode = prefs[Keys.RECORDING_MODE]?.let {
            runCatching { RecordingMode.valueOf(it) }.getOrNull()
        }
        // Only allow ACCESSIBILITY_MOTION on API 34+
        val safeRecMode = if (
            rawRecMode == RecordingMode.ACCESSIBILITY_MOTION &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        ) {
            RecordingMode.ACCESSIBILITY_MOTION
        } else {
            RecordingMode.OVERLAY_CAPTURE
        }

        AppSettings(
            defaultPlaybackSpeed = (prefs[Keys.DEFAULT_SPEED] ?: 1.0f).coerceIn(0.25f, 4.0f),
            defaultRepeatMode = prefs[Keys.DEFAULT_REPEAT_MODE]?.let {
                runCatching { RepeatMode.valueOf(it) }.getOrDefault(RepeatMode.ONCE)
            } ?: RepeatMode.ONCE,
            defaultRepeatCount = (prefs[Keys.DEFAULT_REPEAT_COUNT] ?: 1).coerceIn(1, 999),
            preferredRecordingMode = safeRecMode,
            recordingCountdownSec = (prefs[Keys.RECORDING_COUNTDOWN] ?: 3).coerceIn(0, 10),
            showTouchTrails = prefs[Keys.SHOW_TOUCH_TRAILS] ?: true,
            volumeDownEmergencyStop = prefs[Keys.VOLUME_DOWN_STOP] ?: true,
            defaultButtonColorArgb = prefs[Keys.DEFAULT_BTN_COLOR] ?: 0xFF9B5CFFL,
            defaultButtonSizeDp = (prefs[Keys.DEFAULT_BTN_SIZE] ?: 60).coerceIn(48, 88),
            defaultButtonAlpha = (prefs[Keys.DEFAULT_BTN_ALPHA] ?: 0.90f).coerceIn(0.30f, 1.0f),
            floatingPanelCollapsedByDefault = prefs[Keys.PANEL_COLLAPSED] ?: false
        )
    }

    suspend fun updateDefaultSpeed(speed: Float) {
        context.settingsDataStore.edit { it[Keys.DEFAULT_SPEED] = speed.coerceIn(0.25f, 4.0f) }
    }

    suspend fun updateDefaultRepeatMode(mode: RepeatMode) {
        context.settingsDataStore.edit { it[Keys.DEFAULT_REPEAT_MODE] = mode.name }
    }

    suspend fun updateDefaultRepeatCount(count: Int) {
        context.settingsDataStore.edit { it[Keys.DEFAULT_REPEAT_COUNT] = count.coerceIn(1, 999) }
    }

    suspend fun updatePreferredRecordingMode(mode: RecordingMode) {
        val safeMode = if (
            mode == RecordingMode.ACCESSIBILITY_MOTION &&
            Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        ) {
            RecordingMode.OVERLAY_CAPTURE
        } else {
            mode
        }
        context.settingsDataStore.edit { it[Keys.RECORDING_MODE] = safeMode.name }
    }

    suspend fun updateRecordingCountdown(seconds: Int) {
        context.settingsDataStore.edit { it[Keys.RECORDING_COUNTDOWN] = seconds.coerceIn(0, 10) }
    }

    suspend fun updateShowTouchTrails(show: Boolean) {
        context.settingsDataStore.edit { it[Keys.SHOW_TOUCH_TRAILS] = show }
    }

    suspend fun updateVolumeDownEmergencyStop(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.VOLUME_DOWN_STOP] = enabled }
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
}
