package com.example.accessibility

import android.accessibilityservice.AccessibilityService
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
import com.example.GameMacroApplication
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
    data class Failed(val reason: String) : GestureDispatchOutcome()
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
    private var toolbarBoundsProvider: (() -> Rect?)? = null

    @Volatile
    private var onToolbarTouchDuringMotionCapture: ((rawX: Float, rawY: Float) -> Unit)? = null

    @Volatile
    private var onEmergencyStopRequested: (() -> Unit)? = null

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

    fun registerToolbarInterceptHandler(
        boundsProvider: (() -> Rect?)?,
        onToolbarTap: ((rawX: Float, rawY: Float) -> Unit)?
    ) {
        toolbarBoundsProvider = boundsProvider
        onToolbarTouchDuringMotionCapture = onToolbarTap
    }

    internal fun handleToolbarHitTest(rawX: Float, rawY: Float, actionMasked: Int): Boolean {
        val bounds = toolbarBoundsProvider?.invoke() ?: return false
        if (bounds.contains(rawX.toInt(), rawY.toInt())) {
            if (actionMasked == MotionEvent.ACTION_UP) {
                onToolbarTouchDuringMotionCapture?.invoke(rawX, rawY)
            }
            return true
        }
        return false
    }

    internal fun triggerEmergencyStop() {
        setTouchscreenMotionCapture(false)
        onEmergencyStopRequested?.invoke()
    }

    /**
     * Enables or disables Android 14+ (API 34+) AccessibilityService touchscreen motion capture.
     * Always returns false on Android 10–13 where this platform API does not exist.
     */
    fun setTouchscreenMotionCapture(enabled: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            _isMotionCaptureActive.value = false
            return false
        }
        val service = serviceRef?.get() ?: run {
            _isMotionCaptureActive.value = false
            return false
        }
        val result = service.updateMotionEventCapture(enabled)
        _isMotionCaptureActive.value = enabled && result
        return result
    }

    suspend fun dispatchGesture(gesture: GestureDescription): GestureDispatchOutcome {
        if (serviceRef?.get() == null) {
            return GestureDispatchOutcome.Failed("Accessibility Service disconnected.")
        }

        return suspendCancellableCoroutine { cont ->
            pendingDispatchContinuation.getAndSet(cont)?.let { previous ->
                if (previous.isActive) {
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
                if (activeService == null) {
                    finishWith(GestureDispatchOutcome.Failed("Accessibility Service disconnected."))
                    return@post
                }
                try {
                    val accepted = activeService.dispatchGesture(
                        gesture,
                        object : AccessibilityService.GestureResultCallback() {
                            override fun onCompleted(gestureDescription: GestureDescription?) {
                                finishWith(GestureDispatchOutcome.Completed)
                            }

                            override fun onCancelled(gestureDescription: GestureDescription?) {
                                finishWith(GestureDispatchOutcome.Cancelled)
                            }
                        },
                        mainHandler
                    )
                    if (!accepted) {
                        finishWith(
                            GestureDispatchOutcome.Failed(
                                "Android rejected gesture dispatch. Ensure no other modal or gesture conflict is active."
                            )
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "dispatchGesture threw exception", e)
                    finishWith(
                        GestureDispatchOutcome.Failed(
                            e.message ?: "Gesture dispatch failed due to system restriction."
                        )
                    )
                }
            }
        }
    }
}

class GameMacroAccessibilityService : AccessibilityService() {

    private var activeToolbarTouchPointer: Int = -1

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Guarantee motion event interception is OFF by default so normal touch is never blocked
        updateMotionEventCapture(false)
        AccessibilityServiceBridge.attach(this)
        Log.i(
            TAG,
            "Connected. API=${Build.VERSION.SDK_INT}, maxStrokes=${GestureDescription.getMaxStrokeCount()}, maxDuration=${GestureDescription.getMaxGestureDuration()}"
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally minimal: we do not inspect or log third-party app screen content
    }

    override fun onMotionEvent(event: MotionEvent) {
        super.onMotionEvent(event)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        if (!AccessibilityServiceBridge.isMotionCaptureActive.value) return
        if (!event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) return

        val actionMasked = event.actionMasked
        val actionIndex = event.actionIndex
        if (actionIndex !in 0 until event.pointerCount) return
        val pointerId = event.getPointerId(actionIndex)
        val rawX = event.getRawX(actionIndex)
        val rawY = event.getRawY(actionIndex)

        // Allow taps on the floating recording toolbar to stop/pause capture seamlessly
        if (actionMasked == MotionEvent.ACTION_DOWN) {
            if (AccessibilityServiceBridge.handleToolbarHitTest(rawX, rawY, actionMasked)) {
                activeToolbarTouchPointer = pointerId
                return
            }
        }
        if (activeToolbarTouchPointer == pointerId) {
            if (actionMasked == MotionEvent.ACTION_UP || actionMasked == MotionEvent.ACTION_CANCEL) {
                AccessibilityServiceBridge.handleToolbarHitTest(rawX, rawY, actionMasked)
                activeToolbarTouchPointer = -1
            }
            return
        }

        val app = application as? GameMacroApplication ?: return
        app.container.recordingEngine.onMotionEvent(event)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (AccessibilityServiceBridge.volumeDownStopEnabled &&
            event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN &&
            event.action == KeyEvent.ACTION_DOWN
        ) {
            val app = application as? GameMacroApplication
            val isPlaying = app?.container?.playbackEngine?.state?.value is com.example.playback.PlaybackState.Playing
            val isCapturing = AccessibilityServiceBridge.isMotionCaptureActive.value
            if (isPlaying || isCapturing) {
                Log.i(TAG, "Volume Down emergency stop triggered")
                app?.container?.playbackEngine?.stopAll()
                AccessibilityServiceBridge.triggerEmergencyStop()
                return true
            }
        }
        return super.onKeyEvent(event)
    }

    internal fun updateMotionEventCapture(enabled: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        return try {
            val info = serviceInfo ?: return false
            info.motionEventSources = if (enabled) InputDevice.SOURCE_TOUCHSCREEN else 0
            setServiceInfo(info)
            Log.i(TAG, "Updated Android 14+ motionEventSources=$enabled")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to update motionEventSources", e)
            false
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "AccessibilityService interrupted")
        updateMotionEventCapture(false)
        (application as? GameMacroApplication)?.container?.playbackEngine?.stopAll()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        updateMotionEventCapture(false)
        (application as? GameMacroApplication)?.container?.playbackEngine?.stopAll()
        AccessibilityServiceBridge.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        updateMotionEventCapture(false)
        AccessibilityServiceBridge.detach(this)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GameMacroA11yService"
    }
}
