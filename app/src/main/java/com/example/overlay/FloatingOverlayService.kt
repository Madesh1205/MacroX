package com.example.overlay

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.Log
import android.util.TypedValue
import android.view.Choreographer
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.BuildConfig
import com.example.GameMacroApplication
import com.example.MainActivity
import com.example.R
import com.example.accessibility.AccessibilityServiceBridge
import com.example.accessibility.MotionCaptureToggleResult
import com.example.direct.ActivePlaybackBackend
import com.example.direct.ActiveRecordingPipeline
import com.example.direct.DirectConnectionState
import com.example.direct.DirectDockTouchFilter
import com.example.direct.DirectEngineStatus
import com.example.direct.DirectMultiHoldReleaseTracker
import com.example.direct.DirectTouchEventFrame
import com.example.direct.DockScreenBounds
import com.example.direct.HoldTriggerKey
import com.example.direct.RecordingFallbackHooks
import com.example.model.AppSettings
import com.example.model.DockEdge
import com.example.model.FloatingButtonConfig
import com.example.model.FloatingButtonTriggerMode
import com.example.model.MacroData
import com.example.model.RecordingMode
import com.example.model.RepeatMode
import com.example.playback.AccessibilityGestureBatchDispatcher
import com.example.playback.GestureScheduler
import com.example.playback.PlaybackState
import com.example.recording.LiveEchoOutcome
import com.example.recording.LiveTouchEchoCoordinator
import com.example.recording.OverlaySuspendResult
import com.example.recording.QuickSaveRecordingHandler
import com.example.recording.QuickSaveResult
import com.example.recording.RecordingStatus
import com.example.util.MacroFormatters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

enum class DockState {
    EDGE_TAB_HIDDEN,
    DOCK_IDLE,
    DOCK_DRAWER_OPEN,
    DOCK_RECORDING
}

object OverlayServiceState {
    private val _isMacroOverlayActive = MutableStateFlow(false)
    val isMacroOverlayActive: StateFlow<Boolean> = _isMacroOverlayActive.asStateFlow()

    private val _isRecordingOverlayActive = MutableStateFlow(false)
    val isRecordingOverlayActive: StateFlow<Boolean> = _isRecordingOverlayActive.asStateFlow()

    private val _dockState = MutableStateFlow(DockState.DOCK_IDLE)
    val dockState: StateFlow<DockState> = _dockState.asStateFlow()

    internal fun setMacroOverlayActive(active: Boolean) {
        _isMacroOverlayActive.value = active
    }

    internal fun setRecordingOverlayActive(active: Boolean) {
        _isRecordingOverlayActive.value = active
    }

    internal fun setDockState(state: DockState) {
        _dockState.value = state
    }
}

/**
 * Unified Foreground Service managing MacroX's floating gaming overlays:
 * 1. Sleek Unified Gaming Dock (Idle / Quick Drawer / Inline Recording / Translucent Edge Tab)
 * 2. Customizable Draggable Floating Macro Trigger Buttons
 * 3. Translucent Overlay Touch Pad (Android 10-15) & Android 14+ Accessibility Motion Capture
 */
class FloatingOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val container get() = (application as GameMacroApplication).container

    // Unified Dock window & views
    private var dockRootContainer: LinearLayout? = null
    private var dockParams: WindowManager.LayoutParams? = null
    private var dockState: DockState = DockState.DOCK_IDLE

    // Edge Tab view (shown in EDGE_TAB_HIDDEN)
    private var edgeTabView: LinearLayout? = null
    private var edgeTabIndicator: View? = null
    private var edgeTabChevron: ImageView? = null

    // Main Dock Card (shown in DOCK_IDLE, DOCK_DRAWER_OPEN, DOCK_RECORDING)
    private var dockCardContainer: LinearLayout? = null

    // Idle bar views
    private var idleBarRow: LinearLayout? = null
    private var idleHideIcon: ImageView? = null
    private var idlePlayBtn: ImageView? = null
    private var idleMacroChipLabel: TextView? = null
    private var idleMacroChipChevron: ImageView? = null
    private var idleRecordBtn: ImageView? = null
    private var idleButtonsToggleBtn: ImageView? = null
    private var idleDirectPill: TextView? = null

    // Quick Drawer views
    private var drawerContainer: LinearLayout? = null
    private var drawerSpeedRow: LinearLayout? = null
    private var drawerTurboChip: TextView? = null
    private var drawerLoopChip: TextView? = null
    private var drawerMacroListContainer: LinearLayout? = null

    // Inline Recording bar views
    private var recordingBarRow: LinearLayout? = null
    private var recStatusLabel: TextView? = null
    private var recToggleBtn: ImageView? = null
    private var recPassthroughBtn: TextView? = null
    private var recSaveBtn: ImageView? = null
    private var recCloseBtn: ImageView? = null

    // Full-screen Overlay Touch Pad (Android 10-15)
    private var touchPadView: TouchTrailOverlayView? = null
    private var touchPadParams: WindowManager.LayoutParams? = null

    // Floating trigger buttons
    private data class ManagedButtonView(
        val config: FloatingButtonConfig,
        val view: TextView,
        val params: WindowManager.LayoutParams,
        val touchController: HoldTriggerTouchController
    )

    private val floatingButtonViews = LinkedHashMap<Long, ManagedButtonView>()
    private var areMacroButtonsVisible: Boolean = true

    // Live reactive state cache
    private var cachedMacros: List<MacroData> = emptyList()
    private var cachedMacrosById: Map<Long, MacroData> = emptyMap()
    private var currentSettings: AppSettings = AppSettings()
    private var activeMacroId: Long? = null
    private var dockEdge: DockEdge = DockEdge.LEFT
    private var expandedDockX: Int = 16
    private var expandedDockY: Int = OverlayLayoutSafety.UNINITIALIZED_DOCK_POS_Y
    private var hasAppliedInitialDockPos: Boolean = false

    // Recording & Live Touch Echo state
    private var recMode: RecordingMode = RecordingMode.OVERLAY_CAPTURE
    private var isDirectPassiveRecording: Boolean = false
    private var isDirectCaptureStreaming: Boolean = false
    private var recShowTrails: Boolean = true
    private var isSavingRecording: Boolean = false
    private var lastToastErrorMessage: String? = null
    private var hasShownEchoA11yNotice: Boolean = false
    private var liveEchoSessionJob: Job? = null
    private var lastCaptureLayerMode: RecordingMode? = null
    private var lastCaptureLayerActive: Boolean? = null

    // Auto-hide & Hold-to-Repeat state
    private enum class DirectHoldMonitorState {
        IDLE,
        STARTING,
        ACTIVE
    }

    private var isDockDragging: Boolean = false
    private var isDockPlayHoldActive: Boolean = false
    private var isFloatingButtonHoldActive: Boolean = false
    private var isVolumeUpHoldActive: Boolean = false
    private var dockPlayHoldController: HoldTriggerTouchController? = null
    private val holdSessionCoordinator by lazy {
        HoldPlaybackSessionCoordinator(container.playbackEngine)
    }
    private val pressedHoldTriggers = LinkedHashSet<HoldTriggerKey>()
    private val directMultiHoldTracker = DirectMultiHoldReleaseTracker()
    private var directHoldMonitorJob: Job? = null
    @Volatile
    private var directHoldMonitorState: DirectHoldMonitorState = DirectHoldMonitorState.IDLE
    @Volatile
    private var isDirectHoldMonitorActive: Boolean = false
    private val directHoldSessionSeq = java.util.concurrent.atomic.AtomicLong(0L)

    // Coroutine observers
    private var dataObserverJob: Job? = null
    private var playbackObserverJob: Job? = null
    private var activePlaybacksObserverJob: Job? = null
    private var recTimerJob: Job? = null
    private var recStateObserverJob: Job? = null
    private var a11yDisconnectObserverJob: Job? = null
    private var directStatusObserverJob: Job? = null
    private var directCaptureControlJob: Job? = null
    private var directFrameConsumerJob: Job? = null
    private var directFrameChannel: Channel<DirectTouchEventFrame>? = null
    private val floatingButtonToggleController by lazy {
        FloatingMacroButtonToggleController(container.playbackEngine)
    }
    private val directDockTouchFilter = DirectDockTouchFilter()

    private val autoHideController: DockAutoHideController by lazy {
        DockAutoHideController(scope = serviceScope) {
            if (dockState == DockState.DOCK_IDLE && !isDockDragging && !isAnyHoldActive()) {
                snapAndHideToEdge()
            }
        }
    }

    private val liveTouchEchoCoordinator: LiveTouchEchoCoordinator by lazy {
        LiveTouchEchoCoordinator(
            dispatcher = AccessibilityGestureBatchDispatcher,
            suspendCapture = { suspendCaptureForEcho() },
            restoreCapture = { restoreCaptureAfterEcho() },
            onSuspendClock = { container.recordingEngine.suspendClockForEcho() },
            onResumeClock = { container.recordingEngine.resumeClockAfterEcho() }
        )
    }

    private val quickSaveHandler by lazy {
        QuickSaveRecordingHandler(
            buildSnapshot = { defaultName, speed, repeatMode, repeatCount ->
                container.recordingEngine.snapshotMacroForSave(
                    defaultName = defaultName,
                    defaultSpeed = speed,
                    repeatMode = repeatMode,
                    repeatCount = repeatCount
                )
            },
            persistMacro = { macro ->
                withContext(Dispatchers.IO) {
                    container.macroRepository.saveMacro(macro)
                }
            },
            onSelectSavedMacro = { savedId ->
                activeMacroId = savedId
                withContext(Dispatchers.IO) {
                    container.settingsRepository.updateActiveDockMacroId(savedId)
                }
            },
            onClearRecordingBuffers = {
                container.recordingEngine.completeSavedSession()
            },
            onAutoCreateFloatingButton = { savedId, savedMacro ->
                if (!currentSettings.autoCreateButtonOnQuickSave) {
                    false
                } else {
                    val (screenW, screenH) = getScreenDimensions()
                    val btnSizePx = dpToPx(currentSettings.defaultButtonSizeDp.coerceIn(48, 88))
                    val dockRect = getUnifiedDockScreenRect()?.let {
                        ScreenBox(it.left, it.top, it.right, it.bottom)
                    }
                    withContext(Dispatchers.IO) {
                        val existing = container.macroRepository.getAllFloatingButtonsOnce()
                        val planned = AutoButtonPlacementPlanner.buildAutoButtonForMacro(
                            macro = savedMacro.copy(id = savedId),
                            existingButtons = existing,
                            settings = currentSettings,
                            screenWidthPx = screenW,
                            screenHeightPx = screenH,
                            buttonSizePx = btnSizePx,
                            dockBox = dockRect,
                            safeMarginPx = dpToPx(12),
                            topSafeInsetPx = dpToPx(56),
                            bottomSafeInsetPx = dpToPx(72),
                            buttonGapPx = dpToPx(12)
                        )
                        if (planned != null) {
                            container.macroRepository.saveFloatingButton(planned) > 0L
                        } else {
                            false
                        }
                    }
                }
            }
        )
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        AccessibilityServiceBridge.registerEmergencyStopListener {
            serviceScope.launch {
                cancelAllActiveHoldTriggers()
                if (dockState == DockState.DOCK_RECORDING) {
                    container.recordingEngine.pauseRecording()
                    updateRecordingCaptureLayer()
                }
            }
        }
        AccessibilityServiceBridge.registerVolumeUpHoldListeners(
            onStart = {
                serviceScope.launch {
                    startVolumeUpHoldPlayback()
                }
            },
            onStop = {
                serviceScope.launch {
                    stopVolumeUpHoldPlayback()
                }
            }
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START_MACRO_OVERLAY

        when (action) {
            ACTION_STOP_ALL_PLAYBACK -> {
                cancelAllActiveHoldTriggers()
                container.playbackEngine.stopAll()
                if (!OverlayServiceState.isMacroOverlayActive.value &&
                    !OverlayServiceState.isRecordingOverlayActive.value
                ) {
                    stopSelfSafely()
                }
                return START_NOT_STICKY
            }

            ACTION_STOP_ALL_OVERLAYS -> {
                container.playbackEngine.stopAll()
                stopAllOverlaysAndShutdown()
                return START_NOT_STICKY
            }

            ACTION_STOP_MACRO_OVERLAY -> {
                container.playbackEngine.stopAll()
                stopAllOverlaysAndShutdown()
                return START_NOT_STICKY
            }

            ACTION_STOP_RECORDING_OVERLAY -> {
                exitRecordingMode(cancelSession = false)
                if (!OverlayServiceState.isMacroOverlayActive.value) {
                    stopAllOverlaysAndShutdown()
                } else {
                    startAsForeground(isRecording = false)
                }
                return START_NOT_STICKY
            }

            ACTION_EXPAND_DOCK -> {
                if (dockRootContainer != null && dockState == DockState.EDGE_TAB_HIDDEN) {
                    transitionDockState(DockState.DOCK_IDLE)
                }
                return START_NOT_STICKY
            }
        }

        val isRecordingAction = (action == ACTION_START_RECORDING_OVERLAY)
        if (!startAsForeground(isRecording = isRecordingAction)) {
            stopSelfSafely()
            return START_NOT_STICKY
        }

        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "Overlay permission missing; aborting overlay start")
            stopSelfSafely()
            return START_NOT_STICKY
        }

        when (action) {
            ACTION_START_MACRO_OVERLAY -> {
                val startHidden = intent?.getBooleanExtra(EXTRA_START_COLLAPSED, false) ?: false
                ensureUnifiedDockStarted(
                    initialState = if (startHidden) DockState.EDGE_TAB_HIDDEN else DockState.DOCK_IDLE
                )
            }

            ACTION_START_RECORDING_OVERLAY -> {
                val modeName = intent?.getStringExtra(EXTRA_RECORDING_MODE)
                val requestedMode = modeName?.let {
                    runCatching { RecordingMode.valueOf(it) }.getOrNull()
                } ?: currentSettings.preferredRecordingMode
                recShowTrails = intent?.getBooleanExtra(EXTRA_SHOW_TRAILS, currentSettings.showTouchTrails)
                    ?: currentSettings.showTouchTrails

                ensureUnifiedDockStarted(initialState = DockState.DOCK_RECORDING)
                enterRecordingMode(requestedMode)
            }
        }

        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val (width, height) = getScreenDimensions()
        container.recordingEngine.updateDisplayMetrics(width, height, newConfig.orientation)
        // H1 FIX: Propagate display size & rotation updates to active Direct Helper ProtocolBParser
        if (isDirectPassiveRecording && isDirectCaptureStreaming) {
            val rotation = currentDisplayRotation()
            serviceScope.launch(Dispatchers.IO) {
                runCatching {
                    container.directCoordinator.directEngine.updateDisplay(width, height, rotation)
                }
            }
        }

        dockRootContainer?.let { root ->
            dockParams?.let { params ->
                if (dockState == DockState.EDGE_TAB_HIDDEN) {
                    val tabW = dpToPx(EDGE_TAB_WIDTH_DP)
                    val tabH = dpToPx(EDGE_TAB_HEIGHT_DP)
                    params.x = if (dockEdge == DockEdge.LEFT) 0 else (width - tabW).coerceAtLeast(0)
                    params.y = params.y.coerceIn(dpToPx(24), (height - tabH - dpToPx(24)).coerceAtLeast(0))
                    expandedDockY = params.y
                } else {
                    params.x = params.x.coerceIn(0, (width - root.width.coerceAtLeast(dpToPx(220))).coerceAtLeast(0))
                    params.y = params.y.coerceIn(0, (height - root.height.coerceAtLeast(dpToPx(56))).coerceAtLeast(0))
                    expandedDockX = params.x
                    expandedDockY = params.y
                }
                safeUpdateViewLayout(root, params)
            }
        }

        floatingButtonViews.values.forEach { managed ->
            val sizePx = dpToPx(managed.config.sizeDp)
            managed.params.x = managed.params.x.coerceIn(0, (width - sizePx).coerceAtLeast(0))
            managed.params.y = managed.params.y.coerceIn(0, (height - sizePx).coerceAtLeast(0))
            safeUpdateViewLayout(managed.view, managed.params)
        }
    }

    override fun onDestroy() {
        autoHideController.cancelAll()
        liveEchoSessionJob?.cancel()
        liveEchoSessionJob = null
        container.recordingEngine.setOnGestureClusterCompleted(null)
        if (dockState == DockState.DOCK_RECORDING && !isSavingRecording) {
            container.recordingEngine.cancelSession()
        }
        cancelAllActiveHoldTriggers()
        floatingButtonToggleController.clearAll()
        container.playbackEngine.stopAll()
        dispatchDirectCancelPlaybackDetached()
        AccessibilityServiceBridge.registerEmergencyStopListener(null)
        AccessibilityServiceBridge.registerVolumeUpHoldListeners(null, null)
        AccessibilityServiceBridge.registerToolbarInterceptHandler(null, null)
        AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
        // HIGH-08: Teardown all overlay views and dispatch Direct Helper capture shutdown on
        // container.applicationScope BEFORE cancelling serviceScope so stopCapture() is never
        // cancelled mid-flight during Service.onDestroy().
        teardownAllOverlayViews()
        container.applicationScope.launch(Dispatchers.IO) {
            runCatching { container.settingsRepository.clearRuntimeSessionActive() }
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    // -------------------------------------------------------------------------
    // 1. UNIFIED DOCK LIFECYCLE & STATE MACHINE
    // -------------------------------------------------------------------------

    private fun ensureUnifiedDockStarted(initialState: DockState) {
        if (dockRootContainer == null) {
            areMacroButtonsVisible = true
            buildAndAttachUnifiedDock(initialState)
            OverlayServiceState.setMacroOverlayActive(true)
            startObservers()
        } else if (initialState == DockState.DOCK_IDLE && dockState == DockState.EDGE_TAB_HIDDEN) {
            transitionDockState(DockState.DOCK_IDLE)
        }
    }

    private fun startObservers() {
        dataObserverJob?.cancel()
        dataObserverJob = serviceScope.launch {
            combine(
                container.macroRepository.enabledFloatingButtons,
                container.macroRepository.allMacros,
                container.settingsRepository.settingsFlow
            ) { buttons, macros, settings ->
                Triple(buttons, macros, settings)
            }.collect { (buttons, macros, settings) ->
                val prevSettings = currentSettings
                currentSettings = settings
                recShowTrails = settings.showTouchTrails
                cachedMacros = macros
                cachedMacrosById = macros.associateBy { it.id }

                if (!hasAppliedInitialDockPos) {
                    hasAppliedInitialDockPos = true
                    dockEdge = settings.dockEdge
                    expandedDockX = settings.dockPosX
                    expandedDockY = settings.dockPosY
                    applyDockWindowPositionForState(dockState)
                }

                // Keep active macro valid; default to persisted ID or most recent macro
                val persistedId = settings.activeDockMacroId
                activeMacroId = when {
                    activeMacroId != null && cachedMacrosById.containsKey(activeMacroId) -> activeMacroId
                    persistedId != null && cachedMacrosById.containsKey(persistedId) -> persistedId
                    macros.isNotEmpty() -> macros.first().id
                    else -> null
                }

                syncFloatingButtons(buttons)
                refreshDockActiveMacroAndControls()
                if (prevSettings.dockAutoHideDelaySec != settings.dockAutoHideDelaySec) {
                    syncAutoHideConditions()
                }
                if (dockState == DockState.DOCK_DRAWER_OPEN ||
                    prevSettings.defaultPlaybackSpeed != settings.defaultPlaybackSpeed ||
                    prevSettings.turboZeroGapEnabled != settings.turboZeroGapEnabled ||
                    prevSettings.defaultRepeatMode != settings.defaultRepeatMode
                ) {
                    refreshDrawerContents()
                }
            }
        }

        playbackObserverJob?.cancel()
        playbackObserverJob = serviceScope.launch {
            container.playbackEngine.state.collect { state ->
                updatePlaybackIndicators(state)
                updateButtonHighlights()
                when (state) {
                    is PlaybackState.Error -> {
                        if (state.message != lastToastErrorMessage) {
                            lastToastErrorMessage = state.message
                            Toast.makeText(this@FloatingOverlayService, state.message, Toast.LENGTH_SHORT).show()
                        }
                    }
                    PlaybackState.Idle, is PlaybackState.Playing, is PlaybackState.Paused -> {
                        lastToastErrorMessage = null
                    }
                    is PlaybackState.Interrupted -> {
                        Toast.makeText(
                            this@FloatingOverlayService,
                            state.reason,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }

        activePlaybacksObserverJob?.cancel()
        activePlaybacksObserverJob = serviceScope.launch {
            container.playbackEngine.activePlaybacks.collect { activeMap ->
                reconcileFinishedHoldTriggers(activeMap.keys)
                syncDirectHoldMonitorState()
                updateButtonHighlights()
                serviceScope.launch(Dispatchers.IO) {
                    runCatching {
                        val firstActive = activeMap.values.firstOrNull()
                        if (firstActive != null) {
                            container.settingsRepository.markRuntimeSessionActive("PLAYBACK", firstActive.macroName)
                        } else if (dockState != DockState.DOCK_RECORDING) {
                            container.settingsRepository.clearRuntimeSessionActive()
                        }
                    }
                }
            }
        }

        a11yDisconnectObserverJob?.cancel()
        a11yDisconnectObserverJob = serviceScope.launch {
            var wasConnected = AccessibilityServiceBridge.isConnected.value
            AccessibilityServiceBridge.isConnected.collect { connected ->
                if (wasConnected && !connected) {
                    cancelAllActiveHoldTriggers()
                    if (dockState == DockState.DOCK_RECORDING &&
                        !isDirectPassiveRecording &&
                        recMode == RecordingMode.ACCESSIBILITY_MOTION &&
                        container.recordingEngine.state.value.status == RecordingStatus.RECORDING
                    ) {
                        container.recordingEngine.pauseRecording()
                        updateRecordingCaptureLayer()
                        Toast.makeText(
                            this@FloatingOverlayService,
                            "Accessibility Service disconnected — recording paused.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    if (container.playbackEngine.isPlayingAny() &&
                        container.playbackRouter.activeBackend() != ActivePlaybackBackend.DIRECT_INJECTION
                    ) {
                        container.playbackEngine.stopAll()
                        Toast.makeText(
                            this@FloatingOverlayService,
                            "Accessibility Service disconnected — playback stopped.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                wasConnected = connected
            }
        }

        directStatusObserverJob?.cancel()
        directStatusObserverJob = serviceScope.launch {
            var wasDirectActive = container.directCoordinator.engineStatus.value.isActive
            container.directCoordinator.engineStatus.collect { directStatus ->
                updateDirectStatusPill(directStatus)
                if (wasDirectActive && !directStatus.isActive) {
                    if (directHoldMonitorState != DirectHoldMonitorState.IDLE) {
                        stopAllHardwareMonitoredScreenHolds()
                    }
                    if (isDirectPassiveRecording && dockState == DockState.DOCK_RECORDING) {
                        isDirectPassiveRecording = false
                        stopDirectPassiveCaptureAsync()
                        val useOverlayFallback = currentSettings.autoFallbackOnDisconnect
                        val fallbackMode = if (useOverlayFallback) RecordingMode.OVERLAY_CAPTURE else null
                        if (useOverlayFallback) {
                            recMode = RecordingMode.OVERLAY_CAPTURE
                        }
                        val preservedCount = container.recordingRouter.handleDirectDisconnectDuringRecording(
                            recordingEngine = container.recordingEngine,
                            fallbackMode = fallbackMode,
                            hooks = if (useOverlayFallback) recordingFallbackHooks else null
                        )
                        lastCaptureLayerMode = null
                        lastCaptureLayerActive = false
                        updateRecordingCaptureLayer()
                        val disconnectMsg = if (useOverlayFallback) {
                            "Direct Mode disconnected — paused ($preservedCount gestures preserved). Switched to Overlay Pad fallback — tap ● to continue."
                        } else {
                            "Direct Mode disconnected — paused ($preservedCount gestures preserved). Save now or reactivate Direct Helper."
                        }
                        Toast.makeText(
                            this@FloatingOverlayService,
                            disconnectMsg,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                wasDirectActive = directStatus.isActive
            }
        }
    }

    private fun stopAllOverlaysAndShutdown() {
        autoHideController.cancelAll()
        liveEchoSessionJob?.cancel()
        liveEchoSessionJob = null
        stopDirectPassiveCaptureAsync()
        isDirectPassiveRecording = false
        container.recordingEngine.setOnGestureClusterCompleted(null)
        cancelAllActiveHoldTriggers()
        floatingButtonToggleController.clearAll()
        container.playbackEngine.stopAll()
        dispatchDirectCancelPlaybackDetached()
        AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
        AccessibilityServiceBridge.registerToolbarInterceptHandler(null, null)
        if (dockState == DockState.DOCK_RECORDING && !isSavingRecording) {
            container.recordingEngine.cancelSession()
        }
        teardownAllOverlayViews()
        stopSelfSafely()
    }

    private fun teardownAllOverlayViews() {
        autoHideController.cancelAll()
        liveEchoSessionJob?.cancel()
        liveEchoSessionJob = null

        // Cancel in-flight observer & capture-start jobs BEFORE dispatching detached stopCapture()
        // so teardown cannot cancel the helper stop command.
        dataObserverJob?.cancel()
        dataObserverJob = null
        playbackObserverJob?.cancel()
        playbackObserverJob = null
        activePlaybacksObserverJob?.cancel()
        activePlaybacksObserverJob = null
        recTimerJob?.cancel()
        recTimerJob = null
        recStateObserverJob?.cancel()
        recStateObserverJob = null
        a11yDisconnectObserverJob?.cancel()
        a11yDisconnectObserverJob = null
        directStatusObserverJob?.cancel()
        directStatusObserverJob = null
        directCaptureControlJob?.cancel()
        directCaptureControlJob = null

        stopDirectPassiveCaptureAsync()
        isDirectPassiveRecording = false
        container.recordingEngine.setOnGestureClusterCompleted(null)
        cancelAllActiveHoldTriggers()

        touchPadView?.let { safeRemoveView(it) }
        touchPadView = null
        touchPadParams = null

        floatingButtonViews.values.forEach {
            it.touchController.onExternalCancel()
            safeRemoveView(it.view)
        }
        floatingButtonViews.clear()

        dockPlayHoldController?.onExternalCancel()
        dockPlayHoldController = null

        dockRootContainer?.let { safeRemoveView(it) }
        dockRootContainer = null
        dockParams = null
        edgeTabView = null
        edgeTabIndicator = null
        edgeTabChevron = null
        dockCardContainer = null
        idleBarRow = null
        idleHideIcon = null
        idlePlayBtn = null
        idleMacroChipLabel = null
        idleMacroChipChevron = null
        idleRecordBtn = null
        idleButtonsToggleBtn = null
        idleDirectPill = null
        drawerContainer = null
        drawerSpeedRow = null
        drawerTurboChip = null
        drawerLoopChip = null
        drawerMacroListContainer = null
        recordingBarRow = null
        recStatusLabel = null
        recToggleBtn = null
        recPassthroughBtn = null
        recSaveBtn = null
        recCloseBtn = null

        OverlayServiceState.setRecordingOverlayActive(false)
        OverlayServiceState.setMacroOverlayActive(false)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildAndAttachUnifiedDock(initialState: DockState) {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            // Prevent accidental pass-through to the game when touching dock padding/margins
            setOnTouchListener { _, _ -> true }
        }

        // 1. Translucent Edge Tab (EDGE_TAB_HIDDEN)
        val tab = buildEdgeTabView()
        edgeTabView = tab
        root.addView(tab)

        // 2. Sleek Gaming Dock Card (DOCK_IDLE / DOCK_DRAWER_OPEN / DOCK_RECORDING)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            setOnTouchListener { _, _ -> true }
            background = roundedDrawable(
                fillColor = COLOR_DOCK_BG,
                strokeColor = COLOR_BORDER_IDLE,
                strokeWidthPx = dpToPx(1.25f),
                cornerRadiusPx = dpToPx(22f).toFloat()
            )
            setPadding(dpToPx(6), dpToPx(5), dpToPx(6), dpToPx(5))
        }
        dockCardContainer = card

        // 2a. Idle Row
        val idleRow = buildIdleBarRow(root)
        idleBarRow = idleRow
        card.addView(idleRow)

        // 2b. Inline Recording Row
        val recRow = buildRecordingBarRow(root)
        recordingBarRow = recRow
        card.addView(recRow)

        // 2c. Compact Quick Drawer (attached inside card below Idle Row)
        val drawer = buildQuickDrawer()
        drawerContainer = drawer
        card.addView(drawer)

        root.addView(card)

        val params = createOverlayLayoutParams(x = expandedDockX, y = expandedDockY)
        dockRootContainer = root
        dockParams = params

        // Attach edge-tab drag + tap-to-expand
        attachEdgeTabBehavior(tab, root, params)

        safeAddView(root, params)
        transitionDockState(initialState)
    }

    private fun buildEdgeTabView(): LinearLayout {
        val tabW = dpToPx(EDGE_TAB_WIDTH_DP)
        val tabH = dpToPx(EDGE_TAB_HEIGHT_DP)
        val tab = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(tabW, tabH)
            alpha = EDGE_TAB_IDLE_ALPHA
            isClickable = true
        }

        val indicator = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dpToPx(3), dpToPx(18))
            background = roundedDrawable(
                fillColor = COLOR_ELECTRIC_PURPLE,
                strokeColor = Color.TRANSPARENT,
                strokeWidthPx = 0,
                cornerRadiusPx = dpToPx(2f).toFloat()
            )
        }
        edgeTabIndicator = indicator

        val chevron = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dpToPx(14), dpToPx(14)).apply {
                topMargin = dpToPx(2)
            }
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setImageDrawable(DockIconDrawable(DockIconType.CHEVRON_RIGHT, COLOR_TEXT_PRIMARY, dpToPx(14)))
        }
        edgeTabChevron = chevron

        tab.addView(indicator)
        tab.addView(chevron)
        updateEdgeTabShape()
        return tab
    }

    private fun buildIdleBarRow(rootForDrag: View): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val grip = ImageView(this).apply {
            val w = dpToPx(22)
            val h = dpToPx(34)
            layoutParams = LinearLayout.LayoutParams(w, h)
            scaleType = ImageView.ScaleType.CENTER
            setImageDrawable(DockIconDrawable(DockIconType.DRAG_GRIP, COLOR_TEXT_MUTED, dpToPx(16)))
            contentDescription = "Drag dock"
        }

        val hideBtn = makeCircleIconButton(
            icon = DockIconType.CHEVRON_LEFT,
            bgColor = COLOR_SURFACE_ELEVATED,
            iconColor = COLOR_TEXT_SECONDARY,
            contentDesc = "Hide dock to screen edge"
        ) {
            snapAndHideToEdge()
        }
        idleHideIcon = hideBtn

        val playBtn = makeCircleIconButton(
            icon = DockIconType.PLAY,
            bgColor = COLOR_ELECTRIC_PURPLE,
            iconColor = COLOR_TEXT_PRIMARY,
            contentDesc = "Play or hold to repeat active macro"
        ) {
            // Handled by dockPlayHoldController touch listener below
        }
        val playHoldController = HoldTriggerTouchController(
            scope = serviceScope,
            isDraggable = false,
            touchSlopPx = dpToPx(8),
            holdStartDelayMs = 0L,
            isHoldModeEnabled = { isDockPlayInHoldMode() },
            onTap = {
                autoHideController.onUserInteraction()
                onDockPlayOrStopClicked()
            },
            onHoldStart = {
                isDockPlayHoldActive = true
                syncAutoHideConditions()
                pressedHoldTriggers.add(HoldTriggerKey.DockPlay)
                directMultiHoldTracker.registerTrigger(
                    key = HoldTriggerKey.DockPlay,
                    bounds = getViewScreenBounds(playBtn),
                    marginPx = dpToPx(36f).toFloat()
                )
                syncDirectHoldMonitorState()
                runWhenHardwareHoldMonitorReady(HoldTriggerKey.DockPlay) {
                    startDockHoldPlayback(fromScreenTouchHold = true)
                }
            },
            onHoldStop = {
                pressedHoldTriggers.remove(HoldTriggerKey.DockPlay)
                directMultiHoldTracker.unregisterTrigger(HoldTriggerKey.DockPlay)
                isDockPlayHoldActive = false
                holdSessionCoordinator.onDockHoldStopped()
                syncDirectHoldMonitorState()
                syncAutoHideConditions()
                updateButtonHighlights()
            },
            onVisualHoldChanged = { holding ->
                updateDockPlayHoldVisual(holding)
            },
            shouldIgnoreActionCancelWhileHolding = { isDirectHoldMonitorActive },
            onPressDown = {
                if (isDockPlayInHoldMode()) {
                    pressedHoldTriggers.add(HoldTriggerKey.DockPlay)
                    directMultiHoldTracker.registerTrigger(
                        key = HoldTriggerKey.DockPlay,
                        bounds = getViewScreenBounds(playBtn),
                        marginPx = dpToPx(36f).toFloat()
                    )
                    syncDirectHoldMonitorState()
                }
            },
            onPressEndedWithoutHold = {
                pressedHoldTriggers.remove(HoldTriggerKey.DockPlay)
                directMultiHoldTracker.unregisterTrigger(HoldTriggerKey.DockPlay)
                syncDirectHoldMonitorState()
            }
        )
        dockPlayHoldController = playHoldController
        playBtn.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> playHoldController.onActionDown(event.rawX, event.rawY)
                MotionEvent.ACTION_MOVE -> playHoldController.onActionMove(event.rawX, event.rawY)
                MotionEvent.ACTION_UP -> playHoldController.onActionUp()
                MotionEvent.ACTION_CANCEL -> playHoldController.onActionCancel()
            }
            true
        }
        idlePlayBtn = playBtn

        // Compact active macro + speed chip that toggles Quick Drawer
        val chip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            background = roundedDrawable(
                fillColor = COLOR_SURFACE_SECONDARY,
                strokeColor = COLOR_SURFACE_DIVIDER,
                strokeWidthPx = dpToPx(1f),
                cornerRadiusPx = dpToPx(17f).toFloat()
            )
            setPadding(dpToPx(10), dpToPx(6), dpToPx(8), dpToPx(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dpToPx(34)
            ).apply {
                marginStart = dpToPx(5)
                marginEnd = dpToPx(5)
            }
            setOnClickListener {
                val next = if (dockState == DockState.DOCK_DRAWER_OPEN) {
                    DockState.DOCK_IDLE
                } else {
                    DockState.DOCK_DRAWER_OPEN
                }
                transitionDockState(next)
            }
        }

        val chipLabel = TextView(this).apply {
            text = "No Macro · 1x"
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dpToPx(116)
        }
        idleMacroChipLabel = chipLabel

        val chipChevron = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dpToPx(14), dpToPx(14)).apply {
                marginStart = dpToPx(4)
            }
            setImageDrawable(DockIconDrawable(DockIconType.CHEVRON_DOWN, COLOR_BRIGHT_PURPLE, dpToPx(14)))
        }
        idleMacroChipChevron = chipChevron

        chip.addView(chipLabel)
        chip.addView(chipChevron)

        val recBtn = makeCircleIconButton(
            icon = DockIconType.RECORD,
            bgColor = COLOR_CRIMSON_SUBTLE,
            iconColor = COLOR_STATUS_ERROR,
            contentDesc = "Record new macro"
        ) {
            enterRecordingMode(currentSettings.preferredRecordingMode)
        }
        idleRecordBtn = recBtn

        val btnsToggle = makeCircleIconButton(
            icon = DockIconType.BUTTONS,
            bgColor = COLOR_SURFACE_ELEVATED,
            iconColor = COLOR_BRIGHT_PURPLE,
            contentDesc = "Toggle floating trigger buttons"
        ) {
            autoHideController.onUserInteraction()
            areMacroButtonsVisible = !areMacroButtonsVisible
            applyFloatingButtonsVisibility()
            refreshButtonsToggleIcon()
            Toast.makeText(
                this,
                if (areMacroButtonsVisible) "Floating buttons shown" else "Floating buttons hidden",
                Toast.LENGTH_SHORT
            ).show()
        }
        idleButtonsToggleBtn = btnsToggle

        val directPill = TextView(this).apply {
            text = "STD"
            setTextColor(COLOR_TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            isClickable = true
            contentDescription = "Direct Mode status — open Activation Center"
            background = roundedDrawable(
                fillColor = COLOR_SURFACE_SECONDARY,
                strokeColor = COLOR_SURFACE_DIVIDER,
                strokeWidthPx = dpToPx(1f),
                cornerRadiusPx = dpToPx(12f).toFloat()
            )
            setPadding(dpToPx(7), dpToPx(4), dpToPx(7), dpToPx(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dpToPx(26)
            ).apply {
                marginStart = dpToPx(5)
            }
            visibility = if (BuildConfig.DIRECT_MODE_ENABLED) View.VISIBLE else View.GONE
            setOnClickListener {
                autoHideController.onUserInteraction()
                openActivationCenterFromDock()
            }
        }
        idleDirectPill = directPill
        updateDirectStatusPill(container.directCoordinator.engineStatus.value)

        row.addView(grip)
        row.addView(hideBtn)
        row.addView(spacer(dpToPx(5)))
        row.addView(playBtn)
        row.addView(chip)
        row.addView(recBtn)
        if (BuildConfig.DIRECT_MODE_ENABLED) {
            row.addView(directPill)
        }
        row.addView(spacer(dpToPx(5)))
        row.addView(btnsToggle)

        // Attach drag on grip after dockParams exists via post-binding or direct wrapper
        grip.setOnTouchListener(createDockDragListener(rootForDrag))
        return row
    }

    private fun updateDirectStatusPill(status: DirectEngineStatus) {
        val pill = idleDirectPill ?: return
        when (status.state) {
            DirectConnectionState.ACTIVE -> {
                pill.text = "DIRECT"
                pill.setTextColor(COLOR_STATUS_SUCCESS)
                pill.background = roundedDrawable(
                    fillColor = Color.argb(38, 34, 197, 94),
                    strokeColor = COLOR_STATUS_SUCCESS,
                    strokeWidthPx = dpToPx(1f),
                    cornerRadiusPx = dpToPx(12f).toFloat()
                )
            }
            DirectConnectionState.FALLBACK_DISCONNECTED -> {
                pill.text = "FALLBK"
                pill.setTextColor(COLOR_STATUS_WARNING)
                pill.background = roundedDrawable(
                    fillColor = Color.argb(34, 245, 158, 11),
                    strokeColor = COLOR_STATUS_WARNING,
                    strokeWidthPx = dpToPx(1f),
                    cornerRadiusPx = dpToPx(12f).toFloat()
                )
            }
            else -> {
                pill.text = "STD"
                pill.setTextColor(COLOR_TEXT_MUTED)
                pill.background = roundedDrawable(
                    fillColor = COLOR_SURFACE_SECONDARY,
                    strokeColor = COLOR_SURFACE_DIVIDER,
                    strokeWidthPx = dpToPx(1f),
                    cornerRadiusPx = dpToPx(12f).toFloat()
                )
            }
        }
    }

    private fun openActivationCenterFromDock() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_OPEN_ACTIVATION_CENTER, true)
        }
        runCatching { startActivity(intent) }
    }

    private fun buildRecordingBarRow(rootForDrag: View): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }

        val grip = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dpToPx(22), dpToPx(34))
            scaleType = ImageView.ScaleType.CENTER
            setImageDrawable(DockIconDrawable(DockIconType.DRAG_GRIP, COLOR_TEXT_MUTED, dpToPx(16)))
            setOnTouchListener(createDockDragListener(rootForDrag))
        }

        val statusTv = TextView(this).apply {
            text = "0.0s · 0"
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dpToPx(4), 0, dpToPx(6), 0)
        }
        recStatusLabel = statusTv

        val recToggle = makeCircleIconButton(
            icon = DockIconType.RECORD,
            bgColor = COLOR_STATUS_ERROR,
            iconColor = COLOR_TEXT_PRIMARY,
            contentDesc = "Start or pause recording"
        ) {
            onRecToggleClicked()
        }
        recToggleBtn = recToggle

        val passBtn = TextView(this).apply {
            text = "GAME"
            setTextColor(COLOR_BRIGHT_PURPLE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isClickable = true
            background = roundedDrawable(
                fillColor = COLOR_SURFACE_ELEVATED,
                strokeColor = COLOR_SURFACE_DIVIDER,
                strokeWidthPx = dpToPx(1f),
                cornerRadiusPx = dpToPx(17f).toFloat()
            )
            setPadding(dpToPx(9), dpToPx(6), dpToPx(9), dpToPx(6))
            minHeight = dpToPx(34)
            setOnClickListener {
                if (isDirectPassiveRecording) {
                    if (container.recordingEngine.state.value.status == RecordingStatus.RECORDING) {
                        container.recordingEngine.pauseRecording()
                    } else {
                        val (w, h) = getScreenDimensions()
                        container.recordingEngine.startRecording(w, h, resources.configuration.orientation)
                    }
                } else if (recMode == RecordingMode.OVERLAY_CAPTURE) {
                    container.recordingEngine.togglePassthrough()
                } else {
                    if (container.recordingEngine.state.value.status == RecordingStatus.RECORDING) {
                        container.recordingEngine.pauseRecording()
                    } else {
                        val (w, h) = getScreenDimensions()
                        container.recordingEngine.startRecording(w, h, resources.configuration.orientation)
                    }
                }
                updateRecordingCaptureLayer()
            }
        }
        recPassthroughBtn = passBtn

        val saveBtn = makeCircleIconButton(
            icon = DockIconType.CHECK,
            bgColor = COLOR_STATUS_SUCCESS,
            iconColor = COLOR_OBSIDIAN,
            contentDesc = "Quick save macro"
        ) {
            onRecQuickSaveClicked()
        }
        recSaveBtn = saveBtn

        val cancelBtn = makeCircleIconButton(
            icon = DockIconType.CLOSE,
            bgColor = COLOR_CRIMSON_SUBTLE,
            iconColor = COLOR_STATUS_ERROR,
            contentDesc = "Cancel recording"
        ) {
            onRecCancelClicked()
        }
        recCloseBtn = cancelBtn

        row.addView(grip)
        row.addView(statusTv)
        row.addView(recToggle)
        row.addView(spacer(dpToPx(5)))
        row.addView(passBtn)
        row.addView(spacer(dpToPx(5)))
        row.addView(saveBtn)
        row.addView(spacer(dpToPx(5)))
        row.addView(cancelBtn)

        return row
    }

    private fun buildQuickDrawer(): LinearLayout {
        val drawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            isClickable = true
            setOnTouchListener { _, _ -> true }
            setPadding(dpToPx(4), dpToPx(8), dpToPx(4), dpToPx(4))
        }

        // Divider
        drawer.addView(
            View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dpToPx(1f).coerceAtLeast(1)
                ).apply { bottomMargin = dpToPx(8) }
                setBackgroundColor(COLOR_SURFACE_DIVIDER)
            }
        )

        // Speed Presets Row (1x, 2x, 5x, 10x, 20x)
        val speedRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dpToPx(6) }
        }
        drawerSpeedRow = speedRow
        drawer.addView(speedRow)

        // Turbo Zero-Gap + Loop Mode Row
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dpToPx(8) }
        }

        val turboChip = makePillChip("⚡ TURBO OFF", false) {
            val next = !currentSettings.turboZeroGapEnabled
            currentSettings = currentSettings.copy(turboZeroGapEnabled = next)
            refreshDrawerContents()
            refreshDockActiveMacroAndControls()
            serviceScope.launch(Dispatchers.IO) {
                container.settingsRepository.updateTurboZeroGapEnabled(next)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dpToPx(32), 1f)
        }
        drawerTurboChip = turboChip

        val loopChip = makePillChip("1x ONCE", false) {
            val nextMode = when (currentSettings.defaultRepeatMode) {
                RepeatMode.ONCE -> RepeatMode.INFINITE
                RepeatMode.INFINITE -> RepeatMode.HOLD_TO_REPEAT
                RepeatMode.HOLD_TO_REPEAT -> RepeatMode.ONCE
                RepeatMode.COUNT -> RepeatMode.INFINITE
            }
            currentSettings = currentSettings.copy(defaultRepeatMode = nextMode)
            refreshDrawerContents()
            refreshDockActiveMacroAndControls()
            serviceScope.launch(Dispatchers.IO) {
                container.settingsRepository.updateDefaultRepeatMode(nextMode)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dpToPx(32), 1f).apply {
                marginStart = dpToPx(6)
            }
        }
        drawerLoopChip = loopChip

        modeRow.addView(turboChip)
        modeRow.addView(loopChip)
        drawer.addView(modeRow)

        // Scrollable Saved Macros Picker
        val macroScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dpToPx(8) }
            isVerticalScrollBarEnabled = true
        }
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        drawerMacroListContainer = listContainer
        macroScroll.addView(listContainer)
        drawer.addView(macroScroll)

        // Footer Controls: STOP ALL | APP | CLOSE
        val footerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val stopAllBtn = TextView(this).apply {
            text = "STOP ALL"
            setTextColor(COLOR_TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isClickable = true
            background = roundedDrawable(COLOR_STATUS_ERROR, Color.TRANSPARENT, 0, dpToPx(10f).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, dpToPx(32), 1.3f)
            setOnClickListener {
                cancelAllActiveHoldTriggers()
                container.playbackEngine.stopAll()
            }
        }

        val appBtn = TextView(this).apply {
            text = "APP"
            setTextColor(COLOR_BRIGHT_PURPLE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isClickable = true
            background = roundedDrawable(COLOR_SURFACE_ELEVATED, COLOR_SURFACE_DIVIDER, dpToPx(1f), dpToPx(10f).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, dpToPx(32), 0.8f).apply {
                marginStart = dpToPx(6)
            }
            setOnClickListener {
                transitionDockState(DockState.DOCK_IDLE)
                openMainApp(openSaveDialog = false)
            }
        }

        val closeBtn = TextView(this).apply {
            text = "CLOSE"
            setTextColor(COLOR_STATUS_ERROR)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            isClickable = true
            background = roundedDrawable(COLOR_CRIMSON_SUBTLE, Color.TRANSPARENT, 0, dpToPx(10f).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, dpToPx(32), 0.9f).apply {
                marginStart = dpToPx(6)
            }
            setOnClickListener {
                stopAllOverlaysAndShutdown()
            }
        }

        footerRow.addView(stopAllBtn)
        footerRow.addView(appBtn)
        footerRow.addView(closeBtn)
        drawer.addView(footerRow)

        refreshDrawerContents()
        return drawer
    }

    private fun transitionDockState(newState: DockState) {
        dockState = newState
        OverlayServiceState.setDockState(newState)
        OverlayServiceState.setRecordingOverlayActive(newState == DockState.DOCK_RECORDING)

        when (newState) {
            DockState.EDGE_TAB_HIDDEN -> {
                edgeTabView?.visibility = View.VISIBLE
                dockCardContainer?.visibility = View.GONE
                drawerContainer?.visibility = View.GONE
                updateEdgeTabShape()
            }

            DockState.DOCK_IDLE -> {
                edgeTabView?.visibility = View.GONE
                dockCardContainer?.visibility = View.VISIBLE
                idleBarRow?.visibility = View.VISIBLE
                recordingBarRow?.visibility = View.GONE
                drawerContainer?.visibility = View.GONE
                idleMacroChipChevron?.setImageDrawable(
                    DockIconDrawable(DockIconType.CHEVRON_DOWN, COLOR_BRIGHT_PURPLE, dpToPx(14))
                )
            }

            DockState.DOCK_DRAWER_OPEN -> {
                edgeTabView?.visibility = View.GONE
                dockCardContainer?.visibility = View.VISIBLE
                idleBarRow?.visibility = View.VISIBLE
                recordingBarRow?.visibility = View.GONE
                drawerContainer?.visibility = View.VISIBLE
                idleMacroChipChevron?.setImageDrawable(
                    DockIconDrawable(DockIconType.CHEVRON_UP, COLOR_BRIGHT_PURPLE, dpToPx(14))
                )
                refreshDrawerContents()
            }

            DockState.DOCK_RECORDING -> {
                edgeTabView?.visibility = View.GONE
                dockCardContainer?.visibility = View.VISIBLE
                idleBarRow?.visibility = View.GONE
                drawerContainer?.visibility = View.GONE
                recordingBarRow?.visibility = View.VISIBLE
            }
        }

        updateDockCardBorder()
        applyDockWindowPositionForState(newState)
        applyFloatingButtonsVisibility()
        refreshDockActiveMacroAndControls()
        syncAutoHideConditions()
    }

    private fun snapAndHideToEdge() {
        val (screenW, _) = getScreenDimensions()
        val currentX = dockParams?.x ?: expandedDockX
        val barWidth = dockRootContainer?.width?.takeIf { it > 0 } ?: dpToPx(240)
        val centerX = currentX + barWidth / 2
        dockEdge = if (centerX <= screenW / 2) DockEdge.LEFT else DockEdge.RIGHT
        expandedDockX = currentX
        expandedDockY = dockParams?.y ?: expandedDockY
        persistDockPosition()
        transitionDockState(DockState.EDGE_TAB_HIDDEN)
    }

    private fun getStatusBarHeightPx(): Int {
        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) resources.getDimensionPixelSize(resId) else dpToPx(28)
    }

    private fun applyDockWindowPositionForState(state: DockState) {
        val root = dockRootContainer ?: return
        val params = dockParams ?: return
        val (screenW, screenH) = getScreenDimensions()
        val density = resources.displayMetrics.density
        val statusBarPx = getStatusBarHeightPx()

        if (state == DockState.EDGE_TAB_HIDDEN) {
            val tabW = dpToPx(EDGE_TAB_WIDTH_DP)
            val tabH = dpToPx(EDGE_TAB_HEIGHT_DP)
            val (_, resolvedY) = OverlayLayoutSafety.resolveSafeDockCoordinates(
                settings = currentSettings.copy(dockEdge = dockEdge, dockPosX = expandedDockX, dockPosY = expandedDockY),
                screenWidthPx = screenW,
                screenHeightPx = screenH,
                density = density,
                dockWidthPx = tabW,
                dockHeightPx = tabH,
                statusBarHeightPx = statusBarPx
            )
            params.x = if (dockEdge == DockEdge.LEFT) 0 else (screenW - tabW).coerceAtLeast(0)
            params.y = resolvedY
            expandedDockY = resolvedY
        } else {
            val estWidth = if (state == DockState.DOCK_DRAWER_OPEN) dpToPx(276) else dpToPx(264)
            val estHeight = if (state == DockState.DOCK_DRAWER_OPEN) dpToPx(290) else dpToPx(56)
            val (resolvedX, resolvedY) = OverlayLayoutSafety.resolveSafeDockCoordinates(
                settings = currentSettings.copy(dockEdge = dockEdge, dockPosX = expandedDockX, dockPosY = expandedDockY),
                screenWidthPx = screenW,
                screenHeightPx = screenH,
                density = density,
                dockWidthPx = estWidth,
                dockHeightPx = estHeight,
                statusBarHeightPx = statusBarPx
            )
            params.x = resolvedX
            params.y = resolvedY
            expandedDockX = resolvedX
            expandedDockY = resolvedY
        }
        safeUpdateViewLayout(root, params)
    }

    private fun updateEdgeTabShape() {
        val tab = edgeTabView ?: return
        val r = dpToPx(12f).toFloat()
        val radii = if (dockEdge == DockEdge.LEFT) {
            floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        } else {
            floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        }
        val st = container.playbackEngine.state.value
        val isPlaying = st is PlaybackState.Playing
        val isPaused = st is PlaybackState.Paused
        tab.alpha = if (isPlaying || isPaused) EDGE_TAB_PLAYING_ALPHA else EDGE_TAB_IDLE_ALPHA
        tab.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = radii
            setColor(COLOR_DOCK_BG)
            setStroke(
                dpToPx(1f),
                when {
                    isPaused -> COLOR_STATUS_WARNING
                    isPlaying -> COLOR_ELECTRIC_PURPLE
                    else -> COLOR_BORDER_IDLE
                }
            )
        }
        edgeTabChevron?.setImageDrawable(
            DockIconDrawable(
                iconType = if (dockEdge == DockEdge.LEFT) DockIconType.CHEVRON_RIGHT else DockIconType.CHEVRON_LEFT,
                tintColor = if (isPlaying || isPaused) COLOR_BRIGHT_PURPLE else COLOR_TEXT_PRIMARY,
                sizePx = dpToPx(14)
            )
        )
        edgeTabIndicator?.background = roundedDrawable(
            fillColor = when {
                isPaused -> COLOR_STATUS_WARNING
                isPlaying -> COLOR_STATUS_SUCCESS
                else -> COLOR_ELECTRIC_PURPLE
            },
            strokeColor = Color.TRANSPARENT,
            strokeWidthPx = 0,
            cornerRadiusPx = dpToPx(2f).toFloat()
        )
        idleHideIcon?.setImageDrawable(
            DockIconDrawable(
                iconType = if (dockEdge == DockEdge.LEFT) DockIconType.CHEVRON_LEFT else DockIconType.CHEVRON_RIGHT,
                tintColor = COLOR_TEXT_SECONDARY,
                sizePx = dpToPx(18)
            )
        )
    }

    private fun updateDockCardBorder() {
        val st = container.playbackEngine.state.value
        val isPlaying = st is PlaybackState.Playing
        val isPaused = st is PlaybackState.Paused
        val strokeColor = when {
            dockState == DockState.DOCK_RECORDING -> COLOR_STATUS_ERROR
            isPaused -> COLOR_STATUS_WARNING
            isPlaying -> COLOR_BRIGHT_PURPLE
            else -> COLOR_BORDER_IDLE
        }
        dockCardContainer?.background = roundedDrawable(
            fillColor = COLOR_DOCK_BG,
            strokeColor = strokeColor,
            strokeWidthPx = dpToPx(if (isPlaying || isPaused || dockState == DockState.DOCK_RECORDING) 1.5f else 1.25f),
            cornerRadiusPx = dpToPx(20f).toFloat()
        )
    }

    private fun refreshDockActiveMacroAndControls() {
        val activeMacro = activeMacroId?.let { cachedMacrosById[it] }
        val speedText = formatSpeedLabel(currentSettings.defaultPlaybackSpeed)
        val turboBadge = if (currentSettings.turboZeroGapEnabled) "⚡" else ""
        val loopBadge = when (currentSettings.defaultRepeatMode) {
            RepeatMode.INFINITE -> "∞"
            RepeatMode.HOLD_TO_REPEAT -> "✋"
            RepeatMode.COUNT -> "×${currentSettings.defaultRepeatCount}"
            RepeatMode.ONCE -> ""
        }
        val shortName = activeMacro?.name?.take(8) ?: "Macros"
        idleMacroChipLabel?.text = "$shortName · $speedText$turboBadge$loopBadge"
        refreshButtonsToggleIcon()
        updateEdgeTabShape()
    }

    private fun refreshButtonsToggleIcon() {
        idleButtonsToggleBtn?.apply {
            background = circleDrawable(
                fillColor = if (areMacroButtonsVisible) COLOR_PURPLE_SUBTLE else COLOR_SURFACE_ELEVATED,
                strokeColor = if (areMacroButtonsVisible) COLOR_ELECTRIC_PURPLE else COLOR_SURFACE_DIVIDER
            )
            setImageDrawable(
                DockIconDrawable(
                    iconType = DockIconType.BUTTONS,
                    tintColor = if (areMacroButtonsVisible) COLOR_BRIGHT_PURPLE else COLOR_TEXT_MUTED,
                    sizePx = dpToPx(17)
                )
            )
        }
    }

    private fun refreshDrawerContents() {
        // Speed preset chips
        drawerSpeedRow?.let { row ->
            row.removeAllViews()
            GestureScheduler.SPEED_PRESETS.forEachIndexed { idx, preset ->
                val selected = abs(currentSettings.defaultPlaybackSpeed - preset) < 0.05f
                val chip = makePillChip(formatSpeedLabel(preset), selected) {
                    currentSettings = currentSettings.copy(defaultPlaybackSpeed = preset)
                    refreshDrawerContents()
                    refreshDockActiveMacroAndControls()
                    serviceScope.launch(Dispatchers.IO) {
                        container.settingsRepository.updateDefaultSpeed(preset)
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, dpToPx(30), 1f).apply {
                        if (idx > 0) marginStart = dpToPx(4)
                    }
                }
                row.addView(chip)
            }
        }

        // Turbo chip
        drawerTurboChip?.apply {
            val enabled = currentSettings.turboZeroGapEnabled
            text = if (enabled) "⚡ TURBO ON" else "⚡ TURBO OFF"
            stylePillChip(this, enabled, accentColor = COLOR_ELECTRIC_PURPLE)
        }

        // Repeat / Hold mode chip
        drawerLoopChip?.apply {
            when (currentSettings.defaultRepeatMode) {
                RepeatMode.INFINITE -> {
                    text = "∞ LOOP ON"
                    stylePillChip(this, true, accentColor = COLOR_BRIGHT_PURPLE)
                }
                RepeatMode.HOLD_TO_REPEAT -> {
                    text = "✋ HOLD"
                    stylePillChip(this, true, accentColor = COLOR_ELECTRIC_PURPLE)
                }
                RepeatMode.COUNT -> {
                    text = "${currentSettings.defaultRepeatCount}x REPEAT"
                    stylePillChip(this, true, accentColor = COLOR_BRIGHT_PURPLE)
                }
                RepeatMode.ONCE -> {
                    text = "1x ONCE"
                    stylePillChip(this, false, accentColor = COLOR_BRIGHT_PURPLE)
                }
            }
        }

        // Saved macros list (capped to 4 visible rows via ScrollView height)
        drawerMacroListContainer?.let { list ->
            list.removeAllViews()
            if (cachedMacros.isEmpty()) {
                list.addView(
                    TextView(this).apply {
                        text = "No macros yet — tap ● on the bar to record."
                        setTextColor(COLOR_TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        setPadding(dpToPx(6), dpToPx(8), dpToPx(6), dpToPx(8))
                    }
                )
            } else {
                val maxListHeight = dpToPx(144)
                (list.parent as? ScrollView)?.layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    if (cachedMacros.size > 3) maxListHeight else LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dpToPx(8) }

                cachedMacros.take(25).forEachIndexed { idx, macro ->
                    val isSelected = macro.id == activeMacroId
                    val itemRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        isClickable = true
                        background = roundedDrawable(
                            fillColor = if (isSelected) COLOR_PURPLE_SUBTLE else COLOR_SURFACE_SECONDARY,
                            strokeColor = if (isSelected) COLOR_ELECTRIC_PURPLE else COLOR_SURFACE_DIVIDER,
                            strokeWidthPx = dpToPx(1f),
                            cornerRadiusPx = dpToPx(10f).toFloat()
                        )
                        setPadding(dpToPx(10), dpToPx(7), dpToPx(10), dpToPx(7))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply {
                            if (idx > 0) topMargin = dpToPx(5)
                        }
                        setOnClickListener {
                            activeMacroId = macro.id
                            refreshDockActiveMacroAndControls()
                            refreshDrawerContents()
                            serviceScope.launch(Dispatchers.IO) {
                                container.settingsRepository.updateActiveDockMacroId(macro.id)
                            }
                            transitionDockState(DockState.DOCK_IDLE)
                        }
                    }

                    val titleTv = TextView(this).apply {
                        text = macro.name
                        setTextColor(if (isSelected) COLOR_TEXT_PRIMARY else COLOR_TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }

                    val metaTv = TextView(this).apply {
                        text = "${MacroFormatters.formatActionCount(macro.strokes.size)} · ${MacroFormatters.formatDuration(macro.totalDurationMs)}"
                        setTextColor(if (isSelected) COLOR_BRIGHT_PURPLE else COLOR_TEXT_MUTED)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                        typeface = Typeface.MONOSPACE
                        setPadding(dpToPx(6), 0, 0, 0)
                    }

                    itemRow.addView(titleTv)
                    itemRow.addView(metaTv)
                    list.addView(itemRow)
                }
            }
        }
    }

    private fun updatePlaybackIndicators(state: PlaybackState) {
        val isPlaying = state is PlaybackState.Playing
        val isPaused = state is PlaybackState.Paused
        idlePlayBtn?.apply {
            background = circleDrawable(
                fillColor = when {
                    isDockPlayHoldActive -> COLOR_STATUS_WARNING
                    isPaused -> COLOR_STATUS_WARNING
                    isPlaying -> COLOR_STATUS_ERROR
                    else -> COLOR_ELECTRIC_PURPLE
                },
                strokeColor = if (isPlaying || isPaused || isDockPlayHoldActive) COLOR_TEXT_PRIMARY else Color.TRANSPARENT
            )
            setImageDrawable(
                DockIconDrawable(
                    iconType = if (isPlaying && !isDockPlayHoldActive) DockIconType.STOP else DockIconType.PLAY,
                    tintColor = COLOR_TEXT_PRIMARY,
                    sizePx = dpToPx(18)
                )
            )
        }
        updateDockCardBorder()
        updateEdgeTabShape()
    }

    private fun onDockPlayOrStopClicked() {
        when (container.playbackEngine.state.value) {
            is PlaybackState.Playing -> {
                container.playbackEngine.stopAll()
                return
            }
            is PlaybackState.Paused -> {
                container.playbackEngine.resumeAll()
                return
            }
            else -> Unit
        }

        val macro = activeMacroId?.let { cachedMacrosById[it] } ?: cachedMacros.firstOrNull()
        if (macro == null) {
            Toast.makeText(
                this,
                "No saved macro yet — tap ● on the dock to record one.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        if (activeMacroId != macro.id) {
            activeMacroId = macro.id
            serviceScope.launch(Dispatchers.IO) {
                container.settingsRepository.updateActiveDockMacroId(macro.id)
            }
        }

        val (width, height) = getScreenDimensions()
        container.playbackEngine.playMacro(
            macro = macro,
            targetWidth = width,
            targetHeight = height,
            speedOverride = currentSettings.defaultPlaybackSpeed,
            repeatModeOverride = currentSettings.defaultRepeatMode,
            repeatCountOverride = currentSettings.defaultRepeatCount,
            turboZeroGap = currentSettings.turboZeroGapEnabled
        )
    }

    // -------------------------------------------------------------------------
    // 2. INLINE RECORDING & ATOMIC QUICK-SAVE ON THE SAME DOCK
    // -------------------------------------------------------------------------

    private fun enterRecordingMode(requestedMode: RecordingMode) {
        cancelAllActiveHoldTriggers()
        container.playbackEngine.stopAll()
        stopDirectPassiveCaptureAsync()
        isSavingRecording = false
        hasShownEchoA11yNotice = false
        lastCaptureLayerMode = null
        lastCaptureLayerActive = null
        liveEchoSessionJob?.cancel()
        liveEchoSessionJob = null

        val routeDecision = container.recordingRouter.resolvePipeline(
            preferredMode = requestedMode,
            preferDirectMode = currentSettings.preferDirectMode,
            apiLevel = Build.VERSION.SDK_INT,
            accessibilityConnected = AccessibilityServiceBridge.isConnected.value
        )
        if (routeDecision.pipeline == ActiveRecordingPipeline.DIRECT_UNAVAILABLE) {
            isDirectPassiveRecording = false
            Toast.makeText(this, routeDecision.reason, Toast.LENGTH_LONG).show()
            if (dockRootContainer != null && dockState == DockState.DOCK_RECORDING) {
                transitionDockState(DockState.DOCK_IDLE)
                startAsForeground(isRecording = false)
            }
            return
        }

        isDirectPassiveRecording = routeDecision.pipeline == ActiveRecordingPipeline.DIRECT_PASSIVE
        val effectiveMode = when (routeDecision.pipeline) {
            ActiveRecordingPipeline.DIRECT_PASSIVE -> RecordingMode.DIRECT_CAPTURE
            ActiveRecordingPipeline.ACCESSIBILITY_MOTION -> RecordingMode.ACCESSIBILITY_MOTION
            ActiveRecordingPipeline.OVERLAY_TOUCH_PAD,
            ActiveRecordingPipeline.DIRECT_UNAVAILABLE -> RecordingMode.OVERLAY_CAPTURE
        }
        recMode = effectiveMode

        val (width, height) = getScreenDimensions()
        container.recordingEngine.prepareSession(
            mode = effectiveMode,
            screenWidth = width,
            screenHeight = height,
            orientation = resources.configuration.orientation
        )

        container.recordingRouter.applyPipelineHooks(
            isDirectPassive = isDirectPassiveRecording,
            fallbackMode = effectiveMode,
            hooks = recordingFallbackHooks
        )

        transitionDockState(DockState.DOCK_RECORDING)
        startAsForeground(isRecording = true)

        recStateObserverJob?.cancel()
        var markedRecordingActive = false
        recStateObserverJob = serviceScope.launch {
            container.recordingEngine.state.collect { state ->
                if (dockState == DockState.DOCK_RECORDING) {
                    updateRecordingBarUi(state.status, state.isPassthrough, state.elapsedMs, state.strokeCount)
                    updateRecordingCaptureLayer()
                    val shouldMarkRecording = state.status == RecordingStatus.RECORDING
                    if (shouldMarkRecording && !markedRecordingActive) {
                        markedRecordingActive = true
                        serviceScope.launch(Dispatchers.IO) {
                            runCatching {
                                container.settingsRepository.markRuntimeSessionActive(
                                    kind = "RECORDING",
                                    label = recMode.name
                                )
                            }
                        }
                    } else if (!shouldMarkRecording && markedRecordingActive) {
                        markedRecordingActive = false
                    }
                }
            }
        }

        recTimerJob?.cancel()
        recTimerJob = serviceScope.launch {
            while (isActive) {
                delay(100L)
                container.recordingEngine.tickElapsed()
            }
        }

        val recHint = when {
            effectiveMode == RecordingMode.DIRECT_CAPTURE ->
                "Direct Mode ready — tap ● and play normally (zero touch interception)."
            effectiveMode == RecordingMode.ACCESSIBILITY_MOTION &&
                AccessibilityServiceBridge.isTouchExplorationActive() ->
                "Touch Exploration (e.g. TalkBack) is ON — disable it or switch to Overlay Pad / Direct Mode."
            effectiveMode == RecordingMode.ACCESSIBILITY_MOTION ->
                "Accessibility Motion Capture ready — tap ● to record (tap A11Y on dock to pause)."
            currentSettings.liveTouchEchoEnabled && AccessibilityServiceBridge.isConnected.value ->
                "Overlay Touch Pad ready — tap ● to record with Live Echo (~50ms), then ✓ to save."
            else ->
                "Overlay Touch Pad ready — tap ● to record gestures (tap GAME to interact freely)."
        }
        Toast.makeText(this, recHint, Toast.LENGTH_SHORT).show()
    }

    private fun exitRecordingMode(cancelSession: Boolean) {
        liveEchoSessionJob?.cancel()
        liveEchoSessionJob = null
        stopDirectPassiveCaptureAsync()
        isDirectPassiveRecording = false
        lastCaptureLayerMode = null
        lastCaptureLayerActive = null
        container.recordingEngine.setOnGestureClusterCompleted(null)
        container.recordingEngine.resumeClockAfterEcho()
        AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
        AccessibilityServiceBridge.registerToolbarInterceptHandler(null, null)

        recTimerJob?.cancel()
        recTimerJob = null
        recStateObserverJob?.cancel()
        recStateObserverJob = null

        touchPadView?.let { safeRemoveView(it) }
        touchPadView = null
        touchPadParams = null

        if (cancelSession) {
            container.recordingEngine.cancelSession()
        }

        isSavingRecording = false
        if (dockRootContainer != null) {
            transitionDockState(DockState.DOCK_IDLE)
            startAsForeground(isRecording = false)
        } else {
            OverlayServiceState.setRecordingOverlayActive(false)
        }
        serviceScope.launch(Dispatchers.IO) {
            runCatching {
                val activePlayback = container.playbackEngine.activePlaybacks.value.values.firstOrNull()
                if (activePlayback != null) {
                    container.settingsRepository.markRuntimeSessionActive("PLAYBACK", activePlayback.macroName)
                } else {
                    container.settingsRepository.clearRuntimeSessionActive()
                }
            }
        }
    }

    private fun onRecToggleClicked() {
        if (isSavingRecording) return
        val currentStatus = container.recordingEngine.state.value.status
        if (currentStatus == RecordingStatus.RECORDING) {
            liveEchoSessionJob?.cancel()
            liveEchoSessionJob = null
            container.recordingEngine.pauseRecording()
        } else {
            if (recMode == RecordingMode.DIRECT_CAPTURE && !isDirectPassiveRecording) {
                val directStatus = container.directCoordinator.engineStatus.value
                if (directStatus.isActive && directStatus.capabilities.canCaptureRawTouch) {
                    isDirectPassiveRecording = true
                } else {
                    Toast.makeText(
                        this,
                        "Direct Helper is disconnected — reactivate Direct Mode or switch capture mode on the Record tab.",
                        Toast.LENGTH_LONG
                    ).show()
                    return
                }
            }
            val (w, h) = getScreenDimensions()
            container.recordingEngine.startRecording(w, h, resources.configuration.orientation)
        }
        updateRecordingCaptureLayer()
    }

    private fun onRecQuickSaveClicked() {
        if (isSavingRecording) return
        isSavingRecording = true
        val wasDirectPassive = isDirectPassiveRecording
        lastCaptureLayerMode = null
        lastCaptureLayerActive = null
        liveEchoSessionJob?.cancel()
        liveEchoSessionJob = null
        stopDirectPassiveCaptureAsync()
        isDirectPassiveRecording = false
        AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
        // Temporarily remove touch pad while saving so taps aren't captured mid-save
        touchPadView?.let { safeRemoveView(it) }
        touchPadView = null
        touchPadParams = null

        val nextNumber = cachedMacros.size + 1
        val autoName = "Macro $nextNumber"

        serviceScope.launch {
            val result = quickSaveHandler.quickSave(
                defaultName = autoName,
                defaultSpeed = currentSettings.defaultPlaybackSpeed,
                repeatMode = currentSettings.defaultRepeatMode,
                repeatCount = currentSettings.defaultRepeatCount
            )
            isSavingRecording = false
            when (result) {
                is QuickSaveResult.Saved -> {
                    if (result.autoButtonCreated) {
                        areMacroButtonsVisible = true
                    }
                    exitRecordingMode(cancelSession = false)
                    refreshDockActiveMacroAndControls()
                    val msg = if (result.autoButtonCreated) {
                        "Saved '${result.macro.name}' + added floating button!"
                    } else {
                        "Saved '${result.macro.name}' (${result.macro.strokes.size} actions) — ready to play!"
                    }
                    Toast.makeText(this@FloatingOverlayService, msg, Toast.LENGTH_SHORT).show()
                }

                QuickSaveResult.EmptyRecording -> {
                    // Never close or discard when empty; stay paused in recording UI and preserve Direct Passive state
                    isDirectPassiveRecording = wasDirectPassive
                    val emptyMsg = when {
                        wasDirectPassive || recMode == RecordingMode.DIRECT_CAPTURE -> {
                            val diag = container.directCoordinator.engineStatus.value.capabilities.captureDiagnostic
                            if (!diag.isNullOrBlank()) {
                                "No Direct gestures captured yet ($diag)."
                            } else {
                                "No Direct gestures captured yet — tap ● and tap/swipe on screen first."
                            }
                        }
                        recMode == RecordingMode.ACCESSIBILITY_MOTION -> {
                            AccessibilityServiceBridge.getMotionCaptureDiagnostics()?.formatZeroEventHint()
                                ?: "No Accessibility gestures captured yet — tap ● and perform taps/swipes first."
                        }
                        else -> "No gestures captured yet — tap ● and perform taps/swipes first."
                    }
                    Toast.makeText(
                        this@FloatingOverlayService,
                        emptyMsg,
                        Toast.LENGTH_LONG
                    ).show()
                }

                is QuickSaveResult.Failed -> {
                    // Keep recording UI open and preserve all captured strokes and Direct Passive state for retry
                    isDirectPassiveRecording = wasDirectPassive
                    Toast.makeText(
                        this@FloatingOverlayService,
                        "Save failed: ${result.reason}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun onRecCancelClicked() {
        if (isSavingRecording) return
        exitRecordingMode(cancelSession = true)
        Toast.makeText(this, "Recording cancelled.", Toast.LENGTH_SHORT).show()
    }

    private fun updateRecordingBarUi(
        status: RecordingStatus,
        isPassthrough: Boolean,
        elapsedMs: Long,
        strokeCount: Int
    ) {
        val secText = String.format(Locale.US, "%.1fs", elapsedMs / 1000f)
        recStatusLabel?.text = "$secText · $strokeCount"

        recToggleBtn?.apply {
            if (status == RecordingStatus.RECORDING) {
                background = circleDrawable(COLOR_STATUS_WARNING, Color.TRANSPARENT)
                setImageDrawable(DockIconDrawable(DockIconType.PAUSE, COLOR_OBSIDIAN, dpToPx(17)))
            } else {
                background = circleDrawable(COLOR_STATUS_ERROR, Color.TRANSPARENT)
                setImageDrawable(DockIconDrawable(DockIconType.RECORD, COLOR_TEXT_PRIMARY, dpToPx(17)))
            }
        }

        val liveEchoActive = currentSettings.liveTouchEchoEnabled && AccessibilityServiceBridge.isConnected.value
        recPassthroughBtn?.apply {
            if (isDirectPassiveRecording || recMode == RecordingMode.DIRECT_CAPTURE) {
                text = if (status == RecordingStatus.RECORDING) "DIRECT" else "PAUSED"
                setTextColor(if (status == RecordingStatus.RECORDING) COLOR_STATUS_SUCCESS else COLOR_STATUS_WARNING)
            } else if (recMode == RecordingMode.ACCESSIBILITY_MOTION) {
                // Android 14+ Motion Capture is strictly independent from Direct Mode and Live Touch Echo
                text = if (status == RecordingStatus.RECORDING) "A11Y" else "GAME"
                setTextColor(if (status == RecordingStatus.RECORDING) COLOR_STATUS_SUCCESS else COLOR_BRIGHT_PURPLE)
            } else {
                text = when {
                    isPassthrough -> "GAME"
                    liveEchoActive -> "ECHO"
                    else -> "PAD"
                }
                setTextColor(if (isPassthrough) COLOR_BRIGHT_PURPLE else COLOR_STATUS_SUCCESS)
            }
        }

        recSaveBtn?.alpha = if (strokeCount > 0) 1.0f else 0.45f
    }

    private fun updateRecordingCaptureLayer() {
        val state = container.recordingEngine.state.value
        val shouldCapture = dockState == DockState.DOCK_RECORDING &&
            !isSavingRecording &&
            state.status == RecordingStatus.RECORDING &&
            !state.isPassthrough

        if (isDirectPassiveRecording) {
            // Direct Mode passive capture uses no blocking overlay and no Accessibility interception
            touchPadView?.let { safeRemoveView(it) }
            touchPadView = null
            touchPadParams = null
            AccessibilityServiceBridge.setTouchscreenMotionCapture(false)

            if (shouldCapture && !isDirectCaptureStreaming) {
                isDirectCaptureStreaming = true
                directDockTouchFilter.reset()
                val (w, h) = getScreenDimensions()
                val rotation = currentDisplayRotation()

                // M2 FIX: Bounded single-consumer channel prevents per-frame coroutine allocation
                // and preserves strict FIFO frame order onto Main thread.
                directFrameConsumerJob?.cancel()
                directFrameChannel?.close()
                val frameChannel = Channel<DirectTouchEventFrame>(
                    capacity = DIRECT_FRAME_CHANNEL_CAPACITY,
                    onBufferOverflow = BufferOverflow.DROP_OLDEST
                )
                directFrameChannel = frameChannel
                directFrameConsumerJob = serviceScope.launch(Dispatchers.Main.immediate) {
                    var hardwareClockOffsetMs: Long? = null
                    for (rawFrame in frameChannel) {
                        if (!isDirectPassiveRecording) continue
                        val dockBounds = getUnifiedDockScreenRect()?.let { r ->
                            DockScreenBounds(r.left, r.top, r.right, r.bottom)
                        }
                        val sanitized = directDockTouchFilter.filter(rawFrame, dockBounds)
                        if (sanitized != null) {
                            // Anchor evdev kernel monotonic timestamps onto SystemClock.uptimeMillis()
                            // so exact inter-event hardware deltas are preserved while matching
                            // RecordingEngine's elapsed timer & pause/finalize clock domain.
                            val offset = hardwareClockOffsetMs
                                ?: (SystemClock.uptimeMillis() - sanitized.eventTimeMs).also {
                                    hardwareClockOffsetMs = it
                                }
                            val alignedFrame = sanitized.copy(
                                eventTimeMs = (sanitized.eventTimeMs + offset).coerceAtLeast(0L)
                            )
                            container.recordingRouter.forwardDirectFrame(container.recordingEngine, alignedFrame)
                        }
                    }
                }

                directCaptureControlJob?.cancel()
                directCaptureControlJob = serviceScope.launch {
                    val startResult = container.directCoordinator.directEngine.startCapture(
                        displayWidth = w,
                        displayHeight = h,
                        displayRotation = rotation,
                        onFrame = { frame ->
                            if (isDirectPassiveRecording) {
                                frameChannel.trySend(frame)
                            }
                        },
                        onDisconnected = { reason ->
                            Log.w(TAG, "Direct passive capture disconnected: $reason")
                            serviceScope.launch(Dispatchers.Main.immediate) {
                                if (isDirectPassiveRecording && dockState == DockState.DOCK_RECORDING) {
                                    isDirectPassiveRecording = false
                                    stopDirectPassiveCaptureAsync()
                                    val useOverlayFallback = currentSettings.autoFallbackOnDisconnect
                                    if (useOverlayFallback) {
                                        recMode = RecordingMode.OVERLAY_CAPTURE
                                    }
                                    val preserved = container.recordingRouter.handleDirectDisconnectDuringRecording(
                                        recordingEngine = container.recordingEngine,
                                        fallbackMode = if (useOverlayFallback) RecordingMode.OVERLAY_CAPTURE else null,
                                        hooks = if (useOverlayFallback) recordingFallbackHooks else null
                                    )
                                    lastCaptureLayerMode = null
                                    lastCaptureLayerActive = false
                                    updateRecordingCaptureLayer()
                                    val msg = if (useOverlayFallback) {
                                        "Direct capture stopped ($reason) — paused ($preserved gestures preserved). Switched to Overlay Pad fallback."
                                    } else {
                                        "Direct capture stopped ($reason) — paused ($preserved gestures preserved)."
                                    }
                                    Toast.makeText(
                                        this@FloatingOverlayService,
                                        msg,
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                            }
                        }
                    )
                    if (startResult.isFailure) {
                        val failureReason = startResult.exceptionOrNull()?.message
                            ?.takeIf { it.isNotBlank() }
                            ?: "Direct passive capture unavailable on this device"
                        Log.w(TAG, "Direct passive startCapture failed: $failureReason")
                        // Never cancel our own directCaptureControlJob before completing cleanup!
                        isDirectPassiveRecording = false
                        cleanupDirectCaptureStreams(cancelControlJob = false, notifyHelper = false)
                        val useOverlayFallback = currentSettings.autoFallbackOnDisconnect
                        if (useOverlayFallback) {
                            recMode = RecordingMode.OVERLAY_CAPTURE
                        }
                        container.recordingRouter.handleDirectDisconnectDuringRecording(
                            recordingEngine = container.recordingEngine,
                            fallbackMode = if (useOverlayFallback) RecordingMode.OVERLAY_CAPTURE else null,
                            hooks = if (useOverlayFallback) recordingFallbackHooks else null
                        )
                        lastCaptureLayerMode = null
                        lastCaptureLayerActive = false
                        val failMsg = if (useOverlayFallback) {
                            "$failureReason — switched to Overlay Pad fallback (tap ● to record)."
                        } else {
                            "$failureReason — switch capture mode on the Record tab."
                        }
                        Toast.makeText(
                            this@FloatingOverlayService,
                            failMsg,
                            Toast.LENGTH_LONG
                        ).show()
                        updateRecordingCaptureLayer()
                    }
                }
            } else if (!shouldCapture && isDirectCaptureStreaming) {
                stopDirectPassiveCaptureAsync()
            }
            lastCaptureLayerMode = recMode
            lastCaptureLayerActive = shouldCapture
            return
        }

        // Never fight an active Live Touch Echo suspension window
        if (liveTouchEchoCoordinator.isEchoing) return

        // Avoid redundant setServiceInfo() / WindowManager calls on 100ms timer ticks and trail updates.
        // Repeated setServiceInfo() calls on Android 14 reset AccessibilityInputFilter mid-gesture!
        val padAttachedMatches = if (recMode == RecordingMode.OVERLAY_CAPTURE) {
            (touchPadView != null) == shouldCapture
        } else {
            touchPadView == null && AccessibilityServiceBridge.isMotionCaptureActive.value == shouldCapture
        }
        if (lastCaptureLayerMode == recMode && lastCaptureLayerActive == shouldCapture && padAttachedMatches) {
            return
        }

        lastCaptureLayerMode = recMode
        lastCaptureLayerActive = shouldCapture

        if (recMode == RecordingMode.ACCESSIBILITY_MOTION) {
            touchPadView?.let { safeRemoveView(it) }
            touchPadView = null
            touchPadParams = null
            when (val toggleResult = AccessibilityServiceBridge.setTouchscreenMotionCaptureDetailed(shouldCapture)) {
                is MotionCaptureToggleResult.Rejected -> {
                    if (shouldCapture) {
                        lastCaptureLayerActive = false
                        container.recordingEngine.pauseRecording()
                        Toast.makeText(
                            this,
                            toggleResult.reason,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                is MotionCaptureToggleResult.Applied -> {
                    if (shouldCapture && toggleResult.touchExplorationWarning) {
                        Toast.makeText(
                            this,
                            "Touch Exploration (TalkBack) is ON — disable it or use Overlay Pad / Direct Mode.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        } else if (recMode == RecordingMode.OVERLAY_CAPTURE) {
            AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
            if (shouldCapture) {
                attachTouchCapturePadIfNeeded()
                setTouchPadTouchable(true)
            } else {
                touchPadView?.let { safeRemoveView(it) }
                touchPadView = null
                touchPadParams = null
            }
        }
    }

    private val recordingFallbackHooks = object : RecordingFallbackHooks {
        override fun configureDirectPassive() {
            liveEchoSessionJob?.cancel()
            liveEchoSessionJob = null
            container.recordingEngine.setOnGestureClusterCompleted(null)
            AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
            AccessibilityServiceBridge.registerToolbarInterceptHandler(null, null)
        }

        override fun configureOverlayPadWithEcho() {
            // Android 10-13 (and optional Android 14+) Overlay Touch Pad pipeline:
            // Dedicated parent job for this recording session's FIFO echo queue.
            liveEchoSessionJob?.cancel()
            liveEchoSessionJob = SupervisorJob(serviceScope.coroutineContext[Job])
            AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
            AccessibilityServiceBridge.registerToolbarInterceptHandler(null, null)

            container.recordingEngine.setOnGestureClusterCompleted { clusterStrokes ->
                if (isDirectPassiveRecording || recMode != RecordingMode.OVERLAY_CAPTURE) return@setOnGestureClusterCompleted
                if (dockState != DockState.DOCK_RECORDING || isSavingRecording) return@setOnGestureClusterCompleted
                if (!currentSettings.liveTouchEchoEnabled) return@setOnGestureClusterCompleted

                val echoParent = liveEchoSessionJob?.takeIf { it.isActive }
                    ?: SupervisorJob(serviceScope.coroutineContext[Job]).also { liveEchoSessionJob = it }
                val (w, h) = getScreenDimensions()
                // Post onto non-immediate Dispatchers.Main so TouchTrailOverlayView.onTouchEvent(ACTION_UP)
                // finishes returning to ViewRootImpl BEFORE WindowManager.updateViewLayout() suspends the pad.
                serviceScope.launch(echoParent + Dispatchers.Main) {
                    val outcome = liveTouchEchoCoordinator.echoClusterSerialized(
                        strokes = clusterStrokes,
                        screenWidth = w,
                        screenHeight = h,
                        echoEnabled = currentSettings.liveTouchEchoEnabled
                    )
                    when (outcome) {
                        LiveEchoOutcome.Echoed,
                        LiveEchoOutcome.SkippedDisabled,
                        LiveEchoOutcome.SkippedEmpty -> Unit

                        LiveEchoOutcome.SkippedDisconnected -> {
                            if (!hasShownEchoA11yNotice) {
                                hasShownEchoA11yNotice = true
                                Toast.makeText(
                                    this@FloatingOverlayService,
                                    "Enable Accessibility Service for Live Touch Echo into games (gestures still saved).",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }

                        LiveEchoOutcome.SkippedAlreadyEchoing -> {
                            Log.w(TAG, "Live Touch Echo skipped overlapping request")
                        }

                        is LiveEchoOutcome.OverlayUpdateFailed -> {
                            Log.e(TAG, "[${outcome.gestureId}] Echo failed updating overlay: ${outcome.reason}")
                        }

                        is LiveEchoOutcome.RejectedBySystem -> {
                            Log.w(TAG, "[${outcome.gestureId}] Echo rejected by dispatchGesture(): ${outcome.reason}")
                        }

                        is LiveEchoOutcome.Cancelled -> {
                            Log.w(TAG, "[${outcome.gestureId}] Echo cancelled: ${outcome.reason}")
                        }

                        is LiveEchoOutcome.TimedOut -> {
                            Log.e(TAG, "[${outcome.gestureId}] Echo callback timed out: ${outcome.reason}")
                        }

                        is LiveEchoOutcome.DispatchFailed -> {
                            Log.e(TAG, "[${outcome.gestureId}] Echo dispatch failed: ${outcome.reason}")
                        }
                    }
                }
            }
        }

        override fun configureAccessibilityMotionWithToolbarIntercept() {
            // Android 14+ Accessibility Motion Capture pipeline:
            // Strictly isolated — NEVER invoke LiveTouchEchoCoordinator in this mode.
            liveEchoSessionJob?.cancel()
            liveEchoSessionJob = null
            container.recordingEngine.setOnGestureClusterCompleted(null)
            // Register unified dock screen bounds so Android 14+ motion interception never blocks dock buttons
            AccessibilityServiceBridge.registerToolbarInterceptHandler(
                boundsProvider = { getUnifiedDockScreenRect() },
                onToolbarTap = { rawX, rawY ->
                    serviceScope.launch {
                        handleDockTapDuringApi34Capture(rawX, rawY)
                    }
                }
            )
            if (AccessibilityServiceBridge.isTouchExplorationActive()) {
                Log.w(
                    TAG,
                    "System Touch Exploration is active — Android 14+ will NOT deliver SOURCE_TOUCHSCREEN to onMotionEvent()."
                )
            }
        }
    }

    private fun stopDirectPassiveCaptureAsync() {
        cleanupDirectCaptureStreams(cancelControlJob = true, notifyHelper = true)
    }

    private fun cleanupDirectCaptureStreams(cancelControlJob: Boolean, notifyHelper: Boolean) {
        directFrameConsumerJob?.cancel()
        directFrameConsumerJob = null
        directFrameChannel?.close()
        directFrameChannel = null
        directDockTouchFilter.reset()
        val wasStreaming = isDirectCaptureStreaming
        isDirectCaptureStreaming = false
        if (cancelControlJob) {
            directCaptureControlJob?.cancel()
            directCaptureControlJob = null
        }
        if (wasStreaming && notifyHelper) {
            dispatchDirectStopCaptureDetached()
        }
    }

    /**
     * Dispatches `STOP_CAPTURE` to Direct Helper on [AppContainer.applicationScope] with a strict
     * timeout so helper capture teardown completes cleanly even when [FloatingOverlayService] is
     * being destroyed and [serviceScope] is cancelled (HIGH-08).
     */
    private fun dispatchDirectStopCaptureDetached() {
        container.applicationScope.launch {
            withTimeoutOrNull(DIRECT_STOP_CAPTURE_TIMEOUT_MS) {
                runCatching { container.directCoordinator.directEngine.stopCapture() }
            }
        }
    }

    /**
     * Dispatches `CANCEL_INJECTION` on [AppContainer.applicationScope] so service shutdown can
     * never leave pressed synthetic pointers stuck in Direct Helper even after [serviceScope]
     * is cancelled.
     */
    private fun dispatchDirectCancelPlaybackDetached() {
        if (!container.directCoordinator.engineStatus.value.isActive) return
        container.applicationScope.launch {
            withTimeoutOrNull(DIRECT_STOP_CAPTURE_TIMEOUT_MS) {
                runCatching { container.directCoordinator.directEngine.cancelPlayback(null) }
            }
        }
    }

    private fun currentDisplayRotation(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
    }

    private suspend fun suspendCaptureForEcho(): OverlaySuspendResult =
        withContext(Dispatchers.Main.immediate) {
            // Defense-in-depth: Android 14+ Accessibility Motion Capture MUST NEVER invoke echo
            if (recMode == RecordingMode.ACCESSIBILITY_MOTION) {
                return@withContext OverlaySuspendResult.Failed(
                    "Live Touch Echo is not used in Android 14+ Accessibility Motion Capture mode."
                )
            }

            val pad = touchPadView
                ?: return@withContext OverlaySuspendResult.Failed("Touch capture overlay view is null.")
            val params = touchPadParams
                ?: return@withContext OverlaySuspendResult.Failed("Touch capture overlay LayoutParams are null.")
            if (!pad.isAttachedToWindow) {
                return@withContext OverlaySuspendResult.Failed("Touch capture overlay is not attached to WindowManager.")
            }

            val previousFlags = params.flags
            val previousAlpha = params.alpha
            val previousVisibility = pad.visibility

            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            // Android 12 (API 31) blocks untrusted touches passing through opaque/visible overlays.
            // Setting alpha = 0f and View.INVISIBLE alongside FLAG_NOT_TOUCHABLE guarantees the
            // SurfaceFlinger layer cannot trigger untrusted-touch occlusion during echo dispatch.
            params.alpha = 0f
            pad.visibility = View.INVISIBLE

            val updated = try {
                windowManager.updateViewLayout(pad, params)
                true
            } catch (e: Exception) {
                params.flags = previousFlags
                params.alpha = previousAlpha
                pad.visibility = previousVisibility
                Log.e(TAG, "Failed to apply FLAG_NOT_TOUCHABLE on touchPadView before echo", e)
                return@withContext OverlaySuspendResult.Failed(
                    "WindowManager.updateViewLayout failed: ${e.message ?: e::class.java.simpleName}"
                )
            }

            if (!updated || !pad.isAttachedToWindow) {
                return@withContext OverlaySuspendResult.Failed("Touch capture overlay detached during layout update.")
            }

            val flagsAfterUpdate = (pad.layoutParams as? WindowManager.LayoutParams)?.flags ?: 0
            if ((flagsAfterUpdate and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0) {
                return@withContext OverlaySuspendResult.Failed("FLAG_NOT_TOUCHABLE was not reflected on touchPadView.")
            }

            // Wait for 2 Choreographer VSync frames so ViewRootImpl.performTraversals() ->
            // relayoutWindow() -> SurfaceFlinger -> InputFlinger commits the non-touchable window
            // before AccessibilityService.dispatchGesture() injects touch events.
            awaitChoreographerFrames(2)

            if (pad !== touchPadView || !pad.isAttachedToWindow) {
                return@withContext OverlaySuspendResult.Failed("Touch capture overlay detached before frame commit.")
            }
            val flagsAfterCommit = (pad.layoutParams as? WindowManager.LayoutParams)?.flags ?: 0
            if ((flagsAfterCommit and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) == 0) {
                return@withContext OverlaySuspendResult.Failed("FLAG_NOT_TOUCHABLE was cleared before echo dispatch.")
            }

            OverlaySuspendResult.Confirmed
        }

    private suspend fun restoreCaptureAfterEcho() = withContext(Dispatchers.Main.immediate) {
        if (recMode == RecordingMode.ACCESSIBILITY_MOTION) {
            return@withContext
        }

        val recState = container.recordingEngine.state.value
        val shouldKeepCapturing = dockState == DockState.DOCK_RECORDING &&
            !isSavingRecording &&
            recState.status == RecordingStatus.RECORDING &&
            !recState.isPassthrough

        val pad = touchPadView ?: return@withContext
        if (shouldKeepCapturing) {
            setTouchPadTouchable(true)
        } else {
            // User switched to GAME passthrough, paused, or saved during the echo: remove pad cleanly
            safeRemoveView(pad)
            touchPadView = null
            touchPadParams = null
            lastCaptureLayerActive = false
        }
    }

    private suspend fun awaitChoreographerFrames(frameCount: Int) {
        repeat(frameCount.coerceAtLeast(1)) {
            suspendCancellableCoroutine<Unit> { cont ->
                val choreographer = Choreographer.getInstance()
                val callback = Choreographer.FrameCallback {
                    if (cont.isActive) {
                        cont.resume(Unit)
                    }
                }
                cont.invokeOnCancellation {
                    choreographer.removeFrameCallback(callback)
                }
                choreographer.postFrameCallback(callback)
            }
        }
    }

    private fun setTouchPadTouchable(touchable: Boolean): Boolean {
        val pad = touchPadView ?: return false
        val params = touchPadParams ?: return false
        if (!pad.isAttachedToWindow) return false
        val wasNotTouchable = (params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0
        val needsRestoreVisual = touchable && (params.alpha < 1f || pad.visibility != View.VISIBLE)
        val needsHideVisual = !touchable && (params.alpha > 0f || pad.visibility == View.VISIBLE)

        if (touchable && (wasNotTouchable || needsRestoreVisual)) {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            params.alpha = 1f
            pad.visibility = View.VISIBLE
            return safeUpdateViewLayout(pad, params)
        } else if (!touchable && (!wasNotTouchable || needsHideVisual)) {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            params.alpha = 0f
            pad.visibility = View.INVISIBLE
            return safeUpdateViewLayout(pad, params)
        }
        return true
    }

    private fun attachTouchCapturePadIfNeeded() {
        if (touchPadView != null) return
        val pad = TouchTrailOverlayView(
            context = this,
            recordingEngine = container.recordingEngine,
            showTrailsProvider = { recShowTrails },
            isEchoingProvider = { liveTouchEchoCoordinator.isEchoing },
            isLiveEchoActiveProvider = {
                currentSettings.liveTouchEchoEnabled && AccessibilityServiceBridge.isConnected.value
            }
        )
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            alpha = 1f
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        touchPadView = pad
        touchPadParams = params
        safeAddView(pad, params)

        // Keep the Unified Dock stacked ABOVE the full-screen Touch Pad so buttons stay clickable
        dockRootContainer?.let { dock ->
            dockParams?.let { dp ->
                safeRemoveView(dock)
                safeAddView(dock, dp)
            }
        }
    }

    private fun getUnifiedDockScreenRect(): Rect? {
        val dock = dockRootContainer ?: return null
        if (!dock.isAttachedToWindow || dock.visibility != View.VISIBLE || dock.width <= 0 || dock.height <= 0) {
            return null
        }
        val loc = IntArray(2)
        dock.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + dock.width, loc[1] + dock.height)
    }

    private fun handleDockTapDuringApi34Capture(rawX: Float, rawY: Float) {
        val candidates = listOf(
            recToggleBtn to { onRecToggleClicked() },
            recSaveBtn to { onRecQuickSaveClicked() },
            recCloseBtn to { onRecCancelClicked() },
            recPassthroughBtn to {
                container.recordingEngine.pauseRecording()
                updateRecordingCaptureLayer()
            }
        )
        val rect = Rect()
        val loc = IntArray(2)
        for ((view, action) in candidates) {
            if (view != null && view.visibility == View.VISIBLE) {
                view.getLocationOnScreen(loc)
                rect.set(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
                if (rect.contains(rawX.toInt(), rawY.toInt())) {
                    action()
                    return
                }
            }
        }
        // Fallback: tapping anywhere on the dock during API 34 capture safely pauses recording
        container.recordingEngine.pauseRecording()
        updateRecordingCaptureLayer()
    }

    // -------------------------------------------------------------------------
    // 3. STANDALONE DRAGGABLE FLOATING MACRO TRIGGER BUTTONS
    // -------------------------------------------------------------------------

    @SuppressLint("ClickableViewAccessibility")
    private fun syncFloatingButtons(configs: List<FloatingButtonConfig>) {
        val activeIds = configs.map { it.id }.toSet()

        val toRemove = floatingButtonViews.keys.filter { it !in activeIds }
        toRemove.forEach { id ->
            floatingButtonViews.remove(id)?.let {
                it.touchController.onExternalCancel()
                safeRemoveView(it.view)
            }
        }

        val (screenW, screenH) = getScreenDimensions()
        val shouldBeVisible = areMacroButtonsVisible && dockState != DockState.DOCK_RECORDING

        for (config in configs) {
            val sizePx = dpToPx(config.sizeDp.coerceIn(48, 88))
            val clampedX = config.posX.coerceIn(0, (screenW - sizePx).coerceAtLeast(0))
            val clampedY = config.posY.coerceIn(0, (screenH - sizePx).coerceAtLeast(0))

            val existing = floatingButtonViews[config.id]
            if (existing == null) {
                val btnView = createMacroButtonView(config, sizePx)
                val params = createOverlayLayoutParams(clampedX, clampedY).apply {
                    width = sizePx
                    height = sizePx
                }

                var dragInitialX = clampedX
                var dragInitialY = clampedY
                val touchController = HoldTriggerTouchController(
                    scope = serviceScope,
                    isDraggable = true,
                    touchSlopPx = dpToPx(8),
                    holdStartDelayMs = HoldTriggerTouchController.DEFAULT_DRAGGABLE_HOLD_DELAY_MS,
                    isHoldModeEnabled = { isFloatingButtonInHoldMode(config.id) },
                    onTap = { onFloatingMacroButtonTapped(config.id) },
                    onHoldStart = {
                        isFloatingButtonHoldActive = true
                        syncAutoHideConditions()
                        val key = HoldTriggerKey.FloatingButton(config.id)
                        pressedHoldTriggers.add(key)
                        directMultiHoldTracker.registerTrigger(
                            key = key,
                            bounds = getViewScreenBounds(btnView),
                            marginPx = dpToPx(36f).toFloat()
                        )
                        syncDirectHoldMonitorState()
                        runWhenHardwareHoldMonitorReady(key) {
                            startFloatingButtonHoldPlayback(config.id)
                        }
                    },
                    onHoldStop = {
                        val key = HoldTriggerKey.FloatingButton(config.id)
                        pressedHoldTriggers.remove(key)
                        directMultiHoldTracker.unregisterTrigger(key)
                        isFloatingButtonHoldActive = floatingButtonViews.values.any {
                            it.config.id != config.id && it.touchController.isHoldActive
                        }
                        holdSessionCoordinator.onFloatingButtonHoldStopped(buttonId = config.id)
                        syncDirectHoldMonitorState()
                        syncAutoHideConditions()
                        updateButtonHighlights()
                    },
                    onDragStart = {
                        floatingButtonToggleController.onButtonPressCancelledOrDragged(config.id)
                        dragInitialX = params.x
                        dragInitialY = params.y
                    },
                    onDragMove = { dx, dy ->
                        val (w, h) = getScreenDimensions()
                        params.x = (dragInitialX + dx).coerceIn(0, (w - btnView.width).coerceAtLeast(0))
                        params.y = (dragInitialY + dy).coerceIn(0, (h - btnView.height).coerceAtLeast(0))
                        safeUpdateViewLayout(btnView, params)
                    },
                    onDragFinished = {
                        val finalX = params.x
                        val finalY = params.y
                        floatingButtonViews[config.id]?.let { managed ->
                            floatingButtonViews[config.id] = managed.copy(
                                config = managed.config.copy(posX = finalX, posY = finalY)
                            )
                        }
                        serviceScope.launch(Dispatchers.IO) {
                            container.macroRepository.updateFloatingButtonPosition(config.id, finalX, finalY)
                        }
                    },
                    onVisualHoldChanged = { holding ->
                        floatingButtonViews[config.id]?.let { managed ->
                            styleMacroButtonView(
                                managed.view,
                                managed.config,
                                isPlaying = holding || isButtonPlaying(managed.config)
                            )
                        }
                    },
                    shouldIgnoreActionCancelWhileHolding = { isDirectHoldMonitorActive },
                    onPressDown = {
                        val managed = floatingButtonViews[config.id]
                        val macroId = managed?.config?.macroId
                        floatingButtonToggleController.onButtonPressDown(config.id, macroId)
                        if (isFloatingButtonInHoldMode(config.id)) {
                            val key = HoldTriggerKey.FloatingButton(config.id)
                            pressedHoldTriggers.add(key)
                            directMultiHoldTracker.registerTrigger(
                                key = key,
                                bounds = getViewScreenBounds(managed?.view ?: btnView),
                                marginPx = dpToPx(36f).toFloat()
                            )
                            syncDirectHoldMonitorState()
                        }
                    },
                    onPressEndedWithoutHold = {
                        val key = HoldTriggerKey.FloatingButton(config.id)
                        pressedHoldTriggers.remove(key)
                        directMultiHoldTracker.unregisterTrigger(key)
                        syncDirectHoldMonitorState()
                    }
                )

                btnView.setOnTouchListener { _, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            dragInitialX = params.x
                            dragInitialY = params.y
                            touchController.onActionDown(event.rawX, event.rawY)
                        }
                        MotionEvent.ACTION_MOVE -> touchController.onActionMove(event.rawX, event.rawY)
                        MotionEvent.ACTION_UP -> touchController.onActionUp()
                        MotionEvent.ACTION_CANCEL -> {
                            floatingButtonToggleController.onButtonPressCancelledOrDragged(config.id)
                            touchController.onActionCancel()
                        }
                    }
                    true
                }

                btnView.visibility = if (shouldBeVisible) View.VISIBLE else View.GONE
                safeAddView(btnView, params)
                floatingButtonViews[config.id] = ManagedButtonView(config, btnView, params, touchController)
            } else {
                val updatedView = existing.view
                styleMacroButtonView(
                    updatedView,
                    config,
                    isPlaying = existing.touchController.isHoldActive || isButtonPlaying(config)
                )
                var layoutChanged = false
                if (existing.params.width != sizePx || existing.params.height != sizePx) {
                    existing.params.width = sizePx
                    existing.params.height = sizePx
                    layoutChanged = true
                }
                if (abs(existing.config.posX - config.posX) > 4 || abs(existing.config.posY - config.posY) > 4) {
                    existing.params.x = clampedX
                    existing.params.y = clampedY
                    layoutChanged = true
                }
                val targetVis = if (shouldBeVisible) View.VISIBLE else View.GONE
                if (updatedView.visibility != targetVis) {
                    updatedView.visibility = targetVis
                }
                if (layoutChanged) {
                    safeUpdateViewLayout(updatedView, existing.params)
                }
                floatingButtonViews[config.id] = existing.copy(config = config)
            }
        }
    }

    private fun applyFloatingButtonsVisibility() {
        val visible = areMacroButtonsVisible && dockState != DockState.DOCK_RECORDING
        val vis = if (visible) View.VISIBLE else View.GONE
        floatingButtonViews.values.forEach { managed ->
            managed.view.visibility = vis
        }
    }

    private fun createMacroButtonView(config: FloatingButtonConfig, sizePx: Int): TextView {
        return TextView(this).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dpToPx(6), dpToPx(4), dpToPx(6), dpToPx(4))
            width = sizePx
            height = sizePx
            styleMacroButtonView(this, config, isPlaying = false)
        }
    }

    private fun styleMacroButtonView(view: TextView, config: FloatingButtonConfig, isPlaying: Boolean) {
        val label = config.label.ifBlank { "M" }.take(8)
        val alphaValue = config.alpha.coerceIn(0.30f, 1.0f)
        val signature = "$label|${config.colorArgb}|$alphaValue|$isPlaying"
        if (view.tag == signature) {
            return
        }
        view.tag = signature

        val accentColor = config.colorArgb.toInt()
        val fillColor = if (isPlaying) accentColor else Color.argb(232, 25, 22, 34)
        val strokeColor = if (isPlaying) COLOR_TEXT_PRIMARY else accentColor
        val textColor = if (isPlaying) COLOR_OBSIDIAN else COLOR_TEXT_PRIMARY

        view.text = label
        view.setTextColor(textColor)
        view.alpha = alphaValue
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            setStroke(dpToPx(if (isPlaying) 2.5f else 1.75f), strokeColor)
        }
    }

    private fun updateButtonHighlights() {
        floatingButtonViews.values.forEach { managed ->
            val playing = managed.touchController.isHoldActive || isButtonPlaying(managed.config)
            styleMacroButtonView(managed.view, managed.config, isPlaying = playing)
        }
    }

    private fun isButtonPlaying(config: FloatingButtonConfig): Boolean {
        val macroId = config.macroId ?: return false
        return container.playbackEngine.isPlayingMacro(macroId)
    }

    private fun isFloatingButtonInHoldMode(buttonId: Long): Boolean {
        val config = floatingButtonViews[buttonId]?.config ?: return false
        return when (config.triggerMode) {
            FloatingButtonTriggerMode.HOLD_TO_REPEAT -> true
            FloatingButtonTriggerMode.TOGGLE -> false
            FloatingButtonTriggerMode.FOLLOW_MACRO -> {
                if (currentSettings.defaultRepeatMode == RepeatMode.HOLD_TO_REPEAT) {
                    true
                } else {
                    val macroId = config.macroId ?: return false
                    cachedMacrosById[macroId]?.repeatMode == RepeatMode.HOLD_TO_REPEAT
                }
            }
        }
    }

    private fun isDockPlayInHoldMode(): Boolean {
        if (currentSettings.defaultRepeatMode == RepeatMode.HOLD_TO_REPEAT) return true
        val macro = activeMacroId?.let { cachedMacrosById[it] } ?: cachedMacros.firstOrNull()
        return macro?.repeatMode == RepeatMode.HOLD_TO_REPEAT
    }

    private fun onFloatingMacroButtonTapped(buttonId: Long) {
        val config = floatingButtonViews[buttonId]?.config ?: return
        val macro = config.macroId?.let { cachedMacrosById[it] }
        val (width, height) = getScreenDimensions()
        val repeatOverride = if (
            config.triggerMode == FloatingButtonTriggerMode.TOGGLE &&
            macro?.repeatMode == RepeatMode.HOLD_TO_REPEAT
        ) {
            RepeatMode.INFINITE
        } else {
            null
        }
        val outcome = floatingButtonToggleController.onButtonTapped(
            buttonId = buttonId,
            macro = macro,
            targetWidth = width,
            targetHeight = height,
            turboZeroGap = currentSettings.turboZeroGapEnabled,
            repeatModeOverride = repeatOverride
        )
        if (outcome == FloatingButtonTapOutcome.UNASSIGNED) {
            Toast.makeText(
                this,
                "Assign a saved macro to '${config.label.ifBlank { "button" }}' in MacroX.",
                Toast.LENGTH_SHORT
            ).show()
        }
        updateButtonHighlights()
    }

    private fun startFloatingButtonHoldPlayback(buttonId: Long) {
        val managed = floatingButtonViews[buttonId] ?: return
        val config = managed.config
        val macroId = config.macroId
        val macro = macroId?.let { cachedMacrosById[it] }
        if (macroId == null || macro == null) {
            managed.touchController.onExternalCancel()
            isFloatingButtonHoldActive = floatingButtonViews.values.any { it.touchController.isHoldActive }
            syncDirectHoldMonitorState()
            syncAutoHideConditions()
            updateButtonHighlights()
            Toast.makeText(
                this,
                "Assign a saved macro to '${config.label.ifBlank { "button" }}' in MacroX.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val (width, height) = getScreenDimensions()
        val started = container.playbackEngine.startMacro(
            macro = macro,
            targetWidth = width,
            targetHeight = height,
            buttonId = buttonId,
            repeatModeOverride = RepeatMode.HOLD_TO_REPEAT,
            turboZeroGap = currentSettings.turboZeroGapEnabled,
            fromScreenTouchHold = true,
            allowConcurrentMacros = true
        )
        if (started) {
            holdSessionCoordinator.onFloatingButtonHoldStarted(buttonId, macroId)
        } else {
            managed.touchController.onExternalCancel()
            isFloatingButtonHoldActive = floatingButtonViews.values.any { it.touchController.isHoldActive }
            syncDirectHoldMonitorState()
            syncAutoHideConditions()
        }
        updateButtonHighlights()
    }

    private fun startDockHoldPlayback(fromScreenTouchHold: Boolean, isVolumeUp: Boolean = false) {
        val macro = activeMacroId?.let { cachedMacrosById[it] } ?: cachedMacros.firstOrNull()
        if (macro == null) {
            if (!isVolumeUp) {
                isDockPlayHoldActive = false
                dockPlayHoldController?.onExternalCancel()
                syncDirectHoldMonitorState()
                syncAutoHideConditions()
            }
            Toast.makeText(
                this,
                "No saved macro yet — tap ● on the dock to record one.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        val (width, height) = getScreenDimensions()
        val started = container.playbackEngine.startMacro(
            macro = macro,
            targetWidth = width,
            targetHeight = height,
            speedOverride = currentSettings.defaultPlaybackSpeed,
            repeatModeOverride = RepeatMode.HOLD_TO_REPEAT,
            turboZeroGap = currentSettings.turboZeroGapEnabled,
            fromScreenTouchHold = fromScreenTouchHold,
            allowConcurrentMacros = true
        )
        if (started) {
            if (isVolumeUp) {
                holdSessionCoordinator.onVolumeUpHoldStarted(macro.id)
            } else {
                holdSessionCoordinator.onDockHoldStarted(macro.id)
            }
        } else if (!isVolumeUp) {
            isDockPlayHoldActive = false
            dockPlayHoldController?.onExternalCancel()
            syncDirectHoldMonitorState()
            syncAutoHideConditions()
        }
        updateButtonHighlights()
    }

    private fun startVolumeUpHoldPlayback() {
        if (dockState == DockState.DOCK_RECORDING) return
        val macro = activeMacroId?.let { cachedMacrosById[it] } ?: cachedMacros.firstOrNull()
        if (macro == null) {
            Toast.makeText(
                this,
                "Select or record a macro before using Volume Up Hold-to-Repeat.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        isVolumeUpHoldActive = true
        syncAutoHideConditions()
        startDockHoldPlayback(fromScreenTouchHold = false, isVolumeUp = true)
    }

    private fun stopVolumeUpHoldPlayback() {
        if (isVolumeUpHoldActive) {
            isVolumeUpHoldActive = false
            holdSessionCoordinator.onVolumeUpHoldStopped()
            syncAutoHideConditions()
            updateButtonHighlights()
        }
    }

    private fun updateDockPlayHoldVisual(isHolding: Boolean) {
        if (isHolding) {
            idlePlayBtn?.background = circleDrawable(COLOR_STATUS_WARNING, COLOR_TEXT_PRIMARY)
        } else {
            updatePlaybackIndicators(container.playbackEngine.state.value)
        }
    }

    private fun isAnyHoldActive(): Boolean =
        isDockPlayHoldActive || isFloatingButtonHoldActive || isVolumeUpHoldActive

    private fun isAnyScreenHoldActive(): Boolean =
        isDockPlayHoldActive || isFloatingButtonHoldActive

    private fun getViewScreenBounds(view: View?): DockScreenBounds? {
        if (view == null || view.width <= 0 || view.height <= 0) return null
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return DockScreenBounds(
            left = loc[0],
            top = loc[1],
            right = loc[0] + view.width,
            bottom = loc[1] + view.height
        )
    }

    private fun canUseDirectHardwareHoldMonitor(): Boolean {
        val directStatus = container.directCoordinator.engineStatus.value
        return BuildConfig.DIRECT_MODE_ENABLED &&
            currentSettings.preferDirectMode &&
            directStatus.isActive &&
            directStatus.capabilities.canCaptureRawTouch &&
            dockState != DockState.DOCK_RECORDING &&
            !isDirectPassiveRecording
    }

    private fun hasAnyHoldCapableTrigger(): Boolean {
        if (currentSettings.defaultRepeatMode == RepeatMode.HOLD_TO_REPEAT) return true
        return floatingButtonViews.values.any { managed ->
            isFloatingButtonInHoldMode(managed.config.id)
        }
    }

    private fun shouldKeepDirectHoldMonitorRunning(): Boolean {
        return canUseDirectHardwareHoldMonitor() &&
            (pressedHoldTriggers.isNotEmpty() ||
                isAnyScreenHoldActive() ||
                (container.playbackEngine.isPlayingAny() && hasAnyHoldCapableTrigger()))
    }

    private fun isTriggerStillHoldActive(key: HoldTriggerKey): Boolean {
        return when (key) {
            is HoldTriggerKey.FloatingButton ->
                floatingButtonViews[key.buttonId]?.touchController?.isHoldActive == true
            HoldTriggerKey.DockPlay ->
                isDockPlayHoldActive && dockPlayHoldController?.isHoldActive == true
        }
    }

    private fun runWhenHardwareHoldMonitorReady(
        key: HoldTriggerKey,
        onReadyToPlay: () -> Unit
    ) {
        if (directHoldMonitorState != DirectHoldMonitorState.STARTING) {
            onReadyToPlay()
            return
        }
        val inFlightJob = directHoldMonitorJob
        if (inFlightJob == null || !inFlightJob.isActive) {
            onReadyToPlay()
            return
        }
        serviceScope.launch {
            inFlightJob.join()
            if (isTriggerStillHoldActive(key)) {
                onReadyToPlay()
            }
        }
    }

    /**
     * Maintains a single shared `/dev/input/eventX` hardware finger-release stream across all
     * active/pending Hold-to-Repeat triggers and any active Direct Mode playback when hold-capable
     * buttons exist. Sharing one capture stream prevents pressing a second Hold button from
     * tearing down an active hold, and ensures pressing a Hold button while another macro is
     * already injecting touches survives synthetic `ACTION_CANCEL` during the drag-delay window.
     */
    private fun syncDirectHoldMonitorState() {
        val shouldRun = shouldKeepDirectHoldMonitorRunning()
        if (!shouldRun) {
            if (directHoldMonitorState != DirectHoldMonitorState.IDLE || directHoldMonitorJob != null) {
                stopDirectHoldReleaseMonitor()
            }
            return
        }

        if (directHoldMonitorState != DirectHoldMonitorState.IDLE) {
            return
        }

        val seq = directHoldSessionSeq.incrementAndGet()
        directHoldMonitorJob?.cancel()
        directHoldMonitorState = DirectHoldMonitorState.STARTING
        isDirectHoldMonitorActive = true

        val (width, height) = getScreenDimensions()
        val rotation = currentDisplayRotation()

        directHoldMonitorJob = serviceScope.launch {
            val started: Boolean = withContext(Dispatchers.IO) {
                runCatching {
                    container.directCoordinator.directEngine.startCapture(
                        displayWidth = width,
                        displayHeight = height,
                        displayRotation = rotation,
                        onFrame = { frame ->
                            if (directHoldSessionSeq.get() != seq) return@startCapture
                            val releasedKeys = directMultiHoldTracker.onHardwareFrame(frame)
                            if (releasedKeys.isNotEmpty()) {
                                serviceScope.launch(Dispatchers.Main.immediate) {
                                    if (directHoldSessionSeq.get() == seq) {
                                        for (releasedKey in releasedKeys) {
                                            handleHardwareTriggerReleased(releasedKey)
                                        }
                                        syncDirectHoldMonitorState()
                                    }
                                }
                            }
                        },
                        onDisconnected = { _ ->
                            serviceScope.launch(Dispatchers.Main.immediate) {
                                if (directHoldSessionSeq.get() == seq) {
                                    stopAllHardwareMonitoredScreenHolds()
                                }
                            }
                        }
                    ).isSuccess
                }.getOrDefault(false)
            }

            if (directHoldSessionSeq.get() != seq || !shouldKeepDirectHoldMonitorRunning()) {
                if (directHoldSessionSeq.get() == seq) {
                    directHoldMonitorState = DirectHoldMonitorState.IDLE
                    isDirectHoldMonitorActive = false
                    directHoldMonitorJob = null
                }
                if (started && !isDirectPassiveRecording) {
                    dispatchDirectStopCaptureDetached()
                }
                return@launch
            }

            if (started) {
                directHoldMonitorState = DirectHoldMonitorState.ACTIVE
                isDirectHoldMonitorActive = true
            } else {
                directHoldMonitorState = DirectHoldMonitorState.IDLE
                isDirectHoldMonitorActive = false
                directHoldMonitorJob = null
                cancelViewCancelledHoldsWithoutHardwareMonitor()
            }
        }
    }

    private fun cancelViewCancelledHoldsWithoutHardwareMonitor() {
        dockPlayHoldController?.let { controller ->
            if (controller.isAwaitingHardwareAfterViewCancel) {
                pressedHoldTriggers.remove(HoldTriggerKey.DockPlay)
                directMultiHoldTracker.unregisterTrigger(HoldTriggerKey.DockPlay)
                isDockPlayHoldActive = false
                controller.onExternalCancel()
            }
        }
        floatingButtonViews.values.forEach { managed ->
            if (managed.touchController.isAwaitingHardwareAfterViewCancel) {
                val key = HoldTriggerKey.FloatingButton(managed.config.id)
                pressedHoldTriggers.remove(key)
                directMultiHoldTracker.unregisterTrigger(key)
                managed.touchController.onExternalCancel()
            }
        }
        isFloatingButtonHoldActive = floatingButtonViews.values.any { it.touchController.isHoldActive }
        isDockPlayHoldActive = dockPlayHoldController?.isHoldActive == true
        syncAutoHideConditions()
        updateButtonHighlights()
    }

    private fun stopDirectHoldReleaseMonitor() {
        directHoldSessionSeq.incrementAndGet()
        directHoldMonitorJob?.cancel()
        directHoldMonitorJob = null
        val wasRunning = directHoldMonitorState != DirectHoldMonitorState.IDLE
        directHoldMonitorState = DirectHoldMonitorState.IDLE
        isDirectHoldMonitorActive = false
        holdSessionCoordinator.clearHardwareMonitorOwner()
        if (wasRunning && !isDirectPassiveRecording) {
            dispatchDirectStopCaptureDetached()
        }
    }

    private fun handleHardwareTriggerReleased(key: HoldTriggerKey) {
        pressedHoldTriggers.remove(key)
        directMultiHoldTracker.unregisterTrigger(key)
        when (key) {
            is HoldTriggerKey.FloatingButton -> {
                floatingButtonViews[key.buttonId]?.touchController?.onExternalCancel()
            }
            HoldTriggerKey.DockPlay -> {
                isDockPlayHoldActive = false
                dockPlayHoldController?.onExternalCancel()
            }
        }
        isFloatingButtonHoldActive = floatingButtonViews.values.any { it.touchController.isHoldActive }
        isDockPlayHoldActive = dockPlayHoldController?.isHoldActive == true
        syncAutoHideConditions()
        updateButtonHighlights()
    }

    private fun stopAllHardwareMonitoredScreenHolds() {
        stopDirectHoldReleaseMonitor()
        pressedHoldTriggers.clear()
        directMultiHoldTracker.clear()
        holdSessionCoordinator.onHardwareHoldReleased(
            sessionSeq = null,
            onCancelButtonController = { btnId ->
                floatingButtonViews[btnId]?.touchController?.onExternalCancel()
            },
            onCancelDockController = {
                isDockPlayHoldActive = false
                dockPlayHoldController?.onExternalCancel()
            }
        )
        // Also cancel any pending (<90ms) View-cancelled triggers that no longer have hardware tracking
        floatingButtonViews.values.forEach { managed ->
            if (managed.touchController.isAwaitingHardwareAfterViewCancel || managed.touchController.isHoldActive) {
                managed.touchController.onExternalCancel()
            }
        }
        if (dockPlayHoldController?.isAwaitingHardwareAfterViewCancel == true ||
            dockPlayHoldController?.isHoldActive == true
        ) {
            dockPlayHoldController?.onExternalCancel()
        }
        isFloatingButtonHoldActive = floatingButtonViews.values.any { it.touchController.isHoldActive }
        isDockPlayHoldActive = dockPlayHoldController?.isHoldActive == true
        syncAutoHideConditions()
        updateButtonHighlights()
    }

    private fun reconcileFinishedHoldTriggers(activeMacroIds: Set<Long>) {
        var changed = false
        for (buttonId in holdSessionCoordinator.findOrphanedHeldButtons(activeMacroIds)) {
            changed = true
            holdSessionCoordinator.onFloatingButtonHoldStoppedByEngine(buttonId)
            val key = HoldTriggerKey.FloatingButton(buttonId)
            pressedHoldTriggers.remove(key)
            directMultiHoldTracker.unregisterTrigger(key)
            floatingButtonViews[buttonId]?.touchController?.onExternalCancel()
        }
        if (holdSessionCoordinator.isDockHoldOrphaned(activeMacroIds)) {
            changed = true
            holdSessionCoordinator.onDockHoldStoppedByEngine()
            pressedHoldTriggers.remove(HoldTriggerKey.DockPlay)
            directMultiHoldTracker.unregisterTrigger(HoldTriggerKey.DockPlay)
            isDockPlayHoldActive = false
            dockPlayHoldController?.onExternalCancel()
        }
        if (holdSessionCoordinator.isVolumeUpHoldOrphaned(activeMacroIds)) {
            changed = true
            holdSessionCoordinator.onVolumeUpHoldStoppedByEngine()
            isVolumeUpHoldActive = false
        }
        if (changed) {
            isFloatingButtonHoldActive = floatingButtonViews.values.any { it.touchController.isHoldActive }
            isDockPlayHoldActive = dockPlayHoldController?.isHoldActive == true
            syncAutoHideConditions()
        }
    }

    private fun cancelAllActiveHoldTriggers() {
        pressedHoldTriggers.clear()
        directMultiHoldTracker.clear()
        stopDirectHoldReleaseMonitor()
        holdSessionCoordinator.clearAllHoldTracking()
        isDockPlayHoldActive = false
        isFloatingButtonHoldActive = false
        isVolumeUpHoldActive = false
        dockPlayHoldController?.onExternalCancel()
        floatingButtonViews.values.forEach { it.touchController.onExternalCancel() }
        syncAutoHideConditions()
    }

    private fun syncAutoHideConditions() {
        autoHideController.updateConditions(
            dockState = dockState,
            isDragging = isDockDragging,
            isHoldingTrigger = isAnyHoldActive(),
            delaySec = currentSettings.dockAutoHideDelaySec
        )
    }

    // -------------------------------------------------------------------------
    // 4. DRAG, EDGE SNAPPING & VIEW HELPERS
    // -------------------------------------------------------------------------

    @SuppressLint("ClickableViewAccessibility")
    private fun createDockDragListener(rootView: View): View.OnTouchListener {
        var initialX = 0
        var initialY = 0
        var startX = 0f
        var startY = 0f
        var isDragging = false
        val slop = dpToPx(6)

        return View.OnTouchListener { _, event ->
            val params = dockParams ?: return@OnTouchListener true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    startX = event.rawX
                    startY = event.rawY
                    isDragging = false
                    isDockDragging = true
                    syncAutoHideConditions()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - startX).roundToInt()
                    val dy = (event.rawY - startY).roundToInt()
                    if (!isDragging && (abs(dx) > slop || abs(dy) > slop)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val (w, h) = getScreenDimensions()
                        params.x = (initialX + dx).coerceIn(0, (w - rootView.width).coerceAtLeast(0))
                        params.y = (initialY + dy).coerceIn(0, (h - rootView.height).coerceAtLeast(0))
                        safeUpdateViewLayout(rootView, params)
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDockDragging = false
                    if (isDragging) {
                        val (w, _) = getScreenDimensions()
                        expandedDockX = params.x
                        expandedDockY = params.y
                        dockEdge = if (params.x + rootView.width / 2 <= w / 2) DockEdge.LEFT else DockEdge.RIGHT
                        updateEdgeTabShape()
                        persistDockPosition()
                    }
                    syncAutoHideConditions()
                    true
                }

                else -> true
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachEdgeTabBehavior(
        tabView: View,
        rootView: View,
        params: WindowManager.LayoutParams
    ) {
        var initialY = 0
        var startX = 0f
        var startY = 0f
        var isDragging = false
        val slop = dpToPx(8)

        tabView.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialY = params.y
                    startX = event.rawX
                    startY = event.rawY
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - startX).roundToInt()
                    val dy = (event.rawY - startY).roundToInt()
                    if (!isDragging && (abs(dx) > slop || abs(dy) > slop)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val (w, h) = getScreenDimensions()
                        val tabW = dpToPx(EDGE_TAB_WIDTH_DP)
                        val tabH = dpToPx(EDGE_TAB_HEIGHT_DP)
                        val nextEdge = if (event.rawX <= w / 2f) DockEdge.LEFT else DockEdge.RIGHT
                        if (nextEdge != dockEdge) {
                            dockEdge = nextEdge
                            updateEdgeTabShape()
                        }
                        params.x = if (dockEdge == DockEdge.LEFT) 0 else (w - tabW).coerceAtLeast(0)
                        params.y = (initialY + dy).coerceIn(dpToPx(24), (h - tabH - dpToPx(24)).coerceAtLeast(0))
                        safeUpdateViewLayout(rootView, params)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        expandedDockY = params.y
                        persistDockPosition()
                    } else {
                        transitionDockState(DockState.DOCK_IDLE)
                    }
                    true
                }

                else -> true
            }
        }
    }

    private fun persistDockPosition() {
        val edge = dockEdge
        val x = expandedDockX
        val y = expandedDockY
        serviceScope.launch(Dispatchers.IO) {
            container.settingsRepository.updateDockPosition(edge, x, y)
        }
    }

    private fun makeCircleIconButton(
        icon: DockIconType,
        bgColor: Int,
        iconColor: Int,
        contentDesc: String,
        onClick: () -> Unit
    ): ImageView {
        val sz = dpToPx(34)
        return ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(sz, sz)
            scaleType = ImageView.ScaleType.CENTER
            isClickable = true
            contentDescription = contentDesc
            background = circleDrawable(bgColor, Color.TRANSPARENT)
            setImageDrawable(DockIconDrawable(icon, iconColor, dpToPx(17)))
            setOnClickListener { onClick() }
        }
    }

    private fun makePillChip(label: String, selected: Boolean, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            isClickable = true
            setPadding(dpToPx(6), dpToPx(4), dpToPx(6), dpToPx(4))
            stylePillChip(this, selected, COLOR_ELECTRIC_PURPLE)
            setOnClickListener { onClick() }
        }
    }

    private fun stylePillChip(tv: TextView, selected: Boolean, accentColor: Int) {
        tv.setTextColor(if (selected) COLOR_TEXT_PRIMARY else COLOR_TEXT_SECONDARY)
        tv.background = roundedDrawable(
            fillColor = if (selected) accentColor else COLOR_SURFACE_SECONDARY,
            strokeColor = if (selected) COLOR_BRIGHT_PURPLE else COLOR_SURFACE_DIVIDER,
            strokeWidthPx = dpToPx(1f),
            cornerRadiusPx = dpToPx(10f).toFloat()
        )
    }

    private fun circleDrawable(fillColor: Int, strokeColor: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            if (strokeColor != Color.TRANSPARENT) {
                setStroke(dpToPx(1f), strokeColor)
            }
        }

    private fun openMainApp(openSaveDialog: Boolean) {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_OPEN_SAVE_DIALOG, openSaveDialog)
        }
        runCatching { startActivity(intent) }
            .onFailure { Log.e(TAG, "Unable to launch MainActivity from overlay", it) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragBehavior(
        target: View,
        rootView: View,
        params: WindowManager.LayoutParams,
        onTap: (() -> Unit)?,
        onDragFinished: ((Int, Int) -> Unit)?
    ) {
        var initialX = 0
        var initialY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var isDragging = false
        val slop = dpToPx(8)

        target.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchStartX).roundToInt()
                    val dy = (event.rawY - touchStartY).roundToInt()
                    if (!isDragging && (abs(dx) > slop || abs(dy) > slop)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val (w, h) = getScreenDimensions()
                        params.x = (initialX + dx).coerceIn(0, (w - rootView.width).coerceAtLeast(0))
                        params.y = (initialY + dy).coerceIn(0, (h - rootView.height).coerceAtLeast(0))
                        safeUpdateViewLayout(rootView, params)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        onDragFinished?.invoke(params.x, params.y)
                    } else {
                        onTap?.invoke()
                    }
                    true
                }

                else -> true
            }
        }
    }

    private fun createOverlayLayoutParams(x: Int, y: Int): WindowManager.LayoutParams {
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SPLIT_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }
    }

    private fun spacer(widthPx: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(widthPx, 1)
    }

    private fun roundedDrawable(
        fillColor: Int,
        strokeColor: Int,
        strokeWidthPx: Int,
        cornerRadiusPx: Float
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = cornerRadiusPx
        setColor(fillColor)
        if (strokeWidthPx > 0 && strokeColor != Color.TRANSPARENT) {
            setStroke(strokeWidthPx, strokeColor)
        }
    }

    private fun formatSpeedLabel(speed: Float): String {
        return if (speed >= 1f && abs(speed - speed.roundToInt()) < 0.01f) {
            "${speed.roundToInt()}x"
        } else {
            String.format(Locale.US, "%.2fx", speed).trimEnd('0').trimEnd('.')
        }
    }

    private fun getScreenDimensions(): Pair<Int, Int> {
        val displayManager = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val defaultDisplay = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        val rotation = defaultDisplay?.rotation
        val isLandscape = when (rotation) {
            Surface.ROTATION_90, Surface.ROTATION_270 -> true
            Surface.ROTATION_0, Surface.ROTATION_180 -> false
            else -> resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        }

        val (rawW, rawH) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // maximumWindowMetrics reflects full physical display bounds (including status/nav bars
            // and cutouts), matching MotionEvent.getRawX/getRawY and dispatchGesture() coordinates.
            val bounds = windowManager.maximumWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            (defaultDisplay ?: windowManager.defaultDisplay).getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }

        var overlayRight = 0
        var overlayBottom = 0
        touchPadView?.let { pad ->
            if (pad.isAttachedToWindow && pad.width > 0 && pad.height > 0) {
                val loc = IntArray(2)
                pad.getLocationOnScreen(loc)
                overlayRight = loc[0] + pad.width
                overlayBottom = loc[1] + pad.height
            }
        }

        return LiveTouchEchoCoordinator.resolveDisplayBounds(
            rawWidthPx = rawW,
            rawHeightPx = rawH,
            isLandscape = isLandscape,
            overlayRightPx = overlayRight,
            overlayBottomPx = overlayBottom
        )
    }

    private fun safeAddView(view: View, params: WindowManager.LayoutParams) {
        try {
            windowManager.addView(view, params)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add overlay view", e)
        }
    }

    private fun safeUpdateViewLayout(view: View, params: WindowManager.LayoutParams): Boolean {
        return try {
            if (view.isAttachedToWindow) {
                windowManager.updateViewLayout(view, params)
                true
            } else {
                false
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update overlay view layout", e)
            false
        }
    }

    private fun safeRemoveView(view: View) {
        try {
            if (view.isAttachedToWindow) {
                windowManager.removeView(view)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to remove overlay view", e)
        }
    }

    private fun startAsForeground(isRecording: Boolean): Boolean {
        return try {
            val notification = buildNotification(isRecording)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to promote FloatingOverlayService to foreground", e)
            false
        }
    }

    private fun stopSelfSafely() {
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        stopSelf()
    }

    private fun buildNotification(isRecording: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopAllIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, FloatingOverlayService::class.java).setAction(ACTION_STOP_ALL_PLAYBACK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val expandDockIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, FloatingOverlayService::class.java).setAction(ACTION_EXPAND_DOCK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val closeOverlayIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, FloatingOverlayService::class.java).setAction(ACTION_STOP_ALL_OVERLAYS),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(if (isRecording) "MacroX Recording Active" else "MacroX Gaming Dock Active")
            .setContentText("Record & replay macros from the unified dock. Tap STOP ALL anytime.")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(0, "STOP ALL", stopAllIntent)
            .addAction(0, "Show Dock", expandDockIntent)
            .addAction(0, "Close", closeOverlayIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "MacroX Floating Controls",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps the MacroX unified floating dock and recording overlay running cleanly."
        }
        manager.createNotificationChannel(channel)
    }

    private fun dpToPx(dp: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp.toFloat(), resources.displayMetrics).roundToInt()

    private fun dpToPx(dp: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics).roundToInt()

    companion object {
        private const val TAG = "FloatingOverlayService"
        private const val CHANNEL_ID = "macrox_overlay_channel"
        private const val NOTIFICATION_ID = 4201
        private const val DIRECT_FRAME_CHANNEL_CAPACITY = 256

        private const val EDGE_TAB_WIDTH_DP = 18
        private const val EDGE_TAB_HEIGHT_DP = 60
        private const val EDGE_TAB_IDLE_ALPHA = 0.35f
        private const val EDGE_TAB_PLAYING_ALPHA = 0.72f

        private val COLOR_OBSIDIAN = Color.parseColor("#09090D")
        private val COLOR_DOCK_BG = Color.argb(236, 18, 17, 24)
        private val COLOR_SURFACE_SECONDARY = Color.parseColor("#191622")
        private val COLOR_SURFACE_ELEVATED = Color.parseColor("#211B2C")
        private val COLOR_SURFACE_DIVIDER = Color.parseColor("#292431")
        private val COLOR_BORDER_IDLE = Color.argb(195, 118, 81, 181)
        private val COLOR_ELECTRIC_PURPLE = Color.parseColor("#9B5CFF")
        private val COLOR_BRIGHT_PURPLE = Color.parseColor("#B47AFF")
        private val COLOR_PURPLE_SUBTLE = Color.parseColor("#2A1F42")
        private val COLOR_TEXT_PRIMARY = Color.parseColor("#F5F2FA")
        private val COLOR_TEXT_SECONDARY = Color.parseColor("#A6A0B2")
        private val COLOR_TEXT_MUTED = Color.parseColor("#706A7C")
        private val COLOR_STATUS_SUCCESS = Color.parseColor("#55D995")
        private val COLOR_STATUS_WARNING = Color.parseColor("#E8A849")
        private val COLOR_STATUS_ERROR = Color.parseColor("#FF5C78")
        private val COLOR_CRIMSON_SUBTLE = Color.parseColor("#351824")

        const val ACTION_START_MACRO_OVERLAY = "com.example.action.START_MACRO_OVERLAY"
        const val ACTION_STOP_MACRO_OVERLAY = "com.example.action.STOP_MACRO_OVERLAY"
        const val ACTION_START_RECORDING_OVERLAY = "com.example.action.START_RECORDING_OVERLAY"
        const val ACTION_STOP_RECORDING_OVERLAY = "com.example.action.STOP_RECORDING_OVERLAY"
        const val ACTION_STOP_ALL_PLAYBACK = "com.example.action.STOP_ALL_PLAYBACK"
        const val ACTION_STOP_ALL_OVERLAYS = "com.example.action.STOP_ALL_OVERLAYS"
        const val ACTION_EXPAND_DOCK = "com.example.action.EXPAND_DOCK"

        const val EXTRA_START_COLLAPSED = "extra_start_collapsed"
        const val EXTRA_RECORDING_MODE = "extra_recording_mode"
        const val EXTRA_SHOW_TRAILS = "extra_show_trails"

        fun startMacroOverlay(context: Context, startCollapsed: Boolean): Boolean {
            return runCatching {
                val intent = Intent(context, FloatingOverlayService::class.java).apply {
                    action = ACTION_START_MACRO_OVERLAY
                    putExtra(EXTRA_START_COLLAPSED, startCollapsed)
                }
                context.startForegroundService(intent)
                true
            }.getOrElse {
                Log.e(TAG, "Unable to start macro overlay service", it)
                false
            }
        }

        fun stopMacroOverlay(context: Context) {
            runCatching {
                val intent = Intent(context, FloatingOverlayService::class.java).apply {
                    action = ACTION_STOP_MACRO_OVERLAY
                }
                context.startService(intent)
            }
        }

        fun startRecordingOverlay(
            context: Context,
            mode: RecordingMode,
            showTrails: Boolean
        ): Boolean {
            return runCatching {
                val intent = Intent(context, FloatingOverlayService::class.java).apply {
                    action = ACTION_START_RECORDING_OVERLAY
                    putExtra(EXTRA_RECORDING_MODE, mode.name)
                    putExtra(EXTRA_SHOW_TRAILS, showTrails)
                }
                context.startForegroundService(intent)
                true
            }.getOrElse {
                Log.e(TAG, "Unable to start recording overlay service", it)
                false
            }
        }

        fun stopRecordingOverlay(context: Context) {
            runCatching {
                val intent = Intent(context, FloatingOverlayService::class.java).apply {
                    action = ACTION_STOP_RECORDING_OVERLAY
                }
                context.startService(intent)
            }
        }

        private const val DIRECT_STOP_CAPTURE_TIMEOUT_MS = 1_500L
    }
}
