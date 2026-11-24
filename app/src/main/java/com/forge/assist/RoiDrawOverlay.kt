package com.forge.assist

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
    private val greatPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x5500FF00
    }
    private val okPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x33FFFF00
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
        color = Color.WHITE
        textSize = 13f * dp
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun sx(n: Float): Float = (roi[0] + n * (roi[2] - roi[0])) * width
    private fun sy(n: Float): Float = (roi[1] + n * (roi[3] - roi[1])) * height

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = result
        if (r == null) {
            hint(canvas, "等待首帧…")
            return
        }
        val bx0 = roi[0] * width; val by0 = roi[1] * height
        val bx1 = roi[2] * width; val by1 = roi[3] * height
        canvas.drawRect(bx0, by0, bx1, by1, roiPaint)

        if (r.hold) {
            hint(canvas, "用户选卡中 · 引擎待机（不点击）")
            return
        }
        if (!r.ok) {
            hint(canvas, "框内未量到判定条 · 调整框或等待")
            return
        }

        val y0 = sy(r.judgeY0)
        val y1 = sy(r.judgeY1)
        for (i in r.zoneType.indices) {
            val p = if (r.zoneType[i] == 0f) greatPaint else okPaint
            canvas.drawRect(sx(r.zoneX0[i]), y0, sx(r.zoneX1[i]), y1, p)
        }
        if (r.pointerX >= 0f) {
            val x = sx(r.pointerX)
            canvas.drawLine(x, by0, x, by1, ptrPaint)
        }

        val txt = "GREAT ${String.format("%.3f", r.greatX0)}~${String.format("%.3f", r.greatX1)}  " +
            "ptr ${String.format("%.3f", r.pointerX)}  conf ${String.format("%.2f", r.pointerConf)}  " +
            "fill ${String.format("%.2f", r.barFill)}${if (r.predicted) " (预测)" else ""}"
        hint(canvas, txt)
    }

    private fun hint(canvas: Canvas, s: String) {
        val w = hintText.measureText(s) + 20f * dp
        val top = 8f * dp
        canvas.drawRect(8f * dp, top, 8f * dp + w, top + 24f * dp, hintBg)
        canvas.drawText(s, 18f * dp, top + 18f * dp, hintText)
    }
}
