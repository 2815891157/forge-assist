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
    private val ptrPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.CYAN
        strokeWidth = 3f * dp
    }
    private val hintBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF000000.toInt()   // 不透明：半透明混合色扣不掉，会污染裁图
    }
    private val hintText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFF00FF.toInt()
        textSize = 13f * dp
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    /** 全链路唯一基准 = 物理屏像素。Canvas 单位就是物理像素（窗口 TOP|START 全屏、无缩放），
     *  所以直接乘 physW/physH；绝不乘 View.width —— 那会随系统栏/窗口策略变化而整体错位。 */
    private fun sx(n: Float): Float {
        val pw = CaptureService.physW.takeIf { it > 0 } ?: width
        return (roi[0] + n * (roi[2] - roi[0])) * pw
    }
    private fun sy(n: Float): Float {
        val ph = CaptureService.physH.takeIf { it > 0 } ?: height
        return (roi[1] + n * (roi[3] - roi[1])) * ph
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
            // 引擎的 zoneX0/1[1] 是 outerRun 放宽过的 GREAT 可视化区间（vga/vgb），
            // 比真实橙段 ga/gb 宽，画出来就会往右盖到右边黄段上 —— 用户看到的
            // 「左边紫线、右边黄线、刚好套在右边黄色块」就是它。
            // NORMAL 模式改用真实点击区间 tapX0/tapX1（= ga/gb），三段边界统一。
            val normal = r.zoneType.size == 3 && r.zoneType[0] == 1f && r.zoneType[1] == 0f
            val b1 = if (normal) sx(r.tapX0) else sx(r.zoneX0[1])
            val b2 = if (normal) sx(r.tapX1) else sx(r.zoneX1[1])
            for (i in r.zoneType.indices) {
                val x0 = when { i == 0 -> bx0; i == 1 -> b1; else -> b2 }
                val x1 = when { i == r.zoneType.size - 1 -> bx1; i == 0 -> b1; else -> b2 }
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
