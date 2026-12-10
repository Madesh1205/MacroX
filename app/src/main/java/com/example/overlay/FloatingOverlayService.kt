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
import android.util.DisplayMetrics
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.GameMacroApplication
import com.example.MainActivity
import com.example.R
import com.example.accessibility.AccessibilityServiceBridge
import com.example.model.FloatingButtonConfig
import com.example.model.MacroData
import com.example.model.RecordingMode
import com.example.playback.PlaybackState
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
import kotlin.math.abs
import kotlin.math.roundToInt

object OverlayServiceState {
    private val _isMacroOverlayActive = MutableStateFlow(false)
    val isMacroOverlayActive: StateFlow<Boolean> = _isMacroOverlayActive.asStateFlow()

    private val _isRecordingOverlayActive = MutableStateFlow(false)
    val isRecordingOverlayActive: StateFlow<Boolean> = _isRecordingOverlayActive.asStateFlow()

    internal fun setMacroOverlayActive(active: Boolean) {
        _isMacroOverlayActive.value = active
    }

    internal fun setRecordingOverlayActive(active: Boolean) {
        _isRecordingOverlayActive.value = active
    }
}

/**
 * Foreground Service managing WindowManager overlays:
 * 1. Draggable Floating Macro Buttons + Collapsed/Expanded Control Hub + Dedicated STOP ALL
 * 2. Floating Recording Toolbar + Translucent Overlay Touch Pad (Android 10–15)
 *    or Android 14+ Accessibility Motion Event Capture coordination.
 */
class FloatingOverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val container get() = (application as GameMacroApplication).container

    // Macro Control Overlay views
    private var controlPanelView: View? = null
    private var controlPanelParams: WindowManager.LayoutParams? = null
    private var isPanelCollapsed: Boolean = false
    private var areMacroButtonsVisible: Boolean = true
    private var panelStatusText: TextView? = null
    private var panelStopButton: TextView? = null
    private var panelExpandedContent: View? = null
    private var panelCollapseButton: TextView? = null

    private data class ManagedButtonView(
        val config: FloatingButtonConfig,
        val view: TextView,
        val params: WindowManager.LayoutParams
    )

    private val floatingButtonViews = LinkedHashMap<Long, ManagedButtonView>()
    private var cachedMacrosById: Map<Long, MacroData> = emptyMap()
    private var macroObserverJob: Job? = null
    private var playbackObserverJob: Job? = null
    private var lastToastErrorMessage: String? = null

    // Recording Overlay views
    private var recordingToolbarView: View? = null
    private var recordingToolbarParams: WindowManager.LayoutParams? = null
    private var touchPadView: TouchTrailOverlayView? = null
    private var recTimerJob: Job? = null
    private var recStateObserverJob: Job? = null
    private var a11yDisconnectObserverJob: Job? = null
    private var recMode: RecordingMode = RecordingMode.OVERLAY_CAPTURE
    private var recShowTrails: Boolean = true

    private var recStatusLabel: TextView? = null
    private var recToggleBtn: TextView? = null
    private var recPassthroughBtn: TextView? = null
    private var recSaveBtn: TextView? = null
    private var recCloseBtn: TextView? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        AccessibilityServiceBridge.registerEmergencyStopListener {
            serviceScope.launch {
                if (OverlayServiceState.isRecordingOverlayActive.value) {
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
                stopRecordingOverlayInternal()
                stopMacroOverlayInternal()
                stopSelfSafely()
                return START_NOT_STICKY
            }

            ACTION_STOP_MACRO_OVERLAY -> {
                stopMacroOverlayInternal()
                if (!OverlayServiceState.isRecordingOverlayActive.value) {
                    stopSelfSafely()
                } else {
                    startAsForeground(isRecording = true)
                }
                return START_NOT_STICKY
            }

            ACTION_STOP_RECORDING_OVERLAY -> {
                stopRecordingOverlayInternal()
                if (!OverlayServiceState.isMacroOverlayActive.value) {
                    stopSelfSafely()
                } else {
                    startAsForeground(isRecording = false)
                }
                return START_NOT_STICKY
            }
        }

        // For startForegroundService() actions, always call startForeground() first on Android 12-15
        // to guarantee ForegroundServiceDidNotStartInTimeException can never occur.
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
                val collapsed = intent?.getBooleanExtra(EXTRA_START_COLLAPSED, false) ?: false
                startMacroOverlayInternal(collapsed)
            }
            ACTION_START_RECORDING_OVERLAY -> {
                val modeName = intent?.getStringExtra(EXTRA_RECORDING_MODE)
                val requestedMode = modeName?.let {
                    runCatching { RecordingMode.valueOf(it) }.getOrNull()
                } ?: RecordingMode.OVERLAY_CAPTURE
                recShowTrails = intent?.getBooleanExtra(EXTRA_SHOW_TRAILS, true) ?: true
                startRecordingOverlayInternal(requestedMode)
            }
        }

        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val (width, height) = getScreenDimensions()
        container.recordingEngine.updateDisplayMetrics(width, height, newConfig.orientation)

        // Clamp control panel inside new bounds
        controlPanelView?.let { view ->
            controlPanelParams?.let { params ->
                params.x = params.x.coerceIn(0, (width - 120).coerceAtLeast(0))
                params.y = params.y.coerceIn(0, (height - 120).coerceAtLeast(0))
                safeUpdateViewLayout(view, params)
            }
        }

        // Clamp all floating macro buttons inside new bounds
        floatingButtonViews.values.forEach { managed ->
            val sizePx = dpToPx(managed.config.sizeDp)
            managed.params.x = managed.params.x.coerceIn(0, (width - sizePx).coerceAtLeast(0))
            managed.params.y = managed.params.y.coerceIn(0, (height - sizePx).coerceAtLeast(0))
            safeUpdateViewLayout(managed.view, managed.params)
        }

        recordingToolbarView?.let { view ->
            recordingToolbarParams?.let { params ->
                params.x = params.x.coerceIn(0, (width - 200).coerceAtLeast(0))
                params.y = params.y.coerceIn(0, (height - 140).coerceAtLeast(0))
                safeUpdateViewLayout(view, params)
            }
        }
    }

    override fun onDestroy() {
        AccessibilityServiceBridge.registerEmergencyStopListener(null)
        AccessibilityServiceBridge.registerToolbarInterceptHandler(null, null)
        AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
        stopRecordingOverlayInternal()
        stopMacroOverlayInternal()
        serviceScope.cancel()
        super.onDestroy()
    }

    // -------------------------------------------------------------------------
    // 1. FLOATING MACRO BUTTONS & CONTROL HUB
    // -------------------------------------------------------------------------

    private fun startMacroOverlayInternal(startCollapsed: Boolean) {
        if (OverlayServiceState.isMacroOverlayActive.value) {
            return
        }
        isPanelCollapsed = startCollapsed
        areMacroButtonsVisible = true
        buildAndAttachControlPanel()
        OverlayServiceState.setMacroOverlayActive(true)

        macroObserverJob?.cancel()
        macroObserverJob = serviceScope.launch {
            combine(
                container.macroRepository.enabledFloatingButtons,
                container.macroRepository.allMacros
            ) { buttons, macros ->
                buttons to macros
            }.collect { (buttons, macros) ->
                cachedMacrosById = macros.associateBy { it.id }
                syncFloatingButtons(buttons)
            }
        }

        playbackObserverJob?.cancel()
        playbackObserverJob = serviceScope.launch {
            container.playbackEngine.state.collect { state ->
                updatePanelPlaybackState(state)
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
                        // Status text in hub already reflects interruption
                    }
                }
            }
        }
    }

    private fun stopMacroOverlayInternal() {
        macroObserverJob?.cancel()
        macroObserverJob = null
        playbackObserverJob?.cancel()
        playbackObserverJob = null

        floatingButtonViews.values.forEach { safeRemoveView(it.view) }
        floatingButtonViews.clear()

        controlPanelView?.let { safeRemoveView(it) }
        controlPanelView = null
        controlPanelParams = null
        panelStatusText = null
        panelStopButton = null
        panelExpandedContent = null
        panelCollapseButton = null

        OverlayServiceState.setMacroOverlayActive(false)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildAndAttachControlPanel() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedDrawable(
                fillColor = Color.argb(238, 18, 17, 24),
                strokeColor = Color.argb(210, 155, 92, 255),
                strokeWidthPx = dpToPx(1.25f),
                cornerRadiusPx = dpToPx(16f).toFloat()
            )
            setPadding(dpToPx(10), dpToPx(8), dpToPx(10), dpToPx(8))
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val dragBadge = TextView(this).apply {
            text = "GM"
            setTextColor(Color.parseColor("#F5F2FA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedDrawable(
                fillColor = Color.parseColor("#9B5CFF"),
                strokeColor = Color.TRANSPARENT,
                strokeWidthPx = 0,
                cornerRadiusPx = dpToPx(10f).toFloat()
            )
            val sz = dpToPx(32)
            layoutParams = LinearLayout.LayoutParams(sz, sz)
        }

        val statusTv = TextView(this).apply {
            text = "Ready"
            setTextColor(Color.parseColor("#F5F2FA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setPadding(dpToPx(8), 0, dpToPx(8), 0)
        }
        panelStatusText = statusTv

        val collapseBtn = makeMiniButton(
            text = if (isPanelCollapsed) "+" else "−",
            bgColor = Color.parseColor("#211B2C"),
            textColor = Color.parseColor("#B47AFF")
        ).apply {
            setOnClickListener {
                isPanelCollapsed = !isPanelCollapsed
                applyPanelCollapsedState()
            }
        }
        panelCollapseButton = collapseBtn

        headerRow.addView(dragBadge)
        headerRow.addView(statusTv)
        headerRow.addView(collapseBtn)
        root.addView(headerRow)

        val expandedBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dpToPx(8), 0, 0)
        }
        panelExpandedContent = expandedBox

        val stopAllBtn = TextView(this).apply {
            text = "STOP ALL"
            setTextColor(Color.parseColor("#F5F2FA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedDrawable(
                fillColor = Color.parseColor("#FF5C78"),
                strokeColor = Color.TRANSPARENT,
                strokeWidthPx = 0,
                cornerRadiusPx = dpToPx(10f).toFloat()
            )
            setPadding(dpToPx(12), dpToPx(8), dpToPx(12), dpToPx(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                container.playbackEngine.stopAll()
            }
        }
        panelStopButton = stopAllBtn

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dpToPx(6), 0, 0)
        }

        val hideButtonsBtn = makeMiniButton(
            text = "HIDE",
            bgColor = Color.parseColor("#191622"),
            textColor = Color.parseColor("#A6A0B2")
        ).apply {
            setOnClickListener {
                areMacroButtonsVisible = !areMacroButtonsVisible
                text = if (areMacroButtonsVisible) "HIDE" else "SHOW"
                val vis = if (areMacroButtonsVisible) View.VISIBLE else View.GONE
                floatingButtonViews.values.forEach { it.view.visibility = vis }
            }
        }

        val openAppBtn = makeMiniButton(
            text = "APP",
            bgColor = Color.parseColor("#211B2C"),
            textColor = Color.parseColor("#B47AFF")
        ).apply {
            setOnClickListener { openMainApp(openSaveDialog = false) }
        }

        val closeBtn = makeMiniButton(
            text = "✕",
            bgColor = Color.parseColor("#261922"),
            textColor = Color.parseColor("#FF5C78")
        ).apply {
            setOnClickListener {
                stopMacroOverlayInternal()
                if (!OverlayServiceState.isRecordingOverlayActive.value) {
                    stopSelfSafely()
                } else {
                    startAsForeground(isRecording = true)
                }
            }
        }

        actionRow.addView(hideButtonsBtn)
        actionRow.addView(spacer(dpToPx(6)))
        actionRow.addView(openAppBtn)
        actionRow.addView(spacer(dpToPx(6)))
        actionRow.addView(closeBtn)

        expandedBox.addView(stopAllBtn)
        expandedBox.addView(actionRow)
        root.addView(expandedBox)

        val params = createOverlayLayoutParams(x = dpToPx(16), y = dpToPx(120))
        attachDragBehavior(
            target = dragBadge,
            rootView = root,
            params = params,
            onTap = {
                isPanelCollapsed = !isPanelCollapsed
                applyPanelCollapsedState()
            },
            onDragFinished = null
        )

        controlPanelView = root
        controlPanelParams = params
        applyPanelCollapsedState()
        safeAddView(root, params)
    }

    private fun applyPanelCollapsedState() {
        panelExpandedContent?.visibility = if (isPanelCollapsed) View.GONE else View.VISIBLE
        panelStatusText?.visibility = if (isPanelCollapsed) View.GONE else View.VISIBLE
        panelCollapseButton?.text = if (isPanelCollapsed) "+" else "−"
    }

    private fun updatePanelPlaybackState(state: PlaybackState) {
        val tv = panelStatusText ?: return
        when (state) {
            PlaybackState.Idle -> {
                tv.text = "Ready"
                tv.setTextColor(Color.parseColor("#55D995"))
            }
            is PlaybackState.Playing -> {
                val loopInfo = state.totalIterations?.let { "${state.currentIteration}/$it" }
                    ?: "∞#${state.currentIteration}"
                tv.text = "${state.macroName.take(10)} $loopInfo"
                tv.setTextColor(Color.parseColor("#B47AFF"))
            }
            is PlaybackState.Interrupted -> {
                tv.text = "Interrupted"
                tv.setTextColor(Color.parseColor("#E8A849"))
            }
            is PlaybackState.Error -> {
                tv.text = "A11y Err"
                tv.setTextColor(Color.parseColor("#FF5C78"))
            }
        }
    }

    private fun syncFloatingButtons(configs: List<FloatingButtonConfig>) {
        val activeIds = configs.map { it.id }.toSet()

        // Remove deleted or disabled buttons
        val toRemove = floatingButtonViews.keys.filter { it !in activeIds }
        toRemove.forEach { id ->
            floatingButtonViews.remove(id)?.let { safeRemoveView(it.view) }
        }

        val (screenW, screenH) = getScreenDimensions()

        // Add or update active buttons
        for (config in configs) {
            val sizePx = dpToPx(config.sizeDp.coerceIn(48, 88))
            val clampedX = config.posX.coerceIn(0, (screenW - sizePx).coerceAtLeast(0))
            val clampedY = config.posY.coerceIn(0, (screenH - sizePx).coerceAtLeast(0))

            val existing = floatingButtonViews[config.id]
            if (existing == null) {
                val btnView = createMacroButtonView(config, sizePx)
                val params = createOverlayLayoutParams(clampedX, clampedY)
                params.width = sizePx
                params.height = sizePx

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
                // Preserve live dragged position unless config coordinates explicitly reset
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
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dpToPx(6), dpToPx(4), dpToPx(6), dpToPx(4))
            width = sizePx
            height = sizePx
            styleMacroButtonView(this, config, isPlaying = false)
        }
    }

    private fun styleMacroButtonView(view: TextView, config: FloatingButtonConfig, isPlaying: Boolean) {
        val accentColor = config.colorArgb.toInt()
        val fillColor = if (isPlaying) accentColor else Color.argb(232, 25, 22, 34)
        val strokeColor = if (isPlaying) Color.parseColor("#F5F2FA") else accentColor
        val textColor = if (isPlaying) Color.parseColor("#09090D") else Color.parseColor("#F5F2FA")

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
                "Assign a saved macro to '${config.label.ifBlank { "button" }}' in Game Macro.",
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
            targetHeight = height
        )
    }

    // -------------------------------------------------------------------------
    // 2. FLOATING RECORDING TOOLBAR & CAPTURE LAYER
    // -------------------------------------------------------------------------

    private fun startRecordingOverlayInternal(requestedMode: RecordingMode) {
        // Stop macro playback before recording
        container.playbackEngine.stopAll()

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

        if (recordingToolbarView == null) {
            buildAndAttachRecordingToolbar()
        }
        OverlayServiceState.setRecordingOverlayActive(true)

        // Wire toolbar bounds hit-testing so Android 14+ motion interception never blocks Stop/Pause
        AccessibilityServiceBridge.registerToolbarInterceptHandler(
            boundsProvider = { getRecordingToolbarScreenRect() },
            onToolbarTap = { rawX, rawY ->
                serviceScope.launch {
                    handleToolbarTapFromMotionEvent(rawX, rawY)
                }
            }
        )

        recStateObserverJob?.cancel()
        recStateObserverJob = serviceScope.launch {
            container.recordingEngine.state.collect { state ->
                updateRecordingToolbarUi(state.status, state.isPassthrough, state.elapsedMs, state.strokeCount)
                updateRecordingCaptureLayer()
            }
        }

        recTimerJob?.cancel()
        recTimerJob = serviceScope.launch {
            while (isActive) {
                delay(100L)
                container.recordingEngine.tickElapsed()
            }
        }

        a11yDisconnectObserverJob?.cancel()
        a11yDisconnectObserverJob = serviceScope.launch {
            AccessibilityServiceBridge.isConnected.collect { connected ->
                if (!connected &&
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
            }
        }
    }

    private fun stopRecordingOverlayInternal() {
        AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
        AccessibilityServiceBridge.registerToolbarInterceptHandler(null, null)

        recTimerJob?.cancel()
        recTimerJob = null
        recStateObserverJob?.cancel()
        recStateObserverJob = null
        a11yDisconnectObserverJob?.cancel()
        a11yDisconnectObserverJob = null

        touchPadView?.let { safeRemoveView(it) }
        touchPadView = null

        recordingToolbarView?.let { safeRemoveView(it) }
        recordingToolbarView = null
        recordingToolbarParams = null

        recStatusLabel = null
        recToggleBtn = null
        recPassthroughBtn = null
        recSaveBtn = null
        recCloseBtn = null

        OverlayServiceState.setRecordingOverlayActive(false)
    }

    private fun buildAndAttachRecordingToolbar() {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedDrawable(
                fillColor = Color.argb(242, 18, 17, 24),
                strokeColor = Color.parseColor("#9B5CFF"),
                strokeWidthPx = dpToPx(1.25f),
                cornerRadiusPx = dpToPx(16f).toFloat()
            )
            setPadding(dpToPx(10), dpToPx(8), dpToPx(10), dpToPx(8))
        }

        val dragHandle = TextView(this).apply {
            text = "⠿"
            setTextColor(Color.parseColor("#A6A0B2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dpToPx(4), dpToPx(2), dpToPx(6), dpToPx(2))
        }

        val statusLabel = TextView(this).apply {
            text = "0.0s · 0"
            setTextColor(Color.parseColor("#F5F2FA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setPadding(0, 0, dpToPx(8), 0)
        }
        recStatusLabel = statusLabel

        val recBtn = makeMiniButton(
            text = "● REC",
            bgColor = Color.parseColor("#9B5CFF"),
            textColor = Color.parseColor("#F5F2FA")
        ).apply {
            setOnClickListener { onRecToggleClicked() }
        }
        recToggleBtn = recBtn

        val passBtn = makeMiniButton(
            text = if (recMode == RecordingMode.ACCESSIBILITY_MOTION) "API34" else "GAME",
            bgColor = Color.parseColor("#211B2C"),
            textColor = Color.parseColor("#B47AFF")
        ).apply {
            setOnClickListener {
                if (recMode == RecordingMode.OVERLAY_CAPTURE) {
                    container.recordingEngine.togglePassthrough()
                } else {
                    container.recordingEngine.pauseRecording()
                }
            }
        }
        recPassthroughBtn = passBtn

        val saveBtn = makeMiniButton(
            text = "SAVE",
            bgColor = Color.parseColor("#55D995"),
            textColor = Color.parseColor("#09090D")
        ).apply {
            setOnClickListener { onRecSaveClicked() }
        }
        recSaveBtn = saveBtn

        val closeBtn = makeMiniButton(
            text = "✕",
            bgColor = Color.parseColor("#261922"),
            textColor = Color.parseColor("#FF5C78")
        ).apply {
            setOnClickListener { onRecCloseClicked() }
        }
        recCloseBtn = closeBtn

        bar.addView(dragHandle)
        bar.addView(statusLabel)
        bar.addView(recBtn)
        bar.addView(spacer(dpToPx(6)))
        bar.addView(passBtn)
        bar.addView(spacer(dpToPx(6)))
        bar.addView(saveBtn)
        bar.addView(spacer(dpToPx(6)))
        bar.addView(closeBtn)

        val params = createOverlayLayoutParams(x = dpToPx(16), y = dpToPx(48))
        attachDragBehavior(
            target = dragHandle,
            rootView = bar,
            params = params,
            onTap = null,
            onDragFinished = null
        )

        recordingToolbarView = bar
        recordingToolbarParams = params
        safeAddView(bar, params)
    }

    private fun onRecToggleClicked() {
        val currentStatus = container.recordingEngine.state.value.status
        if (currentStatus == RecordingStatus.RECORDING) {
            container.recordingEngine.pauseRecording()
        } else {
            val (w, h) = getScreenDimensions()
            container.recordingEngine.startRecording(w, h, resources.configuration.orientation)
        }
    }

    private fun onRecSaveClicked() {
        AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
        val built = container.recordingEngine.stopAndBuildMacro(
            defaultName = "Macro ${System.currentTimeMillis() % 1000}"
        )
        stopRecordingOverlayInternal()
        if (!OverlayServiceState.isMacroOverlayActive.value) {
            stopSelfSafely()
        } else {
            startAsForeground(isRecording = false)
        }
        if (built != null) {
            openMainApp(openSaveDialog = true)
        } else {
            Toast.makeText(this, "No gestures recorded to save.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun onRecCloseClicked() {
        AccessibilityServiceBridge.setTouchscreenMotionCapture(false)
        container.recordingEngine.cancelSession()
        stopRecordingOverlayInternal()
        if (!OverlayServiceState.isMacroOverlayActive.value) {
            stopSelfSafely()
        } else {
            startAsForeground(isRecording = false)
        }
    }

    private fun updateRecordingToolbarUi(
        status: RecordingStatus,
        isPassthrough: Boolean,
        elapsedMs: Long,
        strokeCount: Int
    ) {
        val secText = String.format("%.1fs", elapsedMs / 1000f)
        recStatusLabel?.text = "$secText · $strokeCount"

        recToggleBtn?.apply {
            if (status == RecordingStatus.RECORDING) {
                text = "❚❚ PAUSE"
                background = roundedDrawable(Color.parseColor("#E8A849"), Color.TRANSPARENT, 0, dpToPx(10f).toFloat())
                setTextColor(Color.parseColor("#09090D"))
            } else {
                text = "● REC"
                background = roundedDrawable(Color.parseColor("#9B5CFF"), Color.TRANSPARENT, 0, dpToPx(10f).toFloat())
                setTextColor(Color.parseColor("#F5F2FA"))
            }
        }

        recPassthroughBtn?.apply {
            if (recMode == RecordingMode.ACCESSIBILITY_MOTION) {
                text = if (status == RecordingStatus.RECORDING) "CAP34" else "PASS"
                setTextColor(if (status == RecordingStatus.RECORDING) Color.parseColor("#55D995") else Color.parseColor("#A6A0B2"))
            } else {
                text = if (isPassthrough) "GAME" else "PAD"
                setTextColor(if (isPassthrough) Color.parseColor("#B47AFF") else Color.parseColor("#55D995"))
            }
        }
    }

    private fun updateRecordingCaptureLayer() {
        val state = container.recordingEngine.state.value
        val shouldCapture = state.status == RecordingStatus.RECORDING && !state.isPassthrough

        if (recMode == RecordingMode.ACCESSIBILITY_MOTION) {
            // Remove overlay pad if any, toggle Android 14+ OS motion capture
            touchPadView?.let { safeRemoveView(it) }
            touchPadView = null
            val active = AccessibilityServiceBridge.setTouchscreenMotionCapture(shouldCapture)
            if (shouldCapture && !active) {
                container.recordingEngine.pauseRecording()
                Toast.makeText(
                    this,
                    "Accessibility Service disconnected — re-enable it or use Overlay Touch Pad.",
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

        // Keep the floating recording toolbar stacked ABOVE the full-screen capture pad
        recordingToolbarView?.let { bar ->
            recordingToolbarParams?.let { barParams ->
                safeRemoveView(bar)
                safeAddView(bar, barParams)
            }
        }
    }

    private fun getRecordingToolbarScreenRect(): Rect? {
        val bar = recordingToolbarView ?: return null
        val loc = IntArray(2)
        bar.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + bar.width, loc[1] + bar.height)
    }

    private fun handleToolbarTapFromMotionEvent(rawX: Float, rawY: Float) {
        val candidates = listOf(
            recToggleBtn to { onRecToggleClicked() },
            recSaveBtn to { onRecSaveClicked() },
            recCloseBtn to { onRecCloseClicked() },
            recPassthroughBtn to { container.recordingEngine.pauseRecording() }
        )
        val rect = Rect()
        val loc = IntArray(2)
        for ((view, action) in candidates) {
            if (view != null) {
                view.getLocationOnScreen(loc)
                rect.set(loc[0], loc[1], loc[0] + view.width, loc[1] + view.height)
                if (rect.contains(rawX.toInt(), rawY.toInt())) {
                    action()
                    return
                }
            }
        }
        // Fallback: tapping anywhere on toolbar during API 34 capture safely pauses capture
        container.recordingEngine.pauseRecording()
    }

    // -------------------------------------------------------------------------
    // HELPERS
    // -------------------------------------------------------------------------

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
                else -> false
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

    private fun makeMiniButton(text: String, bgColor: Int, textColor: Int): TextView {
        return TextView(this).apply {
            this.text = text
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = roundedDrawable(bgColor, Color.TRANSPARENT, 0, dpToPx(10f).toFloat())
            setPadding(dpToPx(10), dpToPx(7), dpToPx(10), dpToPx(7))
            minWidth = dpToPx(36)
            minHeight = dpToPx(32)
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
        if (strokeWidthPx > 0) setStroke(strokeWidthPx, strokeColor)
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

        val closeOverlayIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, FloatingOverlayService::class.java).setAction(ACTION_STOP_ALL_OVERLAYS),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(
                getString(if (isRecording) R.string.notification_recording_title else R.string.notification_overlay_title)
            )
            .setContentText(
                getString(if (isRecording) R.string.notification_recording_text else R.string.notification_overlay_text)
            )
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.action_stop_all), stopAllIntent)
            .addAction(0, getString(R.string.action_close_overlay), closeOverlayIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
        }
        manager.createNotificationChannel(channel)
    }

    private fun dpToPx(dp: Int): Int = dpToPx(dp.toFloat())
    private fun dpToPx(dp: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics).roundToInt()

    companion object {
        private const val TAG = "FloatingOverlayService"
        private const val CHANNEL_ID = "game_macro_overlay_channel"
        private const val NOTIFICATION_ID = 7001

        const val ACTION_START_MACRO_OVERLAY = "com.example.action.START_MACRO_OVERLAY"
        const val ACTION_STOP_MACRO_OVERLAY = "com.example.action.STOP_MACRO_OVERLAY"
        const val ACTION_START_RECORDING_OVERLAY = "com.example.action.START_RECORDING_OVERLAY"
        const val ACTION_STOP_RECORDING_OVERLAY = "com.example.action.STOP_RECORDING_OVERLAY"
        const val ACTION_STOP_ALL_PLAYBACK = "com.example.action.STOP_ALL_PLAYBACK"
        const val ACTION_STOP_ALL_OVERLAYS = "com.example.action.STOP_ALL_OVERLAYS"

        const val EXTRA_START_COLLAPSED = "extra_start_collapsed"
        const val EXTRA_RECORDING_MODE = "extra_recording_mode"
        const val EXTRA_SHOW_TRAILS = "extra_show_trails"

        fun startMacroOverlay(context: Context, startCollapsed: Boolean): Boolean {
            if (!Settings.canDrawOverlays(context)) return false
            val intent = Intent(context, FloatingOverlayService::class.java).apply {
                action = ACTION_START_MACRO_OVERLAY
                putExtra(EXTRA_START_COLLAPSED, startCollapsed)
            }
            return runCatching {
                context.startForegroundService(intent)
                true
            }.onFailure { e ->
                Log.e(TAG, "Unable to start macro overlay foreground service", e)
            }.getOrDefault(false)
        }

        fun stopMacroOverlay(context: Context) {
            if (!OverlayServiceState.isMacroOverlayActive.value &&
                !OverlayServiceState.isRecordingOverlayActive.value
            ) {
                return
            }
            val intent = Intent(context, FloatingOverlayService::class.java).apply {
                action = ACTION_STOP_MACRO_OVERLAY
            }
            runCatching { context.startService(intent) }
                .onFailure { e -> Log.w(TAG, "Unable to dispatch stop macro overlay intent", e) }
        }

        fun startRecordingOverlay(context: Context, mode: RecordingMode, showTrails: Boolean): Boolean {
            if (!Settings.canDrawOverlays(context)) return false
            val intent = Intent(context, FloatingOverlayService::class.java).apply {
                action = ACTION_START_RECORDING_OVERLAY
                putExtra(EXTRA_RECORDING_MODE, mode.name)
                putExtra(EXTRA_SHOW_TRAILS, showTrails)
            }
            return runCatching {
                context.startForegroundService(intent)
                true
            }.onFailure { e ->
                Log.e(TAG, "Unable to start recording overlay foreground service", e)
            }.getOrDefault(false)
        }

        fun stopRecordingOverlay(context: Context) {
            if (!OverlayServiceState.isRecordingOverlayActive.value &&
                !OverlayServiceState.isMacroOverlayActive.value
            ) {
                return
            }
            val intent = Intent(context, FloatingOverlayService::class.java).apply {
                action = ACTION_STOP_RECORDING_OVERLAY
            }
            runCatching { context.startService(intent) }
                .onFailure { e -> Log.w(TAG, "Unable to dispatch stop recording overlay intent", e) }
        }
    }
}
