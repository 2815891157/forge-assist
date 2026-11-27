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
 * 所有 Paint 一律不开 ANTI_ALIAS —— 抗锯齿会把纯色线边缘混成半透明色，
 * 一旦被 MediaProjection 抓回裁图，isOverlay / scrubDebugColors 都扣不掉，
 * 上一帧自己画的线就变成引擎的第二个"判定线"，在左右两端来回闪。
 * 只用纯色、硬边、窗口 alpha=1，擦除才能 100% 生效。
 */
class RoiDrawOverlay(context: Context) : View(context) {

    var result: RoiEngine.Result? = null
    var roi: FloatArray = floatArrayOf(0.30f, 0.32f, 0.70f, 0.62f)

    private val dp = resources.displayMetrics.density
    private val roiPaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.GREEN
        strokeWidth = 2f * dp
    }
    // 整条判定条组件轮廓：用户框选的就是整条胶囊，右端按条高自适应圆角。
    // 分段色块（品红/黄矩形框）整组删除：它用引擎放宽过的 GREAT 可视化区间画，
    // 会往右溢出套在右边黄段上，且多两条竖线混进裁图，是"紫线+黄线"的来源。
    // GREAT 数值仍保留在 HUD 文字里，不再画框。
    private val barOutline = Paint().apply {
        style = Paint.Style.STROKE
        color = 0xFF00FF00.toInt()
        strokeWidth = 2f * dp
    }
    private val ptrPaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.CYAN
        strokeWidth = 3f * dp
    }
    private val hintBg = Paint().apply {
        style = Paint.Style.FILL
        color = 0xFF000000.toInt()   // 不透明，纯色，好擦
    }
    private val hintText = Paint().apply {
        style = Paint.Style.FILL
        color = 0xFFFF00FF.toInt()
        textSize = 13f * dp
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    /** 全链路唯一基准 = 物理屏绝对像素。roi 乘 physW/physH 后，还要减掉本窗口在
     *  屏幕上的偏移（TYPE_ACCESSIBILITY_OVERLAY 与框选层的窗口位置可能不同），
     *  才能画到 View 的局部坐标系里。绝不乘 View.width —— 它会随系统栏/OEM 策略变化。 */
    private fun screenOff(): IntArray {
        val l = IntArray(2)
        try { getLocationOnScreen(l) } catch (_: Throwable) {}
        return l
    }
    private fun sx(n: Float): Float {
        val pw = CaptureService.physW.takeIf { it > 0 } ?: width
        return (roi[0] + n * (roi[2] - roi[0])) * pw - screenOff()[0]
    }
    private fun sy(n: Float): Float {
        val ph = CaptureService.physH.takeIf { it > 0 } ?: height
        return (roi[1] + n * (roi[3] - roi[1])) * ph - screenOff()[1]
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bx0 = sx(0f); val by0 = sy(0f)
        val bx1 = sx(1f); val by1 = sy(1f)
        canvas.drawRect(bx0, by0, bx1, by1, roiPaint)
        // 测试模式：只画框 + 一行说明。不碰 Result（可能为空），不画色块/判定线。
        if (CaptureService.templateTest) {
            hint(canvas, "模板测试：匹配成功即点击", by0, by1)
            return
        }
        val r = result
        if (r == null) {
            hint(canvas, "等待首帧…")
            return
        }

        // 判定线单独画在最后并置顶，不被 hold / !ok 吞掉。
        val showBar = !r.hold && r.ok
        val y0 = sy(r.judgeY0)
        val y1 = sy(r.judgeY1)
        val barH = y1 - y0
        // 用户框选 ROI 就是整条胶囊：组件框横贯整框，右端按条高自适应圆角。
        // 只画暖色三段会让右上角差一大截（右侧蓝色轨道段没框到），这是旧版偏差主因。
        val radius = Math.min(barH * 0.45f, (bx1 - bx0) * 0.03f)
        val barRect = RectF(bx0, y0, bx1, y1)
        val barPath = Path().apply { addRoundRect(barRect, radius, radius, Path.Direction.CW) }

        // 只画整条胶囊轮廓。不再画三段色块、不再 clip/save/restore ——
        // 画的东西越少，混进裁图的可能越小，也不会再有"紫线套右边黄块"。
        if (showBar) canvas.drawPath(barPath, barOutline)

        // 判定线只画本帧真实观测位置，纯青硬边线，不做任何位置推算。
        // 引擎无观测时 pointerConf=0 / pointerX=-1，此时不画线、也不用旧位置兜底。
        if (r.pointerConf > 0f && r.pointerX >= 0f) {
            val x = sx(Math.max(0f, Math.min(1f, r.pointerX)))
            ptrPaint.alpha = 255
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
