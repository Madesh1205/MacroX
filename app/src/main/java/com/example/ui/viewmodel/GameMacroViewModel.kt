package com.example.ui.viewmodel

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.GameMacroApplication
import com.example.accessibility.AccessibilityServiceBridge
import com.example.model.AppSettings
import com.example.model.FloatingButtonConfig
import com.example.model.MacroData
import com.example.model.MacroSortOption
import com.example.model.RecordingMode
import com.example.model.RepeatMode
import com.example.overlay.FloatingOverlayService
import com.example.overlay.OverlayServiceState
import com.example.permissions.DeviceCompatibilityReport
import com.example.permissions.PermissionStatus
import com.example.permissions.PermissionsManager
import com.example.playback.PlaybackState
import com.example.recording.RecordingSessionState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GameMacroViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val container = (application as GameMacroApplication).container
    private val macroRepository = container.macroRepository
    private val settingsRepository = container.settingsRepository
    private val recordingEngine = container.recordingEngine
    private val playbackEngine = container.playbackEngine

    val compatibilityReport: DeviceCompatibilityReport = PermissionsManager.getCompatibilityReport()

    private val _permissionStatus = MutableStateFlow(PermissionsManager.getPermissionStatus(appContext))
    val permissionStatus: StateFlow<PermissionStatus> = _permissionStatus.asStateFlow()

    val settings: StateFlow<AppSettings> = settingsRepository.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = AppSettings()
    )

    val allMacros: StateFlow<List<MacroData>> = macroRepository.allMacros.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val recentMacros: StateFlow<List<MacroData>> = macroRepository.recentMacros.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val floatingButtons: StateFlow<List<FloatingButtonConfig>> = macroRepository.allFloatingButtons.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val playbackState: StateFlow<PlaybackState> = playbackEngine.state
    val recordingState: StateFlow<RecordingSessionState> = recordingEngine.state
    val isMacroOverlayActive: StateFlow<Boolean> = OverlayServiceState.isMacroOverlayActive
    val isRecordingOverlayActive: StateFlow<Boolean> = OverlayServiceState.isRecordingOverlayActive

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _sortOption = MutableStateFlow(MacroSortOption.RECENT)
    val sortOption: StateFlow<MacroSortOption> = _sortOption.asStateFlow()

    val filteredMacros: StateFlow<List<MacroData>> = combine(
        allMacros,
        _searchQuery,
        _sortOption
    ) { macros, query, sort ->
        val trimmed = query.trim().lowercase()
        val matching = if (trimmed.isEmpty()) {
            macros
        } else {
            macros.filter {
                it.name.lowercase().contains(trimmed) || it.description.lowercase().contains(trimmed)
            }
        }
        when (sort) {
            MacroSortOption.RECENT -> matching.sortedByDescending { it.updatedAt }
            MacroSortOption.NAME -> matching.sortedBy { it.name.lowercase() }
            MacroSortOption.DURATION -> matching.sortedByDescending { it.totalDurationMs }
            MacroSortOption.GESTURE_COUNT -> matching.sortedByDescending { it.strokes.size }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    private val _snackbarEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val snackbarEvents: SharedFlow<String> = _snackbarEvents.asSharedFlow()

    init {
        // Keep AccessibilityServiceBridge in sync with live connection and settings
        viewModelScope.launch {
            AccessibilityServiceBridge.isConnected.collect {
                refreshPermissions()
            }
        }
        viewModelScope.launch {
            settings.collect { cfg ->
                AccessibilityServiceBridge.volumeDownStopEnabled = cfg.volumeDownEmergencyStop
            }
        }
    }

    fun refreshPermissions() {
        _permissionStatus.value = PermissionsManager.getPermissionStatus(appContext)
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun updateSortOption(option: MacroSortOption) {
        _sortOption.value = option
    }

    fun observeMacro(id: Long) = macroRepository.observeMacro(id)

    fun startRecordingSession(mode: RecordingMode): Boolean {
        refreshPermissions()
        val perms = _permissionStatus.value
        if (!perms.overlayGranted) {
            emitMessage("Grant 'Display over other apps' permission to launch the floating recording toolbar.")
            return false
        }
        if (mode == RecordingMode.ACCESSIBILITY_MOTION &&
            (!compatibilityReport.supportsAccessibilityMotionCapture || !perms.isPlaybackReady)
        ) {
            emitMessage("Android 14+ Motion Capture requires the Accessibility Service enabled.")
            return false
        }
        val started = FloatingOverlayService.startRecordingOverlay(
            context = appContext,
            mode = mode,
            showTrails = settings.value.showTouchTrails
        )
        if (!started) {
            emitMessage("Could not start floating recording service. Check overlay permission and battery restrictions.")
            return false
        }
        emitMessage("Recording toolbar active — switch to your game and press REC.")
        return true
    }

    fun stopRecordingOverlay() {
        AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
        FloatingOverlayService.stopRecordingOverlay(appContext)
    }

    fun resumeOrStartRecordingInSession() {
        val (w, h) = currentScreenSize()
        val orientation = appContext.resources.configuration.orientation
        recordingEngine.startRecording(w, h, orientation)
    }

    fun pauseRecordingInSession() {
        AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
        recordingEngine.pauseRecording()
    }

    fun stopAndFinalizeRecordingInSession() {
        AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
        val count = allMacros.value.size + 1
        val built = recordingEngine.stopAndBuildMacro(defaultName = "Macro $count")
        FloatingOverlayService.stopRecordingOverlay(appContext)
        if (built == null) {
            emitMessage("No gestures were captured in this session.")
        }
    }

    fun cancelRecordingInSession() {
        AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
        recordingEngine.cancelSession()
        FloatingOverlayService.stopRecordingOverlay(appContext)
        emitMessage("Recording cancelled.")
    }

    fun savePendingRecordedMacro(name: String, onSaved: (Long) -> Unit = {}) {
        val pending = recordingState.value.pendingSaveMacro ?: return
        val currentSettings = settings.value
        val toSave = pending.copy(
            name = name.trim().ifEmpty { "Macro ${System.currentTimeMillis() % 1000}" },
            defaultSpeed = currentSettings.defaultPlaybackSpeed,
            repeatMode = currentSettings.defaultRepeatMode,
            repeatCount = currentSettings.defaultRepeatCount
        )
        recordingEngine.consumePendingSaveMacro()
        viewModelScope.launch {
            val newId = macroRepository.saveMacro(toSave)
            emitMessage("Saved '${toSave.name}' (${toSave.strokes.size} gestures).")
            onSaved(newId)
        }
    }

    fun discardPendingRecordedMacro() {
        recordingEngine.consumePendingSaveMacro()
    }

    fun createBlankMacro(name: String, onCreated: (Long) -> Unit) {
        viewModelScope.launch {
            val (w, h) = currentScreenSize()
            val cfg = settings.value
            val macro = MacroData(
                name = name.trim().ifEmpty { "New Macro" },
                recordedWidth = w,
                recordedHeight = h,
                defaultSpeed = cfg.defaultPlaybackSpeed,
                repeatMode = cfg.defaultRepeatMode,
                repeatCount = cfg.defaultRepeatCount
            )
            val id = macroRepository.saveMacro(macro)
            emitMessage("Created '${macro.name}'. Add gestures in the Timeline Editor.")
            onCreated(id)
        }
    }

    fun updateMacro(macro: MacroData) {
        viewModelScope.launch {
            macroRepository.updateMacro(macro)
            emitMessage("Saved changes to '${macro.name}'.")
        }
    }

    fun renameMacro(id: Long, newName: String) {
        viewModelScope.launch {
            macroRepository.renameMacro(id, newName)
            emitMessage("Renamed macro to '${newName.trim()}'.")
        }
    }

    fun duplicateMacro(id: Long) {
        viewModelScope.launch {
            val copyId = macroRepository.duplicateMacro(id)
            if (copyId != null) {
                emitMessage("Duplicated macro.")
            }
        }
    }

    fun deleteMacro(id: Long) {
        viewModelScope.launch {
            if (playbackEngine.isPlayingMacro(id)) {
                playbackEngine.stopAll()
            }
            macroRepository.deleteMacro(id)
            emitMessage("Deleted macro.")
        }
    }

    fun playMacro(
        macro: MacroData,
        speedOverride: Float? = null,
        repeatModeOverride: RepeatMode? = null,
        repeatCountOverride: Int? = null
    ) {
        refreshPermissions()
        if (!_permissionStatus.value.isPlaybackReady) {
            emitMessage("Enable MacroX Gesture Engine in Accessibility Settings to replay macros.")
            return
        }
        val (w, h) = currentScreenSize()
        playbackEngine.playMacro(
            macro = macro,
            targetWidth = w,
            targetHeight = h,
            speedOverride = speedOverride,
            repeatModeOverride = repeatModeOverride,
            repeatCountOverride = repeatCountOverride,
            turboZeroGap = settings.value.turboZeroGapEnabled
        )
    }

    fun stopAllPlayback() {
        playbackEngine.stopAll()
        emitMessage("Stopped all macro playback.")
    }

    fun dismissPlaybackError() {
        playbackEngine.clearMessageState()
    }

    fun toggleMacroOverlay(enable: Boolean) {
        refreshPermissions()
        if (enable) {
            if (!_permissionStatus.value.overlayGranted) {
                emitMessage("Grant overlay permission first to launch the MacroX floating dock.")
                return
            }
            val started = FloatingOverlayService.startMacroOverlay(
                context = appContext,
                startCollapsed = settings.value.floatingPanelCollapsedByDefault
            )
            if (started) {
                emitMessage("MacroX Floating Dock active — switch to your game.")
            } else {
                emitMessage("Could not start floating dock service. Verify overlay permission.")
            }
        } else {
            playbackEngine.stopAll()
            FloatingOverlayService.stopMacroOverlay(appContext)
            emitMessage("Floating dock closed.")
        }
    }

    fun launchUnifiedDock() {
        toggleMacroOverlay(enable = !isMacroOverlayActive.value)
    }

    fun addFloatingButton() {
        viewModelScope.launch {
            val cfg = settings.value
            val existingCount = floatingButtons.value.size
            val firstMacroId = allMacros.value.firstOrNull()?.id
            val newBtn = FloatingButtonConfig(
                macroId = firstMacroId,
                label = "M${existingCount + 1}",
                colorArgb = cfg.defaultButtonColorArgb,
                sizeDp = cfg.defaultButtonSizeDp,
                alpha = cfg.defaultButtonAlpha,
                posX = 48 + (existingCount % 3) * 140,
                posY = 260 + (existingCount / 3) * 160,
                isEnabled = true
            )
            macroRepository.saveFloatingButton(newBtn)
            emitMessage("Added floating button '${newBtn.label}'.")
        }
    }

    fun updateFloatingButton(config: FloatingButtonConfig) {
        viewModelScope.launch {
            macroRepository.updateFloatingButton(config)
        }
    }

    fun deleteFloatingButton(id: Long) {
        viewModelScope.launch {
            macroRepository.deleteFloatingButton(id)
            emitMessage("Removed floating button.")
        }
    }

    fun resetFloatingButtonPositions() {
        viewModelScope.launch {
            macroRepository.resetFloatingButtonPositions()
            emitMessage("Reset floating button positions.")
        }
    }

    fun exportMacrosToUri(uri: Uri, singleMacroId: Long? = null) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val json = if (singleMacroId != null) {
                        macroRepository.exportMacroJson(singleMacroId)
                            ?: throw IllegalStateException("Macro not found.")
                    } else {
                        macroRepository.exportAllMacrosJson()
                    }
                    appContext.contentResolver.openOutputStream(uri)?.use { stream ->
                        stream.write(json.toByteArray(Charsets.UTF_8))
                    } ?: throw IllegalStateException("Unable to open destination file.")
                }
            }
            result.onSuccess {
                emitMessage("Exported macro JSON successfully.")
            }.onFailure { err ->
                emitMessage("Export failed: ${err.message}")
            }
        }
    }

    fun importMacrosFromUri(uri: Uri) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val content = appContext.contentResolver.openInputStream(uri)?.use { stream ->
                        stream.bufferedReader(Charsets.UTF_8).readText()
                    } ?: throw IllegalStateException("Unable to read selected JSON file.")
                    macroRepository.importMacrosFromJson(content).getOrThrow()
                }
            }
            result.onSuccess { count ->
                emitMessage("Imported $count macro${if (count == 1) "" else "s"} from JSON.")
            }.onFailure { err ->
                emitMessage("Import failed: ${err.message}")
            }
        }
    }

    // Settings updates
    fun setDefaultSpeed(speed: Float) = viewModelScope.launch { settingsRepository.updateDefaultSpeed(speed) }
    fun setTurboZeroGapEnabled(enabled: Boolean) = viewModelScope.launch { settingsRepository.updateTurboZeroGapEnabled(enabled) }
    fun setDefaultRepeatMode(mode: RepeatMode) = viewModelScope.launch { settingsRepository.updateDefaultRepeatMode(mode) }
    fun setDefaultRepeatCount(count: Int) = viewModelScope.launch { settingsRepository.updateDefaultRepeatCount(count) }
    fun setPreferredRecordingMode(mode: RecordingMode) = viewModelScope.launch { settingsRepository.updatePreferredRecordingMode(mode) }
    fun setRecordingCountdown(sec: Int) = viewModelScope.launch { settingsRepository.updateRecordingCountdown(sec) }
    fun setShowTouchTrails(show: Boolean) = viewModelScope.launch { settingsRepository.updateShowTouchTrails(show) }
    fun setVolumeDownEmergencyStop(enabled: Boolean) = viewModelScope.launch { settingsRepository.updateVolumeDownEmergencyStop(enabled) }
    fun setDefaultButtonAppearance(colorArgb: Long, sizeDp: Int, alpha: Float) = viewModelScope.launch {
        settingsRepository.updateDefaultButtonAppearance(colorArgb, sizeDp, alpha)
    }
    fun setPanelCollapsedByDefault(collapsed: Boolean) = viewModelScope.launch {
        settingsRepository.updatePanelCollapsedByDefault(collapsed)
    }

    private fun currentScreenSize(): Pair<Int, Int> {
        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    }

    private fun emitMessage(message: String) {
        _snackbarEvents.tryEmit(message)
    }
}
