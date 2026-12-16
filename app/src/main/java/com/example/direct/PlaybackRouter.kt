package com.example.direct

import com.example.accessibility.GestureDispatchOutcome
import com.example.direct.protocol.DirectIpcProtocol
import com.example.playback.AccessibilityGestureBatchDispatcher
import com.example.playback.DispatchBatch
import com.example.playback.GestureBatchDispatcher
import com.example.playback.GestureScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

enum class ActivePlaybackBackend {
    DIRECT_INJECTION,
    ACCESSIBILITY_GESTURE
}

/**
 * Modular playback router implementing [GestureBatchDispatcher] so MacroX's existing
 * [com.example.playback.PlaybackEngine] (20x Turbo Zero-Gap, Hold-to-Repeat, Volume Up Hold,
 * Volume Down STOP ALL) automatically uses Direct Mode injection when active & preferred and
 * falls back cleanly to AccessibilityService gesture dispatch otherwise.
 */
class PlaybackRouter(
    private val directEngine: DirectEngine,
    private val accessibilityDispatcher: GestureBatchDispatcher = AccessibilityGestureBatchDispatcher,
    private val preferDirectProvider: () -> Boolean = { true },
    private val autoFallbackProvider: () -> Boolean = { true },
    private val directModeFeatureEnabled: Boolean = true
) : GestureBatchDispatcher {

    private val cancelScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun activeBackend(): ActivePlaybackBackend {
        val status = directEngine.status.value
        val directReady = directModeFeatureEnabled &&
            preferDirectProvider() &&
            status.isActive &&
            status.capabilities.canInjectDirectTouch
        return if (directReady) {
            ActivePlaybackBackend.DIRECT_INJECTION
        } else {
            ActivePlaybackBackend.ACCESSIBILITY_GESTURE
        }
    }

    override fun isConnected(): Boolean {
        return activeBackend() == ActivePlaybackBackend.DIRECT_INJECTION ||
            accessibilityDispatcher.isConnected()
    }

    override fun canDispatchGestures(): Boolean {
        return activeBackend() == ActivePlaybackBackend.DIRECT_INJECTION ||
            accessibilityDispatcher.canDispatchGestures()
    }

    override fun maxStrokeCount(): Int {
        return if (activeBackend() == ActivePlaybackBackend.DIRECT_INJECTION) {
            GestureScheduler.DEFAULT_MAX_SIMULTANEOUS_STROKES
        } else {
            accessibilityDispatcher.maxStrokeCount()
        }
    }

    override fun maxBatchStrokeCount(): Int {
        return if (activeBackend() == ActivePlaybackBackend.DIRECT_INJECTION) {
            DirectIpcProtocol.MAX_BATCH_STROKES
        } else {
            accessibilityDispatcher.maxBatchStrokeCount()
        }
    }

    override fun maxGestureDurationMs(): Long {
        return if (activeBackend() == ActivePlaybackBackend.DIRECT_INJECTION) {
            GestureScheduler.DEFAULT_MAX_GESTURE_DURATION_MS
        } else {
            accessibilityDispatcher.maxGestureDurationMs()
        }
    }

    override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome {
        return dispatchBatch(batch, gestureId = "")
    }

    override suspend fun dispatchBatch(batch: DispatchBatch, gestureId: String): GestureDispatchOutcome {
        if (activeBackend() == ActivePlaybackBackend.DIRECT_INJECTION) {
            val directResult = directEngine.injectGesture(batch, gestureId)
            if (directResult is GestureDispatchOutcome.Completed ||
                directResult is GestureDispatchOutcome.Cancelled
            ) {
                return directResult
            }
            // H6 FIX: Only fall back to Accessibility for THIS batch if Direct injection failed
            // BEFORE any pointer DOWN reached the OS. If ACTION_DOWN was already injected, never
            // replay the same gesture a second time (subsequent batches will route via Accessibility).
            if (directResult is GestureDispatchOutcome.Failed &&
                !directResult.partiallyDispatched &&
                autoFallbackProvider() &&
                accessibilityDispatcher.canDispatchGestures()
            ) {
                return accessibilityDispatcher.dispatchBatch(batch, gestureId)
            }
            return directResult
        }

        return accessibilityDispatcher.dispatchBatch(batch, gestureId)
    }

    override fun onCancelMacro(macroId: Long, gestureIdPrefix: String) {
        if (directEngine.status.value.isActive) {
            cancelScope.launch {
                runCatching { directEngine.cancelPlayback(gestureIdPrefix) }
            }
        }
    }

    override fun onCancelRequested() {
        if (directEngine.status.value.isActive) {
            cancelScope.launch {
                runCatching { directEngine.cancelPlayback(null) }
            }
        }
    }

    /**
     * Immediately interrupts active Direct Mode injection and releases all active injected pointers
     * when STOP ALL, Volume Down, or Hold-to-Repeat release triggers.
     */
    suspend fun cancelActiveDirectPlayback() {
        if (directEngine.status.value.isActive) {
            runCatching { directEngine.cancelPlayback(null) }
        }
    }
}
