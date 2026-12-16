package com.example.direct

import com.example.accessibility.GestureDispatchOutcome
import com.example.playback.DispatchBatch
import kotlinx.coroutines.flow.StateFlow

enum class DirectActivationChannel(val label: String) {
    NONE("Not Activated"),
    SHIZUKU("Shizuku"),
    WIRELESS_ADB("Wireless ADB"),
    USB_ADB("USB ADB")
}

enum class DirectConnectionState {
    INACTIVE,
    ACTIVATING,
    ACTIVE,
    DEGRADED,
    FALLBACK_DISCONNECTED
}

data class DirectCapabilities(
    val canCaptureRawTouch: Boolean = false,
    val canInjectDirectTouch: Boolean = false,
    val touchDevicePath: String? = null,
    val axisMinX: Int = 0,
    val axisMaxX: Int = 0,
    val axisMinY: Int = 0,
    val axisMaxY: Int = 0,
    val helperUid: Int = -1,
    val helperPid: Int = -1,
    val bootId: String = "",
    val protocolVersion: Int = 1,
    val macroxRegistered: Boolean = false,
    val captureDiagnostic: String = "",
    val injectDiagnostic: String = ""
) {
    val isPrivilegedShellOrRoot: Boolean
        get() = helperUid == 2000 || helperUid == 0
}

data class DirectEngineStatus(
    val state: DirectConnectionState = DirectConnectionState.INACTIVE,
    val channel: DirectActivationChannel = DirectActivationChannel.NONE,
    val capabilities: DirectCapabilities = DirectCapabilities(),
    val port: Int = DEFAULT_IPC_PORT,
    val lastHeartbeatMs: Long = 0L,
    val lastError: String? = null,
    val statusSummary: String = "Direct Mode inactive — using standard Overlay Pad / Accessibility fallback.",
    val isCapturing: Boolean = false,
    val isInjecting: Boolean = false
) {
    val isActive: Boolean
        get() = state == DirectConnectionState.ACTIVE

    companion object {
        const val DEFAULT_IPC_PORT = 47821
    }
}

data class DirectPointerPoint(
    val pointerId: Int,
    val x: Float,
    val y: Float
)

data class DirectTouchEventFrame(
    val actionMasked: Int,
    val actionIndex: Int,
    val pointers: List<DirectPointerPoint>,
    val eventTimeMs: Long
)

sealed class DirectConnectResult {
    data class Connected(val status: DirectEngineStatus) : DirectConnectResult()
    data class Failed(val reason: String) : DirectConnectResult()
}

/**
 * Modular contract for MacroX Direct Mode.
 * Isolates all privileged helper IPC behind a single clean interface so core MacroX
 * recording/playback/UI code remains decoupled and can automatically fall back to
 * Overlay Touch Pad and AccessibilityService whenever Direct Mode is unavailable.
 */
interface DirectEngine {
    val status: StateFlow<DirectEngineStatus>

    suspend fun connect(
        port: Int = DirectEngineStatus.DEFAULT_IPC_PORT,
        token: String,
        channel: DirectActivationChannel
    ): DirectConnectResult

    suspend fun disconnect(shutdownHelper: Boolean = false)

    suspend fun getStatus(): DirectEngineStatus

    suspend fun startCapture(
        displayWidth: Int,
        displayHeight: Int,
        displayRotation: Int,
        onFrame: (DirectTouchEventFrame) -> Unit,
        onDisconnected: (String) -> Unit = {}
    ): Result<Unit>

    suspend fun updateDisplay(
        displayWidth: Int,
        displayHeight: Int,
        displayRotation: Int
    ): Result<Unit> = Result.success(Unit)

    suspend fun stopCapture(): Result<Unit>

    suspend fun injectGesture(
        batch: DispatchBatch,
        gestureId: String = ""
    ): GestureDispatchOutcome

    suspend fun cancelPlayback(): Result<Unit>

    suspend fun cancelPlayback(gestureIdPrefix: String?): Result<Unit> = cancelPlayback()
}
