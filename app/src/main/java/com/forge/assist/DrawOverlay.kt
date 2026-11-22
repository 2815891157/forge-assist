package com.forge.assist

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View

/**
 * 识别结果绘制层。
 *
 * 相对旧版的两个关键改动（旧版的表现就是"屏幕左上右上角两个红色半圆，别的什么都没有"）：
 *
 *  1. **没标定成功时不再画那两个红色按钮圈**。旧版把两个圈无条件画在最外层，
 *     且纵坐标取 `(trackT + trackB) / 2`；引擎没标定时 trackT = trackB = 0，
 *     圈心就落在 y=0，被屏幕顶边裁成两个"半圆"，分别挂在左上/右上角
 *     （横坐标是 width*0.148 与 width*0.854）。于是用户看到的只有这两个半圆，
 *     完全不知道引擎其实卡在哪一步 —— 这正是这次现象的由来。
 *  2. **把引擎自己给出的 reason 直接画到屏幕上**。FrameResult.reason 原本被彻底丢弃，
 *     现在没标定/在卡牌界面/标定失效时，屏幕顶部会写清楚原因和下一步该做什么，
 *     不用连 adb 抓 logcat 就能定位。
 *
 * 颜色沿用旧值，并且刻意避开识别引擎用到的颜色谓词（r>=200 的暖色/亮色判定、b>r+5 的偏蓝判定）。
 */
class DrawOverlay(context: Context) : View(context) {

    var result: ForgeDetector.FrameResult? = null
    var imgScaleX: Float = 1f
    var imgScaleY: Float = 1f

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#00E676")
        strokeWidth = 4f
    }
    private val beamPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#00E676")
        strokeWidth = 3f
    }
    private val zonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        alpha = 200
    }
    private val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#FF3030")
        strokeWidth = 5f
    }
    private val predPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#00E5FF")
        strokeWidth = 2f
    }
    private val hintBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xB3000000.toInt()
    }
    private val hintText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 12f * resources.displayMetrics.scaledDensity
    }

    private fun sx(v: Int): Float = imgScaleX * v
    private fun sy(v: Int): Float = imgScaleY * v

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = result ?: run {
            drawHint(canvas, "等待识别数据…", "如果一直停在这里，说明一帧画面都没抓到")
            return
        }

        if (!r.calibrated) {
            // Nothing detected this frame -> draw no lines at all (no stale boxes).
            drawHint(canvas, "${titleFor(r.reason)} [${r.width}x${r.height}]", detailFor(r.reason))
            return
        }

        // 判定条外框
        if (r.barL >= 0 && r.barR > r.barL && r.barB > r.barT) {
            canvas.drawRect(sx(r.barL), sy(r.barT), sx(r.barR), sy(r.barB), barPaint)
        }

        // 目标区（橙/黄/蓝）
        for (i in r.zoneStart.indices) {
            zonePaint.color = when (r.zoneType.getOrElse(i) { 0 }) {
                1 -> Color.parseColor("#FFFF00")
                2 -> Color.parseColor("#FFFF30")
                3 -> Color.parseColor("#FF29B6F6")
                else -> Color.parseColor("#CCCCCC")
            }
            canvas.drawRect(
                sx(r.zoneStart[i]), sy(r.trackT),
                sx(r.zoneEnd[i]), sy(r.trackB), zonePaint
            )
        }

        // 判定线
        if (r.beamX >= 0) {
            val half = maxOf(10f, r.beamW / 2f)
            canvas.drawRect(
                sx(r.beamX - half.toInt()), sy(r.barT - 8),
                sx(r.beamX + half.toInt()), sy(r.barB + 8), beamPaint
            )
        }

        // 预测点击位置
        if (r.predictedX >= 0) {
            val x = sx(r.predictedX)
            canvas.drawLine(x, sy(r.barT - 8), x, sy(r.barB + 8), predPaint)
        }

        // 两个按钮圈：画在引擎标定的真实按钮中心（固定元素，一次锁定），半径按参考图比例
        val rad = r.width * 0.070f * imgScaleX
        if (r.btnLX > 0 && r.btnRX > 0) {
            canvas.drawCircle(sx(r.btnLX), sy(r.btnLY), rad, btnPaint)
            canvas.drawCircle(sx(r.btnRX), sy(r.btnRY), rad, btnPaint)
        }
    }

    private fun titleFor(reason: String): String = when (reason) {
        "card" -> "当前不是锻造界面"
        "recalibrate-failed" -> "锻造条跟丢了"
        "not-calibrated", "" -> "没找到锻造条"
        else -> "没找到锻造条（$reason）"
    }

    private fun detailFor(reason: String): String = when (reason) {
        "card" -> "画面里是卡牌/选卡界面，回到锻造判定条出现时会自动接上"

        "recalibrate-failed" -> "判定条位置变了或短暂消失，把锻造界面完整留在屏幕上即可重新锁定"

        else -> "锻造条要出现在画面约 73%~82% 高度处才会被锁定；" +
            "确认游戏画面本身能被录屏（部分应用禁止被截取，画面会是全黑）"
    }

    /** 屏幕顶部居中提示（用屏幕像素坐标，不参与图像→屏幕缩放） */
    private fun drawHint(canvas: Canvas, title: String, detail: String) {
        val w = width.toFloat()
        val pad = 18f * resources.displayMetrics.density
        val top = resources.displayMetrics.density * 46f
        val fm = hintText.fontMetrics
        val lineH = (fm.descent - fm.ascent)
        val boxH = lineH * 2f + pad
        val boxW = minOf(w - pad, hintText.measureText(detail) + pad * 2f)
        val left = (w - boxW) / 2f
        canvas.drawRoundRect(left, top, left + boxW, top + boxH, 10f, 10f, hintBg)
        val cx = w / 2f
        val base1 = top + pad * 0.7f - fm.ascent          // 第一行基线
        canvas.drawText(title, cx, base1, hintText)
        canvas.drawText(shrink(detail, boxW - pad), cx, base1 + lineH, hintText)
    }

    private fun shrink(text: String, maxWidth: Float): String {
        if (hintText.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && hintText.measureText(text.substring(0, end) + "…") > maxWidth) end--
        return text.substring(0, end) + "…"
    }

    private fun drawSearchArea(canvas: Canvas, r: ForgeDetector.FrameResult) {
        val w = if (r.width > 0) r.width else width
        val h = if (r.height > 0) r.height else height
        val x0 = (w * 0.30f).toInt(); val x1 = (w * 0.72f).toInt()
        val y0 = (h * 0.68f).toInt(); val y1 = (h * 0.86f).toInt()
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.parseColor("#55FFFFFF"); strokeWidth = 2f }
        canvas.drawRect(sx(x0), sy(y0), sx(x1), sy(y1), p)
    }
}
