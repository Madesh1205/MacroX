package com.example.playback

import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.util.Log
import com.example.accessibility.AccessibilityServiceBridge
import com.example.accessibility.GestureDispatchOutcome
import com.example.model.MacroData
import com.example.model.RepeatMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.hypot

data class ActiveMacroPlayback(
    val macroId: Long,
    val macroName: String,
    val buttonId: Long? = null,
    val currentIteration: Int,
    val totalIterations: Int?, // null for INFINITE / HOLD_TO_REPEAT
    val speedMultiplier: Float,
    val currentBatchIndex: Int,
    val totalBatches: Int,
    val turboZeroGap: Boolean = false,
    val isPaused: Boolean = false
)

sealed class PlaybackState {
    data object Idle : PlaybackState()
    data class Playing(
        val macroId: Long,
        val macroName: String,
        val currentIteration: Int,
        val totalIterations: Int?, // null for INFINITE
        val speedMultiplier: Float,
        val currentBatchIndex: Int,
        val totalBatches: Int,
        val turboZeroGap: Boolean = false
    ) : PlaybackState()

    data class Paused(
        val macroId: Long,
        val macroName: String,
        val currentIteration: Int,
        val totalIterations: Int?,
        val speedMultiplier: Float,
        val currentBatchIndex: Int,
        val totalBatches: Int,
        val turboZeroGap: Boolean = false
    ) : PlaybackState()

    data class Interrupted(
        val macroName: String,
        val reason: String
    ) : PlaybackState()

    data class Error(
        val message: String
    ) : PlaybackState()
}

/**
 * Abstraction over Android AccessibilityService / Direct Mode gesture dispatch so PlaybackEngine
 * can execute against real Android pipelines in production and deterministic fakes in JVM tests.
 */
interface GestureBatchDispatcher {
    fun isConnected(): Boolean
    fun canDispatchGestures(): Boolean = isConnected()
    fun maxStrokeCount(): Int
    fun maxBatchStrokeCount(): Int = maxStrokeCount()
    fun maxGestureDurationMs(): Long
    suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome
    suspend fun dispatchBatch(batch: DispatchBatch, gestureId: String): GestureDispatchOutcome =
        dispatchBatch(batch)
    fun onCancelMacro(macroId: Long, gestureIdPrefix: String) {}
    fun onCancelRequested() {}
}

object AccessibilityGestureBatchDispatcher : GestureBatchDispatcher {
    // Android's AccessibilityService.dispatchGesture() only supports one active GestureDescription
    // at a time (a second concurrent call cancels the first). Serializing batch dispatches with a
    // cancellable Mutex allows multiple independent macros to remain active without cancelling
    // each other's in-flight gestures.
    private val dispatchMutex = Mutex()

    override fun isConnected(): Boolean = AccessibilityServiceBridge.isConnected.value

    override fun canDispatchGestures(): Boolean = AccessibilityServiceBridge.canDispatchGestures()

    override fun maxStrokeCount(): Int = runCatching {
        GestureDescription.getMaxStrokeCount()
    }.getOrDefault(GestureScheduler.DEFAULT_MAX_SIMULTANEOUS_STROKES)

    override fun maxGestureDurationMs(): Long = runCatching {
        GestureDescription.getMaxGestureDuration()
    }.getOrDefault(GestureScheduler.DEFAULT_MAX_GESTURE_DURATION_MS)

    override suspend fun dispatchBatch(batch: DispatchBatch): GestureDispatchOutcome {
        return dispatchBatch(batch, gestureId = "")
    }

    override suspend fun dispatchBatch(batch: DispatchBatch, gestureId: String): GestureDispatchOutcome {
        return dispatchMutex.withLock {
            val gesture = buildGestureDescription(batch)
            AccessibilityServiceBridge.dispatchGesture(gesture, gestureId)
        }
    }

    internal fun buildGestureDescription(batch: DispatchBatch): GestureDescription {
        val builder = GestureDescription.Builder()
        for (stroke in batch.strokes) {
            val path = Path()
            val first = stroke.points.first()
            path.moveTo(first.x, first.y)

            var hasMovement = false
            if (stroke.points.size > 1) {
                for (i in 1 until stroke.points.size) {
                    val pt = stroke.points[i]
                    if (hypot((pt.x - first.x).toDouble(), (pt.y - first.y).toDouble()) >= 0.5) {
                        hasMovement = true
                    }
                    path.lineTo(pt.x, pt.y)
                }
            }
            if (!hasMovement) {
                // Tiny sub-pixel offset ensures reliable Path length across OEM Android builds
                path.lineTo(first.x + 0.5f, first.y + 0.5f)
            }

            val strokeDesc = GestureDescription.StrokeDescription(
                path,
                stroke.relativeStartTimeMs.coerceAtLeast(0L),
                stroke.durationMs.coerceAtLeast(1L)
            )
            builder.addStroke(strokeDesc)
        }
        return builder.build()
    }
}

/**
 * Executes planned gesture batches through [GestureBatchDispatcher] (Direct Mode or Accessibility)
 * with independent per-macro playback lifecycles, atomic toggle/start/stop semantics, strict
 * duplicate-instance prevention, and safe pointer cancellation.
 *
 * Concurrency & Cancellation Guarantees:
 * - Multiple distinct macros (e.g., independent floating buttons) maintain independent playback
 *   states in [activePlaybacks] and can be started/stopped individually via [toggleMacro] /
 *   [startMacro] / [stopMacro].
 * - A given `macroId` can NEVER run in duplicate instances even under rapid concurrent button taps.
 * - Calling [stopMacro] immediately cancels only that macro's coroutine, loops, pending delays,
 *   and active injected pointers (leaving unrelated active macros untouched).
 * - Calling [stopAll] (STOP ALL, Volume Down, dock close, or service destruction) immediately
 *   cancels every active macro and releases all active injected pointers.
 */
class PlaybackEngine(
    private val onMacroPlayed: suspend (Long) -> Unit = {},
    private val dispatcher: GestureBatchDispatcher = AccessibilityGestureBatchDispatcher,
    coroutineDispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    private data class RunningMacroSession(
        val macroId: Long,
        val macroName: String,
        val buttonId: Long?,
        val sessionId: Long,
        val gestureIdPrefix: String,
        var job: Job? = null,
        var snapshot: ActiveMacroPlayback,
        var paused: Boolean = false,
        var resumeGate: CompletableDeferred<Unit>? = null
    )

    private val scope = CoroutineScope(SupervisorJob() + coroutineDispatcher)
    private val playbackLock = Any()
    private val runningSessions = LinkedHashMap<Long, RunningMacroSession>()
    private val sessionSequence = AtomicLong(0L)

    private val _state = MutableStateFlow<PlaybackState>(PlaybackState.Idle)
    val state: StateFlow<PlaybackState> = _state.asStateFlow()

    private val _activePlaybacks = MutableStateFlow<Map<Long, ActiveMacroPlayback>>(emptyMap())
    val activePlaybacks: StateFlow<Map<Long, ActiveMacroPlayback>> = _activePlaybacks.asStateFlow()

    private val _lastErrorMessage = MutableStateFlow<String?>(null)
    val lastErrorMessage: StateFlow<String?> = _lastErrorMessage.asStateFlow()

    fun isPlayingMacro(macroId: Long): Boolean = synchronized(playbackLock) {
        runningSessions.containsKey(macroId)
    }

    fun isPausedMacro(macroId: Long): Boolean = synchronized(playbackLock) {
        runningSessions[macroId]?.paused == true
    }

    fun isPlayingAny(): Boolean = synchronized(playbackLock) {
        runningSessions.isNotEmpty()
    }

    fun activeMacroIds(): Set<Long> = synchronized(playbackLock) {
        runningSessions.keys.toSet()
    }

    /**
     * Atomically toggles [macro]:
     * - If [macro.id] is currently playing, immediately stops ONLY [macro.id] and returns `false`.
     * - Otherwise starts [macro] independently without stopping other active macros and returns `true`.
     */
    fun toggleMacro(
        macro: MacroData,
        targetWidth: Int,
        targetHeight: Int,
        buttonId: Long? = null,
        speedOverride: Float? = null,
        repeatModeOverride: RepeatMode? = null,
        repeatCountOverride: Int? = null,
        turboZeroGap: Boolean = false,
        fromScreenTouchHold: Boolean = false
    ): Boolean {
        synchronized(playbackLock) {
            if (runningSessions.containsKey(macro.id)) {
                stopMacroLocked(macro.id)
                return false
            }
            return startMacroLocked(
                macro = macro,
                targetWidth = targetWidth,
                targetHeight = targetHeight,
                buttonId = buttonId,
                speedOverride = speedOverride,
                repeatModeOverride = repeatModeOverride,
                repeatCountOverride = repeatCountOverride,
                turboZeroGap = turboZeroGap,
                fromScreenTouchHold = fromScreenTouchHold,
                allowConcurrentMacros = true
            )
        }
    }

    /**
     * Starts [macro] while strictly preventing duplicate instances of the same `macro.id`.
     * Returns `true` if a new playback instance started, or `false` if this macro is already
     * running or validation/connection failed.
     */
    fun startMacro(
        macro: MacroData,
        targetWidth: Int,
        targetHeight: Int,
        buttonId: Long? = null,
        speedOverride: Float? = null,
        repeatModeOverride: RepeatMode? = null,
        repeatCountOverride: Int? = null,
        turboZeroGap: Boolean = false,
        fromScreenTouchHold: Boolean = false,
        allowConcurrentMacros: Boolean = true
    ): Boolean = synchronized(playbackLock) {
        startMacroLocked(
            macro = macro,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            buttonId = buttonId,
            speedOverride = speedOverride,
            repeatModeOverride = repeatModeOverride,
            repeatCountOverride = repeatCountOverride,
            turboZeroGap = turboZeroGap,
            fromScreenTouchHold = fromScreenTouchHold,
            allowConcurrentMacros = allowConcurrentMacros
        )
    }

    fun playMacro(
        macro: MacroData,
        targetWidth: Int,
        targetHeight: Int,
        speedOverride: Float? = null,
        repeatModeOverride: RepeatMode? = null,
        repeatCountOverride: Int? = null,
        turboZeroGap: Boolean = false,
        fromScreenTouchHold: Boolean = false,
        buttonId: Long? = null,
        allowConcurrentMacros: Boolean = false
    ) {
        synchronized(playbackLock) {
            if (!allowConcurrentMacros) {
                stopAllLocked()
            }
            startMacroLocked(
                macro = macro,
                targetWidth = targetWidth,
                targetHeight = targetHeight,
                buttonId = buttonId,
                speedOverride = speedOverride,
                repeatModeOverride = repeatModeOverride,
                repeatCountOverride = repeatCountOverride,
                turboZeroGap = turboZeroGap,
                fromScreenTouchHold = fromScreenTouchHold,
                allowConcurrentMacros = allowConcurrentMacros
            )
        }
    }

    /**
     * Immediately stops ONLY [macroId] (cancelling its loops, pending delays, and active injected
     * pointers) without disturbing other concurrently active macros.
     */
    fun stopMacro(macroId: Long): Boolean = synchronized(playbackLock) {
        stopMacroLocked(macroId)
    }

    fun pauseMacro(macroId: Long): Boolean = synchronized(playbackLock) {
        pauseMacroLocked(macroId)
    }

    fun resumeMacro(macroId: Long): Boolean = synchronized(playbackLock) {
        resumeMacroLocked(macroId)
    }

    fun pauseAll(): Int = synchronized(playbackLock) {
        var count = 0
        runningSessions.keys.toList().forEach { id ->
            if (pauseMacroLocked(id)) count++
        }
        count
    }

    fun resumeAll(): Int = synchronized(playbackLock) {
        var count = 0
        runningSessions.keys.toList().forEach { id ->
            if (resumeMacroLocked(id)) count++
        }
        count
    }

    fun stopAll() {
        synchronized(playbackLock) {
            stopAllLocked()
        }
        safeLogInfo("Playback stopped (STOP ALL)")
    }

    fun notifyInterrupted(macroName: String, reason: String) {
        val safeReason = com.example.util.MacroFormatters.scrubDiagnosticsText(reason)
            ?: "Playback was interrupted."
        synchronized(playbackLock) {
            _lastErrorMessage.value = safeReason
            if (runningSessions.isEmpty()) {
                _state.value = PlaybackState.Interrupted(
                    macroName = macroName.ifBlank { "Macro" },
                    reason = safeReason
                )
            }
        }
    }

    fun clearMessageState() {
        synchronized(playbackLock) {
            if (runningSessions.isEmpty() &&
                (_state.value is PlaybackState.Error || _state.value is PlaybackState.Interrupted)
            ) {
                _state.value = PlaybackState.Idle
            }
        }
    }

    private fun startMacroLocked(
        macro: MacroData,
        targetWidth: Int,
        targetHeight: Int,
        buttonId: Long?,
        speedOverride: Float?,
        repeatModeOverride: RepeatMode?,
        repeatCountOverride: Int?,
        turboZeroGap: Boolean,
        fromScreenTouchHold: Boolean,
        allowConcurrentMacros: Boolean
    ): Boolean {
        if (runningSessions.containsKey(macro.id)) {
            // Strict duplicate-instance prevention: same macro must never run twice concurrently
            return false
        }

        if (!dispatcher.isConnected()) {
            val errMsg = "Accessibility Service is not active. Enable MacroX Gesture Engine in Android Settings."
            _lastErrorMessage.value = errMsg
            if (runningSessions.isEmpty()) {
                _state.value = PlaybackState.Error(errMsg)
            }
            return false
        }

        val speed = (speedOverride ?: macro.defaultSpeed).coerceIn(
            GestureScheduler.MIN_SPEED,
            GestureScheduler.MAX_SPEED
        )
        val repeatMode = repeatModeOverride ?: macro.repeatMode
        val totalIterations: Int? = when (repeatMode) {
            RepeatMode.ONCE -> 1
            RepeatMode.COUNT -> (repeatCountOverride ?: macro.repeatCount).coerceAtLeast(1)
            RepeatMode.INFINITE, RepeatMode.HOLD_TO_REPEAT -> null
        }

        val maxStrokes = dispatcher.maxStrokeCount()
        val maxBatchStrokes = dispatcher.maxBatchStrokeCount()
        val maxDuration = dispatcher.maxGestureDurationMs()

        val planResult = GestureScheduler.planPlayback(
            macro = macro,
            speedMultiplier = speed,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            maxSimultaneousStrokes = maxStrokes,
            maxGestureDurationMs = maxDuration,
            turboZeroGap = turboZeroGap,
            maxBatchStrokes = maxBatchStrokes
        )

        val plan = when (planResult) {
            is PlaybackPlanResult.Invalid -> {
                safeLogWarn("Playback validation failed: ${planResult.reason}")
                if (runningSessions.isEmpty()) {
                    _state.value = PlaybackState.Error(planResult.reason)
                }
                return false
            }
            is PlaybackPlanResult.Valid -> planResult.plan
        }

        if (!allowConcurrentMacros && runningSessions.isNotEmpty()) {
            stopAllLocked()
        }

        val sessionId = sessionSequence.incrementAndGet()
        val gestureIdPrefix = "m${macro.id}-s${sessionId}-"
        val initialSnapshot = ActiveMacroPlayback(
            macroId = macro.id,
            macroName = macro.name,
            buttonId = buttonId,
            currentIteration = 1,
            totalIterations = totalIterations,
            speedMultiplier = speed,
            currentBatchIndex = 1,
            totalBatches = plan.batches.size,
            turboZeroGap = turboZeroGap
        )
        val session = RunningMacroSession(
            macroId = macro.id,
            macroName = macro.name,
            buttonId = buttonId,
            sessionId = sessionId,
            gestureIdPrefix = gestureIdPrefix,
            snapshot = initialSnapshot
        )
        // Register synchronously BEFORE launching coroutine so rapid taps see live state immediately
        runningSessions[macro.id] = session
        publishStateLocked(preferredState = initialSnapshot.toPlayingState())

        session.job = scope.launch {
            runMacroSession(
                session = session,
                macro = macro,
                plan = plan,
                repeatMode = repeatMode,
                totalIterations = totalIterations,
                speed = speed,
                turboZeroGap = turboZeroGap,
                fromScreenTouchHold = fromScreenTouchHold
            )
        }
        return true
    }

    private suspend fun runMacroSession(
        session: RunningMacroSession,
        macro: MacroData,
        plan: PlaybackPlan,
        repeatMode: RepeatMode,
        totalIterations: Int?,
        speed: Float,
        turboZeroGap: Boolean,
        fromScreenTouchHold: Boolean
    ) {
        if (macro.id > 0L) {
            runCatching { onMacroPlayed(macro.id) }
        }

        var iteration = 0
        var consecutiveScreenHoldCancels = 0
        var terminalState: PlaybackState = PlaybackState.Idle
        try {
            while (
                currentCoroutineIsActive(session) &&
                (totalIterations == null || iteration < totalIterations)
            ) {
                awaitResumeIfPaused(session)
                if (!currentCoroutineIsActive(session)) break

                if (!dispatcher.isConnected()) {
                    terminalState = PlaybackState.Error("Accessibility Service disconnected.")
                    return
                }

                iteration++
                var batchIdx = 0
                while (batchIdx < plan.batches.size && currentCoroutineIsActive(session)) {
                    awaitResumeIfPaused(session)
                    if (!currentCoroutineIsActive(session)) break

                    val batch = plan.batches[batchIdx]
                    updateSessionProgress(
                        session = session,
                        iteration = iteration,
                        totalIterations = totalIterations,
                        speed = speed,
                        batchIndex = batchIdx + 1,
                        totalBatches = plan.batches.size,
                        turboZeroGap = turboZeroGap
                    )

                    if (batch.delayBeforeBatchMs > 0L) {
                        delay(batch.delayBeforeBatchMs)
                    }
                    awaitResumeIfPaused(session)
                    if (!currentCoroutineIsActive(session)) break

                    if (!dispatcher.isConnected()) {
                        terminalState = PlaybackState.Error("Accessibility Service disconnected.")
                        return
                    }

                    val gestureId = "${session.gestureIdPrefix}i${iteration}-b${batchIdx + 1}"
                    when (val outcome = dispatcher.dispatchBatch(batch, gestureId)) {
                        GestureDispatchOutcome.Completed -> {
                            consecutiveScreenHoldCancels = 0
                            batchIdx++
                        }
                        GestureDispatchOutcome.Cancelled -> {
                            if (!isSessionCurrent(session)) {
                                // Stopped explicitly by user/service — do not surface Interrupted
                                terminalState = PlaybackState.Idle
                                return
                            }
                            if (isSessionPaused(session)) {
                                awaitResumeIfPaused(session)
                                continue
                            }
                            if (repeatMode == RepeatMode.HOLD_TO_REPEAT && fromScreenTouchHold) {
                                consecutiveScreenHoldCancels++
                                if (consecutiveScreenHoldCancels == 1 && currentCoroutineIsActive(session)) {
                                    delay(25L)
                                    continue
                                }
                                safeLogWarn("Screen hold gesture collision on '${macro.name}'")
                                terminalState = PlaybackState.Interrupted(
                                    macroName = macro.name,
                                    reason = "Your device blocks screen touch + macro together — hold Volume Up for uninterrupted Hold-to-Repeat."
                                )
                                return
                            }
                            if (repeatMode == RepeatMode.HOLD_TO_REPEAT &&
                                !fromScreenTouchHold &&
                                currentCoroutineIsActive(session)
                            ) {
                                delay(40L)
                                break
                            }
                            safeLogWarn("Gesture cancelled during '${macro.name}'")
                            terminalState = PlaybackState.Interrupted(
                                macroName = macro.name,
                                reason = "Gesture was interrupted by screen touch or system event."
                            )
                            return
                        }
                        is GestureDispatchOutcome.Failed -> {
                            if (!isSessionCurrent(session)) {
                                terminalState = PlaybackState.Idle
                                return
                            }
                            val scrubbedReason = com.example.util.MacroFormatters.scrubDiagnosticsText(outcome.reason)
                                ?: "Gesture dispatch failed."
                            safeLogError("Gesture dispatch failed: $scrubbedReason", null)
                            terminalState = PlaybackState.Error(scrubbedReason)
                            return
                        }
                    }
                }

                if (
                    currentCoroutineIsActive(session) &&
                    (totalIterations == null || iteration < totalIterations)
                ) {
                    if (turboZeroGap) {
                        yield()
                    } else {
                        delay(STANDARD_LOOP_GAP_MS)
                    }
                    awaitResumeIfPaused(session)
                }
            }
        } catch (_: CancellationException) {
            terminalState = PlaybackState.Idle
        } catch (e: Exception) {
            val scrubbed = com.example.util.MacroFormatters.scrubDiagnosticsText(e.message)
                ?: e.javaClass.simpleName
            safeLogError("Playback error: $scrubbed", null)
            terminalState = PlaybackState.Error(scrubbed)
        } finally {
            finishSession(session, terminalState)
        }
    }

    private suspend fun awaitResumeIfPaused(session: RunningMacroSession) {
        while (currentCoroutineIsActive(session)) {
            val gate = synchronized(playbackLock) {
                val current = runningSessions[session.macroId]
                if (current != null && current.sessionId == session.sessionId && current.paused) {
                    current.resumeGate ?: CompletableDeferred<Unit>().also { current.resumeGate = it }
                } else {
                    null
                }
            } ?: return
            gate.await()
        }
    }

    private fun isSessionPaused(session: RunningMacroSession): Boolean = synchronized(playbackLock) {
        val current = runningSessions[session.macroId]
        current != null && current.sessionId == session.sessionId && current.paused
    }

    private fun pauseMacroLocked(macroId: Long): Boolean {
        val session = runningSessions[macroId] ?: return false
        if (session.paused) return false
        session.paused = true
        if (session.resumeGate == null) {
            session.resumeGate = CompletableDeferred()
        }
        session.snapshot = session.snapshot.copy(isPaused = true)
        dispatcher.onCancelMacro(macroId, session.gestureIdPrefix)
        publishStateLocked(preferredState = session.snapshot.toPlaybackState())
        safeLogInfo("Paused macro playback id=$macroId (${session.macroName})")
        return true
    }

    private fun resumeMacroLocked(macroId: Long): Boolean {
        val session = runningSessions[macroId] ?: return false
        if (!session.paused) return false
        session.paused = false
        val gate = session.resumeGate
        session.resumeGate = null
        session.snapshot = session.snapshot.copy(isPaused = false)
        gate?.complete(Unit)
        publishStateLocked(preferredState = session.snapshot.toPlaybackState())
        safeLogInfo("Resumed macro playback id=$macroId (${session.macroName})")
        return true
    }

    private fun stopMacroLocked(macroId: Long): Boolean {
        val session = runningSessions.remove(macroId) ?: return false
        session.paused = false
        session.resumeGate?.cancel()
        session.resumeGate = null
        session.job?.cancel()
        session.job = null
        dispatcher.onCancelMacro(macroId, session.gestureIdPrefix)
        publishStateLocked(preferredState = null)
        safeLogInfo("Stopped macro playback id=$macroId (${session.macroName})")
        return true
    }

    private fun stopAllLocked() {
        val sessions = runningSessions.values.toList()
        runningSessions.clear()
        sessions.forEach { s ->
            s.paused = false
            s.resumeGate?.cancel()
            s.resumeGate = null
            s.job?.cancel()
            s.job = null
        }
        dispatcher.onCancelRequested()
        _activePlaybacks.value = emptyMap()
        _state.value = PlaybackState.Idle
    }

    private fun isSessionCurrent(session: RunningMacroSession): Boolean = synchronized(playbackLock) {
        runningSessions[session.macroId]?.sessionId == session.sessionId
    }

    private suspend fun currentCoroutineIsActive(session: RunningMacroSession): Boolean {
        return kotlinx.coroutines.currentCoroutineContext().isActive && isSessionCurrent(session)
    }

    private fun updateSessionProgress(
        session: RunningMacroSession,
        iteration: Int,
        totalIterations: Int?,
        speed: Float,
        batchIndex: Int,
        totalBatches: Int,
        turboZeroGap: Boolean
    ) {
        synchronized(playbackLock) {
            val current = runningSessions[session.macroId] ?: return
            if (current.sessionId != session.sessionId) return
            val updated = current.snapshot.copy(
                currentIteration = iteration,
                totalIterations = totalIterations,
                speedMultiplier = speed,
                currentBatchIndex = batchIndex,
                totalBatches = totalBatches,
                turboZeroGap = turboZeroGap,
                isPaused = current.paused
            )
            current.snapshot = updated
            publishStateLocked(preferredState = updated.toPlaybackState())
        }
    }

    private fun finishSession(session: RunningMacroSession, terminalState: PlaybackState) {
        synchronized(playbackLock) {
            val current = runningSessions[session.macroId]
            if (current == null || current.sessionId != session.sessionId) {
                return
            }
            session.resumeGate?.cancel()
            session.resumeGate = null
            runningSessions.remove(session.macroId)
            when (terminalState) {
                is PlaybackState.Error -> {
                    _lastErrorMessage.value = com.example.util.MacroFormatters
                        .scrubDiagnosticsText(terminalState.message)
                }
                is PlaybackState.Interrupted -> {
                    _lastErrorMessage.value = com.example.util.MacroFormatters
                        .scrubDiagnosticsText(terminalState.reason)
                }
                else -> Unit
            }
            publishStateLocked(preferredState = if (runningSessions.isEmpty()) terminalState else null)
        }
    }

    private fun publishStateLocked(preferredState: PlaybackState?) {
        val snapshotMap = LinkedHashMap<Long, ActiveMacroPlayback>(runningSessions.size)
        for ((id, sess) in runningSessions) {
            snapshotMap[id] = sess.snapshot
        }
        _activePlaybacks.value = snapshotMap

        _state.value = when {
            runningSessions.isEmpty() -> preferredState ?: PlaybackState.Idle
            preferredState is PlaybackState.Playing || preferredState is PlaybackState.Paused -> preferredState
            else -> runningSessions.values.last().snapshot.toPlaybackState()
        }
    }

    private fun ActiveMacroPlayback.toPlaybackState(): PlaybackState =
        if (isPaused) {
            PlaybackState.Paused(
                macroId = macroId,
                macroName = macroName,
                currentIteration = currentIteration,
                totalIterations = totalIterations,
                speedMultiplier = speedMultiplier,
                currentBatchIndex = currentBatchIndex,
                totalBatches = totalBatches,
                turboZeroGap = turboZeroGap
            )
        } else {
            PlaybackState.Playing(
                macroId = macroId,
                macroName = macroName,
                currentIteration = currentIteration,
                totalIterations = totalIterations,
                speedMultiplier = speedMultiplier,
                currentBatchIndex = currentBatchIndex,
                totalBatches = totalBatches,
                turboZeroGap = turboZeroGap
            )
        }

    private fun ActiveMacroPlayback.toPlayingState(): PlaybackState.Playing = PlaybackState.Playing(
        macroId = macroId,
        macroName = macroName,
        currentIteration = currentIteration,
        totalIterations = totalIterations,
        speedMultiplier = speedMultiplier,
        currentBatchIndex = currentBatchIndex,
        totalBatches = totalBatches,
        turboZeroGap = turboZeroGap
    )

    private fun safeLogInfo(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    private fun safeLogWarn(msg: String) {
        runCatching { Log.w(TAG, msg) }
    }

    private fun safeLogError(msg: String, t: Throwable?) {
        val cleanMsg = com.example.util.MacroFormatters.scrubDiagnosticsText(msg) ?: "Playback error"
        val cleanDetail = t?.message?.let { com.example.util.MacroFormatters.scrubDiagnosticsText(it) }
        val logText = if (!cleanDetail.isNullOrBlank()) "$cleanMsg ($cleanDetail)" else cleanMsg
        runCatching { Log.e(TAG, logText) }
    }

    companion object {
        private const val TAG = "PlaybackEngine"
        const val STANDARD_LOOP_GAP_MS = 120L
        const val TURBO_LOOP_GAP_MS = 0L
    }
}
