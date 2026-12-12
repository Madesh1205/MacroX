package com.example.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import com.example.recording.RecordingEngine

/**
 * Translucent full-screen touch capture pad displayed over games during Overlay Capture recording.
 * Renders real-time glowing neon multi-touch trails and finger track labels while forwarding
 * raw MotionEvents to RecordingEngine.
 */
@SuppressLint("ViewConstructor")
class TouchTrailOverlayView(
    context: Context,
    private val recordingEngine: RecordingEngine,
    private val showTrailsProvider: () -> Boolean,
    private val isEchoingProvider: () -> Boolean = { false },
    private val isLiveEchoActiveProvider: () -> Boolean = { false }
) : View(context) {

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 155, 92, 255)
        style = Paint.Style.STROKE
        strokeWidth = 5f
        pathEffect = DashPathEffect(floatArrayOf(22f, 14f), 0f)
    }

    private val scrimPaint = Paint().apply {
        color = Color.argb(34, 9, 9, 13)
        style = Paint.Style.FILL
    }

    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 9f
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F5F2FA")
        textSize = 30f
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 245, 242, 250)
        textSize = 32f
        textAlign = Paint.Align.CENTER
    }

    private val fingerColors = intArrayOf(
        Color.parseColor("#9B5CFF"),
        Color.parseColor("#55D995"),
        Color.parseColor("#64B5F6"),
        Color.parseColor("#E8A849"),
        Color.parseColor("#FF5C78")
    )

    private val reusablePath = Path()
    private val locationOnScreen = IntArray(2)

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        // Defense-in-depth echo-loop prevention while Live Touch Echo is dispatching into the game
        if (isEchoingProvider() || recordingEngine.isEchoSuspended) {
            return false
        }
        recordingEngine.onMotionEvent(event)
        invalidate()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
        canvas.drawRect(4f, 4f, width - 4f, height - 4f, borderPaint)

        val state = recordingEngine.state.value
        if (!showTrailsProvider()) return

        // RecordingEngine stores raw screen coordinates; translate by this view's screen origin
        // so trails always align directly under the user's fingers even with cutouts/insets.
        getLocationOnScreen(locationOnScreen)
        canvas.save()
        canvas.translate(-locationOnScreen[0].toFloat(), -locationOnScreen[1].toFloat())

        // Draw subtle ghost markers of recently captured strokes (last 6)
        val recent = state.recordedStrokes.takeLast(6)
        for (stroke in recent) {
            val baseColor = fingerColors[stroke.fingerId % fingerColors.size]
            trailPaint.color = Color.argb(95, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
            dotPaint.color = Color.argb(120, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))

            val pts = stroke.points
            if (pts.size >= 2) {
                reusablePath.reset()
                reusablePath.moveTo(pts.first().x, pts.first().y)
                for (i in 1 until pts.size) {
                    reusablePath.lineTo(pts[i].x, pts[i].y)
                }
                canvas.drawPath(reusablePath, trailPaint)
            }
            pts.firstOrNull()?.let { start ->
                canvas.drawCircle(start.x, start.y, 14f, dotPaint)
            }
        }

        // Draw currently active multi-touch finger trails brightly
        for ((fingerIdx, pts) in state.activeFingerTrails) {
            val baseColor = fingerColors[fingerIdx % fingerColors.size]
            trailPaint.color = baseColor
            dotPaint.color = baseColor
            ringPaint.color = Color.argb(200, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))

            if (pts.size >= 2) {
                reusablePath.reset()
                reusablePath.moveTo(pts.first().x, pts.first().y)
                for (i in 1 until pts.size) {
                    reusablePath.lineTo(pts[i].x, pts[i].y)
                }
                canvas.drawPath(reusablePath, trailPaint)
            }

            pts.lastOrNull()?.let { head ->
                canvas.drawCircle(head.x, head.y, 38f, ringPaint)
                canvas.drawCircle(head.x, head.y, 18f, dotPaint)
                canvas.drawText("F${fingerIdx + 1}", head.x, head.y - 48f, labelPaint)
            }
        }

        canvas.restore()

        if (state.recordedStrokes.isEmpty() && state.activeFingerTrails.isEmpty()) {
            val hint = if (isLiveEchoActiveProvider()) {
                "LIVE ECHO ON — Taps forward to game (~50ms echo)"
            } else {
                "CAPTURE PAD — Tap, Hold, or Swipe (Tap GAME to interact)"
            }
            canvas.drawText(
                hint,
                width / 2f,
                height - 120f,
                hintPaint
            )
        }
    }
}
