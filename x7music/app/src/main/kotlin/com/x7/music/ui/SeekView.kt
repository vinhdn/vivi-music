package com.x7.music.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View

/** The song's progress. The whole height takes touches, so it can be hit while driving. */
@SuppressLint("ViewConstructor")
class SeekView(context: Context, private val u: Units, private val onSeek: (Float) -> Unit) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var fraction = 0f
    private var dragging = false
    var onDrag: ((Float) -> Unit)? = null

    fun setFraction(value: Float) {
        if (dragging) return
        val next = value.coerceIn(0f, 1f)
        // Less than half a pixel: nothing to draw.
        if (kotlin.math.abs(next - fraction) * width < 0.5f && next != 0f) return
        fraction = next
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val pad = u(14).toFloat()
        val middle = height / 2f
        val half = u(if (dragging) 5 else 3).toFloat()
        val x = pad + (width - 2 * pad) * fraction
        paint.color = 0x38FFFFFF
        canvas.drawRoundRect(pad, middle - half, width - pad, middle + half, half, half, paint)
        paint.color = Palette.TEXT
        canvas.drawRoundRect(pad, middle - half, x, middle + half, half, half, paint)
        canvas.drawCircle(x, middle, u(if (dragging) 13 else 9).toFloat(), paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val pad = u(14).toFloat()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                dragging = true
                parent.requestDisallowInterceptTouchEvent(true)
                fraction = ((event.x - pad) / (width - 2 * pad)).coerceIn(0f, 1f)
                onDrag?.invoke(fraction)
            }
            MotionEvent.ACTION_UP -> { dragging = false; onSeek(fraction) }
            MotionEvent.ACTION_CANCEL -> dragging = false
        }
        invalidate()
        return true
    }
}
