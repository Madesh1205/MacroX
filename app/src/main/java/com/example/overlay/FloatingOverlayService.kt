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
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.GameMacroApplication
import com.example.MainActivity
import com.example.R
import com.example.accessibility.AccessibilityServiceBridge
import com.example.model.AppSettings
import com.example.model.DockEdge
import com.example.model.FloatingButtonConfig
import com.example.model.MacroData
import com.example.model.RecordingMode
import com.example.model.RepeatMode
import com.example.playback.GestureScheduler
import com.example.playback.PlaybackState
import com.example.recording.QuickSaveRecordingHandler
import com.example.recording.QuickSaveResult
import com.example.recording.RecordingStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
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

    // Floating trigger buttons
    private data class ManagedButtonView(
        val config: FloatingButtonConfig,
        val view: TextView,
        val params: WindowManager.LayoutParams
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
    private var expandedDockY: Int = 220
    private var hasAppliedInitialDockPos: Boolean = false

    // Recording session state
    private var recMode: RecordingMode = RecordingMode.OVERLAY_CAPTURE
    private var recShowTrails: Boolean = true
    private var isSavingRecording: Boolean = false
    private var lastToastErrorMessage: String? = null

    // Coroutine observers
    private var dataObserverJob: Job? = null
    private var playbackObserverJob: Job? = null
    private var recTimerJob: Job? = null
    private var recStateObserverJob: Job? = null
    private var a11yDisconnectObserverJob: Job? = null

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
            }
        )
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        AccessibilityServiceBridge.registerEmergencyStopListener {
            serviceScope.launch {
                if (dockState == DockState.DOCK_RECORDING) {
                    container.recordingEngine.pauseRecording()
                    updateRecordingCaptureLayer()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START_MACRO_OVERLAY

        when (action) {
            ACTION_STOP_ALL_PLAYBACK -> {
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
        container.playbackEngine.stopAll()
        AccessibilityServiceBridge.registerEmergencyStopListener(null)
        AccessibilityServiceBridge.registerToolbarInterceptHandler(null, null)
        AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
        teardownAllOverlayViews()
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
                updateButtonHighlights(state)
                when (state) {
                    is PlaybackState.Error -> {
                        if (state.message != lastToastErrorMessage) {
                            lastToastErrorMessage = state.message
                            Toast.makeText(this@FloatingOverlayService, state.message, Toast.LENGTH_SHORT).show()
                        }
                    }
                    PlaybackState.Idle, is PlaybackState.Playing -> {
                        lastToastErrorMessage = null
                    }
                    is PlaybackState.Interrupted -> {
                        Toast.makeText(
                            this@FloatingOverlayService,
                            "Macro interrupted by touch or system event.",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }

        a11yDisconnectObserverJob?.cancel()
        a11yDisconnectObserverJob = serviceScope.launch {
            var wasConnected = AccessibilityServiceBridge.isConnected.value
            AccessibilityServiceBridge.isConnected.collect { connected ->
                if (wasConnected && !connected) {
                    if (dockState == DockState.DOCK_RECORDING &&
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
                    if (container.playbackEngine.state.value is PlaybackState.Playing) {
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
    }

    private fun stopAllOverlaysAndShutdown() {
        container.playbackEngine.stopAll()
        AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
        AccessibilityServiceBridge.registerToolbarInterceptHandler(null, null)
        if (dockState == DockState.DOCK_RECORDING && !isSavingRecording) {
            container.recordingEngine.cancelSession()
        }
        teardownAllOverlayViews()
        stopSelfSafely()
    }

    private fun teardownAllOverlayViews() {
        dataObserverJob?.cancel()
        dataObserverJob = null
        playbackObserverJob?.cancel()
        playbackObserverJob = null
        recTimerJob?.cancel()
        recTimerJob = null
        recStateObserverJob?.cancel()
        recStateObserverJob = null
        a11yDisconnectObserverJob?.cancel()
        a11yDisconnectObserverJob = null

        touchPadView?.let { safeRemoveView(it) }
        touchPadView = null

        floatingButtonViews.values.forEach { safeRemoveView(it.view) }
        floatingButtonViews.clear()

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
            contentDesc = "Play or stop active macro"
        ) {
            onDockPlayOrStopClicked()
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
            areMacroButtonsVisible = !areMacroButtonsVisible
            val vis = if (areMacroButtonsVisible) View.VISIBLE else View.GONE
            floatingButtonViews.values.forEach { it.view.visibility = vis }
            refreshButtonsToggleIcon()
            Toast.makeText(
                this,
                if (areMacroButtonsVisible) "Floating buttons shown" else "Floating buttons hidden",
                Toast.LENGTH_SHORT
            ).show()
        }
        idleButtonsToggleBtn = btnsToggle

        row.addView(grip)
        row.addView(hideBtn)
        row.addView(spacer(dpToPx(5)))
        row.addView(playBtn)
        row.addView(chip)
        row.addView(recBtn)
        row.addView(spacer(dpToPx(5)))
        row.addView(btnsToggle)

        // Attach drag on grip after dockParams exists via post-binding or direct wrapper
        grip.setOnTouchListener(createDockDragListener(rootForDrag))
        return row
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
                if (recMode == RecordingMode.OVERLAY_CAPTURE) {
                    container.recordingEngine.togglePassthrough()
                } else {
                    container.recordingEngine.pauseRecording()
                }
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
            val nextMode = if (currentSettings.defaultRepeatMode == RepeatMode.INFINITE) {
                RepeatMode.ONCE
            } else {
                RepeatMode.INFINITE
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
        refreshDockActiveMacroAndControls()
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

    private fun applyDockWindowPositionForState(state: DockState) {
        val root = dockRootContainer ?: return
        val params = dockParams ?: return
        val (screenW, screenH) = getScreenDimensions()

        if (state == DockState.EDGE_TAB_HIDDEN) {
            val tabW = dpToPx(EDGE_TAB_WIDTH_DP)
            val tabH = dpToPx(EDGE_TAB_HEIGHT_DP)
            params.x = if (dockEdge == DockEdge.LEFT) 0 else (screenW - tabW).coerceAtLeast(0)
            params.y = expandedDockY.coerceIn(dpToPx(24), (screenH - tabH - dpToPx(24)).coerceAtLeast(0))
        } else {
            val estWidth = if (state == DockState.DOCK_DRAWER_OPEN) dpToPx(276) else dpToPx(264)
            val estHeight = if (state == DockState.DOCK_DRAWER_OPEN) dpToPx(290) else dpToPx(56)
            val preferredX = if (dockEdge == DockEdge.RIGHT) {
                (screenW - estWidth - dpToPx(10)).coerceAtLeast(dpToPx(8))
            } else {
                expandedDockX.coerceIn(dpToPx(8), (screenW - estWidth - dpToPx(8)).coerceAtLeast(dpToPx(8)))
            }
            params.x = preferredX
            params.y = expandedDockY.coerceIn(dpToPx(16), (screenH - estHeight - dpToPx(16)).coerceAtLeast(dpToPx(16)))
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
        val isPlaying = container.playbackEngine.state.value is PlaybackState.Playing
        tab.alpha = if (isPlaying) EDGE_TAB_PLAYING_ALPHA else EDGE_TAB_IDLE_ALPHA
        tab.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = radii
            setColor(COLOR_DOCK_BG)
            setStroke(dpToPx(1f), if (isPlaying) COLOR_ELECTRIC_PURPLE else COLOR_BORDER_IDLE)
        }
        edgeTabChevron?.setImageDrawable(
            DockIconDrawable(
                iconType = if (dockEdge == DockEdge.LEFT) DockIconType.CHEVRON_RIGHT else DockIconType.CHEVRON_LEFT,
                tintColor = if (isPlaying) COLOR_BRIGHT_PURPLE else COLOR_TEXT_PRIMARY,
                sizePx = dpToPx(14)
            )
        )
        edgeTabIndicator?.background = roundedDrawable(
            fillColor = if (isPlaying) COLOR_STATUS_SUCCESS else COLOR_ELECTRIC_PURPLE,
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
        val isPlaying = container.playbackEngine.state.value is PlaybackState.Playing
        val strokeColor = when {
            dockState == DockState.DOCK_RECORDING -> COLOR_STATUS_ERROR
            isPlaying -> COLOR_BRIGHT_PURPLE
            else -> COLOR_BORDER_IDLE
        }
        dockCardContainer?.background = roundedDrawable(
            fillColor = COLOR_DOCK_BG,
            strokeColor = strokeColor,
            strokeWidthPx = dpToPx(if (isPlaying || dockState == DockState.DOCK_RECORDING) 1.5f else 1.25f),
            cornerRadiusPx = dpToPx(20f).toFloat()
        )
    }

    private fun refreshDockActiveMacroAndControls() {
        val activeMacro = activeMacroId?.let { cachedMacrosById[it] }
        val speedText = formatSpeedLabel(currentSettings.defaultPlaybackSpeed)
        val turboBadge = if (currentSettings.turboZeroGapEnabled) "⚡" else ""
        val loopBadge = if (currentSettings.defaultRepeatMode == RepeatMode.INFINITE) "∞" else ""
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

        // Loop chip
        drawerLoopChip?.apply {
            val infinite = currentSettings.defaultRepeatMode == RepeatMode.INFINITE
            text = if (infinite) "∞ LOOP ON" else "1x ONCE"
            stylePillChip(this, infinite, accentColor = COLOR_BRIGHT_PURPLE)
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
                        text = "${macro.strokes.size} act · ${macro.totalDurationMs}ms"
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
        idlePlayBtn?.apply {
            background = circleDrawable(
                fillColor = if (isPlaying) COLOR_STATUS_ERROR else COLOR_ELECTRIC_PURPLE,
                strokeColor = if (isPlaying) COLOR_TEXT_PRIMARY else Color.TRANSPARENT
            )
            setImageDrawable(
                DockIconDrawable(
                    iconType = if (isPlaying) DockIconType.STOP else DockIconType.PLAY,
                    tintColor = COLOR_TEXT_PRIMARY,
                    sizePx = dpToPx(18)
                )
            )
        }
        updateDockCardBorder()
        updateEdgeTabShape()
    }

    private fun onDockPlayOrStopClicked() {
        if (container.playbackEngine.state.value is PlaybackState.Playing) {
            container.playbackEngine.stopAll()
            return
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
        container.playbackEngine.stopAll()
        isSavingRecording = false

        val effectiveMode = if (
            requestedMode == RecordingMode.ACCESSIBILITY_MOTION &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            AccessibilityServiceBridge.isConnected.value
        ) {
            RecordingMode.ACCESSIBILITY_MOTION
        } else {
            RecordingMode.OVERLAY_CAPTURE
        }
        recMode = effectiveMode

        val (width, height) = getScreenDimensions()
        container.recordingEngine.prepareSession(
            mode = effectiveMode,
            screenWidth = width,
            screenHeight = height,
            orientation = resources.configuration.orientation
        )

        transitionDockState(DockState.DOCK_RECORDING)
        startAsForeground(isRecording = true)

        // Register unified dock screen bounds so Android 14+ motion interception never blocks dock buttons
        AccessibilityServiceBridge.registerToolbarInterceptHandler(
            boundsProvider = { getUnifiedDockScreenRect() },
            onToolbarTap = { rawX, rawY ->
                serviceScope.launch {
                    handleDockTapDuringApi34Capture(rawX, rawY)
                }
            }
        )

        recStateObserverJob?.cancel()
        recStateObserverJob = serviceScope.launch {
            container.recordingEngine.state.collect { state ->
                if (dockState == DockState.DOCK_RECORDING) {
                    updateRecordingBarUi(state.status, state.isPassthrough, state.elapsedMs, state.strokeCount)
                    updateRecordingCaptureLayer()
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

        Toast.makeText(
            this,
            "Tap ● to start capturing gestures, then ✓ to quick-save.",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun exitRecordingMode(cancelSession: Boolean) {
        AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
        AccessibilityServiceBridge.registerToolbarInterceptHandler(null, null)

        recTimerJob?.cancel()
        recTimerJob = null
        recStateObserverJob?.cancel()
        recStateObserverJob = null

        touchPadView?.let { safeRemoveView(it) }
        touchPadView = null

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
    }

    private fun onRecToggleClicked() {
        if (isSavingRecording) return
        val currentStatus = container.recordingEngine.state.value.status
        if (currentStatus == RecordingStatus.RECORDING) {
            container.recordingEngine.pauseRecording()
        } else {
            val (w, h) = getScreenDimensions()
            container.recordingEngine.startRecording(w, h, resources.configuration.orientation)
        }
    }

    private fun onRecQuickSaveClicked() {
        if (isSavingRecording) return
        isSavingRecording = true
        AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
        // Temporarily remove touch pad while saving so taps aren't captured mid-save
        touchPadView?.let { safeRemoveView(it) }
        touchPadView = null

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
                    exitRecordingMode(cancelSession = false)
                    refreshDockActiveMacroAndControls()
                    Toast.makeText(
                        this@FloatingOverlayService,
                        "Saved '${result.macro.name}' (${result.macro.strokes.size} actions) — ready to play!",
                        Toast.LENGTH_SHORT
                    ).show()
                }

                QuickSaveResult.EmptyRecording -> {
                    // Never close or discard when empty; stay paused in recording UI
                    Toast.makeText(
                        this@FloatingOverlayService,
                        "No gestures captured yet — tap ● and perform taps/swipes first.",
                        Toast.LENGTH_SHORT
                    ).show()
                }

                is QuickSaveResult.Failed -> {
                    // Keep recording UI open and preserve all captured strokes for retry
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

        recPassthroughBtn?.apply {
            if (recMode == RecordingMode.ACCESSIBILITY_MOTION) {
                text = if (status == RecordingStatus.RECORDING) "CAP34" else "PASS"
                setTextColor(if (status == RecordingStatus.RECORDING) COLOR_STATUS_SUCCESS else COLOR_TEXT_SECONDARY)
            } else {
                text = if (isPassthrough) "GAME" else "PAD"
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

        if (recMode == RecordingMode.ACCESSIBILITY_MOTION) {
            touchPadView?.let { safeRemoveView(it) }
            touchPadView = null
            val active = AccessibilityServiceBridge.setTouchscreenMotionCapture(shouldCapture)
            if (shouldCapture && !active) {
                container.recordingEngine.pauseRecording()
                Toast.makeText(
                    this,
                    "Accessibility Service disconnected — re-enable it or switch to Overlay Touch Pad.",
                    Toast.LENGTH_SHORT
                ).show()
            }
        } else {
            AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
            if (shouldCapture) {
                attachTouchCapturePadIfNeeded()
            } else {
                touchPadView?.let { safeRemoveView(it) }
                touchPadView = null
            }
        }
    }

    private fun attachTouchCapturePadIfNeeded() {
        if (touchPadView != null) return
        val pad = TouchTrailOverlayView(
            context = this,
            recordingEngine = container.recordingEngine,
            showTrailsProvider = { recShowTrails }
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
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        touchPadView = pad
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
        val loc = IntArray(2)
        dock.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + dock.width, loc[1] + dock.height)
    }

    private fun handleDockTapDuringApi34Capture(rawX: Float, rawY: Float) {
        val candidates = listOf(
            recToggleBtn to { onRecToggleClicked() },
            recSaveBtn to { onRecQuickSaveClicked() },
            recCloseBtn to { onRecCancelClicked() },
            recPassthroughBtn to { container.recordingEngine.pauseRecording() }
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
    }

    // -------------------------------------------------------------------------
    // 3. STANDALONE DRAGGABLE FLOATING MACRO TRIGGER BUTTONS
    // -------------------------------------------------------------------------

    private fun syncFloatingButtons(configs: List<FloatingButtonConfig>) {
        val activeIds = configs.map { it.id }.toSet()

        val toRemove = floatingButtonViews.keys.filter { it !in activeIds }
        toRemove.forEach { id ->
            floatingButtonViews.remove(id)?.let { safeRemoveView(it.view) }
        }

        val (screenW, screenH) = getScreenDimensions()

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

                attachDragBehavior(
                    target = btnView,
                    rootView = btnView,
                    params = params,
                    onTap = { onFloatingMacroButtonTapped(config.id) },
                    onDragFinished = { finalX, finalY ->
                        floatingButtonViews[config.id]?.let { managed ->
                            floatingButtonViews[config.id] = managed.copy(
                                config = managed.config.copy(posX = finalX, posY = finalY)
                            )
                        }
                        serviceScope.launch(Dispatchers.IO) {
                            container.macroRepository.updateFloatingButtonPosition(config.id, finalX, finalY)
                        }
                    }
                )
                btnView.visibility = if (areMacroButtonsVisible) View.VISIBLE else View.GONE
                safeAddView(btnView, params)
                floatingButtonViews[config.id] = ManagedButtonView(config, btnView, params)
            } else {
                val updatedView = existing.view
                styleMacroButtonView(updatedView, config, isPlaying = isButtonPlaying(config))
                existing.params.width = sizePx
                existing.params.height = sizePx
                if (abs(existing.config.posX - config.posX) > 4 || abs(existing.config.posY - config.posY) > 4) {
                    existing.params.x = clampedX
                    existing.params.y = clampedY
                }
                safeUpdateViewLayout(updatedView, existing.params)
                floatingButtonViews[config.id] = existing.copy(config = config)
            }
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
        val accentColor = config.colorArgb.toInt()
        val fillColor = if (isPlaying) accentColor else Color.argb(232, 25, 22, 34)
        val strokeColor = if (isPlaying) COLOR_TEXT_PRIMARY else accentColor
        val textColor = if (isPlaying) COLOR_OBSIDIAN else COLOR_TEXT_PRIMARY

        view.text = config.label.ifBlank { "M" }.take(8)
        view.setTextColor(textColor)
        view.alpha = config.alpha.coerceIn(0.30f, 1.0f)
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            setStroke(dpToPx(if (isPlaying) 2.5f else 1.75f), strokeColor)
        }
    }

    private fun updateButtonHighlights(state: PlaybackState) {
        floatingButtonViews.values.forEach { managed ->
            val playing = state is PlaybackState.Playing && managed.config.macroId == state.macroId
            styleMacroButtonView(managed.view, managed.config, isPlaying = playing)
        }
    }

    private fun isButtonPlaying(config: FloatingButtonConfig): Boolean {
        val state = container.playbackEngine.state.value
        return state is PlaybackState.Playing && config.macroId == state.macroId
    }

    private fun onFloatingMacroButtonTapped(buttonId: Long) {
        val config = floatingButtonViews[buttonId]?.config ?: return
        val macroId = config.macroId
        val macro = macroId?.let { cachedMacrosById[it] }
        if (macroId == null || macro == null) {
            Toast.makeText(
                this,
                "Assign a saved macro to '${config.label.ifBlank { "button" }}' in MacroX.",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        if (container.playbackEngine.isPlayingMacro(macroId)) {
            container.playbackEngine.stopAll()
            return
        }

        val (width, height) = getScreenDimensions()
        container.playbackEngine.playMacro(
            macro = macro,
            targetWidth = width,
            targetHeight = height,
            turboZeroGap = currentSettings.turboZeroGapEnabled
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
                    if (isDragging) {
                        val (w, _) = getScreenDimensions()
                        expandedDockX = params.x
                        expandedDockY = params.y
                        dockEdge = if (params.x + rootView.width / 2 <= w / 2) DockEdge.LEFT else DockEdge.RIGHT
                        updateEdgeTabShape()
                        persistDockPosition()
                    }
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
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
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
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
    }

    private fun safeAddView(view: View, params: WindowManager.LayoutParams) {
        try {
            windowManager.addView(view, params)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to add overlay view", e)
        }
    }

    private fun safeUpdateViewLayout(view: View, params: WindowManager.LayoutParams) {
        try {
            if (view.isAttachedToWindow) {
                windowManager.updateViewLayout(view, params)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update overlay view layout", e)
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
    }
}
