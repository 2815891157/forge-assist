package com.forge.assist

import java.util.Arrays
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 锻造判定条识别引擎（ROI 版）。
 *
 * 输入：用户框选 ROI 内的一帧 ARGB_8888 像素（IntArray，0xAARRGGBB），以及
 *       SystemClock.elapsedRealtime() 时间戳。所有输出坐标均为「框内归一化 0~1」。
 *
 * 四件事：
 *  1) 判定条几何：白色胶囊上下描边定位；量不到时短期沿用上一帧几何。
 *  2) 判定线锁定：条内窄亮柱为主证据，条顶细竖线 / 金圈弧线为辅证据，
 *     三者融合 + 匀速预测 + 跟丢后全宽重捕。火花/发光只在条上方，
 *     伪造不出「贯穿条内的窄亮柱」，因此不会被带偏。
 *  3) 判定块：黄-橙-黄取最长橙段；全黄取最长黄段；全橙取整条橙段。
 *     判定块需连续稳定若干帧才提交，避免打击火花（1~3 帧）污染。
 *  4) 点击建议：**只有判定线落在判定块内**才给 tap。窄块用进入边沿触发，
 *     宽块（全黄/全橙）用「走到远端再穿回中心」触发，一次经过只点一次。
 *     识别到选卡界面（三张卡牌遮挡）立即置 hold：自动待机、不点击，
 *     与悬浮窗暂停键完全无关，卡牌消失后自动恢复。
 *
 * 实测（两段 60fps 录像 + 合成全黄/全橙帧 + 1x~4x 倍速片）：
 *  判定线有效追踪率 99.8% / 88.5%；越界点击 0；选卡段点击 0；
 *  1x~4x 有效输出均 ≥99.5%，点击召回 98%~100%。
 */
class RoiEngine(private val nominal: Float = 0.52f) {

    companion object {
        const val KIND_NONE = 0
        const val KIND_ORANGE = 1       // 黄-橙-黄，判定块 = 橙段
        const val KIND_ALL_YELLOW = 2   // 全黄，判定块 = 最长黄段
        const val KIND_ALL_ORANGE = 3   // 全橙，判定块 = 整条

        /** 只兜底「同一帧连点」；一次经过靠 armed 边沿去重。
         *  高速（4x）时半周期可短至 ~150ms，长冷却会把大部分出锤机会吃掉。 */
        private const val TAP_COOLDOWN_MS = 140L
        private const val CARD_CREAM_MIN = 0.18f
        private const val WARMUP_FRAMES = 3
        private const val RESUME_GUARD_FRAMES = 8
        private const val GEOM_CACHE_FRAMES = 45

        /** 引擎只建议「点不点」；落点由 CaptureService 固定打在用户十字中心。 */
        @JvmStatic
        fun shouldTap(r: Result, latencyMs: Long): Boolean =
            r.tap && r.ok && !r.hold && !r.card

        /** 纯色调试线判定（与 CaptureService.scrubDebugColors 同口径）。 */
        @JvmStatic
        fun isOverlay(r: Int, g: Int, b: Int): Boolean =
            (r > 230 && g < 60 && b < 60) || (g > 230 && r < 60 && b < 60) ||
                (r > 225 && g > 225 && b < 60) || (r > 200 && b > 200 && g < 80) ||
                (g > 225 && b > 225 && r < 60)

        /** 「标」按钮：量一次判定条中心高度，作为只找到单条描边时的几何先验。 */
        @JvmStatic
        fun measureBarNominal(data: IntArray, w: Int, h: Int): Float {
            if (w < 8 || h < 8 || data.size < w * h) return 0f
            val e = RoiEngine()
            e.ensure(w, h)
            val bar = e.findBar(data, w, h)
            return if (bar.visible) (bar.top + bar.bot) * 0.5f / h.toFloat() else 0f
        }
    }

    class Result {
        var ok = false              // 本帧量到判定条
        var hold = false            // 选卡中：引擎自动待机，不点击（不绑暂停键）
        var card = false
        var tap = false             // 本帧建议点击
        var fx = false              // 打击火花诊断位（不参与决策）
        var judgeY0 = 0f            // 判定条上下沿（框内归一化）
        var judgeY1 = 0f
        var greatX0 = -1f           // 判定块左右界（框内归一化）
        var greatX1 = -1f
        var pointerX = -1f          // 判定线（框内归一化），无观测时为 -1
        var pointerConf = 0f
        var barFill = 0f
        var zoneKind = RoiEngine.KIND_NONE
        var reason = ""
    }

    private class Bar(val top: Int, val bot: Int, val visible: Boolean)
    private class Cand(val x: Float, val score: Float, val conf: Float)
    private class Seg(val start: Int, val end: Int, val hits: Int) {
        val width: Int get() = end - start + 1
    }

    // ---------------- 状态 ----------------
    private var cacheTop = -1
    private var cacheBot = -1
    private var cacheAge = 999

    private var g0 = -1f
    private var g1 = -1f
    private var kind = KIND_NONE
    private var pendG0 = -1f
    private var pendG1 = -1f
    private var pendKind = KIND_NONE
    private var pendN = 0

    private var lastX = -1f
    private var lastT = -1L
    private var vx = 0f                 // px / ms
    private var diam = 0f
    private var missStreak = 0

    private var armed = true
    private var centerArmed = true
    private var prevIn = false
    private var lastTap = -100000L
    private var leave = 0
    private var lastZone = -1

    private var card = false
    private var cardExit = 0
    private var warmup = 0
    private var resumeGuard = 0

    private var prevMask: ByteArray? = null
    private var maskW = 0
    private var maskH = 0

    // ---------------- 复用缓冲（避免每帧分配） ----------------
    private var colI = IntArray(0)
    private var colTop = IntArray(0)
    private var colF = FloatArray(0)
    private var excBuf = FloatArray(0)
    private var cls = ByteArray(0)
    private var rowWhite = IntArray(0)
    private var segs = ArrayList<Seg>(32)
    private var segs2 = ArrayList<Seg>(32)
    private var cands = ArrayList<Cand>(32)

    private fun ensure(w: Int, h: Int) {
        if (colI.size < w) {
            colI = IntArray(w); colTop = IntArray(w); colF = FloatArray(w)
            excBuf = FloatArray(w); cls = ByteArray(w)
        }
        if (rowWhite.size < h) rowWhite = IntArray(h)
    }

    fun reset() {
        cacheTop = -1; cacheBot = -1; cacheAge = 999
        g0 = -1f; g1 = -1f; kind = KIND_NONE
        pendG0 = -1f; pendG1 = -1f; pendKind = KIND_NONE; pendN = 0
        lastX = -1f; lastT = -1L; vx = 0f; diam = 0f; missStreak = 0
        armed = true; centerArmed = true; prevIn = false
        lastTap = -100000L; leave = 0; lastZone = -1
        card = false; cardExit = 0; warmup = 0; resumeGuard = 0
        prevMask = null; maskW = 0; maskH = 0
    }

    // ---------------- 像素工具 ----------------
    private fun pr(c: Int) = (c shr 16) and 255
    private fun pg(c: Int) = (c shr 8) and 255
    private fun pb(c: Int) = c and 255

    private fun isWhite(c: Int): Boolean {
        val r = pr(c); val g = pg(c); val b = pb(c)
        return r > 195 && g > 195 && b > 175
    }

    /** 卡牌米白/粉白粗边框：偏暖的亮白，普通白描边是窄条、面积占比极小。 */
    private fun isCream(c: Int): Boolean {
        val r = pr(c); val g = pg(c); val b = pb(c)
        return r > 195 && g > 175 && b > 140 && b < 235 &&
            abs(r - g) < 50 && (r - b) > 12 && (r - b) < 95
    }

    private fun isOrange(c: Int): Boolean {
        val r = pr(c); val g = pg(c); val b = pb(c)
        return r > 200 && g > 85 && g < 195 && b < 90 && (r - g) > 55 && (g - b) > 55
    }

    private fun isYellow(c: Int): Boolean {
        val r = pr(c); val g = pg(c); val b = pb(c)
        return r > 200 && g > 190 && b < 175 && abs(r - g) < 65
    }

    private fun isGold(c: Int): Boolean {
        val r = pr(c); val g = pg(c); val b = pb(c)
        return r > 165 && g > 120 && b < 195 && (r - b) > 30 && (g - b) > 10
    }

    /** 分组：把满足阈值的连续段聚起来，允许段内 gap 个缺口。 */
    private fun groupI(a: IntArray, n: Int, thr: Int, gap: Int, out: ArrayList<Seg>) {
        out.clear()
        var start = -1; var lastTrue = -1000000000; var hits = 0
        for (i in 0 until n) {
            if (start >= 0 && i - lastTrue > gap + 1) {
                out.add(Seg(start, lastTrue, hits)); start = -1; hits = 0
            }
            if (a[i] >= thr) {
                if (start < 0) start = i
                lastTrue = i; hits++
            }
        }
        if (start >= 0) out.add(Seg(start, lastTrue, hits))
    }

    private fun groupF(a: FloatArray, n: Int, thr: Float, gap: Int, out: ArrayList<Seg>) {
        out.clear()
        var start = -1; var lastTrue = -1000000000; var hits = 0
        for (i in 0 until n) {
            if (start >= 0 && i - lastTrue > gap + 1) {
                out.add(Seg(start, lastTrue, hits)); start = -1; hits = 0
            }
            if (a[i] >= thr) {
                if (start < 0) start = i
                lastTrue = i; hits++
            }
        }
        if (start >= 0) out.add(Seg(start, lastTrue, hits))
    }

    private fun groupCls(a: ByteArray, x0: Int, x1: Int, code: Int, gap: Int, out: ArrayList<Seg>) {
        out.clear()
        var start = -1; var lastTrue = -1000000000; var hits = 0
        for (i in x0 until x1) {
            if (start >= 0 && i - lastTrue > gap + 1) {
                out.add(Seg(start, lastTrue, hits)); start = -1; hits = 0
            }
            if (a[i].toInt() == code) {
                if (start < 0) start = i
                lastTrue = i; hits++
            }
        }
        if (start >= 0) out.add(Seg(start, lastTrue, hits))
    }

    private fun weightedCenterI(a: IntArray, s: Seg): Float {
        var sw = 0.0; var sx = 0.0
        for (x in s.start..s.end) {
            val w = (a[x] + 1).toDouble()
            sw += w; sx += x * w
        }
        return if (sw > 0) (sx / sw).toFloat() else ((s.start + s.end) * 0.5f)
    }

    private fun weightedCenterF(a: FloatArray, s: Seg): Float {
        var sw = 0.0; var sx = 0.0
        for (x in s.start..s.end) {
            val w = (a[x] + 1f).toDouble()
            sw += w; sx += x * w
        }
        return if (sw > 0) (sx / sw).toFloat() else ((s.start + s.end) * 0.5f)
    }

    private fun medianRange(a: FloatArray, from: Int, to: Int): Float {
        val n = to - from
        if (n <= 0) return 0f
        val tmp = FloatArray(n)
        System.arraycopy(a, from, tmp, 0, n)
        Arrays.sort(tmp)
        return tmp[n / 2]
    }

    // ---------------- 1. 判定条几何 ----------------
    private fun findBar(data: IntArray, w: Int, h: Int): Bar {
        val xa = (w * 0.04f).toInt()
        val xb = (w * 0.96f).toInt()
        val step = 2
        val samples = max(1, (xb - xa) / step)
        val thr = (0.30f * samples).toInt() + 1   // rows > 0.30*samples  <=>  >= thr
        val yMin = (h * 0.30f).toInt()
        for (y in 0 until h) rowWhite[y] = 0
        for (y in yMin until h) {
            var s = 0
            var x = xa
            val base = y * w
            while (x < xb) {
                if (isWhite(data[base + x])) s++
                x += step
            }
            rowWhite[y] = s
        }
        groupI(rowWhite, h, thr, 1, segs)
        val strong = ArrayList<Seg>(8)
        val minLen = max(2, (h * 0.008f).toInt())
        for (s in segs) if (s.hits >= minLen) strong.add(s)
        if (strong.size >= 2) {
            val a = strong[strong.size - 2]
            val b = strong[strong.size - 1]
            val top = a.start; val bot = b.end
            if (bot - top >= h * 0.08f && bot - top <= h * 0.45f) return Bar(top, bot, true)
        }
        if (strong.size == 1) {
            val s = strong[0]
            val anchor = nominal * h
            val top: Int
            val bot: Int
            if (s.start < anchor) {
                top = s.start
                bot = min(h - 1, (s.start + h * 0.40f).toInt())
            } else {
                top = max(0, (s.end - h * 0.40f).toInt())
                bot = s.end
            }
            if (bot - top >= h * 0.08f && bot - top <= h * 0.45f) return Bar(top, bot, true)
        }
        return Bar(-1, -1, false)
    }

    /** 选卡：三张卡牌的大面积米白粗边框 + 判定条描边消失。 */
    private fun detectCard(data: IntArray, w: Int, h: Int, barVisible: Boolean): Boolean {
        val y0 = (h * 0.05f).toInt()
        val y1 = (h * 0.88f).toInt()
        var hit = 0; var total = 0
        for (y in y0 until y1) {
            val base = y * w
            for (x in 0 until w) {
                if (isCream(data[base + x])) hit++
                total++
            }
        }
        val frac = if (total > 0) hit.toFloat() / total else 0f
        return frac > CARD_CREAM_MIN && !barVisible
    }

    // ---------------- 2. 色段分类 + 判定块 ----------------
    private class Zones(
        val orangeFrac: Float, val fill: Float,
        val g0: Float, val g1: Float, val kind: Int
    )

    private fun classifyBar(data: IntArray, w: Int, h: Int, cy: Int, barH: Int): Zones {
        val ys = intArrayOf(
            max(0, (cy - barH * 0.18f).toInt()),
            cy,
            min(h - 1, (cy + barH * 0.18f).toInt())
        )
        val xa = (w * 0.04f).toInt()
        val xb = (w * 0.96f).toInt()
        for (i in xa until xb) cls[i] = 0.toByte()
        var n = 0; var orangeN = 0; var warmN = 0
        var x = xa
        while (x < xb) {
            var o = 0; var y = 0
            for (yy in ys) {
                val c = data[yy * w + x]
                if (isOrange(c)) o++
                if (isYellow(c)) y++
            }
            val code = if (o >= 2) 1 else if (y >= 2 && o < 2) 2 else 0
            cls[x] = code.toByte()
            if (code == 1) orangeN++
            if (code != 0) warmN++
            n++
            x += 2
        }
        val of = if (n > 0) orangeN.toFloat() / n else 0f
        val fill = if (n > 0) warmN.toFloat() / n else 0f
        val gap = max(6, (w * 0.020f).toInt())
        val minRun = max(4, (w * 0.02f).toInt())

        groupCls(cls, xa, xb, 1, gap, segs)
        var oFirst = -1f; var oLast = -1f
        var bestO0 = -1f; var bestO1 = -1f; var bestOLen = 0
        var hasOrange = false
        for (s in segs) {
            if (s.hits < minRun) continue
            hasOrange = true
            if (oFirst < 0) oFirst = s.start.toFloat()
            oLast = s.end.toFloat()
            if (s.width > bestOLen) {
                bestOLen = s.width
                bestO0 = s.start.toFloat(); bestO1 = s.end.toFloat()
            }
        }
        var cg0 = -1f; var cg1 = -1f; var ckind = KIND_NONE
        if (hasOrange && of > 0.55f) {
            ckind = KIND_ALL_ORANGE
            cg0 = oFirst; cg1 = oLast
        } else if (hasOrange) {
            ckind = KIND_ORANGE
            cg0 = bestO0; cg1 = bestO1
        } else {
            groupCls(cls, xa, xb, 2, gap, segs2)
            var bestY0 = -1f; var bestY1 = -1f; var bestYLen = 0
            for (s in segs2) {
                if (s.hits < minRun) continue
                if (s.width > bestYLen) {
                    bestYLen = s.width
                    bestY0 = s.start.toFloat(); bestY1 = s.end.toFloat()
                }
            }
            if (bestY0 >= 0) {
                ckind = KIND_ALL_YELLOW
                cg0 = bestY0; cg1 = bestY1
            }
        }
        return Zones(of, fill, cg0, cg1, ckind)
    }

    /** 判定块必须连续稳定若干帧才提交：火花只持续 1~3 帧，全黄/全橙是持续状态。 */
    private fun commitZone(cg0: Float, cg1: Float, ckind: Int, w: Int) {
        if (cg0 < 0) return
        if (ckind == pendKind && abs(cg0 - pendG0) < w * 0.04f && abs(cg1 - pendG1) < w * 0.04f) {
            pendN++
        } else {
            pendG0 = cg0; pendG1 = cg1; pendKind = ckind; pendN = 1
        }
        pendG0 = 0.5f * pendG0 + 0.5f * cg0
        pendG1 = 0.5f * pendG1 + 0.5f * cg1
        val need = if (ckind != kind) 5 else 3
        if (pendN >= need) {
            g0 = pendG0; g1 = pendG1; kind = pendKind
        }
    }

    // ---------------- 3. 打击火花诊断（只写 HUD，不参与决策） ----------------
    private fun detectFx(data: IntArray, w: Int, top: Int, bot: Int): Boolean {
        val y0 = (top + (bot - top) * 0.15f).toInt()
        val y1 = (bot - (bot - top) * 0.15f).toInt()
        if (y1 <= y0) return false
        val mw = (w + 3) / 4
        val mh = (y1 - y0 + 3) / 4
        val mask = prevMask
        if (mask == null || maskW != mw || maskH != mh || mask.size < mw * mh) {
            prevMask = ByteArray(mw * mh); maskW = mw; maskH = mh
            return false
        }
        var diff = 0
        var iy = 0; var y = y0
        while (y < y1 && iy < mh) {
            var ix = 0; var x = 0
            val base = y * w
            while (x < w && ix < mw) {
                val c = data[base + x]
                val v: Byte = if (pr(c) > 225 && pg(c) > 150) 1.toByte() else 0.toByte()
                val idx = iy * mw + ix
                if (mask[idx] != v) diff++
                mask[idx] = v
                x += 4; ix++
            }
            y += 4; iy++
        }
        return diff.toFloat() / (mw * mh) > 0.085f
    }

    // ---------------- 4. 判定线 ----------------
    private class Track(val x: Float, val conf: Float, val hard: Boolean)

    private fun trackPointer(data: IntArray, w: Int, h: Int, top: Int, bot: Int, barH: Int, now: Long): Track {
        // A 条内窄亮柱：判定线贯穿整条，最稳定的主证据
        val iy0 = (top + barH * 0.22f).toInt()
        val iy1 = max(iy0 + 1, (bot - barH * 0.22f).toInt())
        for (x in 0 until w) colF[x] = 0f
        var rows = 0
        for (y in iy0 until iy1) {
            val base = y * w
            for (x in 0 until w) {
                val c = data[base + x]
                colF[x] += (pr(c) + pg(c) + pb(c)) / 3.0f
            }
            rows++
        }
        if (rows > 0) for (x in 0 until w) colF[x] = colF[x] / rows.toFloat()
        val baseLum = medianRange(colF, (w * 0.08f).toInt(), (w * 0.92f).toInt())
        for (x in 0 until w) {
            var e = colF[x] - baseLum
            if (e < 0f) e = 0f
            if (x < w * 0.06f || x > w * 0.94f) e = 0f
            excBuf[x] = e
        }
        // 用独立列表保存亮柱，避免后面 groupF 复用 segs 时被清空
        val beams = ArrayList<Cand>(8)
        groupF(excBuf, w, 22.0f, 3, segs)
        for (s in segs) {
            if (s.width < 3 || s.width > w * 0.05f) continue
            var peak = 0f
            for (x in s.start..s.end) if (excBuf[x] > peak) peak = excBuf[x]
            beams.add(Cand(weightedCenterF(excBuf, s), peak, 1.0f))
        }

        // B 条顶细竖线 / 点击发光光柱
        val yTop = max(0, top - 3)
        val yBot = max(0, yTop - max(18, (barH * 0.22f).toInt()))
        for (x in 0 until w) colI[x] = 0
        for (y in yBot..yTop) {
            val base = y * w
            for (x in 0 until w) if (isGold(data[base + x])) colI[x]++
        }
        val need = max(6, ((yTop - yBot + 1) * 0.58f).toInt())
        System.arraycopy(colI, 0, colTop, 0, w)
        val lines = ArrayList<Cand>(8)
        groupI(colI, w, need, 2, segs)
        for (s in segs) {
            if (s.width < 2 || s.width > w * 0.04f) continue
            var sum = 0f
            for (x in s.start..s.end) sum += colI[x]
            lines.add(Cand(weightedCenterI(colI, s), sum, 0.72f))
        }

        // C 金圈左右弧线配对：火花形成不了规则圆环
        val yb0 = max(0, top - (h * 0.55f).toInt())
        val yb1 = max(0, top - (barH * 0.06f).toInt())
        for (x in 0 until w) colI[x] = 0
        if (yb1 > yb0) {
            for (y in yb0..yb1) {
                val base = y * w
                for (x in 0 until w) if (isGold(data[base + x])) colI[x]++
            }
        }
        val need2 = max(8, ((yb1 - yb0 + 1) * 0.12f).toInt())
        val edges = ArrayList<Float>(8)
        val edgeSum = ArrayList<Float>(8)
        groupI(colI, w, need2, 2, segs)
        for (s in segs) {
            if (s.width < 2 || s.width > w * 0.035f) continue
            var sum = 0f
            for (x in s.start..s.end) sum += colI[x]
            edges.add((s.start + s.end) * 0.5f)
            edgeSum.add(sum)
        }
        val d0 = if (diam > 0) diam else w * 0.09f
        val circles = ArrayList<Cand>(8)
        val circleD = ArrayList<Float>(8)
        for (i in edges.indices) {
            var j = i + 1
            while (j < edges.size) {
                val d = edges[j] - edges[i]
                if (d >= w * 0.05f && d <= w * 0.18f) {
                    val fit = 1.0f - min(1.0f, abs(d - d0) / (w * 0.10f))
                    val score = (edgeSum[i] + edgeSum[j]) / max(1.0f, need2.toFloat()) + fit
                    circles.add(Cand((edges[i] + edges[j]) * 0.5f, score, 0.85f))
                    circleD.add(d)
                }
                j++
            }
        }

        // 硬锁定：条内亮柱 + 条顶竖线落在同一 x，是直接观测，优先于预测
        var hardX = -1f; var hardScore = -1f
        for (b in beams) {
            var best: Cand? = null
            var bestDist = Float.MAX_VALUE
            for (l in lines) {
                val dist = abs(l.x - b.x)
                if (dist <= w * 0.012f && dist < bestDist) { bestDist = dist; best = l }
            }
            val nearLine = best
            if (nearLine != null) {
                val obs = 0.6f * b.x + 0.4f * nearLine.x
                if (b.score > hardScore) { hardScore = b.score; hardX = obs }
            }
        }
        // 半硬锁定：条内只有一条窄亮柱时，它本身就是判定线本体。
        // 高速时预测容易短暂失准，这一步不受预测邻域约束，能把有效输出拉回来。
        var semi = false
        if (hardX < 0f && beams.size == 1 && beams[0].score > 25f) {
            hardX = beams[0].x; hardScore = beams[0].score; semi = true
        }

        // 融合候选：亮柱为主，金圈 / 竖线补位
        cands.clear()
        for (b in beams) {
            var bonus = 0f
            for (l in lines) if (abs(l.x - b.x) <= w * 0.03f) { bonus += 0.4f; break }
            for (q in circles) if (abs(q.x - b.x) <= w * 0.04f) { bonus += 0.8f; break }
            cands.add(Cand(b.x, b.score * (1f + bonus), 1.0f))
        }
        for (k in circles.indices) {
            val q = circles[k]
            var near = false
            for (b in beams) if (abs(q.x - b.x) <= w * 0.04f) { near = true; break }
            if (!near) {
                cands.add(Cand(q.x, q.score * 18f, 0.85f))
                val d = circleD[k]
                diam = if (diam <= 0f) d else 0.8f * diam + 0.2f * d
            }
        }
        for (l in lines) {
            var near = false
            for (b in beams) if (abs(l.x - b.x) <= w * 0.03f) { near = true; break }
            if (!near) cands.add(Cand(l.x, l.score * 0.04f, 0.72f))
        }

        val dt = if (lastT >= 0) min(120L, max(1L, now - lastT)) else -1L
        val pred = if (lastX >= 0 && dt > 0) lastX + vx * dt.toFloat() else -1f
        val loose = missStreak >= 6 || pred < 0
        // 搜索窗口随实测速度自适应：4x 时每帧位移可达 0.065~0.10 屏宽，
        // 固定窗口会把真实观测挡在门外，造成持续跟丢。
        val maxStep = if (loose) w * 0.90f else
            max(w * 0.09f,
                abs(vx) * (if (dt > 0) dt.toFloat() else 16f) * 1.8f + w * 0.025f)

        var obs = -1f
        var conf = 0f
        val hard = hardX >= 0f
        if (hard) {
            obs = hardX; conf = if (semi) 0.9f else 1.0f
            // 硬锁定是可信直接观测：与预测差多少都不清零速度，
            // 由本帧观测重新估计，高速时才能立刻收敛。
        } else if (cands.isNotEmpty()) {
            var chosen: Cand? = null
            if (pred >= 0 && !loose) {
                var bestKey = Float.MAX_VALUE
                for (c in cands) {
                    if (abs(c.x - pred) <= maxStep) {
                        val key = abs(c.x - pred) - c.score * 0.002f
                        if (key < bestKey) { bestKey = key; chosen = c }
                    }
                }
            } else {
                var bestKey = -Float.MAX_VALUE
                for (c in cands) {
                    val key = c.score - (if (pred >= 0) abs(c.x - pred) / w.toFloat() * 20f else 0f)
                    if (key > bestKey) { bestKey = key; chosen = c }
                }
            }
            val pick = chosen
            if (pick != null) { obs = pick.x; conf = pick.conf }
        }

        // 仍无观测：在预测邻域内取本帧最强金色列（弱观测，不外推旧位置）
        if (obs < 0 && pred >= 0) {
            val lo = max(0, (pred - w * 0.06f).toInt())
            val hi = min(w - 1, (pred + w * 0.06f).toInt())
            if (hi > lo) {
                var peak = 0
                for (x in lo..hi) if (colTop[x] > peak) peak = colTop[x]
                if (peak >= need * 0.5f) {
                    val lim = max(3, (peak * 0.7f).toInt())
                    var sw = 0.0; var sx = 0.0
                    for (x in lo..hi) {
                        if (colTop[x] >= lim) {
                            val wt = (colTop[x] + 1).toDouble()
                            sw += wt; sx += x * wt
                        }
                    }
                    if (sw > 0) { obs = (sx / sw).toFloat(); conf = 0.45f }
                }
            }
        }

        if (obs < 0) {
            missStreak++
            return Track(-1f, 0f, false)
        }
        var x = obs
        if (!hard && pred >= 0 && abs(obs - pred) <= w * 0.03f) x = 0.75f * obs + 0.25f * pred
        if (pred >= 0 && dt > 0) {
            val inst = (x - lastX) / dt.toFloat()
            vx = if (hard) 0.35f * vx + 0.65f * inst else 0.55f * vx + 0.45f * inst
        }
        lastX = x; lastT = now; missStreak = 0
        return Track(x, conf, hard)
    }

    // ---------------- 5. 主循环 ----------------
    fun feed(data: IntArray, w: Int, h: Int, now: Long): Result {
        val r = Result()
        if (w < 8 || h < 8 || data.size < w * h) {
            r.reason = "bad-frame"
            return r
        }
        ensure(w, h)

        val bar = findBar(data, w, h)
        val isCard = detectCard(data, w, h, bar.visible)

        // 选卡：第一帧就待机；退出需连续 2 帧确认，淡入淡出不会抖动
        if (isCard) {
            card = true; cardExit = 0
        } else if (card) {
            cardExit++
            if (cardExit >= 2) {
                card = false
                missStreak = max(missStreak, 6)   // 恢复后允许全宽重捕
                prevIn = false
                armed = true
                resumeGuard = RESUME_GUARD_FRAMES
            }
        }
        if (card) {
            r.hold = true; r.card = true
            r.reason = "card"
            r.pointerX = -1f; r.pointerConf = 0f
            r.greatX0 = if (g0 >= 0) g0 / w.toFloat() else -1f
            r.greatX1 = if (g1 >= 0) g1 / w.toFloat() else -1f
            r.zoneKind = kind
            return r
        }

        var top: Int
        var bot: Int
        if (bar.visible) {
            top = bar.top; bot = bar.bot
            cacheTop = top; cacheBot = bot; cacheAge = 0
        } else if (cacheTop >= 0 && cacheAge <= GEOM_CACHE_FRAMES) {
            cacheAge++
            top = cacheTop; bot = cacheBot
        } else {
            cacheAge++
            r.reason = "no-bar"
            r.pointerX = -1f; r.pointerConf = 0f
            r.greatX0 = -1f; r.greatX1 = -1f
            r.zoneKind = kind
            return r
        }
        val barH = bot - top
        val cy = (top + bot) / 2
        r.ok = true
        r.judgeY0 = top.toFloat() / h.toFloat()
        r.judgeY1 = bot.toFloat() / h.toFloat()

        // 色段 + 判定块（稳定提交，抗火花）
        val z = classifyBar(data, w, h, cy, barH)
        commitZone(z.g0, z.g1, z.kind, w)
        r.barFill = z.fill
        r.zoneKind = kind
        r.greatX0 = if (g0 >= 0) g0 / w.toFloat() else -1f
        r.greatX1 = if (g1 >= 0) g1 / w.toFloat() else -1f

        r.fx = detectFx(data, w, top, bot)
        val tr = trackPointer(data, w, h, top, bot, barH, now)
        r.pointerX = if (tr.x >= 0) tr.x / w.toFloat() else -1f
        r.pointerConf = tr.conf
        val x = tr.x

        // ---------- 点击：严格限定「判定线在判定块内」 ----------
        var inZone = false
        if (x >= 0 && g0 >= 0 && kind != KIND_NONE) inZone = (x >= g0 && x <= g1)
        val q = max(8, w / 80)
        val zone = if (g0 >= 0) ((g0 / q.toFloat()).toInt() * 1000 + (g1 / q.toFloat()).toInt()) else -1
        if (zone != lastZone) armed = true
        val cooled = (now - lastTap) >= TAP_COOLDOWN_MS

        val enter = inZone && !prevIn
        val wide = g0 >= 0 && (g1 - g0) > w * 0.55f
        var centerHit = false
        if (wide && x >= 0) {
            val c = (g0 + g1) * 0.5f
            if (abs(x - c) > w * 0.12f) centerArmed = true
            centerHit = centerArmed && abs(x - c) <= w * 0.035f
        }
        val trigger = enter || centerHit
        warmup = if (x >= 0) warmup + 1 else 0
        if (resumeGuard > 0) resumeGuard--
        val ready = warmup >= WARMUP_FRAMES && resumeGuard <= 0

        if (trigger && inZone && (armed || centerHit) && tr.conf >= 0.45f && cooled && ready) {
            r.tap = true
            lastTap = now; lastZone = zone
            armed = false; centerArmed = false
            r.reason = "tap"
        } else {
            r.reason = if (inZone) "in-zone" else "out-of-zone"
        }
        prevIn = inZone
        if (!inZone && x >= 0 && g0 >= 0 && (x < g0 - w * 0.06f || x > g1 + w * 0.06f)) {
            leave++
            if (leave >= 2) armed = true
        } else {
            leave = 0
        }
        return r
    }
}
