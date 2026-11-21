package com.forge.assist

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

class DrawOverlay(context: Context) : View(context) {
    var result: ForgeDetector.FrameResult? = null
    var imgScaleX = 1f
    var imgScaleY = 1f

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF00E676.toInt()
        strokeWidth = 4f
    }
    private val beamPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF00E676.toInt()
        strokeWidth = 3f
    }
    private val zonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        alpha = 200
    }
    private val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFFFF3030.toInt()
        strokeWidth = 5f
    }
    private val predPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF00E5FF.toInt()
        strokeWidth = 2f
    }

    private fun sx(v: Float) = v * imgScaleX
    private fun sy(v: Float) = v * imgScaleY

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val r = result ?: return

        if (r.barL >= 0 && r.barR > r.barL && r.barB > r.barT) {
            c.drawRect(
                sx(r.barL.toFloat()), sy(r.barT.toFloat()),
                sx(r.barR.toFloat()), sy(r.barB.toFloat()), barPaint
            )
        }

        for (i in r.zoneStart.indices) {
            zonePaint.color = when (r.zoneType[i]) {
                ForgeDetector.ZONE_ORANGE -> 0xFFFF8A00.toInt()
                ForgeDetector.ZONE_YELLOW -> 0xFFFFF000.toInt()
                ForgeDetector.ZONE_BLUE -> 0xFF2E9BFF.toInt()
                else -> Color.LTGRAY
            }
            c.drawRect(
                sx(r.zoneStart[i].toFloat()), sy(r.trackT.toFloat()),
                sx(r.zoneEnd[i].toFloat()), sy(r.trackB.toFloat()), zonePaint
            )
        }

        if (r.beamX >= 0) {
            val half = Math.max(10, r.beamW / 2).toFloat()
            c.drawRect(
                sx(r.beamX - half), sy(r.barT.toFloat() - 8),
                sx(r.beamX + half), sy(r.barB.toFloat() + 8), beamPaint
            )
        }
        if (r.predictedX >= 0) {
            val x = sx(r.predictedX.toFloat())
            c.drawLine(x, sy(r.barT.toFloat() - 8), x, sy(r.barB.toFloat() + 8), predPaint)
        }

        val by = sy(((r.trackT + r.trackB) / 2).toFloat())
        val rad = r.width * 0.066f * imgScaleX
        val lx = sx(r.width * 0.148f)
        val rx = sx(r.width * 0.854f)
        c.drawCircle(lx, by, rad, btnPaint)
        c.drawCircle(rx, by, rad, btnPaint)
    }
}
