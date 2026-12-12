package com.example.direct.helper

import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import com.example.direct.DirectPointerPoint
import com.example.direct.protocol.DirectInjectPoint
import com.example.direct.protocol.DirectInjectStroke
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil

/**
 * Low-level sink abstraction for injecting synthesized touch frames so [DirectTouchInjector]
 * runs against Android's privileged InputManagerGlobal / InputManager in UID 2000 and
 * against deterministic fakes in pure-JVM unit tests.
 */
interface DirectMotionEventSink {
    val isAvailable: Boolean
    val backendDescription: String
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
 * Requires `android.permission.INJECT_EVENTS` (granted to ADB shell UID 2000 / root UID 0).
 */
class AndroidInputManagerSink : DirectMotionEventSink {
    private val managerInstance: Any?
    private val injectMethod: Method?
    override val backendDescription: String

    init {
        var instance: Any? = null
        var method: Method? = null
        var desc = "Unavailable"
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
                }
            } catch (_: Throwable) {
                // Try next candidate
            }
        }
        managerInstance = instance
        injectMethod = method
        backendDescription = desc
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
    data object Cancelled : DirectInjectResult()
    data class Failed(val reason: String) : DirectInjectResult()
}

/**
 * Synthesizes accurate multi-pointer touch timelines from [DirectInjectStroke] batches and
 * guarantees clean release of every active injected pointer on cancellation, error, or shutdown.
 */
class DirectTouchInjector(
    private val sink: DirectMotionEventSink,
    private val clockMs: () -> Long = { SystemClock.uptimeMillis() },
    private val sleepMs: (Long) -> Unit = { ms -> if (ms > 0L) Thread.sleep(ms) },
    private val frameStepMs: Long = DEFAULT_FRAME_STEP_MS
) {
    private val lock = Any()
    private val cancelRequested = AtomicBoolean(false)
    private val activePointers = LinkedHashMap<Int, DirectPointerPoint>()
    private var currentDownTimeMs: Long = 0L

    val isAvailable: Boolean
        get() = sink.isAvailable

    val activePointerCount: Int
        get() = synchronized(lock) { activePointers.size }

    fun injectBatch(strokes: List<DirectInjectStroke>): DirectInjectResult {
        if (!sink.isAvailable) {
            return DirectInjectResult.Failed("Direct InputManager backend unavailable.")
        }
        if (strokes.isEmpty()) {
            return DirectInjectResult.Completed
        }

        cancelRequested.set(false)
        val sortedStrokes = strokes.sortedBy { it.relativeStartTimeMs }
        val totalSpanMs = sortedStrokes.maxOf { it.relativeStartTimeMs + it.durationMs.coerceAtLeast(1L) }

        // Build deterministic event timeline timestamps (start/end of every stroke + move ticks)
        val timelineOffsets = sortedSetOf<Long>()
        for (s in sortedStrokes) {
            val start = s.relativeStartTimeMs.coerceAtLeast(0L)
            val end = start + s.durationMs.coerceAtLeast(1L)
            timelineOffsets.add(start)
            timelineOffsets.add(end)
            if (s.points.size > 1 && s.durationMs > frameStepMs) {
                val steps = ceil(s.durationMs.toDouble() / frameStepMs.toDouble()).toInt().coerceAtMost(240)
                for (step in 1 until steps) {
                    val t = start + ((s.durationMs * step) / steps)
                    if (t in (start + 1) until end) {
                        timelineOffsets.add(t)
                    }
                }
            }
        }

        val batchStartClock = clockMs()
        val startedIndices = HashSet<Int>()
        val finishedIndices = HashSet<Int>()

        try {
            for (offsetMs in timelineOffsets) {
                if (cancelRequested.get()) {
                    releaseAllActivePointersLocked(cancel = true)
                    return DirectInjectResult.Cancelled
                }

                val targetClock = batchStartClock + offsetMs
                val waitMs = targetClock - clockMs()
                if (waitMs > 0L) {
                    if (!sleepInterruptibly(waitMs)) {
                        releaseAllActivePointersLocked(cancel = true)
                        return DirectInjectResult.Cancelled
                    }
                }

                val now = maxOf(clockMs(), batchStartClock + offsetMs)

                // 1. Handle pointer DOWN events due at this offset
                for ((idx, stroke) in sortedStrokes.withIndex()) {
                    if (idx !in startedIndices && offsetMs >= stroke.relativeStartTimeMs) {
                        startedIndices.add(idx)
                        val pt = interpolatePoint(stroke.points, 0L, stroke.durationMs)
                        val ok = emitPointerDown(stroke.fingerId, pt.first, pt.second, now)
                        if (!ok) {
                            releaseAllActivePointersLocked(cancel = true)
                            return DirectInjectResult.Failed("InputManager rejected ACTION_DOWN (check INJECT_EVENTS permission or OEM security toggle).")
                        }
                    }
                }

                // 2. Handle pointer MOVE updates for all currently active strokes
                var anyMoved = false
                synchronized(lock) {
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
                }
                if (anyMoved) {
                    val ok = emitMove(now)
                    if (!ok) {
                        releaseAllActivePointersLocked(cancel = true)
                        return DirectInjectResult.Failed("InputManager rejected ACTION_MOVE.")
                    }
                }

                // 3. Handle pointer UP events due at this offset
                for ((idx, stroke) in sortedStrokes.withIndex()) {
                    val endOffset = stroke.relativeStartTimeMs + stroke.durationMs.coerceAtLeast(1L)
                    if (idx in startedIndices && idx !in finishedIndices && offsetMs >= endOffset) {
                        finishedIndices.add(idx)
                        val lastPt = stroke.points.last()
                        val ok = emitPointerUp(stroke.fingerId, lastPt.x, lastPt.y, now)
                        if (!ok) {
                            releaseAllActivePointersLocked(cancel = true)
                            return DirectInjectResult.Failed("InputManager rejected ACTION_UP.")
                        }
                    }
                }
            }

            // Guarantee zero leaked pointers at batch end
            if (activePointerCount > 0) {
                releaseAllActivePointersLocked(cancel = false)
            }
            return if (cancelRequested.get()) DirectInjectResult.Cancelled else DirectInjectResult.Completed
        } catch (e: InterruptedException) {
            releaseAllActivePointersLocked(cancel = true)
            return DirectInjectResult.Cancelled
        } catch (e: Throwable) {
            releaseAllActivePointersLocked(cancel = true)
            return DirectInjectResult.Failed(e.message ?: "Direct touch injection threw exception.")
        }
    }

    /**
     * Immediately interrupts any running gesture timeline and releases all currently pressed
     * injected pointers via ACTION_CANCEL so touches never remain stuck.
     */
    fun cancelAndReleaseAllPointers() {
        cancelRequested.set(true)
        releaseAllActivePointersLocked(cancel = true)
    }

    private fun sleepInterruptibly(totalWaitMs: Long): Boolean {
        var remaining = totalWaitMs
        while (remaining > 0L) {
            if (cancelRequested.get()) return false
            val slice = minOf(remaining, 10L)
            sleepMs(slice)
            remaining -= slice
        }
        return !cancelRequested.get()
    }

    private fun emitPointerDown(pointerId: Int, x: Float, y: Float, eventTimeMs: Long): Boolean {
        val snapshot: List<DirectPointerPoint>
        val action: Int
        val actionIdx: Int
        val downTime: Long
        synchronized(lock) {
            val isFirst = activePointers.isEmpty()
            if (isFirst) {
                currentDownTimeMs = eventTimeMs
            }
            activePointers[pointerId] = DirectPointerPoint(pointerId, x, y)
            snapshot = activePointers.values.toList()
            actionIdx = snapshot.indexOfFirst { it.pointerId == pointerId }.coerceAtLeast(0)
            action = if (isFirst) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_POINTER_DOWN
            downTime = currentDownTimeMs
        }
        return sink.injectFrame(downTime, eventTimeMs, action, actionIdx, snapshot)
    }

    private fun emitMove(eventTimeMs: Long): Boolean {
        val snapshot: List<DirectPointerPoint>
        val downTime: Long
        synchronized(lock) {
            if (activePointers.isEmpty()) return true
            snapshot = activePointers.values.toList()
            downTime = currentDownTimeMs
        }
        return sink.injectFrame(downTime, eventTimeMs, MotionEvent.ACTION_MOVE, 0, snapshot)
    }

    private fun emitPointerUp(pointerId: Int, x: Float, y: Float, eventTimeMs: Long): Boolean {
        val snapshot: List<DirectPointerPoint>
        val action: Int
        val actionIdx: Int
        val downTime: Long
        synchronized(lock) {
            if (!activePointers.containsKey(pointerId)) return true
            activePointers[pointerId] = DirectPointerPoint(pointerId, x, y)
            snapshot = activePointers.values.toList()
            actionIdx = snapshot.indexOfFirst { it.pointerId == pointerId }.coerceAtLeast(0)
            action = if (snapshot.size <= 1) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP
            downTime = currentDownTimeMs
            activePointers.remove(pointerId)
        }
        return sink.injectFrame(downTime, eventTimeMs, action, actionIdx, snapshot)
    }

    private fun releaseAllActivePointersLocked(cancel: Boolean) {
        val now = clockMs()
        synchronized(lock) {
            if (activePointers.isEmpty()) return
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
        }
    }

    companion object {
        const val DEFAULT_FRAME_STEP_MS = 8L // ~120 Hz smooth swipe interpolation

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
            // Linear interpolation between surrounding recorded points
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
