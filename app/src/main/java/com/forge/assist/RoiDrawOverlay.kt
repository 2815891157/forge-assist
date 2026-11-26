package com.forge.assist

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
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
    // 半透明填充压到很低：叠在真实判定条上不遮挡画面，也不污染回帧。
    private val greatPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x3300FF66
    }
    private val okPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x1AFFFF00
    }
    // 整条判定条组件轮廓：用户框选的就是整条胶囊，右端圆角必须画出来。
    private val barOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF00FF88.toInt()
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
        color = Color.WHITE
        textSize = 13f * dp
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun sx(n: Float): Float = (roi[0] + n * (roi[2] - roi[0])) * width
    private fun sy(n: Float): Float = (roi[1] + n * (roi[3] - roi[1])) * height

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
        val bx0 = roi[0] * width; val by0 = roi[1] * height
        val bx1 = roi[2] * width; val by1 = roi[3] * height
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

        if (showBar) canvas.save()
        canvas.clipPath(barPath)
        // 三段色块铺满整条：首段左边界推到框左、末段右边界推到框右，
        // 蓝色轨道段也归 OK 区，色块大小才与真实判定条一致。
        for (i in r.zoneType.indices) {
            val x0 = if (i == 0) bx0 else sx(r.zoneX0[i])
            val x1 = if (i == r.zoneType.size - 1) bx1 else sx(r.zoneX1[i])
            val p = if (r.zoneType[i] == 0f) greatPaint else okPaint
            canvas.drawRect(x0, y0, x1, y1, p)
        }
        if (showBar) { canvas.restore(); canvas.drawPath(barPath, barOutline) }

        // 判定线双层描边：深色粗底 + 青色细线，叠在任何色块上都清晰。
        // 采样 → 主线程 post → invalidate → VSync 有 20~40ms 延迟；高速时按
        // 速度/加速度补到"真正显示的时刻"，否则画出的线永远落后一截。
        if (r.pointerConf > 0f) {
            val lag = if (r.sampleMs > 0L)
                Math.min(0.050f, (SystemClock.elapsedRealtime() - r.sampleMs) / 1000f) else 0f
            val shown = r.pointerX + r.pointerVel * lag + 0.5f * r.pointerAcc * lag * lag
            val x = sx(Math.max(0f, Math.min(1f, shown)))
            // conf<0.9 是失锁外推：线变淡但继续移动，不再冻结或凭空消失。
            ptrPaint.alpha = if (r.pointerConf >= 0.90f) 255 else 170
            ptrHalo.alpha = if (r.pointerConf >= 0.90f) 224 else 140
            canvas.drawLine(x, by0, x, by1, ptrHalo)
            canvas.drawLine(x, by0, x, by1, ptrPaint)
        }

        val txt = when {
            r.hold -> "用户选卡中 · 引擎待机（不点击）"
            !r.ok  -> "框内未量到判定条 · 调整框或等待"
            else -> "GREAT ${String.format("%.3f", r.greatX0)}~${String.format("%.3f", r.greatX1)}  " +
                "ptr ${String.format("%.3f", r.pointerX)}  conf ${String.format("%.2f", r.pointerConf)}  " +
                "fill ${String.format("%.2f", r.barFill)}${if (r.predicted) " (预测)" else ""}" +
                "${if (r.legacyPointer) " [老版指针]" else ""}"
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
