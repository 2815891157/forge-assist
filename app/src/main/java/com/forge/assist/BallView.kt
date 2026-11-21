package com.forge.assist

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.min

class BallView(
    context: Context,
    private val onToggle: () -> Unit,
    private val onMove: (Float, Float) -> Unit
) : View(context) {
    var running = false

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC181C24.toInt()
        style = Paint.Style.FILL
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f - 6
        c.drawCircle(cx, cy, r, fill)
        c.drawCircle(cx, cy, r, ring)
        val s = r * 0.42f
        if (!running) {
            val path = Path().apply {
                moveTo(cx - s * 0.45f, cy - s)
                lineTo(cx + s, cy)
                lineTo(cx - s * 0.45f, cy + s)
                close()
            }
            c.drawPath(path, glyph)
        } else {
            val bw = s * 0.36f
            c.drawRect(cx - s - bw, cy - s, cx - bw, cy + s, glyph)
            c.drawRect(cx + bw, cy - s, cx + s + bw, cy + s, glyph)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX; downY = event.rawY
                lastX = downX; lastY = downY
                moved = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                onMove(event.rawX - lastX, event.rawY - lastY)
                lastX = event.rawX; lastY = event.rawY
                if (abs(event.rawX - downX) > 8 || abs(event.rawY - downY) > 8) moved = true
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (!moved) {
                    onToggle()
                    performClick()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
