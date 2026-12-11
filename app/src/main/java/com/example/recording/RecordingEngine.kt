package com.example.recording

import android.content.res.Configuration
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import com.example.model.GestureStroke
import com.example.model.GestureType
import com.example.model.MacroData
import com.example.model.RecordingMode
import com.example.model.TouchPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID
import kotlin.math.hypot

enum class RecordingStatus {
    IDLE,
    READY,
    RECORDING,
    PAUSED
}

data class RecordingSessionState(
    val status: RecordingStatus = RecordingStatus.IDLE,
    val mode: RecordingMode = RecordingMode.OVERLAY_CAPTURE,
    val isPassthrough: Boolean = true,
    val elapsedMs: Long = 0L,
    val recordedStrokes: List<GestureStroke> = emptyList(),
    val activeFingerTrails: Map<Int, List<TouchPoint>> = emptyMap(),
    val pendingSaveMacro: MacroData? = null,
    val screenWidth: Int = 1080,
    val screenHeight: Int = 2400,
    val orientation: Int = Configuration.ORIENTATION_PORTRAIT
) {
    val activePointerCount: Int get() = activeFingerTrails.size
    val strokeCount: Int get() = recordedStrokes.size
}

/**
 * Multi-touch gesture recording engine shared by Android 14+ AccessibilityService.onMotionEvent
 * and the Android 10-15 translucent Overlay Touch Capture canvas.
 */
class RecordingEngine {

    private val _state = MutableStateFlow(RecordingSessionState())
    val state: StateFlow<RecordingSessionState> = _state.asStateFlow()

    private class ActiveStrokeBuilder(
        val fingerTrackIndex: Int,
        val startElapsedRealtimeMs: Long,
        val macroStartTimeMs: Long,
        val points: MutableList<TouchPoint> = mutableListOf()
    )

    private val lock = Any()
    private val activeStrokesByPointerId = LinkedHashMap<Int, ActiveStrokeBuilder>()
    private val pointerIdToTrackIndex = LinkedHashMap<Int, Int>()
    private val completedStrokes = mutableListOf<GestureStroke>()

    private var sessionStartRealtimeMs: Long = 0L
    private var pausedAtRealtimeMs: Long = 0L
    private var accumulatedPausedMs: Long = 0L
    private var hasReceivedFirstTouch: Boolean = false

    fun prepareSession(
        mode: RecordingMode,
        screenWidth: Int,
        screenHeight: Int,
        orientation: Int
    ) {
        synchronized(lock) {
            clearInternal()
            _state.value = RecordingSessionState(
                status = RecordingStatus.READY,
                mode = mode,
                isPassthrough = true,
                elapsedMs = 0L,
                recordedStrokes = emptyList(),
                activeFingerTrails = emptyMap(),
                pendingSaveMacro = null,
                screenWidth = screenWidth.coerceAtLeast(240),
                screenHeight = screenHeight.coerceAtLeast(240),
                orientation = orientation
            )
        }
        Log.i(TAG, "Recording session prepared: mode=$mode ${screenWidth}x${screenHeight}")
    }

    fun startRecording(screenWidth: Int? = null, screenHeight: Int? = null, orientation: Int? = null) {
        synchronized(lock) {
            val current = _state.value
            if (current.status == RecordingStatus.RECORDING) return
            val now = SystemClock.uptimeMillis()

            if (current.status == RecordingStatus.PAUSED && pausedAtRealtimeMs > 0L) {
                accumulatedPausedMs += (now - pausedAtRealtimeMs).coerceAtLeast(0L)
                pausedAtRealtimeMs = 0L
            } else if (current.status == RecordingStatus.IDLE || current.status == RecordingStatus.READY) {
                clearInternal()
                sessionStartRealtimeMs = now
            }

            _state.update {
                it.copy(
                    status = RecordingStatus.RECORDING,
                    isPassthrough = false,
                    screenWidth = screenWidth?.coerceAtLeast(240) ?: it.screenWidth,
                    screenHeight = screenHeight?.coerceAtLeast(240) ?: it.screenHeight,
                    orientation = orientation ?: it.orientation
                )
            }
        }
        Log.i(TAG, "Recording started")
    }

    fun pauseRecording() {
        synchronized(lock) {
            if (_state.value.status != RecordingStatus.RECORDING) return
            val now = SystemClock.uptimeMillis()
            finalizeAllActiveStrokes(now)
            pausedAtRealtimeMs = now
            _state.update {
                it.copy(
                    status = RecordingStatus.PAUSED,
                    isPassthrough = true,
                    activeFingerTrails = emptyMap(),
                    recordedStrokes = completedStrokes.toList(),
                    elapsedMs = currentElapsedMsLocked(now)
                )
            }
        }
        Log.i(TAG, "Recording paused, strokes=${completedStrokes.size}")
    }

    fun togglePassthrough(): Boolean {
        synchronized(lock) {
            val current = _state.value
            val nextPassthrough = !current.isPassthrough
            if (nextPassthrough && current.status == RecordingStatus.RECORDING) {
                // Pause active capture when switching to passthrough so the user can interact with the game
                val now = SystemClock.uptimeMillis()
                finalizeAllActiveStrokes(now)
                pausedAtRealtimeMs = now
                _state.update {
                    it.copy(
                        status = RecordingStatus.PAUSED,
                        isPassthrough = true,
                        activeFingerTrails = emptyMap(),
                        recordedStrokes = completedStrokes.toList(),
                        elapsedMs = currentElapsedMsLocked(now)
                    )
                }
            } else if (!nextPassthrough && current.status == RecordingStatus.PAUSED) {
                val now = SystemClock.uptimeMillis()
                if (pausedAtRealtimeMs > 0L) {
                    accumulatedPausedMs += (now - pausedAtRealtimeMs).coerceAtLeast(0L)
                    pausedAtRealtimeMs = 0L
                }
                _state.update {
                    it.copy(
                        status = RecordingStatus.RECORDING,
                        isPassthrough = false
                    )
                }
            } else {
                _state.update { it.copy(isPassthrough = nextPassthrough) }
            }
            return _state.value.isPassthrough
        }
    }

    fun updateDisplayMetrics(width: Int, height: Int, orientation: Int) {
        _state.update {
            it.copy(
                screenWidth = width.coerceAtLeast(240),
                screenHeight = height.coerceAtLeast(240),
                orientation = orientation
            )
        }
    }

    fun tickElapsed() {
        synchronized(lock) {
            if (_state.value.status != RecordingStatus.RECORDING) return
            val now = SystemClock.uptimeMillis()
            val elapsed = currentElapsedMsLocked(now)
            _state.update { it.copy(elapsedMs = elapsed) }
        }
    }

    /**
     * Ingests a real Android MotionEvent from either the Overlay Touch Pad or Android 14+
     * AccessibilityService.onMotionEvent().
     */
    fun onMotionEvent(event: MotionEvent) {
        synchronized(lock) {
            if (_state.value.status != RecordingStatus.RECORDING) return

            val eventTime = event.eventTime.takeIf { it > 0L } ?: SystemClock.uptimeMillis()
            val action = event.actionMasked
            val actionIndex = event.actionIndex

            when (action) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (!hasReceivedFirstTouch) {
                        hasReceivedFirstTouch = true
                        sessionStartRealtimeMs = eventTime
                        accumulatedPausedMs = 0L
                    }
                    val pointerId = event.getPointerId(actionIndex)
                    val x = event.getRawX(actionIndex)
                    val y = event.getRawY(actionIndex)
                    beginStrokeLocked(pointerId, x, y, eventTime)
                }

                MotionEvent.ACTION_MOVE -> {
                    val historySize = event.historySize
                    for (p in 0 until event.pointerCount) {
                        val pointerId = event.getPointerId(p)
                        val builder = activeStrokesByPointerId[pointerId] ?: continue

                        // Capture intermediate historical samples for smooth fast swipes
                        for (h in 0 until historySize) {
                            val hTime = event.getHistoricalEventTime(h)
                            val dx = event.getHistoricalX(p, h) - event.getX(p)
                            val dy = event.getHistoricalY(p, h) - event.getY(p)
                            val hx = event.getRawX(p) + dx
                            val hy = event.getRawY(p) + dy
                            appendMovePointLocked(builder, hx, hy, hTime)
                        }
                        appendMovePointLocked(builder, event.getRawX(p), event.getRawY(p), eventTime)
                    }
                }

                MotionEvent.ACTION_POINTER_UP,
                MotionEvent.ACTION_UP -> {
                    val pointerId = event.getPointerId(actionIndex)
                    val x = event.getRawX(actionIndex)
                    val y = event.getRawY(actionIndex)
                    finishStrokeLocked(pointerId, x, y, eventTime)
                }

                MotionEvent.ACTION_CANCEL -> {
                    finalizeAllActiveStrokes(eventTime)
                }
            }

            publishLiveStateLocked(eventTime)
        }
    }

    /**
     * Stops recording and produces a finalized MacroData ready for naming and saving.
     */
    fun stopAndBuildMacro(defaultName: String = "Macro"): MacroData? {
        synchronized(lock) {
            val now = SystemClock.uptimeMillis()
            finalizeAllActiveStrokes(now)

            val strokesSnapshot = normalizeStartTimes(completedStrokes.toList())
            val current = _state.value

            val macro = if (strokesSnapshot.isNotEmpty()) {
                MacroData(
                    id = 0L,
                    name = defaultName,
                    strokes = strokesSnapshot,
                    recordedWidth = current.screenWidth,
                    recordedHeight = current.screenHeight,
                    recordedOrientation = current.orientation,
                    createdAt = System.currentTimeMillis(),
                    updatedAt = System.currentTimeMillis()
                )
            } else {
                null
            }

            clearInternal()
            _state.value = RecordingSessionState(
                status = RecordingStatus.IDLE,
                mode = current.mode,
                isPassthrough = true,
                pendingSaveMacro = macro,
                screenWidth = current.screenWidth,
                screenHeight = current.screenHeight,
                orientation = current.orientation
            )
            Log.i(TAG, "Recording stopped: strokes=${strokesSnapshot.size}")
            return macro
        }
    }

    /**
     * Pauses active capture and builds a normalized MacroData snapshot WITHOUT clearing recorded
     * strokes. Call [completeSavedSession] only after database persistence succeeds so failed saves
     * never discard the user's captured gestures.
     */
    fun snapshotMacroForSave(
        defaultName: String,
        defaultSpeed: Float = 1.0f,
        repeatMode: com.example.model.RepeatMode = com.example.model.RepeatMode.ONCE,
        repeatCount: Int = 1
    ): MacroData? {
        synchronized(lock) {
            val now = SystemClock.uptimeMillis()
            finalizeAllActiveStrokes(now)
            if (_state.value.status == RecordingStatus.RECORDING) {
                pausedAtRealtimeMs = now
            }

            val strokesSnapshot = normalizeStartTimes(completedStrokes.toList())
            val current = _state.value

            _state.update {
                it.copy(
                    status = if (it.status == RecordingStatus.RECORDING) RecordingStatus.PAUSED else it.status,
                    isPassthrough = true,
                    activeFingerTrails = emptyMap(),
                    recordedStrokes = completedStrokes.toList(),
                    elapsedMs = currentElapsedMsLocked(now)
                )
            }

            if (strokesSnapshot.isEmpty()) {
                return null
            }

            val timestamp = System.currentTimeMillis()
            return MacroData(
                id = 0L,
                name = defaultName.trim().ifEmpty { "Macro" },
                strokes = strokesSnapshot,
                recordedWidth = current.screenWidth,
                recordedHeight = current.screenHeight,
                recordedOrientation = current.orientation,
                defaultSpeed = defaultSpeed.coerceIn(
                    com.example.playback.GestureScheduler.MIN_SPEED,
                    com.example.playback.GestureScheduler.MAX_SPEED
                ),
                repeatMode = repeatMode,
                repeatCount = repeatCount.coerceAtLeast(1),
                createdAt = timestamp,
                updatedAt = timestamp
            )
        }
    }

    /**
     * Clears the active recording buffers after a successful quick-save to Room.
     */
    fun completeSavedSession() {
        synchronized(lock) {
            val current = _state.value
            clearInternal()
            _state.value = RecordingSessionState(
                status = RecordingStatus.IDLE,
                mode = current.mode,
                isPassthrough = true,
                pendingSaveMacro = null,
                screenWidth = current.screenWidth,
                screenHeight = current.screenHeight,
                orientation = current.orientation
            )
        }
    }

    fun cancelSession() {
        synchronized(lock) {
            clearInternal()
            _state.value = RecordingSessionState(status = RecordingStatus.IDLE)
        }
    }

    fun consumePendingSaveMacro() {
        _state.update { it.copy(pendingSaveMacro = null) }
    }

    private fun beginStrokeLocked(pointerId: Int, rawX: Float, rawY: Float, eventTime: Long) {
        val trackIndex = allocateTrackIndexLocked(pointerId)
        val macroStart = (eventTime - sessionStartRealtimeMs - accumulatedPausedMs).coerceAtLeast(0L)
        val builder = ActiveStrokeBuilder(
            fingerTrackIndex = trackIndex,
            startElapsedRealtimeMs = eventTime,
            macroStartTimeMs = macroStart,
            points = mutableListOf(TouchPoint(rawX, rawY, 0L))
        )
        activeStrokesByPointerId[pointerId] = builder
    }

    private fun appendMovePointLocked(
        builder: ActiveStrokeBuilder,
        rawX: Float,
        rawY: Float,
        eventTime: Long
    ) {
        val relTime = (eventTime - builder.startElapsedRealtimeMs).coerceAtLeast(0L)
        val last = builder.points.lastOrNull()
        if (last != null) {
            val dist = hypot((rawX - last.x).toDouble(), (rawY - last.y).toDouble())
            val dt = relTime - last.relativeTimeMs
            if (dist < MIN_POINT_DISTANCE_PX && dt < MIN_POINT_INTERVAL_MS) return
        }
        builder.points.add(TouchPoint(rawX, rawY, relTime))
    }

    private fun finishStrokeLocked(pointerId: Int, rawX: Float, rawY: Float, eventTime: Long) {
        val builder = activeStrokesByPointerId.remove(pointerId) ?: return
        pointerIdToTrackIndex.remove(pointerId)
        val duration = (eventTime - builder.startElapsedRealtimeMs).coerceAtLeast(MIN_STROKE_DURATION_MS)
        val last = builder.points.lastOrNull()
        if (last == null || hypot((rawX - last.x).toDouble(), (rawY - last.y).toDouble()) > 1.5) {
            builder.points.add(TouchPoint(rawX, rawY, duration))
        }

        val type = classifyGesture(builder.points, duration)
        completedStrokes.add(
            GestureStroke(
                id = UUID.randomUUID().toString(),
                fingerId = builder.fingerTrackIndex,
                startTimeMs = builder.macroStartTimeMs,
                durationMs = duration,
                points = builder.points.toList(),
                gestureType = type
            )
        )
    }

    private fun finalizeAllActiveStrokes(eventTime: Long) {
        val ids = activeStrokesByPointerId.keys.toList()
        ids.forEach { id ->
            val builder = activeStrokesByPointerId[id]
            val last = builder?.points?.lastOrNull()
            if (last != null) {
                finishStrokeLocked(id, last.x, last.y, eventTime)
            } else {
                activeStrokesByPointerId.remove(id)
                pointerIdToTrackIndex.remove(id)
            }
        }
    }

    private fun allocateTrackIndexLocked(pointerId: Int): Int {
        pointerIdToTrackIndex[pointerId]?.let { return it }
        val used = pointerIdToTrackIndex.values.toSet()
        var candidate = 0
        while (candidate in used && candidate < 9) {
            candidate++
        }
        pointerIdToTrackIndex[pointerId] = candidate
        return candidate
    }

    private fun currentElapsedMsLocked(now: Long): Long {
        if (!hasReceivedFirstTouch && sessionStartRealtimeMs == 0L) return 0L
        val ref = if (pausedAtRealtimeMs > 0L) pausedAtRealtimeMs else now
        return (ref - sessionStartRealtimeMs - accumulatedPausedMs).coerceAtLeast(0L)
    }

    private fun publishLiveStateLocked(now: Long) {
        val trails = activeStrokesByPointerId.values.associate { builder ->
            builder.fingerTrackIndex to builder.points.toList()
        }
        _state.update {
            it.copy(
                elapsedMs = currentElapsedMsLocked(now),
                recordedStrokes = completedStrokes.toList(),
                activeFingerTrails = trails
            )
        }
    }

    private fun clearInternal() {
        activeStrokesByPointerId.clear()
        pointerIdToTrackIndex.clear()
        completedStrokes.clear()
        sessionStartRealtimeMs = 0L
        pausedAtRealtimeMs = 0L
        accumulatedPausedMs = 0L
        hasReceivedFirstTouch = false
    }

    companion object {
        private const val TAG = "RecordingEngine"
        private const val MIN_POINT_DISTANCE_PX = 8.0
        private const val MIN_POINT_INTERVAL_MS = 20L
        private const val MIN_STROKE_DURATION_MS = 20L
        const val SWIPE_DISTANCE_THRESHOLD_PX = 24.0
        const val LONG_PRESS_THRESHOLD_MS = 400L

        fun classifyGesture(points: List<TouchPoint>, durationMs: Long): GestureType {
            if (points.size >= 2) {
                var totalDistance = 0.0
                for (i in 1 until points.size) {
                    totalDistance += hypot(
                        (points[i].x - points[i - 1].x).toDouble(),
                        (points[i].y - points[i - 1].y).toDouble()
                    )
                }
                if (totalDistance >= SWIPE_DISTANCE_THRESHOLD_PX) {
                    return GestureType.SWIPE
                }
            }
            return if (durationMs >= LONG_PRESS_THRESHOLD_MS) {
                GestureType.LONG_PRESS
            } else {
                GestureType.TAP
            }
        }

        fun normalizeStartTimes(strokes: List<GestureStroke>): List<GestureStroke> {
            if (strokes.isEmpty()) return emptyList()
            val sorted = strokes.sortedBy { it.startTimeMs }
            val minStart = sorted.first().startTimeMs
            return if (minStart > 0L) {
                sorted.map { it.copy(startTimeMs = (it.startTimeMs - minStart).coerceAtLeast(0L)) }
            } else {
                sorted
            }
        }
    }
}
