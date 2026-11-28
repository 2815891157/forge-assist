package com.forge.assist

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 框位编辑层：两个可拖的东西，全部用屏幕归一化坐标 [0,1]。
 *  1) ROI 框：拖内部移动，拖四角缩放。只有框内像素会喂给 RoiEngine。
 *  2) 十字标：两条互相垂直的实心长条，中心点完全确定；拖到任意一个锤按钮上。
 *     引擎建议出锤时，点击就打在十字中心（屏幕像素 = 归一化 * 屏幕宽高）。
 *
 * 顶部常驻「完成框选」按钮：编辑层是全屏窗口，会盖住悬浮控制栏，
 * 所以这里自带一个出口，点它就退出编辑并保存（避免触控被抢无法关闭）。
 *
 * 颜色全部用「纯色调试线」色：RoiEngine.isOverlay 会把它们扣掉，
 * 即便窗口排除抓帧失败，也不会被当成目标。
 */
class BoxEditorView(
    context: Context,
    private val onRoiChanged: (FloatArray) -> Unit,
    private val onCrossChanged: (FloatArray) -> Unit,
    private val onRequestFinish: () -> Unit,
) : View(context) {

    var roi: FloatArray = floatArrayOf(0.30f, 0.32f, 0.70f, 0.62f)
    var cross: FloatArray = floatArrayOf(0.50f, 0.86f)

    private val density = resources.displayMetrics.density
    private val handleR = 16f * density
    private val touchSlop = 6f * density
    private val crossHalf = 34f * density
    private val crossHit = 44f * density

    private val finishW = 190f * density
    private val finishH = 44f * density
    private val finishTop = 10f * density

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x22000000
    }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.GREEN
        strokeWidth = 3f * density
    }
    private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.YELLOW
    }
    private val handleEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.BLACK
        strokeWidth = 2f * density
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.CYAN
    }
    private val hintBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF000000.toInt()
    }
    private val hintText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
        textSize = 13f * density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val finishBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF2E7D32.toInt()
    }
    private val finishText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
        textSize = 16f * density
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val finishRect = RectF()

    private enum class Mode { NONE, MOVE, RESIZE, CROSS }
    private var mode = Mode.NONE
    private var corner = -1
    private var grabDx = 0f
    private var grabDy = 0f

    private fun clamp01(v: Float) = if (v < 0f) 0f else if (v > 1f) 1f else v

    private fun layoutFinish(w: Float) {
        val left = (w - finishW) / 2f
        finishRect.set(left, finishTop, left + finishW, finishTop + finishH)
    }

    /** roi 一律相对「物理屏绝对像素」归一化，绝不能用 View.width 当分母：
     *  横屏 / OEM 窗口策略下 View.width 与 physW 不相等，分母偏大就会让 roi 整体偏小，
     *  cropRoi 裁出来的窗口左移 —— 右边丢失、左边多余，而框选时看着完全跟手。 */
    private fun baseW(): Float = (CaptureService.physW.takeIf { it > 0 } ?: width).toFloat()
    private fun baseH(): Float = (CaptureService.physH.takeIf { it > 0 } ?: height).toFloat()
    /** 本窗口左上角在物理屏上的位置。
     *  刘海/挖孔横屏下系统会做「右移」特殊处理，getLocationOnScreen() 单值不可靠，
     *  统一走 CaptureService.resolveOrigin()（屏幕系−窗口系 + cutout 安全区兜底）。 */
    private fun screenOff(): IntArray = CaptureService.resolveOrigin(this)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = baseW()
        val h = baseH()
        if (w < 1f || h < 1f) return
        val off = screenOff()
        val ox = off[0].toFloat(); val oy = off[1].toFloat()

        // roi 是物理屏绝对坐标，画到本 View 上要减掉窗口在屏幕上的偏移。
        val x0 = roi[0] * w - ox; val y0 = roi[1] * h - oy
        val x1 = roi[2] * w - ox; val y1 = roi[3] * h - oy

        canvas.drawRect(x0, y0, x1, y1, fill)
        canvas.drawRect(x0, y0, x1, y1, border)

        val pts = floatArrayOf(x0, y0, x1, y0, x0, y1, x1, y1)
        for (i in 0..3) {
            canvas.drawCircle(pts[i * 2], pts[i * 2 + 1], handleR, handleFill)
            canvas.drawCircle(pts[i * 2], pts[i * 2 + 1], handleR, handleEdge)
        }

        val cx = cross[0] * w - ox
        val cy = cross[1] * h - oy
        canvas.drawRect(cx - crossHalf, cy - 4f * density, cx + crossHalf, cy + 4f * density, crossPaint)
        canvas.drawRect(cx - 4f * density, cy - crossHalf, cx + 4f * density, cy + crossHalf, crossPaint)

        // 顶部「完成框选」按钮（编辑层的固定出口）：按钮在 View 局部坐标里居中。
        layoutFinish(width.toFloat())
        val rr = 10f * density
        canvas.drawRoundRect(finishRect, rr, rr, finishBg)
        val ty = finishRect.centerY() - (finishText.descent() + finishText.ascent()) / 2f
        canvas.drawText("✔ 完成框选", finishRect.centerX(), ty, finishText)

        val lines = listOf(
            "拖框：盖住判定条+小球+底部青条；拖四角缩放",
            "拖十字：放到左右任意一个锤按钮中心（点击打在十字中心）",
            "调好后点顶部「完成框选」或再点悬浮窗「标」",
        )
        var y = finishTop + finishH + 22f * density
        for (s in lines) {
            val tw = hintText.measureText(s)
            canvas.drawRect(8f * density, y - 13f * density, 16f * density + tw, y + 4f * density, hintBg)
            canvas.drawText(s, 12f * density, y, hintText)
            y += 20f * density
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val w = baseW()
        val h = baseH()
        if (w < 1f || h < 1f) return false
        val off = screenOff()
        val ox = off[0]; val oy = off[1]
        // 命中/拖动一律在 View 局部坐标里做；归一化用「窗口偏移 + 局部坐标」的
        // 物理屏绝对像素 / physW，不再除 View.width（那才是左偏的来源）。
        val ex = event.x; val ey = event.y
        val nx = clamp01((ox + ex) / w)
        val ny = clamp01((oy + ey) / h)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                layoutFinish(width.toFloat())
                if (finishRect.contains(ex, ey)) {
                    post { onRequestFinish() }
                    return true
                }
                val x0 = roi[0] * w - ox; val y0 = roi[1] * h - oy
                val x1 = roi[2] * w - ox; val y1 = roi[3] * h - oy
                val pts = floatArrayOf(x0, y0, x1, y0, x0, y1, x1, y1)
                corner = -1
                for (i in 0..3) {
                    if (abs(ex - pts[i * 2]) <= handleR && abs(ey - pts[i * 2 + 1]) <= handleR) {
                        corner = i; break
                    }
                }
                val cx = cross[0] * w - ox; val cy = cross[1] * h - oy
                when {
                    corner >= 0 -> mode = Mode.RESIZE
                    abs(ex - cx) <= crossHit && abs(ey - cy) <= crossHit -> mode = Mode.CROSS
                    ex >= x0 - touchSlop && ex <= x1 + touchSlop && ey >= y0 - touchSlop && ey <= y1 + touchSlop -> {
                        mode = Mode.MOVE
                        grabDx = ex - x0; grabDy = ey - y0
                    }
                    else -> mode = Mode.NONE
                }
                return mode != Mode.NONE
            }

            MotionEvent.ACTION_MOVE -> {
                when (mode) {
                    Mode.MOVE -> {
                        val rw = roi[2] - roi[0]; val rh = roi[3] - roi[1]
                        val nx0 = clamp01((ox + ex - grabDx) / w)
                        val ny0 = clamp01((oy + ey - grabDy) / h)
                        roi[0] = nx0; roi[1] = ny0
                        roi[2] = min(1f, nx0 + rw); roi[3] = min(1f, ny0 + rh)
                    }
                    Mode.RESIZE -> {
                        when (corner) {
                            0 -> { roi[0] = min(nx, roi[2] - 0.06f); roi[1] = min(ny, roi[3] - 0.05f) }
                            1 -> { roi[2] = max(nx, roi[0] + 0.06f); roi[1] = min(ny, roi[3] - 0.05f) }
                            2 -> { roi[0] = min(nx, roi[2] - 0.06f); roi[3] = max(ny, roi[1] + 0.05f) }
                            3 -> { roi[2] = max(nx, roi[0] + 0.06f); roi[3] = max(ny, roi[1] + 0.05f) }
                        }
                        for (i in 0..3) roi[i] = clamp01(roi[i])
                    }
                    Mode.CROSS -> {
                        cross[0] = nx; cross[1] = ny
                    }
                    Mode.NONE -> return false
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                when (mode) {
                    Mode.MOVE, Mode.RESIZE -> onRoiChanged(roi.copyOf())
                    Mode.CROSS -> onCrossChanged(cross.copyOf())
                    Mode.NONE -> Unit
                }
                mode = Mode.NONE
                corner = -1
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
