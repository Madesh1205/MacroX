package com.example.direct.helper

import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import com.example.direct.DirectPointerPoint
import com.example.direct.protocol.DirectInjectPoint
import com.example.direct.protocol.DirectInjectStroke
import com.example.direct.protocol.DirectIpcProtocol
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.ceil

/**
 * Low-level sink abstraction for injecting synthesized touch frames so [DirectTouchInjector]
 * runs against Android's privileged InputManagerGlobal / InputManager in UID 2000 and
 * against deterministic fakes in pure-JVM unit tests.
 */
interface DirectMotionEventSink {
    val isAvailable: Boolean
    val backendDescription: String
    val diagnosticNote: String
        get() = if (isAvailable) backendDescription else "InputManager injection backend unavailable."

    fun injectFrame(
        downTimeMs: Long,
        eventTimeMs: Long,
        actionMasked: Int,
        actionIndex: Int,
        pointers: List<DirectPointerPoint>
    ): Boolean
}

/**
 * Reflection-based Android InputManager injector supporting both:
 * - Android 14+ (API 34+): `android.hardware.input.InputManagerGlobal.getInstance().injectInputEvent(...)`
 * - Android 10–13 (API 29–33): `android.hardware.input.InputManager.getInstance().injectInputEvent(...)`
 *
 * Applies `Display.DEFAULT_DISPLAY` via reflection where supported for multi-display/foldable
 * correctness, and requires `android.permission.INJECT_EVENTS` (UID 2000 shell / UID 0 root).
 */
class AndroidInputManagerSink : DirectMotionEventSink {
    private val managerInstance: Any?
    private val injectMethod: Method?
    private val setDisplayIdMethod: Method?
    override val backendDescription: String
    override val diagnosticNote: String

    init {
        var instance: Any? = null
        var method: Method? = null
        var desc = "Unavailable"
        val errors = ArrayList<String>()
        val classCandidates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            listOf("android.hardware.input.InputManagerGlobal", "android.hardware.input.InputManager")
        } else {
            listOf("android.hardware.input.InputManager", "android.hardware.input.InputManagerGlobal")
        }
        for (className in classCandidates) {
            try {
                val clazz = Class.forName(className)
                val getInstance = clazz.getMethod("getInstance")
                val inst = getInstance.invoke(null)
                val inject = clazz.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType
                )
                inject.isAccessible = true
                if (inst != null) {
                    instance = inst
                    method = inject
                    desc = className.substringAfterLast('.')
                    break
                } else {
                    errors.add("$className.getInstance() returned null")
                }
            } catch (t: Throwable) {
                errors.add("$className: ${t.javaClass.simpleName}(${t.message.orEmpty()})")
            }
        }
        managerInstance = instance
        injectMethod = method
        backendDescription = desc
        setDisplayIdMethod = runCatching {
            MotionEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType).apply {
                isAccessible = true
            }
        }.getOrNull()
        diagnosticNote = if (instance != null && method != null) {
            val dispTag = if (setDisplayIdMethod != null) "displayId=DEFAULT_DISPLAY" else "displayId=implicit"
            "$desc ready ($dispTag; OEM security toggles are validated on first touch injection)"
        } else {
            "InputManager reflection failed: ${errors.joinToString("; ")}"
        }
    }

    override val isAvailable: Boolean
        get() = managerInstance != null && injectMethod != null

    override fun injectFrame(
        downTimeMs: Long,
        eventTimeMs: Long,
        actionMasked: Int,
        actionIndex: Int,
        pointers: List<DirectPointerPoint>
    ): Boolean {
        val inst = managerInstance ?: return false
        val method = injectMethod ?: return false
        if (pointers.isEmpty()) return false

        val count = pointers.size
        val props = Array(count) { i ->
            MotionEvent.PointerProperties().apply {
                id = pointers[i].pointerId
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(count) { i ->
            MotionEvent.PointerCoords().apply {
                x = pointers[i].x
                y = pointers[i].y
                pressure = 1.0f
                size = 0.08f
            }
        }

        val fullAction = when (actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_POINTER_UP -> {
                actionMasked or ((actionIndex.coerceIn(0, count - 1)) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            }
            else -> actionMasked
        }

        val motionEvent = MotionEvent.obtain(
            downTimeMs,
            eventTimeMs,
            fullAction,
            count,
            props,
            coords,
            0,
            0,
            1.0f,
            1.0f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        ) ?: return false

        // Ensure synthesized touch frames target the default display on foldables/multi-display devices
        setDisplayIdMethod?.let { setDisp ->
            runCatching { setDisp.invoke(motionEvent, Display.DEFAULT_DISPLAY) }
        }

        return try {
            val result = method.invoke(inst, motionEvent, INJECT_INPUT_EVENT_MODE_ASYNC)
            result as? Boolean ?: false
        } catch (_: Throwable) {
            false
        } finally {
            motionEvent.recycle()
        }
    }

    companion object {
        const val INJECT_INPUT_EVENT_MODE_ASYNC = 0
    }
}

sealed class DirectInjectResult {
    data object Completed : DirectInjectResult()
    data class Cancelled(val dispatchedAnyPointer: Boolean = true) : DirectInjectResult()
    data class Failed(
        val reason: String,
        val dispatchedAnyPointer: Boolean = false
    ) : DirectInjectResult()
}

/**
 * Synthesizes accurate multi-pointer touch timelines from [DirectInjectStroke] batches,
 * serializes concurrent batches via a fair [ReentrantLock], tracks whether any pointer
 * reached the OS (`dispatchedAnyPointer`) so callers never replay partially injected gestures,
 * and guarantees clean release of every active injected pointer on cancellation, error, or shutdown.
 */
class DirectTouchInjector(
    private val sink: DirectMotionEventSink,
    private val clockMs: () -> Long = { SystemClock.uptimeMillis() },
    private val sleepMs: (Long) -> Unit = { ms -> if (ms > 0L) Thread.sleep(ms) },
    private val frameStepMs: Long = DEFAULT_FRAME_STEP_MS
) {
    private val batchLock = ReentrantLock(true)
    private val pointerLock = Any()
    private val cancelRequested = AtomicBoolean(false)
    private val globalCancelGen = java.util.concurrent.atomic.AtomicLong(0L)
    private val cancelledPrefixes = ArrayDeque<String>()
    private var activeGestureId: String = ""
    private val activePointers = LinkedHashMap<Int, DirectPointerPoint>()
    private var currentDownTimeMs: Long = 0L

    val isAvailable: Boolean
        get() = sink.isAvailable

    val diagnosticNote: String
        get() = sink.diagnosticNote

    val activePointerCount: Int
        get() = synchronized(pointerLock) { activePointers.size }

    fun injectBatch(
        strokes: List<DirectInjectStroke>,
        gestureId: String = ""
    ): DirectInjectResult {
        if (!sink.isAvailable) {
            return DirectInjectResult.Failed(
                reason = "Direct InputManager backend unavailable (${sink.diagnosticNote}).",
                dispatchedAnyPointer = false
            )
        }
        if (strokes.isEmpty()) {
            return DirectInjectResult.Completed
        }
        DirectIpcProtocol.validateInjectStrokes(strokes)?.let { rejected ->
            return DirectInjectResult.Failed(
                reason = "${rejected.code}: ${rejected.reason}",
                dispatchedAnyPointer = false
            )
        }
        val enqueueGen = globalCancelGen.get()
        if (gestureId.isNotBlank() && isGestureCancelledLocked(gestureId)) {
            return DirectInjectResult.Cancelled(dispatchedAnyPointer = false)
        }

        return batchLock.withLock {
            injectBatchSerialized(strokes, gestureId, enqueueGen)
        }
    }

    private fun injectBatchSerialized(
        strokes: List<DirectInjectStroke>,
        gestureId: String,
        enqueueGen: Long
    ): DirectInjectResult {
        if (globalCancelGen.get() != enqueueGen || (gestureId.isNotBlank() && isGestureCancelledLocked(gestureId))) {
            return DirectInjectResult.Cancelled(dispatchedAnyPointer = false)
        }
        synchronized(pointerLock) {
            if (globalCancelGen.get() != enqueueGen || (gestureId.isNotBlank() && isGestureCancelledLocked(gestureId))) {
                return DirectInjectResult.Cancelled(dispatchedAnyPointer = false)
            }
            activeGestureId = gestureId
            cancelRequested.set(false)
        }

        var dispatchedAnyPointer = false
        val sortedStrokes = strokes.sortedWith(
            compareBy<DirectInjectStroke> { it.relativeStartTimeMs }.thenBy { it.fingerId }
        )
        val timelineOffsets = sortedSetOf<Long>()
        for (s in sortedStrokes) {
            val start = s.relativeStartTimeMs.coerceAtLeast(0L)
            val dur = s.durationMs.coerceAtLeast(1L)
            val end = start + dur
            timelineOffsets.add(start)
            timelineOffsets.add(end)
            if (s.points.size > 1) {
                // Include exact recorded inflection timestamps so fast multi-point swipes preserve timing
                val lastRel = s.points.last().relativeTimeMs
                if (lastRel > 0L) {
                    val pointStep = maxOf(1, s.points.size / 64)
                    var i = 1
                    while (i < s.points.lastIndex) {
                        val t = start + ((s.points[i].relativeTimeMs * dur) / lastRel)
                        if (t in (start + 1) until end) {
                            timelineOffsets.add(t)
                        }
                        i += pointStep
                    }
                }
                if (dur > frameStepMs) {
                    val steps = ceil(dur.toDouble() / frameStepMs.toDouble()).toInt().coerceAtMost(240)
                    for (step in 1 until steps) {
                        val t = start + ((dur * step) / steps)
                        if (t in (start + 1) until end) {
                            timelineOffsets.add(t)
                        }
                    }
                }
            }
        }

        val batchStartClock = clockMs()
        val startedIndices = HashSet<Int>()
        val finishedIndices = HashSet<Int>()

        try {
            for (offsetMs in timelineOffsets) {
                if (isBatchCancelled(gestureId, enqueueGen)) {
                    releaseAllActivePointersLocked(cancel = true)
                    return DirectInjectResult.Cancelled(dispatchedAnyPointer = dispatchedAnyPointer)
                }

                val targetClock = batchStartClock + offsetMs
                val waitMs = targetClock - clockMs()
                if (waitMs > 0L) {
                    if (!sleepInterruptibly(waitMs, gestureId, enqueueGen)) {
                        releaseAllActivePointersLocked(cancel = true)
                        return DirectInjectResult.Cancelled(dispatchedAnyPointer = dispatchedAnyPointer)
                    }
                }

                val now = maxOf(clockMs(), batchStartClock + offsetMs)

                // 1. Handle pointer MOVE updates for all currently active strokes so swipes reach
                //    exact waypoints (including their final point) before any pointer lifts.
                when (emitMoveUpdatesAtomic(sortedStrokes, startedIndices, finishedIndices, offsetMs, now, gestureId, enqueueGen)) {
                    EmitOutcome.OK -> Unit
                    EmitOutcome.CANCELLED -> {
                        return DirectInjectResult.Cancelled(dispatchedAnyPointer = dispatchedAnyPointer)
                    }
                    EmitOutcome.REJECTED -> {
                        releaseAllActivePointersLocked(cancel = true)
                        return DirectInjectResult.Failed(
                            reason = "InputManager rejected ACTION_MOVE.",
                            dispatchedAnyPointer = dispatchedAnyPointer
                        )
                    }
                }

                // 2. Handle pointer UP events due at this offset BEFORE starting new strokes so
                //    same-finger sequential strokes lift cleanly without pointer ID collision.
                for ((idx, stroke) in sortedStrokes.withIndex()) {
                    val endOffset = stroke.relativeStartTimeMs + stroke.durationMs.coerceAtLeast(1L)
                    if (idx in startedIndices && idx !in finishedIndices && offsetMs >= endOffset) {
                        finishedIndices.add(idx)
                        val lastPt = stroke.points.last()
                        when (emitPointerUpAtomic(stroke.fingerId, lastPt.x, lastPt.y, now, gestureId, enqueueGen)) {
                            EmitOutcome.OK -> Unit
                            EmitOutcome.CANCELLED -> {
                                return DirectInjectResult.Cancelled(dispatchedAnyPointer = dispatchedAnyPointer)
                            }
                            EmitOutcome.REJECTED -> {
                                releaseAllActivePointersLocked(cancel = true)
                                return DirectInjectResult.Failed(
                                    reason = "InputManager rejected ACTION_UP.",
                                    dispatchedAnyPointer = dispatchedAnyPointer
                                )
                            }
                        }
                    }
                }

                // 3. Handle pointer DOWN events due at this offset
                for ((idx, stroke) in sortedStrokes.withIndex()) {
                    if (idx !in startedIndices && offsetMs >= stroke.relativeStartTimeMs) {
                        startedIndices.add(idx)
                        val pt = interpolatePoint(stroke.points, 0L, stroke.durationMs)
                        val (outcome, alreadyActiveCollision) = emitPointerDownAtomic(
                            pointerId = stroke.fingerId,
                            x = pt.first,
                            y = pt.second,
                            eventTimeMs = now,
                            gestureId = gestureId,
                            enqueueGen = enqueueGen
                        )
                        when (outcome) {
                            EmitOutcome.OK -> {
                                dispatchedAnyPointer = true
                            }
                            EmitOutcome.CANCELLED -> {
                                return DirectInjectResult.Cancelled(dispatchedAnyPointer = dispatchedAnyPointer)
                            }
                            EmitOutcome.REJECTED -> {
                                if (dispatchedAnyPointer) {
                                    releaseAllActivePointersLocked(cancel = true)
                                }
                                return DirectInjectResult.Failed(
                                    reason = if (alreadyActiveCollision) {
                                        "Pointer lifecycle violation: fingerId=${stroke.fingerId} is already active on ACTION_DOWN."
                                    } else {
                                        "InputManager rejected ACTION_DOWN (check INJECT_EVENTS permission or OEM security toggle)."
                                    },
                                    dispatchedAnyPointer = dispatchedAnyPointer
                                )
                            }
                        }
                    }
                }
            }

            // Guarantee zero leaked pointers at batch end
            val cancelledAtEnd = synchronized(pointerLock) {
                val cancelled = isBatchCancelledLocked(gestureId, enqueueGen)
                if (activePointers.isNotEmpty()) {
                    releaseAllActivePointersLocked(cancel = cancelled)
                }
                cancelled
            }
            return if (cancelledAtEnd) {
                DirectInjectResult.Cancelled(dispatchedAnyPointer = dispatchedAnyPointer)
            } else {
                DirectInjectResult.Completed
            }
        } catch (_: InterruptedException) {
            releaseAllActivePointersLocked(cancel = true)
            return DirectInjectResult.Cancelled(dispatchedAnyPointer = dispatchedAnyPointer)
        } catch (e: Throwable) {
            releaseAllActivePointersLocked(cancel = true)
            return DirectInjectResult.Failed(
                reason = e.message ?: "Direct touch injection threw exception.",
                dispatchedAnyPointer = dispatchedAnyPointer
            )
        } finally {
            synchronized(pointerLock) {
                if (activeGestureId == gestureId) {
                    activeGestureId = ""
                }
            }
        }
    }

    /**
     * Cancels ONLY the gesture matching [gestureIdOrPrefix] (exact match or session prefix)
     * without interrupting unrelated independent macro playbacks. If the matching gesture is
     * currently active, its pointers are released immediately via ACTION_CANCEL; if it is
     * queued waiting for [batchLock], it is skipped cleanly upon entry.
     */
    fun cancelGesture(gestureIdOrPrefix: String) {
        val target = gestureIdOrPrefix.trim()
        if (target.isEmpty()) {
            cancelAndReleaseAllPointers()
            return
        }
        synchronized(pointerLock) {
            if (!cancelledPrefixes.contains(target)) {
                if (cancelledPrefixes.size >= MAX_CANCELLED_PREFIX_HISTORY) {
                    cancelledPrefixes.removeFirst()
                }
                cancelledPrefixes.addLast(target)
            }
            if (activeGestureId.isNotEmpty() && matchesTarget(activeGestureId, target)) {
                cancelRequested.set(true)
                releaseAllActivePointersLocked(cancel = true)
            }
        }
    }

    /**
     * Immediately interrupts any running gesture timeline and releases all currently pressed
     * injected pointers via ACTION_CANCEL so touches never remain stuck.
     */
    fun cancelAndReleaseAllPointers() {
        globalCancelGen.incrementAndGet()
        cancelRequested.set(true)
        synchronized(pointerLock) {
            cancelledPrefixes.clear()
            releaseAllActivePointersLocked(cancel = true)
        }
    }

    private fun isBatchCancelled(gestureId: String, enqueueGen: Long): Boolean {
        if (cancelRequested.get() || globalCancelGen.get() != enqueueGen) return true
        return gestureId.isNotBlank() && isGestureCancelledLocked(gestureId)
    }

    private fun isBatchCancelledLocked(gestureId: String, enqueueGen: Long): Boolean {
        if (cancelRequested.get() || globalCancelGen.get() != enqueueGen) return true
        return gestureId.isNotBlank() && cancelledPrefixes.any { prefix -> matchesTarget(gestureId, prefix) }
    }

    private fun isGestureCancelledLocked(gestureId: String): Boolean = synchronized(pointerLock) {
        cancelledPrefixes.any { prefix -> matchesTarget(gestureId, prefix) }
    }

    private fun matchesTarget(gestureId: String, target: String): Boolean {
        return gestureId == target || gestureId.startsWith(target)
    }

    private fun sleepInterruptibly(totalWaitMs: Long, gestureId: String, enqueueGen: Long): Boolean {
        var remaining = totalWaitMs
        while (remaining > 0L) {
            if (isBatchCancelled(gestureId, enqueueGen)) return false
            val slice = minOf(remaining, 10L)
            sleepMs(slice)
            remaining -= slice
        }
        return !isBatchCancelled(gestureId, enqueueGen)
    }

    private enum class EmitOutcome {
        OK,
        CANCELLED,
        REJECTED
    }

    private fun emitMoveUpdatesAtomic(
        sortedStrokes: List<DirectInjectStroke>,
        startedIndices: Set<Int>,
        finishedIndices: Set<Int>,
        offsetMs: Long,
        eventTimeMs: Long,
        gestureId: String,
        enqueueGen: Long
    ): EmitOutcome {
        synchronized(pointerLock) {
            if (isBatchCancelledLocked(gestureId, enqueueGen)) {
                releaseAllActivePointersLocked(cancel = true)
                return EmitOutcome.CANCELLED
            }
            var anyMoved = false
            for ((idx, stroke) in sortedStrokes.withIndex()) {
                if (idx in startedIndices && idx !in finishedIndices) {
                    val relT = (offsetMs - stroke.relativeStartTimeMs).coerceIn(0L, stroke.durationMs)
                    val (x, y) = interpolatePoint(stroke.points, relT, stroke.durationMs)
                    val prev = activePointers[stroke.fingerId]
                    if (prev != null && (prev.x != x || prev.y != y)) {
                        activePointers[stroke.fingerId] = DirectPointerPoint(stroke.fingerId, x, y)
                        anyMoved = true
                    }
                }
            }
            if (!anyMoved || activePointers.isEmpty()) {
                return EmitOutcome.OK
            }
            val snapshot = activePointers.values.toList()
            val ok = sink.injectFrame(currentDownTimeMs, eventTimeMs, MotionEvent.ACTION_MOVE, 0, snapshot)
            return if (ok) EmitOutcome.OK else EmitOutcome.REJECTED
        }
    }

    private fun emitPointerDownAtomic(
        pointerId: Int,
        x: Float,
        y: Float,
        eventTimeMs: Long,
        gestureId: String,
        enqueueGen: Long
    ): Pair<EmitOutcome, Boolean> {
        if (pointerId !in 0 until DirectIpcProtocol.MAX_SIMULTANEOUS_POINTERS || !x.isFinite() || !y.isFinite()) {
            return EmitOutcome.REJECTED to false
        }
        synchronized(pointerLock) {
            if (isBatchCancelledLocked(gestureId, enqueueGen)) {
                releaseAllActivePointersLocked(cancel = true)
                return EmitOutcome.CANCELLED to false
            }
            if (activePointers.containsKey(pointerId)) return EmitOutcome.REJECTED to true
            if (activePointers.size >= DirectIpcProtocol.MAX_SIMULTANEOUS_POINTERS) return EmitOutcome.REJECTED to false
            val isFirst = activePointers.isEmpty()
            val prevDownTime = currentDownTimeMs
            if (isFirst) {
                currentDownTimeMs = eventTimeMs
            }
            activePointers[pointerId] = DirectPointerPoint(pointerId, x, y)
            val snapshot = activePointers.values.toList()
            val actionIdx = snapshot.indexOfFirst { it.pointerId == pointerId }.coerceAtLeast(0)
            val action = if (isFirst) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_POINTER_DOWN
            val downTime = currentDownTimeMs
            val ok = sink.injectFrame(downTime, eventTimeMs, action, actionIdx, snapshot)
            if (!ok) {
                activePointers.remove(pointerId)
                if (activePointers.isEmpty()) {
                    currentDownTimeMs = if (isFirst) 0L else prevDownTime
                }
                return EmitOutcome.REJECTED to false
            }
            return EmitOutcome.OK to false
        }
    }

    private fun emitPointerUpAtomic(
        pointerId: Int,
        x: Float,
        y: Float,
        eventTimeMs: Long,
        gestureId: String,
        enqueueGen: Long
    ): EmitOutcome {
        if (!x.isFinite() || !y.isFinite()) return EmitOutcome.REJECTED
        synchronized(pointerLock) {
            if (isBatchCancelledLocked(gestureId, enqueueGen)) {
                releaseAllActivePointersLocked(cancel = true)
                return EmitOutcome.CANCELLED
            }
            if (!activePointers.containsKey(pointerId)) return EmitOutcome.REJECTED
            activePointers[pointerId] = DirectPointerPoint(pointerId, x, y)
            val snapshot = activePointers.values.toList()
            val actionIdx = snapshot.indexOfFirst { it.pointerId == pointerId }.coerceAtLeast(0)
            val action = if (snapshot.size <= 1) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP
            val downTime = currentDownTimeMs
            activePointers.remove(pointerId)
            if (activePointers.isEmpty()) {
                currentDownTimeMs = 0L
            }
            val ok = sink.injectFrame(downTime, eventTimeMs, action, actionIdx, snapshot)
            return if (ok) EmitOutcome.OK else EmitOutcome.REJECTED
        }
    }

    private fun releaseAllActivePointersLocked(cancel: Boolean) {
        synchronized(pointerLock) {
            if (activePointers.isEmpty()) return
            val now = clockMs()
            val snapshot = activePointers.values.toList()
            val downTime = if (currentDownTimeMs > 0L) currentDownTimeMs else now
            if (cancel) {
                sink.injectFrame(downTime, now, MotionEvent.ACTION_CANCEL, 0, snapshot)
                activePointers.clear()
            } else {
                while (activePointers.isNotEmpty()) {
                    val snap = activePointers.values.toList()
                    val last = snap.last()
                    val action = if (snap.size == 1) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP
                    sink.injectFrame(downTime, now, action, snap.lastIndex, snap)
                    activePointers.remove(last.pointerId)
                }
            }
            currentDownTimeMs = 0L
        }
    }

    companion object {
        const val DEFAULT_FRAME_STEP_MS = 8L // ~120 Hz smooth swipe interpolation
        private const val MAX_CANCELLED_PREFIX_HISTORY = 64

        internal fun interpolatePoint(
            points: List<DirectInjectPoint>,
            relativeTimeMs: Long,
            durationMs: Long
        ): Pair<Float, Float> {
            if (points.size <= 1) {
                val p = points.first()
                return p.x to p.y
            }
            if (relativeTimeMs <= 0L) {
                val p = points.first()
                return p.x to p.y
            }
            if (relativeTimeMs >= durationMs) {
                val p = points.last()
                return p.x to p.y
            }
            val lastRel = points.last().relativeTimeMs
            val useRecordedTimes = lastRel > 0L
            for (i in 1 until points.size) {
                val p0 = points[i - 1]
                val p1 = points[i]
                val t0 = if (useRecordedTimes) {
                    (p0.relativeTimeMs * durationMs) / lastRel
                } else {
                    ((i - 1).toLong() * durationMs) / (points.size - 1).toLong()
                }
                val t1 = if (useRecordedTimes) {
                    (p1.relativeTimeMs * durationMs) / lastRel
                } else {
                    (i.toLong() * durationMs) / (points.size - 1).toLong()
                }
                if (relativeTimeMs <= t1 || i == points.lastIndex) {
                    val span = (t1 - t0).coerceAtLeast(1L)
                    val frac = ((relativeTimeMs - t0).toFloat() / span.toFloat()).coerceIn(0f, 1f)
                    val x = p0.x + (p1.x - p0.x) * frac
                    val y = p0.y + (p1.y - p0.y) * frac
                    return x to y
                }
            }
            val last = points.last()
            return last.x to last.y
        }
    }
}
