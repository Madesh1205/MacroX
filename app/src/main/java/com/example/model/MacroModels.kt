package com.example.model

import com.squareup.moshi.JsonClass
import java.util.UUID

@JsonClass(generateAdapter = true)
data class TouchPoint(
    val x: Float,
    val y: Float,
    val relativeTimeMs: Long
)

enum class GestureType {
    TAP,
    LONG_PRESS,
    SWIPE
}

@JsonClass(generateAdapter = true)
data class GestureStroke(
    val id: String = UUID.randomUUID().toString(),
    val fingerId: Int,
    val startTimeMs: Long,
    val durationMs: Long,
    val points: List<TouchPoint>,
    val gestureType: GestureType = GestureType.TAP
) {
    val endTimeMs: Long
        get() = startTimeMs + durationMs.coerceAtLeast(1L)
}

enum class RepeatMode {
    ONCE,
    COUNT,
    INFINITE,
    HOLD_TO_REPEAT
}

enum class RecordingMode {
    DIRECT_CAPTURE,
    OVERLAY_CAPTURE,
    ACCESSIBILITY_MOTION
}

enum class MacroSortOption(val label: String) {
    RECENT("Modified"),
    RECENTLY_USED("Recently Used"),
    CREATED("Created"),
    NAME("Name"),
    DURATION("Duration"),
    GESTURE_COUNT("Actions")
}

@JsonClass(generateAdapter = true)
data class MacroData(
    val id: Long = 0L,
    val name: String,
    val description: String = "",
    val strokes: List<GestureStroke> = emptyList(),
    val recordedWidth: Int = 1080,
    val recordedHeight: Int = 2400,
    val recordedOrientation: Int = 1, // Configuration.ORIENTATION_PORTRAIT
    val defaultSpeed: Float = 1.0f,
    val repeatMode: RepeatMode = RepeatMode.ONCE,
    val repeatCount: Int = 1,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val lastPlayedAt: Long? = null
) {
    val totalDurationMs: Long
        get() = strokes.maxOfOrNull { it.endTimeMs } ?: 0L

    val distinctFingerCount: Int
        get() = strokes.map { it.fingerId }.distinct().size
}

enum class FloatingButtonTriggerMode(val label: String, val badge: String) {
    FOLLOW_MACRO("Macro Default", "M"),
    TOGGLE("Tap Toggle", "T"),
    HOLD_TO_REPEAT("Hold-to-Repeat", "H")
}

data class FloatingButtonConfig(
    val id: Long = 0L,
    val macroId: Long?,
    val label: String,
    val colorArgb: Long = 0xFF9B5CFFL,
    val sizeDp: Int = 60,
    val alpha: Float = 0.90f,
    val posX: Int = 780,
    val posY: Int = 420,
    val isEnabled: Boolean = true,
    val triggerMode: FloatingButtonTriggerMode = FloatingButtonTriggerMode.FOLLOW_MACRO
)

@JsonClass(generateAdapter = true)
data class GameProfileButtonSnapshot(
    val macroId: Long? = null,
    val label: String,
    val colorArgb: Long = 0xFF9B5CFFL,
    val sizeDp: Int = 60,
    val alpha: Float = 0.90f,
    val posX: Int = 780,
    val posY: Int = 420,
    val isEnabled: Boolean = true,
    val triggerMode: String = FloatingButtonTriggerMode.FOLLOW_MACRO.name
) {
    fun toConfig(): FloatingButtonConfig = FloatingButtonConfig(
        id = 0L,
        macroId = macroId,
        label = label,
        colorArgb = colorArgb,
        sizeDp = sizeDp.coerceIn(48, 88),
        alpha = alpha.coerceIn(0.30f, 1.0f),
        posX = posX.coerceAtLeast(0),
        posY = posY.coerceAtLeast(0),
        isEnabled = isEnabled,
        triggerMode = runCatching { FloatingButtonTriggerMode.valueOf(triggerMode) }
            .getOrDefault(FloatingButtonTriggerMode.FOLLOW_MACRO)
    )

    companion object {
        fun fromConfig(config: FloatingButtonConfig): GameProfileButtonSnapshot = GameProfileButtonSnapshot(
            macroId = config.macroId,
            label = config.label,
            colorArgb = config.colorArgb,
            sizeDp = config.sizeDp.coerceIn(48, 88),
            alpha = config.alpha.coerceIn(0.30f, 1.0f),
            posX = config.posX.coerceAtLeast(0),
            posY = config.posY.coerceAtLeast(0),
            isEnabled = config.isEnabled,
            triggerMode = config.triggerMode.name
        )
    }
}

data class GameProfile(
    val id: Long = 0L,
    val name: String,
    val assignedMacroIds: List<Long> = emptyList(),
    val buttonSnapshots: List<GameProfileButtonSnapshot> = emptyList(),
    val defaultSpeed: Float = 1.0f,
    val repeatMode: RepeatMode = RepeatMode.ONCE,
    val repeatCount: Int = 1,
    val turboZeroGapEnabled: Boolean = false,
    val isActive: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val lastActivatedAt: Long? = null
)

enum class DockEdge {
    LEFT,
    RIGHT
}

data class AppSettings(
    val defaultPlaybackSpeed: Float = 1.0f,
    val turboZeroGapEnabled: Boolean = false,
    val defaultRepeatMode: RepeatMode = RepeatMode.ONCE,
    val defaultRepeatCount: Int = 1,
    val preferredRecordingMode: RecordingMode = RecordingMode.OVERLAY_CAPTURE,
    val recordingCountdownSec: Int = 3,
    val showTouchTrails: Boolean = true,
    val liveTouchEchoEnabled: Boolean = true,
    val volumeDownEmergencyStop: Boolean = true,
    val volumeUpHoldToRepeat: Boolean = true,
    val defaultButtonColorArgb: Long = 0xFF9B5CFFL,
    val defaultButtonSizeDp: Int = 60,
    val defaultButtonAlpha: Float = 0.90f,
    val floatingPanelCollapsedByDefault: Boolean = false,
    val dockAutoHideDelaySec: Int = 3,
    val autoCreateButtonOnQuickSave: Boolean = true,
    val activeDockMacroId: Long? = null,
    val dockEdge: DockEdge = DockEdge.LEFT,
    val dockPosX: Int = 16,
    val dockPosY: Int = -1,
    val preferDirectMode: Boolean = true,
    val autoFallbackOnDisconnect: Boolean = true,
    val lastDirectActivationChannel: com.example.direct.DirectActivationChannel =
        com.example.direct.DirectActivationChannel.NONE,
    val accessibilityDisclosureVersion: Int = 0,
    val accessibilityDisclosureAcceptedAtMs: Long = 0L
)

@JsonClass(generateAdapter = true)
data class MacroExportEnvelope(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val exportedAt: Long = System.currentTimeMillis(),
    val app: String = "MacroX",
    val macros: List<MacroData>
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
    }
}
