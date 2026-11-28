package com.forge.assist

import kotlin.math.abs
import kotlin.math.max

/**
 * 判定引擎（电脑版 game_help.py 判定内核移植）。
 *
 * 桌面专属部分已全部移除：mss 截屏、cv2/numpy、鼠标点击、键盘、config.json、
 * 全屏自动定位校准条、启动倒数 3 秒、预览窗。引擎只做单帧判定并给出「点不点」，
 * 实际点击由 CaptureService 固定打在用户十字中心。
 *
 * 每帧判定链（与原版逐行一致）：
 *  1) 橙色完美区域：参考色 RGB(255,138,0) 每通道差 <25；
 *     每行做水平闭运算（1×65，等价于把间隔 ≤64 的橙段补缝），
 *     按列计数 >= max(8, 0.6×峰值) 取橙段 x0..x1，按行占比 >0.5 取 y0..y1，内缩 4px 得 a..b。
 *  2) 被柔光照亮的窄条：a..b × y0..y1 内，B>30 且 G>160 的列占比 >0.5，
 *     取最长连续段，得亮条宽度与中心 x。
 *  3) 命中：亮条宽度 >= min_lit_px、不铺满整块（排除命中闪光）、
 *     center 模式下亮条中心落在橙区中部（容差 = 橙宽 × center_tolerance）。
 *  4) 一次经过只点一次：armed 边沿 + 冷却；前 50 秒稳妥模式，之后灵敏模式。
 *
 * 输入：用户框选 ROI 内一帧 ARGB_8888（IntArray）+ SystemClock.elapsedRealtime()。
 * 输出：Result，坐标均为框内归一化 0~1。
 */
class RoiEngine(private val nominal: Float = 0.52f) {

    companion object {
        const val KIND_NONE = 0
        const val KIND_ORANGE = 1
        const val KIND_ALL_YELLOW = 2
        const val KIND_ALL_ORANGE = 3

        // game_help.py DEFAULTS（桌面专属项已剔除）
        private const val ORANGE_R = 255
        private const val ORANGE_G = 138
        private const val ORANGE_B = 0
        private const val ORANGE_TOL = 25
        private const val LIT_B_MIN = 30
        private const val LIT_G_MIN = 160
        private const val CLOSE_GAP = 64            // MORPH_CLOSE (1, 65) 等价
        private const val COL_THR_MIN = 8
        private const val COL_THR_RATIO = 0.6f
        private const val MIN_COLS = 30
        private const val MIN_ROWS = 8
        private const val INSET = 4
        private const val MIN_LIT_EARLY = 8
        private const val MIN_LIT_LATE = 4
        private const val CENTER_TOL_EARLY = 0.3f
        private const val CENTER_TOL_LATE = 0.15f
        private const val COOLDOWN_EARLY_MS = 250L
        private const val COOLDOWN_LATE_MS = 100L
        private const val PHASE1_MS = 50_000L
        private const val FLASH_RATIO = 0.85f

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

        /** 「标」按钮：量一次判定条中心高度。 */
        @JvmStatic
        fun measureBarNominal(data: IntArray, w: Int, h: Int): Float {
            if (w < 8 || h < 8 || data.size < w * h) return 0f
            val e = RoiEngine()
            e.ensure(w, h)
            val bd = e.bandColumns(data, w, h) ?: return 0f
            return (bd.y0 + bd.y1) * 0.5f / h.toFloat()
        }
    }

    class Result {
        var ok = false              // 本帧量到判定条（橙区）
        var hold = false
        var card = false
        var tap = false             // 本帧建议点击
        var fx = false
        var judgeY0 = 0f
        var judgeY1 = 0f
        var greatX0 = -1f
        var greatX1 = -1f
        var pointerX = -1f          // 亮条中心（框内归一化），无观测为 -1
        var pointerConf = 0f
        var barFill = 0f
        var zoneKind = RoiEngine.KIND_NONE
        var reason = ""
    }

    private class Band(val a: Int, val b: Int, val x0: Int, val x1: Int, val y0: Int, val y1: Int)
    private class Lit(val width: Int, val center: Int)

    // ---------------- 状态 ----------------
    private var armed = true
    private var lastTapMs = -100_000L
    private var tBegin = -1L

    // ---------------- 复用缓冲（避免每帧分配） ----------------
    private var bufW = 0
    private var bufH = 0
    private var mask = ByteArray(0)
    private var colCount = IntArray(0)
    private var litFlag = BooleanArray(0)

    private fun ensure(w: Int, h: Int) {
        if (bufW == w && bufH == h) return
        bufW = w; bufH = h
        mask = ByteArray(w * h)
        colCount = IntArray(w)
        litFlag = BooleanArray(w)
    }

    fun reset() {
        armed = true
        lastTapMs = -100_000L
        tBegin = -1L
    }

    private fun pr(c: Int) = (c shr 16) and 255
    private fun pg(c: Int) = (c shr 8) and 255
    private fun pb(c: Int) = c and 255

    /** band_columns：橙色区域 (内缩左, 内缩右, 原始左, 原始右, 行上, 行下)。 */
    private fun bandColumns(data: IntArray, w: Int, h: Int): Band? {
        // 1) 橙色掩码 + 每行水平闭运算（把间隔 <= CLOSE_GAP 的橙段补缝）
        for (y in 0 until h) {
            val base = y * w
            for (x in 0 until w) {
                val c = data[base + x]
                val hit = abs(pr(c) - ORANGE_R) < ORANGE_TOL &&
                    abs(pg(c) - ORANGE_G) < ORANGE_TOL &&
                    abs(pb(c) - ORANGE_B) < ORANGE_TOL
                mask[base + x] = if (hit) 1 else 0
            }
            var start = -1
            var prevEnd = -1
            var x = 0
            while (x <= w) {
                val on = x < w && mask[base + x].toInt() == 1
                if (on && start < 0) {
                    start = x
                    if (prevEnd >= 0 && x - prevEnd - 1 <= CLOSE_GAP) {
                        var k = prevEnd + 1
                        while (k < x) { mask[base + k] = 1; k++ }
                    }
                } else if (!on && start >= 0) {
                    prevEnd = x - 1
                    start = -1
                }
                x++
            }
        }

        // 2) 列计数 -> 阈值 -> 橙段 x0..x1
        for (x in 0 until w) colCount[x] = 0
        for (y in 0 until h) {
            val base = y * w
            for (x in 0 until w) if (mask[base + x].toInt() == 1) colCount[x]++
        }
        var maxCount = 0
        for (x in 0 until w) if (colCount[x] > maxCount) maxCount = colCount[x]
        if (maxCount < 10) return null
        val thr = max(COL_THR_MIN, (maxCount * COL_THR_RATIO).toInt())
        var x0 = -1
        var x1 = -1
        var cols = 0
        for (x in 0 until w) {
            if (colCount[x] >= thr) {
                if (x0 < 0) x0 = x
                x1 = x
                cols++
            }
        }
        if (x0 < 0 || cols < MIN_COLS) return null

        // 3) 行占比 > 0.5 -> y0..y1
        val span = x1 - x0 + 1
        var y0 = -1
        var y1 = -1
        var rows = 0
        for (y in 0 until h) {
            val base = y * w
            var cnt = 0
            for (x in x0..x1) if (mask[base + x].toInt() == 1) cnt++
            if (cnt * 2 > span) {
                if (y0 < 0) y0 = y
                y1 = y
                rows++
            }
        }
        if (y0 < 0 || rows < MIN_ROWS) return null

        val a = x0 + INSET
        val b = x1 - INSET
        if (b - a < 15) return null
        return Band(a, b, x0, x1, y0, y1)
    }

    /** lit_run：橙区内找「被柔光照亮」的最长连续列，返回 (宽度, 中心 x)。 */
    private fun litRun(data: IntArray, w: Int, bd: Band): Lit {
        val rows = bd.y1 - bd.y0 + 1
        val cols = bd.b - bd.a + 1
        for (x in bd.a..bd.b) {
            var cnt = 0
            for (y in bd.y0..bd.y1) {
                val c = data[y * w + x]
                if (pb(c) > LIT_B_MIN && pg(c) > LIT_G_MIN) cnt++
            }
            litFlag[x - bd.a] = cnt * 2 > rows
        }
        var bestLen = 0
        var bestS = -1
        var bestE = -1
        var start = -1
        var i = 0
        while (i <= cols) {
            val on = i < cols && litFlag[i]
            if (on && start < 0) {
                start = i
            } else if (!on && start >= 0) {
                val end = i - 1
                val len = end - start + 1
                if (len > bestLen) { bestLen = len; bestS = start; bestE = end }
                start = -1
            }
            i++
        }
        if (bestLen == 0) return Lit(0, -1)
        return Lit(bestLen, bd.a + (bestS + bestE) / 2)
    }

    /** 单帧判定：feed 对应原版 decide + run 循环里的 armed / 冷却 / 两阶段。 */
    fun feed(data: IntArray, w: Int, h: Int, now: Long): Result {
        val r = Result()
        if (w < 8 || h < 8 || data.size < w * h) {
            r.reason = "帧无效"
            return r
        }
        ensure(w, h)
        if (tBegin < 0) tBegin = now
        val late = now - tBegin >= PHASE1_MS
        val minLit = if (late) MIN_LIT_LATE else MIN_LIT_EARLY
        val centerMode = !late
        val centerTol = if (late) CENTER_TOL_LATE else CENTER_TOL_EARLY
        val cooldown = if (late) COOLDOWN_LATE_MS else COOLDOWN_EARLY_MS

        val bd = bandColumns(data, w, h)
        if (bd == null) {
            r.reason = "没有橙色区域"
            armed = true
            return r
        }

        r.ok = true
        r.zoneKind = KIND_ORANGE
        r.greatX0 = bd.x0 / w.toFloat()
        r.greatX1 = bd.x1 / w.toFloat()
        r.judgeY0 = bd.y0 / h.toFloat()
        r.judgeY1 = bd.y1 / h.toFloat()
        r.barFill = (bd.x1 - bd.x0 + 1) / w.toFloat()

        val lit = litRun(data, w, bd)
        if (lit.center >= 0) {
            r.pointerX = lit.center / w.toFloat()
            r.pointerConf = 1f
        }

        val bandW = bd.x1 - bd.x0 + 1
        var hit = false
        when {
            lit.width < minLit -> r.reason = "区域里没有光条"
            lit.width > bandW * FLASH_RATIO -> r.reason = "命中闪光中"
            centerMode && lit.center >= 0 &&
                abs(lit.center.toFloat() - (bd.x0 + bd.x1) * 0.5f) > (bd.x1 - bd.x0) * centerTol ->
                r.reason = "光条还没到区域中部"
            else -> {
                hit = true
                r.reason = "光条在完美区域中"
            }
        }

        if (hit && armed && now - lastTapMs >= cooldown) {
            r.tap = true
            armed = false
            lastTapMs = now
        } else if (!hit) {
            armed = true
        }
        return r
    }
}
