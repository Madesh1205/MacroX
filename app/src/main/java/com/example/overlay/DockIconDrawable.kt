package com.example.overlay

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

enum class DockIconType {
    PLAY,
    STOP,
    RECORD,
    PAUSE,
    CHECK,
    CLOSE,
    CHEVRON_LEFT,
    CHEVRON_RIGHT,
    CHEVRON_DOWN,
    CHEVRON_UP,
    BOLT,
    LOOP,
    BUTTONS,
    DRAG_GRIP
}

/**
 * Crisp, anti-aliased Canvas-drawn icons for the WindowManager Unified Floating Dock.
 * Keeps the overlay lightweight without relying on XML vector inflation or Unicode glyphs.
 */
class DockIconDrawable(
    private val iconType: DockIconType,
    private var tintColor: Int,
    private val sizePx: Int
) : Drawable() {

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = tintColor
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = tintColor
    }

    fun setTintColor(color: Int) {
        if (tintColor != color) {
            tintColor = color
            fillPaint.color = color
            strokePaint.color = color
            invalidateSelf()
        }
    }

    override fun getIntrinsicWidth(): Int = sizePx
    override fun getIntrinsicHeight(): Int = sizePx

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat().coerceAtLeast(1f)
        val h = b.height().toFloat().coerceAtLeast(1f)
        val cx = b.left + w / 2f
        val cy = b.top + h / 2f
        val s = minOf(w, h)
        strokePaint.strokeWidth = (s * 0.11f).coerceAtLeast(2f)

        when (iconType) {
            DockIconType.PLAY -> {
                val path = Path().apply {
                    moveTo(cx - s * 0.18f, cy - s * 0.27f)
                    lineTo(cx + s * 0.28f, cy)
                    lineTo(cx - s * 0.18f, cy + s * 0.27f)
                    close()
                }
                canvas.drawPath(path, fillPaint)
            }

            DockIconType.STOP -> {
                val half = s * 0.23f
                val rect = RectF(cx - half, cy - half, cx + half, cy + half)
                canvas.drawRoundRect(rect, s * 0.06f, s * 0.06f, fillPaint)
            }

            DockIconType.RECORD -> {
                canvas.drawCircle(cx, cy, s * 0.25f, fillPaint)
            }

            DockIconType.PAUSE -> {
                val barW = s * 0.13f
                val barH = s * 0.46f
                val gap = s * 0.09f
                val r = s * 0.04f
                canvas.drawRoundRect(
                    RectF(cx - gap - barW, cy - barH / 2f, cx - gap, cy + barH / 2f),
                    r, r, fillPaint
                )
                canvas.drawRoundRect(
                    RectF(cx + gap, cy - barH / 2f, cx + gap + barW, cy + barH / 2f),
                    r, r, fillPaint
                )
            }

            DockIconType.CHECK -> {
                val path = Path().apply {
                    moveTo(cx - s * 0.26f, cy + s * 0.02f)
                    lineTo(cx - s * 0.06f, cy + s * 0.22f)
                    lineTo(cx + s * 0.28f, cy - s * 0.20f)
                }
                canvas.drawPath(path, strokePaint)
            }

            DockIconType.CLOSE -> {
                val d = s * 0.21f
                canvas.drawLine(cx - d, cy - d, cx + d, cy + d, strokePaint)
                canvas.drawLine(cx + d, cy - d, cx - d, cy + d, strokePaint)
            }

            DockIconType.CHEVRON_LEFT -> {
                val path = Path().apply {
                    moveTo(cx + s * 0.12f, cy - s * 0.24f)
                    lineTo(cx - s * 0.14f, cy)
                    lineTo(cx + s * 0.12f, cy + s * 0.24f)
                }
                canvas.drawPath(path, strokePaint)
            }

            DockIconType.CHEVRON_RIGHT -> {
                val path = Path().apply {
                    moveTo(cx - s * 0.12f, cy - s * 0.24f)
                    lineTo(cx + s * 0.14f, cy)
                    lineTo(cx - s * 0.12f, cy + s * 0.24f)
                }
                canvas.drawPath(path, strokePaint)
            }

            DockIconType.CHEVRON_DOWN -> {
                val path = Path().apply {
                    moveTo(cx - s * 0.22f, cy - s * 0.09f)
                    lineTo(cx, cy + s * 0.13f)
                    lineTo(cx + s * 0.22f, cy - s * 0.09f)
                }
                canvas.drawPath(path, strokePaint)
            }

            DockIconType.CHEVRON_UP -> {
                val path = Path().apply {
                    moveTo(cx - s * 0.22f, cy + s * 0.09f)
                    lineTo(cx, cy - s * 0.13f)
                    lineTo(cx + s * 0.22f, cy + s * 0.09f)
                }
                canvas.drawPath(path, strokePaint)
            }

            DockIconType.BOLT -> {
                val path = Path().apply {
                    moveTo(cx + s * 0.05f, cy - s * 0.30f)
                    lineTo(cx - s * 0.20f, cy + s * 0.03f)
                    lineTo(cx + s * 0.01f, cy + s * 0.03f)
                    lineTo(cx - s * 0.06f, cy + s * 0.30f)
                    lineTo(cx + s * 0.21f, cy - s * 0.04f)
                    lineTo(cx - s * 0.01f, cy - s * 0.04f)
                    close()
                }
                canvas.drawPath(path, fillPaint)
            }

            DockIconType.LOOP -> {
                val r = s * 0.22f
                val oval = RectF(cx - r, cy - r, cx + r, cy + r)
                canvas.drawArc(oval, -50f, 240f, false, strokePaint)
                val arrow = Path().apply {
                    moveTo(cx + s * 0.08f, cy - s * 0.27f)
                    lineTo(cx + s * 0.25f, cy - s * 0.18f)
                    lineTo(cx + s * 0.11f, cy - s * 0.07f)
                }
                canvas.drawPath(arrow, strokePaint)
            }

            DockIconType.BUTTONS -> {
                val r = s * 0.13f
                val off = s * 0.16f
                canvas.drawCircle(cx - off, cy - off, r, strokePaint)
                canvas.drawCircle(cx + off, cy - off, r, fillPaint)
                canvas.drawCircle(cx - off, cy + off, r, fillPaint)
                canvas.drawCircle(cx + off, cy + off, r, strokePaint)
            }

            DockIconType.DRAG_GRIP -> {
                val dotR = (s * 0.065f).coerceAtLeast(1.8f)
                val dx = s * 0.12f
                val dy = s * 0.17f
                for (row in -1..1) {
                    canvas.drawCircle(cx - dx, cy + row * dy, dotR, fillPaint)
                    canvas.drawCircle(cx + dx, cy + row * dy, dotR, fillPaint)
                }
            }
        }
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        strokePaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
