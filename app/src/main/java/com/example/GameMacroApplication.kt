package com.example

import android.app.Application
import android.content.Context
import com.example.accessibility.AccessibilityServiceBridge
import com.example.database.AppDatabase
import com.example.playback.PlaybackEngine
import com.example.recording.RecordingEngine
import com.example.repository.MacroRepository
import com.example.repository.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val database: AppDatabase = AppDatabase.getInstance(appContext)
    val macroRepository: MacroRepository = MacroRepository(
        macroDao = database.macroDao(),
        floatingButtonDao = database.floatingButtonDao()
    )
    val settingsRepository: SettingsRepository = SettingsRepository(appContext)
    val recordingEngine: RecordingEngine = RecordingEngine()
    val playbackEngine: PlaybackEngine = PlaybackEngine(
        onMacroPlayed = { macroId -> macroRepository.markPlayed(macroId) }
    )
}

class GameMacroApplication : Application() {
    lateinit var container: AppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        appScope.launch {
            container.settingsRepository.settingsFlow.collect { cfg ->
                AccessibilityServiceBridge.volumeDownStopEnabled = cfg.volumeDownEmergencyStop
            }
        }
    }
}
