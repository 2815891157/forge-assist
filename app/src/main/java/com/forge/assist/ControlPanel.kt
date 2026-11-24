package com.forge.assist

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View.OnTouchListener
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/** 悬浮控制：开始/暂停、框位编辑、时间条标定、关闭；整条可拖动。 */
class ControlPanel(
    context: Context,
    private val onToggle: () -> Unit,
    private val onClose: () -> Unit,
    private val onBoxToggle: () -> Unit,
    private val onCalibrate: () -> Unit,
) : LinearLayout(context) {

    private val ball: TextView
    private val close: TextView
    private val boxBtn: TextView
    private val calBtn: TextView
    private val status: TextView

    private val density = resources.displayMetrics.density
    private val slop = 8f * density
    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var dragging = false

    private val dragListener = OnTouchListener { _, ev ->
        val lp = layoutParams as? WindowManager.LayoutParams ?: return@OnTouchListener false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                startX = lp.x; startY = lp.y
                downRawX = ev.rawX; downRawY = ev.rawY
                dragging = false
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                if (dragging) {
                    lp.x = startX + dx.toInt()
                    lp.y = startY + dy.toInt()
                    try {
                        (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                            .updateViewLayout(this@ControlPanel, lp)
                    } catch (_: Throwable) {
                    }
                }
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
            else -> false
        }
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), dp(4), dp(4), dp(4))
        background = GradientDrawable().apply {
            cornerRadius = dp(22).toFloat()
            setColor(Color.argb(210, 30, 32, 36))
        }

        ball = circleButton("▶", 44) { onToggle() }
        calBtn = circleButton("标", 34) { onCalibrate() }.apply { textSize = 12f }
        boxBtn = circleButton("框开", 40) { onBoxToggle() }.apply { textSize = 11f }
        close = circleButton("✕", 34) { onClose() }
        status = TextView(context).apply {
            text = "未开始"
            setTextColor(Color.WHITE)
            textSize = 11f
            maxLines = 1
            setPadding(dp(6), 0, dp(6), 0)
        }

        addView(ball)
        addView(status)
        addView(calBtn)
        addView(boxBtn)
        addView(close)
        status.setOnTouchListener(dragListener)
        ball.setOnLongClickListener { onClose(); true }
    }

    fun setRunning(running: Boolean) {
        ball.text = if (running) "⏸" else "▶"
    }

    fun setStatus(text: String, error: Boolean = false) {
        status.text = text
        status.setTextColor(if (error) Color.parseColor("#FF8A80") else Color.WHITE)
    }

    fun setBoxEnabled(editing: Boolean) {
        boxBtn.text = if (editing) "框关" else "框开"
        boxBtn.setTextColor(if (editing) Color.parseColor("#80CBC4") else Color.WHITE)
    }

    private fun circleButton(label: String, sizeDp: Int, action: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(255, 66, 72, 82))
            }
            val s = dp(sizeDp)
            layoutParams = LayoutParams(s, s).apply { marginEnd = dp(4) }
            setOnClickListener { action() }
        }

    private fun dp(v: Int): Int = (v * density + 0.5f).toInt()
}
