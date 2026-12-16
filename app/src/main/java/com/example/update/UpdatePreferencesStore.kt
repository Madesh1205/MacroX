package com.example.update

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

private val Context.updateCacheDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "macrox_update_cache"
)

data class UpdateCacheSnapshot(
    val lastCheckedAtMs: Long = 0L,
    val lastSuccessfulCheckAtMs: Long = 0L,
    val cachedManifestJson: String = "",
    val dismissedVersionCode: Int = 0,
    val rateLimitUntilMs: Long = 0L,
    val pendingDownloadWorkId: String = "",
    val lastAcknowledgedTerminalWorkId: String = "",
)

/**
 * Persists lightweight update check metadata (last check timestamp, cached validated manifest,
 * dismissed version code, rate-limit backoff, and WorkManager terminal-state tracking) in a
 * dedicated DataStore completely separate from user macros (Room) and user app preferences
 * (`game_macro_settings`).
 */
class UpdatePreferencesStore(
    private val dataStore: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.applicationContext.updateCacheDataStore)

    private object Keys {
        val LAST_CHECKED_AT_MS = longPreferencesKey("last_checked_at_ms")
        val LAST_SUCCESSFUL_CHECK_AT_MS = longPreferencesKey("last_successful_check_at_ms")
        val CACHED_MANIFEST_JSON = stringPreferencesKey("cached_manifest_json")
        val DISMISSED_VERSION_CODE = intPreferencesKey("dismissed_version_code")
        val RATE_LIMIT_UNTIL_MS = longPreferencesKey("rate_limit_until_ms")
        val PENDING_DOWNLOAD_WORK_ID = stringPreferencesKey("pending_download_work_id")
        val LAST_ACK_TERMINAL_WORK_ID = stringPreferencesKey("last_ack_terminal_work_id")
    }

    suspend fun readSnapshot(): UpdateCacheSnapshot {
        val prefs = dataStore.data.first()
        return UpdateCacheSnapshot(
            lastCheckedAtMs = prefs[Keys.LAST_CHECKED_AT_MS] ?: 0L,
            lastSuccessfulCheckAtMs = prefs[Keys.LAST_SUCCESSFUL_CHECK_AT_MS] ?: 0L,
            cachedManifestJson = prefs[Keys.CACHED_MANIFEST_JSON].orEmpty(),
            dismissedVersionCode = prefs[Keys.DISMISSED_VERSION_CODE] ?: 0,
            rateLimitUntilMs = prefs[Keys.RATE_LIMIT_UNTIL_MS] ?: 0L,
            pendingDownloadWorkId = prefs[Keys.PENDING_DOWNLOAD_WORK_ID].orEmpty(),
            lastAcknowledgedTerminalWorkId = prefs[Keys.LAST_ACK_TERMINAL_WORK_ID].orEmpty(),
        )
    }

    suspend fun saveUpdateAvailable(manifest: UpdateManifest, nowMs: Long) {
        val json = UpdateManifestParser.toJson(manifest)
        dataStore.edit { prefs ->
            prefs[Keys.LAST_CHECKED_AT_MS] = nowMs
            prefs[Keys.LAST_SUCCESSFUL_CHECK_AT_MS] = nowMs
            prefs[Keys.CACHED_MANIFEST_JSON] = json
            prefs[Keys.RATE_LIMIT_UNTIL_MS] = 0L
        }
    }

    suspend fun saveUpToDate(nowMs: Long) {
        dataStore.edit { prefs ->
            prefs[Keys.LAST_CHECKED_AT_MS] = nowMs
            prefs[Keys.LAST_SUCCESSFUL_CHECK_AT_MS] = nowMs
            prefs[Keys.CACHED_MANIFEST_JSON] = ""
            prefs[Keys.RATE_LIMIT_UNTIL_MS] = 0L
            prefs[Keys.PENDING_DOWNLOAD_WORK_ID] = ""
        }
    }

    suspend fun saveRateLimit(untilEpochMs: Long, nowMs: Long) {
        dataStore.edit { prefs ->
            prefs[Keys.LAST_CHECKED_AT_MS] = nowMs
            prefs[Keys.RATE_LIMIT_UNTIL_MS] = untilEpochMs
        }
    }

    suspend fun markVersionDismissed(versionCode: Int) {
        dataStore.edit { prefs ->
            prefs[Keys.DISMISSED_VERSION_CODE] = versionCode
        }
    }

    suspend fun savePendingDownloadWorkId(workId: String) {
        dataStore.edit { prefs ->
            prefs[Keys.PENDING_DOWNLOAD_WORK_ID] = workId
        }
    }

    suspend fun acknowledgeTerminalWorkId(workId: String) {
        dataStore.edit { prefs ->
            if (prefs[Keys.PENDING_DOWNLOAD_WORK_ID] == workId) {
                prefs[Keys.PENDING_DOWNLOAD_WORK_ID] = ""
            }
            if (workId.isNotBlank()) {
                prefs[Keys.LAST_ACK_TERMINAL_WORK_ID] = workId
            }
        }
    }

    suspend fun clearCachedManifest() {
        dataStore.edit { prefs ->
            prefs[Keys.CACHED_MANIFEST_JSON] = ""
            prefs[Keys.PENDING_DOWNLOAD_WORK_ID] = ""
        }
    }
}

