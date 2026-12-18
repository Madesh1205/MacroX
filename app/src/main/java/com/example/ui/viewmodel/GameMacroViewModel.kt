package com.example.ui.viewmodel

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.BuildConfig
import com.example.GameMacroApplication
import com.example.accessibility.AccessibilityServiceBridge
import com.example.direct.ActivePlaybackBackend
import com.example.direct.ActiveRecordingPipeline
import com.example.direct.DirectConnectResult
import com.example.direct.DirectEngineStatus
import com.example.direct.activation.ShizukuStatusSnapshot
import com.example.direct.activation.WirelessAdbDiscoveryState
import com.example.model.AppSettings
import com.example.model.FloatingButtonConfig
import com.example.model.FloatingButtonTriggerMode
import com.example.model.GameProfile
import com.example.model.MacroData
import com.example.model.MacroJsonSerializer
import com.example.model.MacroSortOption
import com.example.model.RecordingMode
import com.example.model.RepeatMode
import com.example.overlay.AutoButtonPlacementPlanner
import com.example.overlay.FloatingOverlayService
import com.example.overlay.OverlayLayoutSafety
import com.example.overlay.OverlayOverlapReport
import com.example.overlay.OverlayServiceState
import com.example.overlay.ScreenBox
import com.example.permissions.DeviceCompatibilityReport
import com.example.permissions.PermissionStatus
import com.example.permissions.PermissionsManager
import com.example.playback.ActiveMacroPlayback
import com.example.playback.PlaybackState
import com.example.recording.RecordingSessionState
import com.example.repository.ProcessRecoveryNotice
import com.example.update.UpdateUiState
import com.example.util.MacroFormatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class DiagnosticsSnapshot(
    val appVersionLabel: String,
    val androidVersionLabel: String,
    val apiLevel: Int,
    val deviceModel: String,
    val overlayGranted: Boolean,
    val accessibilityEnabledInSettings: Boolean,
    val accessibilityConnected: Boolean,
    val notificationsGranted: Boolean,
    val directStatus: DirectEngineStatus,
    val activePlaybackEngineLabel: String,
    val activeMacroCount: Int,
    val pausedMacroCount: Int,
    val isMacroOverlayActive: Boolean,
    val isRecordingOverlayActive: Boolean,
    val recordingStatusLabel: String,
    val lastPlaybackError: String?,
    val lastUpdateError: String?,
    val activeProfileName: String?,
    val maxSimultaneousStrokes: Int,
    val maxGestureDurationMs: Long
)

class GameMacroViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val container = (application as GameMacroApplication).container
    private val macroRepository = container.macroRepository
    private val settingsRepository = container.settingsRepository
    private val recordingEngine = container.recordingEngine
    private val playbackEngine = container.playbackEngine
    private val directCoordinator = container.directCoordinator
    private val recordingRouter = container.recordingRouter
    private val playbackRouter = container.playbackRouter
    private val updateCoordinator = container.updateCoordinator

    val compatibilityReport: DeviceCompatibilityReport = PermissionsManager.getCompatibilityReport()
    val displayDensity: Float
        get() = appContext.resources.displayMetrics.density.coerceAtLeast(1f)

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

    val gameProfiles: StateFlow<List<GameProfile>> = macroRepository.allGameProfiles.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val playbackState: StateFlow<PlaybackState> = playbackEngine.state
    val activePlaybacks: StateFlow<Map<Long, ActiveMacroPlayback>> = playbackEngine.activePlaybacks
    val lastPlaybackError: StateFlow<String?> = playbackEngine.lastErrorMessage
    val recordingState: StateFlow<RecordingSessionState> = recordingEngine.state
    val isMacroOverlayActive: StateFlow<Boolean> = OverlayServiceState.isMacroOverlayActive
    val isRecordingOverlayActive: StateFlow<Boolean> = OverlayServiceState.isRecordingOverlayActive
    val directStatus: StateFlow<DirectEngineStatus> = directCoordinator.engineStatus
    val shizukuStatus: StateFlow<ShizukuStatusSnapshot> = directCoordinator.shizukuStatus
    val wirelessDiscoveryState: StateFlow<WirelessAdbDiscoveryState> = directCoordinator.wirelessDiscoveryState
    val updateUiState: StateFlow<UpdateUiState> = updateCoordinator.uiState
    val processRecoveryNotice: StateFlow<ProcessRecoveryNotice?> = container.processRecoveryNotice

    val overlapReport: StateFlow<OverlayOverlapReport> = combine(
        floatingButtons,
        settings
    ) { buttons, cfg ->
        val (w, h) = currentScreenSize()
        OverlayLayoutSafety.detectLayoutOverlaps(
            buttons = buttons,
            settings = cfg,
            screenWidthPx = w,
            screenHeightPx = h,
            density = displayDensity
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = OverlayLayoutSafety.detectLayoutOverlaps(emptyList(), AppSettings())
    )

    val diagnosticsSnapshot: StateFlow<DiagnosticsSnapshot> = combine(
        combine(permissionStatus, directStatus, activePlaybacks) { perms, direct, active ->
            Triple(perms, direct, active)
        },
        combine(isMacroOverlayActive, isRecordingOverlayActive, recordingState) { macroOv, recOv, recState ->
            Triple(macroOv, recOv, recState)
        },
        combine(lastPlaybackError, updateUiState, gameProfiles) { pbErr, upd, profiles ->
            Triple(pbErr, upd, profiles)
        }
    ) { (perms, direct, active), (macroOv, recOv, recState), (pbErr, upd, profiles) ->
        val engineLabel = when {
            playbackRouter.activeBackend() == ActivePlaybackBackend.DIRECT_INJECTION ->
                "Direct Mode (${direct.channel.label})"
            perms.isPlaybackReady -> "Accessibility Gesture Engine"
            else -> "Unavailable (enable Accessibility or Direct Mode)"
        }
        val activeProfile = profiles.firstOrNull { it.isActive }?.name
        val pausedCount = active.values.count { it.isPaused }
        DiagnosticsSnapshot(
            appVersionLabel = "v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})",
            androidVersionLabel = compatibilityReport.androidVersionLabel,
            apiLevel = compatibilityReport.apiLevel,
            deviceModel = compatibilityReport.deviceModel,
            overlayGranted = perms.overlayGranted,
            accessibilityEnabledInSettings = perms.accessibilityEnabledInSettings,
            accessibilityConnected = perms.accessibilityServiceConnected,
            notificationsGranted = perms.notificationsGranted,
            directStatus = direct,
            activePlaybackEngineLabel = engineLabel,
            activeMacroCount = active.size,
            pausedMacroCount = pausedCount,
            isMacroOverlayActive = macroOv,
            isRecordingOverlayActive = recOv,
            recordingStatusLabel = recState.status.name,
            lastPlaybackError = MacroFormatters.scrubDiagnosticsText(pbErr),
            lastUpdateError = MacroFormatters.scrubDiagnosticsText(upd.errorMessage),
            activeProfileName = activeProfile,
            maxSimultaneousStrokes = compatibilityReport.maxSimultaneousStrokes,
            maxGestureDurationMs = compatibilityReport.maxGestureDurationMs
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = DiagnosticsSnapshot(
            appVersionLabel = "v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})",
            androidVersionLabel = compatibilityReport.androidVersionLabel,
            apiLevel = compatibilityReport.apiLevel,
            deviceModel = compatibilityReport.deviceModel,
            overlayGranted = _permissionStatus.value.overlayGranted,
            accessibilityEnabledInSettings = _permissionStatus.value.accessibilityEnabledInSettings,
            accessibilityConnected = _permissionStatus.value.accessibilityServiceConnected,
            notificationsGranted = _permissionStatus.value.notificationsGranted,
            directStatus = directStatus.value,
            activePlaybackEngineLabel = "Checking…",
            activeMacroCount = 0,
            pausedMacroCount = 0,
            isMacroOverlayActive = false,
            isRecordingOverlayActive = false,
            recordingStatusLabel = "IDLE",
            lastPlaybackError = null,
            lastUpdateError = null,
            activeProfileName = null,
            maxSimultaneousStrokes = compatibilityReport.maxSimultaneousStrokes,
            maxGestureDurationMs = compatibilityReport.maxGestureDurationMs
        )
    )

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
            MacroSortOption.RECENTLY_USED -> matching.sortedByDescending { it.lastPlayedAt ?: it.updatedAt }
            MacroSortOption.CREATED -> matching.sortedByDescending { it.createdAt }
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
                AccessibilityServiceBridge.volumeUpHoldEnabled = cfg.volumeUpHoldToRepeat
            }
        }
        // Non-blocking, interval-throttled startup check (runs once per app process)
        updateCoordinator.checkOnAppStart()
    }

    fun refreshPermissions() {
        _permissionStatus.value = PermissionsManager.getPermissionStatus(appContext)
        directCoordinator.shizukuManager.refreshStatus()
        updateCoordinator.onHostResumed()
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
        val route = recordingRouter.resolvePipeline(
            preferredMode = mode,
            preferDirectMode = settings.value.preferDirectMode,
            apiLevel = Build.VERSION.SDK_INT,
            accessibilityConnected = perms.isPlaybackReady
        )
        if (mode == RecordingMode.DIRECT_CAPTURE && route.pipeline != ActiveRecordingPipeline.DIRECT_PASSIVE) {
            emitMessage(route.reason)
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
        when (mode) {
            RecordingMode.DIRECT_CAPTURE ->
                emitMessage("Direct Mode passive recording ready — switch to your game and press REC.")
            RecordingMode.ACCESSIBILITY_MOTION ->
                emitMessage("Accessibility Motion Capture ready — switch to your game and press REC.")
            RecordingMode.OVERLAY_CAPTURE ->
                emitMessage("Overlay Touch Pad ready — switch to your game and press REC.")
        }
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
            var autoBtnAdded = false
            if (currentSettings.autoCreateButtonOnQuickSave && newId > 0L) {
                runCatching {
                    val existingButtons = macroRepository.getAllFloatingButtonsOnce()
                    val (w, h) = currentScreenSize()
                    val density = appContext.resources.displayMetrics.density
                    val buttonSizePx = (currentSettings.defaultButtonSizeDp.coerceIn(48, 88) * density).toInt()
                    val dockBox = ScreenBox(
                        left = currentSettings.dockPosX,
                        top = currentSettings.dockPosY,
                        right = currentSettings.dockPosX + (220 * density).toInt(),
                        bottom = currentSettings.dockPosY + (72 * density).toInt()
                    )
                    val planned = AutoButtonPlacementPlanner.buildAutoButtonForMacro(
                        macro = toSave.copy(id = newId),
                        existingButtons = existingButtons,
                        settings = currentSettings,
                        screenWidthPx = w,
                        screenHeightPx = h,
                        buttonSizePx = buttonSizePx,
                        dockBox = dockBox
                    )
                    if (planned != null) {
                        macroRepository.saveFloatingButton(planned)
                        autoBtnAdded = true
                    }
                }
            }
            val suffix = if (autoBtnAdded) " + floating button added." else "."
            emitMessage("Saved '${toSave.name}' (${toSave.strokes.size} gestures)$suffix")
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
                playbackEngine.stopMacro(id)
            }
            macroRepository.deleteMacro(id)
            emitMessage("Deleted macro.")
        }
    }

    fun deleteMacros(ids: Collection<Long>) {
        val targetIds = ids.filter { it > 0L }.distinct()
        if (targetIds.isEmpty()) return
        viewModelScope.launch {
            targetIds.forEach { id ->
                if (playbackEngine.isPlayingMacro(id)) {
                    playbackEngine.stopMacro(id)
                }
            }
            val deleted = macroRepository.deleteMacros(targetIds)
            emitMessage("Deleted ${MacroFormatters.formatMacroCount(deleted)}.")
        }
    }

    fun playMacro(
        macro: MacroData,
        speedOverride: Float? = null,
        repeatModeOverride: RepeatMode? = null,
        repeatCountOverride: Int? = null
    ) {
        refreshPermissions()
        if (!playbackRouter.canDispatchGestures() && !_permissionStatus.value.isPlaybackReady) {
            emitMessage("Activate Direct Mode or enable MacroX Gesture Engine in Accessibility Settings to replay macros.")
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

    fun stopMacro(macroId: Long) {
        playbackEngine.stopMacro(macroId)
    }

    fun pauseMacro(macroId: Long) {
        playbackEngine.pauseMacro(macroId)
    }

    fun resumeMacro(macroId: Long) {
        playbackEngine.resumeMacro(macroId)
    }

    fun pauseAllPlayback() {
        playbackEngine.pauseAll()
    }

    fun resumeAllPlayback() {
        playbackEngine.resumeAll()
    }

    fun stopAllPlayback() {
        playbackEngine.stopAll()
        emitMessage("Stopped all macro playback.")
    }

    fun dismissPlaybackError() {
        playbackEngine.clearMessageState()
        container.dismissProcessRecoveryNotice()
    }

    fun dismissProcessRecoveryNotice() {
        container.dismissProcessRecoveryNotice()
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
            val existingButtons = macroRepository.getAllFloatingButtonsOnce()
            val (w, h) = currentScreenSize()
            val density = displayDensity
            val btnSizePx = (cfg.defaultButtonSizeDp.coerceIn(48, 88) * density).toInt()
            val dockBox = OverlayLayoutSafety.estimateDockBox(
                settings = cfg,
                screenWidthPx = w,
                screenHeightPx = h,
                density = density
            )
            val (safeX, safeY) = AutoButtonPlacementPlanner.planCoordinatesAvoidingBoxes(
                existingButtons = existingButtons,
                settings = cfg,
                screenWidthPx = w,
                screenHeightPx = h,
                buttonSizePx = btnSizePx,
                dockBox = dockBox,
                safeMarginPx = (18 * density).toInt().coerceAtLeast(16),
                topSafeInsetPx = (96 * density).toInt().coerceAtLeast(96),
                bottomSafeInsetPx = (96 * density).toInt().coerceAtLeast(96),
                buttonGapPx = (16 * density).toInt().coerceAtLeast(14)
            )
            val firstMacroId = allMacros.value.firstOrNull()?.id
            val newBtn = FloatingButtonConfig(
                macroId = firstMacroId,
                label = "M${existingButtons.size + 1}",
                colorArgb = cfg.defaultButtonColorArgb,
                sizeDp = cfg.defaultButtonSizeDp.coerceIn(48, 88),
                alpha = cfg.defaultButtonAlpha.coerceIn(0.30f, 1.0f),
                posX = safeX,
                posY = safeY,
                isEnabled = true,
                triggerMode = FloatingButtonTriggerMode.FOLLOW_MACRO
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
            val (w, h) = currentScreenSize()
            macroRepository.resetFloatingButtonPositions(
                settings = settings.value,
                screenWidthPx = w,
                screenHeightPx = h,
                density = displayDensity
            )
            emitMessage("Arranged floating buttons into safe spots away from dock.")
        }
    }

    fun resetDockPosition() {
        viewModelScope.launch {
            settingsRepository.resetDockPosition()
            emitMessage("Reset dock position to default safe zone.")
        }
    }

    // --- Game Profiles ---

    fun createGameProfileFromCurrent(name: String) {
        val clean = name.trim().take(40)
        if (clean.isEmpty()) {
            emitMessage("Enter a profile name first.")
            return
        }
        viewModelScope.launch {
            val id = macroRepository.createGameProfileFromCurrentSetup(clean, settings.value)
            macroRepository.activateGameProfile(id)?.let { activated ->
                settingsRepository.applyProfileRuntimeSettings(
                    speed = activated.defaultSpeed,
                    repeatMode = activated.repeatMode,
                    repeatCount = activated.repeatCount,
                    turboZeroGap = activated.turboZeroGapEnabled
                )
            }
            emitMessage("Saved and activated profile '$clean'.")
        }
    }

    fun activateGameProfile(profileId: Long) {
        viewModelScope.launch {
            val activated = macroRepository.activateGameProfile(profileId)
            if (activated != null) {
                settingsRepository.applyProfileRuntimeSettings(
                    speed = activated.defaultSpeed,
                    repeatMode = activated.repeatMode,
                    repeatCount = activated.repeatCount,
                    turboZeroGap = activated.turboZeroGapEnabled
                )
                emitMessage("Switched to profile '${activated.name}'.")
            }
        }
    }

    fun syncCurrentLayoutToProfile(profileId: Long) {
        viewModelScope.launch {
            if (macroRepository.captureCurrentSetupIntoProfile(profileId, settings.value)) {
                emitMessage("Updated profile with current buttons & speed settings.")
            }
        }
    }

    fun renameGameProfile(profileId: Long, newName: String) {
        val clean = newName.trim().take(40)
        if (clean.isEmpty()) return
        viewModelScope.launch {
            if (macroRepository.renameGameProfile(profileId, clean)) {
                emitMessage("Renamed profile to '$clean'.")
            }
        }
    }

    fun duplicateGameProfile(profileId: Long) {
        viewModelScope.launch {
            if (macroRepository.duplicateGameProfile(profileId) != null) {
                emitMessage("Duplicated profile.")
            }
        }
    }

    fun deleteGameProfile(profileId: Long) {
        viewModelScope.launch {
            macroRepository.deleteGameProfile(profileId)
            emitMessage("Deleted profile.")
        }
    }

    fun currentPreviewScreenSize(): Pair<Int, Int> = currentScreenSize()

    fun exportMacrosToUri(
        uri: Uri,
        singleMacroId: Long? = null,
        selectedMacroIds: Set<Long>? = null
    ) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val json = when {
                        singleMacroId != null -> macroRepository.exportMacroJson(singleMacroId)
                            ?: throw IllegalStateException("Macro not found.")
                        !selectedMacroIds.isNullOrEmpty() -> macroRepository.exportMacrosJson(selectedMacroIds)
                        else -> macroRepository.exportAllMacrosJson()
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
                    // HIGH-06: Fast metadata check before opening the stream when the provider
                    // exposes a file size; readBoundedUtf8() still enforces the exact byte cap.
                    val reportedSize = queryContentSizeBytes(uri)
                    if (reportedSize != null && reportedSize > MacroJsonSerializer.MAX_IMPORT_BYTES) {
                        throw IllegalArgumentException(
                            "Macro JSON file exceeds the 5.0 MB import safety limit."
                        )
                    }
                    val content = appContext.contentResolver.openInputStream(uri)?.use { stream ->
                        MacroJsonSerializer.readBoundedUtf8(stream).getOrThrow()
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

    private fun queryContentSizeBytes(uri: Uri): Long? {
        return runCatching {
            appContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                val colIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (colIdx >= 0 && cursor.moveToFirst() && !cursor.isNull(colIdx)) {
                    cursor.getLong(colIdx).takeIf { it >= 0L }
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    // Settings updates
    fun setDefaultSpeed(speed: Float) = viewModelScope.launch { settingsRepository.updateDefaultSpeed(speed) }
    fun setTurboZeroGapEnabled(enabled: Boolean) = viewModelScope.launch { settingsRepository.updateTurboZeroGapEnabled(enabled) }
    fun setDefaultRepeatMode(mode: RepeatMode) = viewModelScope.launch { settingsRepository.updateDefaultRepeatMode(mode) }
    fun setDefaultRepeatCount(count: Int) = viewModelScope.launch { settingsRepository.updateDefaultRepeatCount(count) }
    fun setPreferredRecordingMode(mode: RecordingMode) = viewModelScope.launch { settingsRepository.updatePreferredRecordingMode(mode) }
    fun setRecordingCountdown(sec: Int) = viewModelScope.launch { settingsRepository.updateRecordingCountdown(sec) }
    fun setShowTouchTrails(show: Boolean) = viewModelScope.launch { settingsRepository.updateShowTouchTrails(show) }
    fun setLiveTouchEchoEnabled(enabled: Boolean) = viewModelScope.launch { settingsRepository.updateLiveTouchEchoEnabled(enabled) }
    fun setVolumeDownEmergencyStop(enabled: Boolean) = viewModelScope.launch { settingsRepository.updateVolumeDownEmergencyStop(enabled) }
    fun setVolumeUpHoldToRepeat(enabled: Boolean) = viewModelScope.launch { settingsRepository.updateVolumeUpHoldToRepeat(enabled) }
    fun setDockAutoHideDelaySec(delaySec: Int) = viewModelScope.launch { settingsRepository.updateDockAutoHideDelaySec(delaySec) }
    fun setAutoCreateButtonOnQuickSave(enabled: Boolean) = viewModelScope.launch { settingsRepository.updateAutoCreateButtonOnQuickSave(enabled) }
    fun setDefaultButtonAppearance(colorArgb: Long, sizeDp: Int, alpha: Float) = viewModelScope.launch {
        settingsRepository.updateDefaultButtonAppearance(colorArgb, sizeDp, alpha)
    }
    fun setPanelCollapsedByDefault(collapsed: Boolean) = viewModelScope.launch {
        settingsRepository.updatePanelCollapsedByDefault(collapsed)
    }

    // Direct Mode actions
    fun setPreferDirectMode(enabled: Boolean) = viewModelScope.launch {
        settingsRepository.updatePreferDirectMode(enabled)
    }

    fun setAutoFallbackOnDisconnect(enabled: Boolean) = viewModelScope.launch {
        settingsRepository.updateAutoFallbackOnDisconnect(enabled)
    }

    fun recordAccessibilityDisclosureConsent(
        version: Int = com.example.permissions.AccessibilityDisclosurePolicy.CURRENT_DISCLOSURE_VERSION
    ) = viewModelScope.launch {
        settingsRepository.recordAccessibilityDisclosureConsent(version = version)
    }

    fun notifyAccessibilityDisclosureDeclined() {
        emitMessage("Accessibility Service not enabled. You can still edit macros, use Overlay Pad recording, or activate Direct Mode.")
    }

    fun activateWithShizuku() {
        viewModelScope.launch {
            when (val res = directCoordinator.activateWithShizuku()) {
                is DirectConnectResult.Connected -> {
                    emitMessage("Direct Mode active via Shizuku (UID ${res.status.capabilities.helperUid}).")
                }
                is DirectConnectResult.Failed -> {
                    emitMessage(res.reason)
                }
            }
        }
    }

    fun requestShizukuPermission() {
        val requested = directCoordinator.shizukuManager.requestPermission()
        if (!requested) {
            emitMessage("Open Shizuku and start its service before granting permission.")
        }
    }

    fun openShizukuApp() {
        if (!directCoordinator.shizukuManager.openShizukuApp()) {
            emitMessage("Shizuku is not installed on this device.")
        }
    }

    fun startWirelessDiscovery() {
        directCoordinator.wirelessActivation.startDiscoveryAndRefresh()
    }

    fun stopWirelessDiscovery() {
        directCoordinator.wirelessDiscovery.stopDiscovery()
    }

    fun launchWirelessPairingNotificationAndSettings() {
        val posted = directCoordinator.showWirelessPairingNotification()
        val opened = directCoordinator.wirelessDiscovery.openDeveloperOptions()
        if (posted) {
            emitMessage("Pairing notification ready — pull down notifications after opening Pair with pairing code.")
        } else if (opened) {
            emitMessage("Enable notifications or return to MacroX to enter the 6-digit Wireless Debugging code.")
        } else {
            emitMessage("Open Settings > Developer Options > Wireless Debugging manually.")
        }
    }

    fun pairWirelessWithCode(
        code: String,
        manualPairingEndpoint: String? = null,
        manualConnectEndpoint: String? = null
    ) {
        viewModelScope.launch {
            when (
                val res = directCoordinator.pairWirelessAndActivate(
                    pairingCode = code,
                    manualPairingEndpoint = manualPairingEndpoint,
                    manualConnectEndpoint = manualConnectEndpoint,
                    updateNotification = false
                )
            ) {
                is DirectConnectResult.Connected -> {
                    emitMessage("Paired & activated Direct Mode (UID ${res.status.capabilities.helperUid}).")
                }
                is DirectConnectResult.Failed -> {
                    emitMessage(res.reason)
                }
            }
        }
    }

    fun reconnectWirelessDirect(manualConnectEndpoint: String? = null) {
        viewModelScope.launch {
            when (
                val res = directCoordinator.reconnectWirelessAndActivate(
                    manualConnectEndpoint = manualConnectEndpoint,
                    updateNotification = false
                )
            ) {
                is DirectConnectResult.Connected -> {
                    emitMessage("Reconnected Direct Helper via Wireless ADB (UID ${res.status.capabilities.helperUid}).")
                }
                is DirectConnectResult.Failed -> {
                    emitMessage(res.reason)
                }
            }
        }
    }

    fun openDeveloperOptions() {
        if (!directCoordinator.wirelessDiscovery.openDeveloperOptions()) {
            emitMessage("Open Settings > Developer Options > Wireless Debugging manually.")
        }
    }

    fun testDirectConnection() {
        viewModelScope.launch {
            val status = directCoordinator.testConnection()
            if (status.isActive) {
                emitMessage("Direct Helper connected (${status.channel.label}, UID ${status.capabilities.helperUid}, PID ${status.capabilities.helperPid}).")
            } else {
                emitMessage(status.statusSummary)
            }
        }
    }

    fun stopDirectHelper() {
        viewModelScope.launch {
            directCoordinator.stopDirectHelper()
            emitMessage("Direct Helper stopped. MacroX automatically fell back to standard mode.")
        }
    }

    fun notifyCopied(label: String) {
        emitMessage("Copied $label to clipboard.")
    }

    // --- In-App Automatic Update Actions ---

    fun checkForUpdatesManual() {
        updateCoordinator.checkForUpdatesManual()
    }

    fun startUpdateDownload() {
        updateCoordinator.startDownload()
    }

    fun cancelUpdateDownload() {
        updateCoordinator.cancelDownload()
    }

    fun installVerifiedUpdate() {
        updateCoordinator.installVerifiedUpdate()
    }

    fun openUpdateDialog() {
        updateCoordinator.openUpdateDialog()
    }

    fun dismissUpdateDialog() {
        updateCoordinator.dismissUpdateDialog()
    }

    fun openInstallPermissionSettings() {
        updateCoordinator.openInstallPermissionSettings()
    }

    fun dismissInstallPermissionDialog() {
        updateCoordinator.dismissInstallPermissionDialog()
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
