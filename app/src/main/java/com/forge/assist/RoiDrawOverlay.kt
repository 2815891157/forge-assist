package com.forge.assist

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

/**
 * 结果绘制层：所有坐标都是「框内归一化」，这里换算到屏幕像素。
 * 颜色用 RoiEngine.isOverlay 会扣掉的纯色调试线色，避免自回声。
 */
class RoiDrawOverlay(context: Context) : View(context) {

    var result: RoiEngine.Result? = null
    var roi: FloatArray = floatArrayOf(0.30f, 0.32f, 0.70f, 0.62f)

    private val dp = resources.displayMetrics.density
    private val roiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.GREEN
        strokeWidth = 2f * dp
    }
    // 分段只画边界、不再做半透明填充：填充色与画面混合后不是纯色，
    // 引擎的 isOverlay 扣不掉，会被当成暖色算进行带投影（实机表现为胶囊上偏）。
    private val greatPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * dp
        color = 0xFFFF00FF.toInt()
    }
    private val okPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * dp
        color = 0xFFFFFF00.toInt()
    }
    // 整条判定条组件轮廓：用户框选的就是整条胶囊，右端圆角必须画出来。
    private val barOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF00FF00.toInt()
        strokeWidth = 2f * dp
    }
    private val ptrHalo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xE0002030.toInt()
        strokeWidth = 7f * dp
    }
    private val ptrPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.CYAN
        strokeWidth = 3f * dp
    }
    private val hintBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xC0000000.toInt()
    }
    private val hintText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFF00FF.toInt()
        textSize = 13f * dp
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    /** 与 cropRoi 严格同源：裁图在 buffer 里的像素矩形 → 屏幕像素。
     *  不再用 roi 乘以 View 宽高做二次推导，避免窗口装饰/状态栏带来的整体偏移。 */
    private fun sx(n: Float): Float {
        val cr = CaptureService.cropRectPx
        return if (cr != null && cr[4] > 0) (cr[0] + n * (cr[2] - cr[0])) * width / cr[4]
               else (roi[0] + n * (roi[2] - roi[0])) * width
    }
    private fun sy(n: Float): Float {
        val cr = CaptureService.cropRectPx
        return if (cr != null && cr[5] > 0) (cr[1] + n * (cr[3] - cr[1])) * height / cr[5]
               else (roi[1] + n * (roi[3] - roi[1])) * height
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) { TapService.drawW = w; TapService.drawH = h }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = result
        if (r == null) {
            hint(canvas, "等待首帧…")
            return
        }
        val bx0 = sx(0f); val by0 = sy(0f)
        val bx1 = sx(1f); val by1 = sy(1f)
        canvas.drawRect(bx0, by0, bx1, by1, roiPaint)

        // 判定条色块只在 ok 且未挂起时画；判定线单独画在最后并置顶，
        // 不被 hold / !ok 的提前 return 吞掉（高速失锁时蓝线会"愣在原地"）。
        val showBar = !r.hold && r.ok
        val y0 = sy(r.judgeY0)
        val y1 = sy(r.judgeY1)
        val barH = y1 - y0
        // 用户框选 ROI 就是整条胶囊：组件框横贯整框，右端按条高自适应圆角。
        // 只画暖色三段会让右上角差一大截（右侧蓝色轨道段没框到），这是旧版偏差主因。
        val radius = Math.min(barH * 0.45f, (bx1 - bx0) * 0.03f)
        val barRect = RectF(bx0, y0, bx1, y1)
        val barPath = Path().apply { addRoundRect(barRect, radius, radius, Path.Direction.CW) }

        // clip 只在 showBar 分支内做，且必须 save/restore 配对：
        // 旧版 clipPath 无条件执行、save 却有条件，hold/!ok 时裁剪区残留，
        // 判定线只画在胶囊矩形里，看起来就是"被色块挡住、卡住"。
        if (showBar) {
            canvas.save()
            canvas.clipPath(barPath)
            for (i in r.zoneType.indices) {
                val x0 = if (i == 0) bx0 else sx(r.zoneX0[i])
                val x1 = if (i == r.zoneType.size - 1) bx1 else sx(r.zoneX1[i])
                val p = if (r.zoneType[i] == 0f) greatPaint else okPaint
                canvas.drawRect(x0, y0, x1, y1, p)
            }
            canvas.restore()
            canvas.drawPath(barPath, barOutline)
        }

        // 判定线双层描边：只画本帧真实观测位置，不做任何位置推算。
        // 引擎无观测时 pointerConf=0 / pointerX=-1，此时不画线、也不用旧位置兜底。
        if (r.pointerConf > 0f && r.pointerX >= 0f) {
            val x = sx(Math.max(0f, Math.min(1f, r.pointerX)))
            ptrPaint.alpha = 255
            ptrHalo.alpha = 224
            canvas.drawLine(x, by0, x, by1, ptrHalo)
            canvas.drawLine(x, by0, x, by1, ptrPaint)
        }

        val txt = when {
            r.hold -> "用户选卡中 · 引擎待机（不点击）"
            !r.ok  -> "框内未量到判定条 · 调整框或等待"
            else -> "GREAT ${String.format("%.3f", r.greatX0)}~${String.format("%.3f", r.greatX1)}  " +
                "ptr ${String.format("%.3f", r.pointerX)}  conf ${String.format("%.2f", r.pointerConf)}  " +
                "fill ${String.format("%.2f", r.barFill)}"
        }
        hint(canvas, txt, by0, by1)
    }

    /** 文字条避开判定线：优先放框上方，放不下才放框下方，不压住青色竖线。 */
    private fun hint(canvas: Canvas, s: String, by0: Float, by1: Float) {
        val w = hintText.measureText(s) + 20f * dp
        val h = 24f * dp
        val top = if (by0 > h + 12f * dp) by0 - h - 6f * dp else Math.min(by1 + 6f * dp, height - h - 6f * dp)
        canvas.drawRect(8f * dp, top, 8f * dp + w, top + h, hintBg)
        canvas.drawText(s, 18f * dp, top + 18f * dp, hintText)
    }
    private fun hint(canvas: Canvas, s: String) = hint(canvas, s, 0f, 0f)
}
