package com.forge.assist

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.min

/**
 * 悬浮球：状态直接用文字写在球里——「未运行」/「运行中」/「异常」。
 *
 * 为什么不靠颜色分辨状态（用户明确要求）：
 * 悬浮球是叠在游戏画面之上的，理论上会被 MediaProjection 一起抓进去。
 * 识别引擎判断目标靠的是颜色谓词，色相不同就可能被当成目标本身。
 * 这里做两层保险：
 *   1) CaptureService 给窗口加了 FLAG_SECURE，正常情况根本不会进抓帧；
 *   2) 即便如此，球上所有颜色一律取**中性灰（r=g=b）且灰阶 ≤190**。
 *      引擎的谓词要么是 r>=200（暖色/亮色/白带），要么要求 b>r+5（偏蓝），
 *      中性灰且 ≤190 同时不满足这两类条件，画进去也不会被认成目标。
 * 同理取消了播放三角/暂停竖线——纯图形远不如一行汉字直白。
 */
class BallView(
    context: Context,
    private val onToggle: () -> Unit,
    private val onMove: (dx: Float, dy: Float) -> Unit,
    private val onDragEnd: () -> Unit,
    private val onLongPress: () -> Unit
) : View(context) {

    companion object {
        const val STATE_STOPPED = 0
        const val STATE_RUNNING = 1
        const val STATE_ERROR = 2

        const val LABEL_STOPPED = "未运行"
        const val LABEL_RUNNING = "运行中"
        const val LABEL_ERROR = "异常"

        private const val FLASH_MS = 150L

        private const val FILL_COLOR = 0xFF2A2A2A.toInt()   // 42,42,42
        private const val RING_COLOR = 0xFF787878.toInt()   // 120,120,120
        private const val TEXT_COLOR = 0xFFB4B4B4.toInt()   // 180,180,180
        private const val FLASH_COLOR = 0xFF969696.toInt()  // 150,150,150
    }

    /** 状态的唯一真相源：由 CaptureService 注入，onDraw 每帧直接读服务真实状态 */
    var stateProvider: (() -> Int)? = null

    /** 贴边收起：只影响描边粗细，不引入任何颜色语义 */
    var docked: Boolean = false

    private val density = resources.displayMetrics.density
    private val touchSlop = 12f * density                      // dp，不是 px
    private val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = FILL_COLOR
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = RING_COLOR
        strokeWidth = 2.5f * density
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = TEXT_COLOR
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val flashRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = FLASH_COLOR
        strokeWidth = 4f * density
    }

    private var activePointer = -1
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var dragged = false
    private var pressed = false
    private var longPressFired = false
    private var flashUntil = 0L

    private val longPressRunnable = Runnable {
        if (pressed && !dragged && !longPressFired) {
            longPressFired = true
            haptic()
            onLongPress()
        }
    }

    init {
        isClickable = true
        isLongClickable = true
    }

    /** 自动点击命中时给一次外圈闪光反馈 */
    fun flashHit() {
        flashUntil = SystemClock.elapsedRealtime() + FLASH_MS
        invalidate()
        postInvalidateDelayed(FLASH_MS + 30L)
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f - 3f * density
        if (r <= 0f) return

        val st = stateProvider?.invoke() ?: STATE_STOPPED

        canvas.drawCircle(cx, cy, r, fill)
        ring.strokeWidth = if (pressed || docked) 4f * density else 2.5f * density
        canvas.drawCircle(cx, cy, r, ring)

        val label = when (st) {
            STATE_RUNNING -> LABEL_RUNNING
            STATE_ERROR -> LABEL_ERROR
            else -> LABEL_STOPPED
        }
        // 字号自适应：横排三字也要塞进圆的内接区域
        val maxW = r * 1.5f
        text.textSize = r * 0.62f
        val w = text.measureText(label)
        if (w > maxW) text.textSize *= maxW / w
        val fm = text.fontMetrics
        canvas.drawText(label, cx, cy - (fm.ascent + fm.descent) / 2f, text)

        if (flashUntil > SystemClock.elapsedRealtime()) {
            canvas.drawCircle(cx, cy, r + 3f * density, flashRing)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointer = event.getPointerId(0)
                downX = event.rawX
                downY = event.rawY
                lastX = event.rawX
                lastY = event.rawY
                dragged = false
                longPressFired = false
                pressed = true
                invalidate()
                removeCallbacks(longPressRunnable)
                postDelayed(longPressRunnable, longPressMs)
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> return true   // 副指针不参与，避免球跳位

            MotionEvent.ACTION_MOVE -> {
                val idx = event.findPointerIndex(activePointer)
                if (idx < 0) return true
                val rx = event.getRawX(idx)
                val ry = event.getRawY(idx)
                if (!dragged && (abs(rx - downX) > touchSlop || abs(ry - downY) > touchSlop)) {
                    dragged = true
                    removeCallbacks(longPressRunnable)
                }
                if (dragged) onMove(rx - lastX, ry - lastY)
                lastX = rx
                lastY = ry
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.getActionIndex()) != activePointer) return true
                val idx = event.findPointerIndex(activePointer)
                if (idx >= 0) {
                    lastX = event.getRawX(idx)
                    lastY = event.getRawY(idx)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                pressed = false
                activePointer = -1
                invalidate()
                when {
                    longPressFired -> Unit
                    dragged -> onDragEnd()
                    else -> {
                        performClick()
                        haptic()
                        onToggle()
                    }
                }
                dragged = false
                longPressFired = false
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                pressed = false
                dragged = false
                longPressFired = false
                activePointer = -1
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun haptic() {
        try {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        } catch (_: Throwable) {
        }
    }
}
