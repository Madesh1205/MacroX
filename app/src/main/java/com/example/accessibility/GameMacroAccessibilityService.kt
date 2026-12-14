package com.example.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import com.example.GameMacroApplication
import com.example.recording.RecordingEngine
import com.example.recording.RecordingStatus
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

sealed class GestureDispatchOutcome {
    data object Completed : GestureDispatchOutcome()
    data object Cancelled : GestureDispatchOutcome()
    data class Failed(
        val reason: String,
        val rejectedBySystem: Boolean = false,
        val partiallyDispatched: Boolean = false
    ) : GestureDispatchOutcome()
}

/**
 * Thread-safe bridge connecting the live AccessibilityService instance to PlaybackEngine,
 * RecordingEngine, FloatingOverlayService, and Compose UI.
 */
object AccessibilityServiceBridge {

    private const val TAG = "AccessibilityBridge"

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val _isMotionCaptureActive = MutableStateFlow(false)
    val isMotionCaptureActive: StateFlow<Boolean> = _isMotionCaptureActive.asStateFlow()

    @Volatile
    private var serviceRef: WeakReference<GameMacroAccessibilityService>? = null

    @Volatile
    var volumeDownStopEnabled: Boolean = true

    @Volatile
    var volumeUpHoldEnabled: Boolean = true

    @Volatile
    private var toolbarBoundsProvider: (() -> Rect?)? = null

    @Volatile
    private var onToolbarTouchDuringMotionCapture: ((rawX: Float, rawY: Float) -> Unit)? = null

    @Volatile
    private var onEmergencyStopRequested: (() -> Unit)? = null

    @Volatile
    private var onVolumeUpHoldStartListener: (() -> Unit)? = null

    @Volatile
    private var onVolumeUpHoldStopListener: (() -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pendingDispatchContinuation =
        AtomicReference<CancellableContinuation<GestureDispatchOutcome>?>(null)

    internal fun attach(service: GameMacroAccessibilityService) {
        serviceRef = WeakReference(service)
        _isConnected.value = true
        Log.i(TAG, "GameMacroAccessibilityService connected")
    }

    internal fun detach(service: GameMacroAccessibilityService) {
        if (serviceRef?.get() === service) {
            serviceRef = null
            _isConnected.value = false
            _isMotionCaptureActive.value = false
            pendingDispatchContinuation.getAndSet(null)?.let { cont ->
                if (cont.isActive) {
                    cont.resume(GestureDispatchOutcome.Failed("Accessibility Service disconnected."))
                }
            }
            Log.i(TAG, "GameMacroAccessibilityService disconnected")
        }
    }

    fun registerEmergencyStopListener(listener: (() -> Unit)?) {
        onEmergencyStopRequested = listener
    }

    fun registerVolumeUpHoldListeners(
        onStart: (() -> Unit)?,
        onStop: (() -> Unit)?
    ) {
        onVolumeUpHoldStartListener = onStart
        onVolumeUpHoldStopListener = onStop
    }

    internal fun notifyVolumeUpHoldStart() {
        onVolumeUpHoldStartListener?.invoke()
    }

    internal fun notifyVolumeUpHoldStop() {
        onVolumeUpHoldStopListener?.invoke()
    }

    fun registerToolbarInterceptHandler(
        boundsProvider: (() -> Rect?)?,
        onToolbarTap: ((rawX: Float, rawY: Float) -> Unit)?
    ) {
        toolbarBoundsProvider = boundsProvider
        onToolbarTouchDuringMotionCapture = onToolbarTap
    }

    internal fun isInToolbarBounds(rawX: Float, rawY: Float): Boolean {
        val bounds = toolbarBoundsProvider?.invoke() ?: return false
        return bounds.contains(rawX.toInt(), rawY.toInt())
    }

    internal fun dispatchToolbarTap(rawX: Float, rawY: Float) {
        onToolbarTouchDuringMotionCapture?.invoke(rawX, rawY)
    }

    internal fun triggerEmergencyStop() {
        setTouchscreenMotionCapture(false)
        onEmergencyStopRequested?.invoke()
    }

    /**
     * Returns true if Android system-level Touch Exploration (such as TalkBack) is currently
     * active. On Android 14+, active Touch Exploration takes precedence over raw
     * SOURCE_TOUCHSCREEN delivery in AccessibilityService.onMotionEvent().
     */
    fun isTouchExplorationActive(): Boolean {
        return serviceRef?.get()?.isSystemTouchExplorationActive() == true
    }

    fun getMotionCaptureDiagnostics(): MotionCaptureDiagnostics? {
        return serviceRef?.get()?.getMotionCaptureDiagnostics()
    }

    /**
     * Enables or disables Android 14+ (API 34+) AccessibilityService touchscreen motion capture
     * idempotently and returns the full [MotionCaptureToggleResult] (including exact rejection
     * reasons when registration fails).
     */
    fun setTouchscreenMotionCaptureDetailed(enabled: Boolean): MotionCaptureToggleResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            _isMotionCaptureActive.value = false
            return MotionCaptureToggleResult.Rejected(
                "Android 14 (API 34+) is required for Accessibility Motion Capture."
            )
        }
        val service = serviceRef?.get() ?: run {
            _isMotionCaptureActive.value = false
            return MotionCaptureToggleResult.Rejected(
                "Accessibility Service is not connected. Enable MacroX Gesture Engine in Android Settings."
            )
        }
        val result = service.updateMotionEventCaptureResult(enabled)
        _isMotionCaptureActive.value = enabled && result is MotionCaptureToggleResult.Applied
        return result
    }

    /**
     * Enables or disables Android 14+ (API 34+) AccessibilityService touchscreen motion capture
     * idempotently. Always returns false on Android 10–13 where this platform API does not exist.
     */
    fun setTouchscreenMotionCapture(enabled: Boolean): Boolean {
        return setTouchscreenMotionCaptureDetailed(enabled) is MotionCaptureToggleResult.Applied
    }

    /**
     * Checks both live AccessibilityService connection AND that Android granted
     * CAPABILITY_CAN_PERFORM_GESTURES to this service instance.
     */
    fun canDispatchGestures(): Boolean {
        val service = serviceRef?.get() ?: return false
        if (!_isConnected.value) return false
        val info = runCatching { service.serviceInfo }.getOrNull() ?: return true
        return (info.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) != 0
    }

    suspend fun dispatchGesture(
        gesture: GestureDescription,
        gestureId: String = ""
    ): GestureDispatchOutcome {
        val logPrefix = if (gestureId.isNotEmpty()) "[$gestureId] " else ""
        if (!canDispatchGestures()) {
            val reason = "Accessibility Service disconnected or lacks CAPABILITY_CAN_PERFORM_GESTURES."
            Log.w(TAG, "${logPrefix}dispatchGesture aborted: $reason")
            return GestureDispatchOutcome.Failed(reason)
        }

        return suspendCancellableCoroutine { cont ->
            pendingDispatchContinuation.getAndSet(cont)?.let { previous ->
                if (previous.isActive) {
                    Log.w(TAG, "${logPrefix}Previous pending gesture continuation superseded; marking Cancelled.")
                    previous.resume(GestureDispatchOutcome.Cancelled)
                }
            }

            cont.invokeOnCancellation {
                pendingDispatchContinuation.compareAndSet(cont, null)
            }

            fun finishWith(outcome: GestureDispatchOutcome) {
                pendingDispatchContinuation.compareAndSet(cont, null)
                if (cont.isActive) {
                    cont.resume(outcome)
                }
            }

            mainHandler.post {
                if (!cont.isActive) {
                    pendingDispatchContinuation.compareAndSet(cont, null)
                    return@post
                }
                val activeService = serviceRef?.get()
                if (activeService == null || !canDispatchGestures()) {
                    val reason = "Accessibility Service disconnected or lacks gesture capability."
                    Log.w(TAG, "${logPrefix}dispatchGesture aborted on main thread: $reason")
                    finishWith(GestureDispatchOutcome.Failed(reason))
                    return@post
                }
                try {
                    val accepted = activeService.dispatchGesture(
                        gesture,
                        object : AccessibilityService.GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                Log.d(TAG, "${logPrefix}GestureResultCallback.onCompleted()")
                                finishWith(GestureDispatchOutcome.Completed)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                Log.w(TAG, "${logPrefix}GestureResultCallback.onCancelled()")
                                finishWith(GestureDispatchOutcome.Cancelled)
                            }
                        },
                        mainHandler
                    )
                    if (!accepted) {
                        val reason = "AccessibilityService.dispatchGesture() returned false (rejected by Android input pipeline)."
                        Log.w(TAG, "${logPrefix}$reason")
                        finishWith(
                            GestureDispatchOutcome.Failed(
                                reason = reason,
                                rejectedBySystem = true
                            )
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "${logPrefix}dispatchGesture threw exception", e)
                    finishWith(
                        GestureDispatchOutcome.Failed(
                            reason = e.message ?: "Gesture dispatch failed due to system restriction."
                        )
                    )
                }
            }
        }
    }
}

class GameMacroAccessibilityService : AccessibilityService() {

    private val volumeKeyController = VolumeKeyController()

    @Volatile
    private var serviceConnected: Boolean = false

    @Volatile
    private var loggedMoveInCurrentGesture: Boolean = false

    private val motionCaptureController by lazy {
        AccessibilityMotionCaptureController(
            adapter = object : MotionCaptureServiceAdapter {
                override val apiLevel: Int
                    get() = Build.VERSION.SDK_INT

                override val isServiceConnected: Boolean
                    get() = serviceConnected

                override val isTouchExplorationActive: Boolean
                    get() = isSystemTouchExplorationActive()

                override fun getServiceInfoSnapshot(): MotionCaptureServiceInfoSnapshot? {
                    val info = runCatching { serviceInfo }.getOrNull() ?: return null
                    val sources = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        info.motionEventSources
                    } else {
                        0
                    }
                    return MotionCaptureServiceInfoSnapshot(
                        flags = info.flags,
                        capabilities = info.capabilities,
                        motionEventSources = sources
                    )
                }

                override fun applyServiceInfo(flags: Int, motionEventSources: Int): Boolean {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
                    return try {
                        val info = serviceInfo ?: return false
                        info.flags = flags
                        info.motionEventSources = motionEventSources
                        setServiceInfo(info)
                        true
                    } catch (e: Exception) {
                        Log.e(TAG, "applyServiceInfo(sources=0x${motionEventSources.toString(16)}) failed", e)
                        false
                    }
                }
            },
            logger = { level, message ->
                when (level) {
                    "E" -> Log.e(TAG, message)
                    "W" -> Log.w(TAG, message)
                    else -> Log.i(TAG, message)
                }
            }
        )
    }

    internal fun isSystemTouchExplorationActive(): Boolean {
        return runCatching {
            val am = getSystemService(ACCESSIBILITY_SERVICE) as? AccessibilityManager
            am?.isTouchExplorationEnabled == true
        }.getOrDefault(false)
    }

    internal fun getMotionCaptureDiagnostics(): MotionCaptureDiagnostics =
        motionCaptureController.getDiagnostics()

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceConnected = true
        // Guarantee motion event interception is OFF by default and FLAG_REQUEST_TOUCH_EXPLORATION_MODE is absent
        motionCaptureController.onServiceConnected()
        volumeKeyController.reset()
        AccessibilityServiceBridge.attach(this)

        val info = runCatching { serviceInfo }.getOrNull()
        val flagsHex = info?.flags?.toString(16) ?: "null"
        val capsHex = info?.capabilities?.toString(16) ?: "null"
        val sourcesHex = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && info != null) {
            info.motionEventSources.toString(16)
        } else {
            "n/a"
        }
        val hasTouchExploreFlag = info != null &&
            (info.flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE) != 0
        Log.i(
            TAG,
            "Connected. API=${Build.VERSION.SDK_INT}, flags=0x$flagsHex, caps=0x$capsHex, " +
                "motionSources=0x$sourcesHex, touchExploreFlag=$hasTouchExploreFlag, " +
                "systemTouchExplore=${isSystemTouchExplorationActive()}, " +
                "maxStrokes=${GestureDescription.getMaxStrokeCount()}, maxDuration=${GestureDescription.getMaxGestureDuration()}"
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally minimal: we do not inspect or log third-party app screen content
    }

    override fun onMotionEvent(event: MotionEvent) {
        super.onMotionEvent(event)
        val actionMasked = event.actionMasked
        val pointerCount = event.pointerCount
        val actionIndex = event.actionIndex
        val validIndex = pointerCount > 0 && actionIndex in 0 until pointerCount
        val actionPointerId = if (validIndex) event.getPointerId(actionIndex) else -1
        val primaryPointerId = if (pointerCount > 0) event.getPointerId(0) else -1
        val rawX = if (validIndex) RecordingEngine.extractDisplayX(event, actionIndex) else 0f
        val rawY = if (validIndex) RecordingEngine.extractDisplayY(event, actionIndex) else 0f

        val app = application as? GameMacroApplication
        val isRecordingActive =
            app?.container?.recordingEngine?.state?.value?.status == RecordingStatus.RECORDING

        val decision = motionCaptureController.routeMotionEvent(
            source = event.source,
            actionMasked = actionMasked,
            actionIndex = actionIndex,
            pointerCount = pointerCount,
            actionPointerId = actionPointerId,
            primaryPointerId = primaryPointerId,
            rawX = rawX,
            rawY = rawY,
            isRecordingActive = isRecordingActive,
            isInToolbarBounds = { x, y -> AccessibilityServiceBridge.isInToolbarBounds(x, y) }
        )

        // Diagnostic logging proving onMotionEvent() delivery and routing decisions
        val shouldLog = when (actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                loggedMoveInCurrentGesture = false
                true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!loggedMoveInCurrentGesture) {
                    loggedMoveInCurrentGesture = true
                    true
                } else {
                    false
                }
            }
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_POINTER_UP,
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL -> true
            else -> decision is MotionEventRouteDecision.Ignored
        }
        if (shouldLog) {
            Log.d(
                TAG,
                "onMotionEvent action=${AccessibilityMotionCaptureController.actionName(actionMasked)} " +
                    "source=0x${event.source.toString(16)} pointers=$pointerCount " +
                    "ptrId=$actionPointerId xy=(${rawX.toInt()},${rawY.toInt()}) " +
                    "eventTime=${event.eventTime} decision=$decision"
            )
        }

        when (decision) {
            MotionEventRouteDecision.ForwardToRecorder -> {
                // Forward synchronously on main thread before Android recycles MotionEvent
                app?.container?.recordingEngine?.onMotionEvent(event)
            }
            is MotionEventRouteDecision.ConsumedByToolbar -> {
                if (decision.triggerTap) {
                    AccessibilityServiceBridge.dispatchToolbarTap(rawX, rawY)
                }
            }
            is MotionEventRouteDecision.Ignored -> Unit
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val app = application as? GameMacroApplication
        val isPlaying = app?.container?.playbackEngine?.state?.value is com.example.playback.PlaybackState.Playing
        val isCapturing = AccessibilityServiceBridge.isMotionCaptureActive.value
        val isOverlayActive = com.example.overlay.OverlayServiceState.isMacroOverlayActive.value
        val isRecordingActive = com.example.overlay.OverlayServiceState.isRecordingOverlayActive.value

        val handled = volumeKeyController.onKeyEvent(
            keyCode = event.keyCode,
            action = event.action,
            repeatCount = event.repeatCount,
            volumeDownStopEnabled = AccessibilityServiceBridge.volumeDownStopEnabled,
            volumeUpHoldEnabled = AccessibilityServiceBridge.volumeUpHoldEnabled,
            isOverlayActive = isOverlayActive,
            isRecordingActive = isRecordingActive,
            isPlaybackOrCaptureActive = isPlaying || isCapturing,
            onEmergencyStop = {
                Log.i(TAG, "Volume Down emergency stop triggered")
                app?.container?.playbackEngine?.stopAll()
                AccessibilityServiceBridge.triggerEmergencyStop()
            },
            onVolumeUpHoldStart = {
                Log.i(TAG, "Volume Up hold-to-repeat started")
                AccessibilityServiceBridge.notifyVolumeUpHoldStart()
            },
            onVolumeUpHoldStop = {
                Log.i(TAG, "Volume Up hold-to-repeat stopped on release")
                app?.container?.playbackEngine?.stopAll()
                AccessibilityServiceBridge.notifyVolumeUpHoldStop()
            }
        )
        return if (handled) true else super.onKeyEvent(event)
    }

    internal fun updateMotionEventCaptureResult(enabled: Boolean): MotionCaptureToggleResult {
        return motionCaptureController.setTouchscreenCaptureEnabled(enabled)
    }

    internal fun updateMotionEventCapture(enabled: Boolean): Boolean {
        return updateMotionEventCaptureResult(enabled) is MotionCaptureToggleResult.Applied
    }

    override fun onInterrupt() {
        Log.w(TAG, "AccessibilityService interrupted")
        updateMotionEventCapture(false)
        volumeKeyController.reset { AccessibilityServiceBridge.notifyVolumeUpHoldStop() }
        (application as? GameMacroApplication)?.container?.playbackEngine?.stopAll()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        updateMotionEventCapture(false)
        serviceConnected = false
        motionCaptureController.resetOnDisconnect()
        volumeKeyController.reset { AccessibilityServiceBridge.notifyVolumeUpHoldStop() }
        (application as? GameMacroApplication)?.container?.playbackEngine?.stopAll()
        AccessibilityServiceBridge.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        updateMotionEventCapture(false)
        serviceConnected = false
        motionCaptureController.resetOnDisconnect()
        volumeKeyController.reset { AccessibilityServiceBridge.notifyVolumeUpHoldStop() }
        AccessibilityServiceBridge.detach(this)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GameMacroA11yService"
    }
}
