package com.forge.assist;

/*
 * RoiEngine.java — 框内判定引擎（纯 Java，零依赖）
 *
 * 只收「用户框选的那一小块 ARGB 像素」(0xAARRGGBB, Bitmap.getPixels 格式)，
 * 输出均为框内归一化 0..1。不碰取帧、悬浮窗、无障碍、点击坐标。
 * 弹窗只判框内牛皮纸米白：不认卡、不读文字、不替用户选、不点任何东西。
 * 喂进来的若不像框选 ROI（结构校验不过），reject=true、ok=false、conf=0，
 * 所有组件输出归零，不再自信给错值；上层可据此提示「框选不对」。
 *
 * 接入：
 *   RoiEngine e = new RoiEngine(barNominal);   // 时间条满宽/框宽，一次标定
 *   RoiEngine.Result r = e.feed(px, w, h, SystemClock.elapsedRealtime());
 *   if (r.paperEvent == RoiEngine.PaperEvent.APPEARED)    pause();
 *   if (r.paperEvent == RoiEngine.PaperEvent.DISAPPEARED) resume();
 *   if (RoiEngine.shouldTap(r, LEAD_MS)) tapService.tap(hammerX, hammerY);
 *
 * 想加 package 就在第一行加；换画质只改下面 static final 阈值，流程不动。
 */
public final class RoiEngine {

    /** 每帧电平：米白在 / 不在，两个值不一样。 */
    public enum PaperSignal { PAPER_VISIBLE, PAPER_GONE }
    /** 只在翻转那一帧给一次，其余帧 NONE。 */
    public enum PaperEvent { NONE, APPEARED, DISAPPEARED }
    /** 判定条形态：有橙优先点橙；整条橙也可点；无橙则允许点黄。 */
    public enum BarMode { NORMAL, FULL_ORANGE, YELLOW_ONLY }

    public static final class Result {
        public boolean ok;                       // 本帧是否量到判定条
        public boolean hold;                     // 挂起，零操作
        public boolean reject;                   // 喂进来的不像用户框选 ROI，拒绝输出
        public BarMode barMode;                  // 本帧判定条形态
        public float[] zoneType;                 // 3 段：0=GREAT 1=OK
        public float[] zoneX0;
        public float[] zoneX1;
        public float greatX0, greatX1, greatW;  // 橙段；无橙时为 0
        public float tapX0, tapX1;               // 本帧允许点击的区间
        public float judgeY0, judgeY1;
        public float pointerX;                   // 判定线 x = 白锤/小圆球中心
        public float pointerConf;                // 0 / 0.70(外推) / 0.95(实测)
        public float pointerVel;
        public float pointerAcc;                // 归一化/秒²，加速段提前量与外推用
        public long   sampleMs;                 // 采样时刻，绘制层补偿显示延迟
        public boolean predicted;
        public boolean legacyPointer;            // 本帧是否走「临时测试」老版指针识别
        public float barFill;
        public PaperSignal paper;
        public PaperEvent  paperEvent;
        public float       paperRatio;

        Result() {
            zoneType = new float[3]; zoneX0 = new float[3]; zoneX1 = new float[3];
            barMode = BarMode.NORMAL;
            paper = PaperSignal.PAPER_GONE;
            paperEvent = PaperEvent.NONE;
        }
    }

    // ===== 颜色判据 =====
    // 只扣纯色调试线本身，绝不膨胀；阈值必须够严，否则会连亮青时间条一起扣掉。
    private static boolean isOverlay(int r, int g, int b) {
        return (r > 230 && g < 60 && b < 60) ||
               (g > 230 && r < 60 && b < 60) ||
               (r > 225 && g > 225 && b < 60) ||
               (r > 200 && b > 200 && g < 80) ||
               (g > 225 && b > 225 && r < 60);
    }
    // 橙段 G 偏低，下限不能卡到 166 以上，否则整条被挖成两段。
    private static boolean isWarm(int r, int g, int b) {
        return r > 170 && g > 110 && b < 140 && r > b + 50;
    }
    private static boolean isOrange(int r, int g, int b) {
        return r > 200 && g > 110 && g < 190 && b < 100 && r > g + 55;
    }
    private static boolean isBall(int r, int g, int b) {
        return r > 190 && g > 165 && b < 190 && r > b + 40;
    }
    // 白锤：低饱和亮白/暖白。橙色火焰(min 低)、金色发光描边(diff 大)都不命中。
    private static boolean isHammer(int r, int g, int b) {
        int mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
        return mn > 160 && (mx - mn) < 62 && r >= b - 6 && b > 120;
    }
    // 金色圆环：b 偏高，区别于橙色火焰(b 通常 <110)。
    private static boolean isRing(int r, int g, int b) {
        return r > 185 && g > 155 && b > 105 && b < 205 && r > b + 22 && g > b + 6;
    }
    private static boolean isCyan(int r, int g, int b) {
        return g > r + 18 && b > r + 6 && g > 140 && b > 120;
    }
    // 判定条白色圆角轨道/发光边：亮、低饱和、不偏青。不是暖色，暖色投影量不到它。
    // 系统提示气泡（"截图被系统停止"/"音频被抢占"）是近白中性大色块，
    // isPaper 要求 r-b>=12 抓不到它；它盖住橙区会让引擎误判「无橙」并放宽狂点。
    private static boolean isWhiteMask(int r, int g, int b) {
        int mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
        return mn > 185 && (mx - mn) < 40;
    }

    private static boolean isTrack(int r, int g, int b) {
        int mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
        return mn > 135 && (mx - mn) < 80 && b <= r + 14 && r > 130 && g > 130;
    }
    // 牛皮纸 RGB≈(207,188,174)。排除纯白(r-b=0)、黄橙条(r-b>85)、
    // 蓝/青底(b 最大)、深色文字框(太暗)。
    private static boolean isPaper(int r, int g, int b) {
        int d = r - b;
        return d >= 12 && d <= 85
            && r > 140 && g > 125 && b > 100
            && r < 250 && g < 250
            && Math.abs(r - g) < 45
            && g > b + 3;
    }
    // 不能用全图占比：裁剪帧上下大片留白，米白只占 0.0377 会漏。
    // 米白是「连续横带」：弹窗帧 71 行/552 行、带内 0.43~0.62。
    // 实机录屏曾误报：深灰提示条下沿 3 行暖灰像素、带内 0.36 就过了旧阈值，
    // 故连续行数下限抬到 8 行(或 0.05h)、带内抬到 0.40。
    private static final float PAPER_ROW_T     = 0.20f;
    private static final float PAPER_BAND_T    = 0.40f;
    private static final float PAPER_ROWS_FRAC = 0.05f;
    private static final int   PAPER_MIN_ROWS  = 8;
    private static final int   PAPER_DEBOUNCE  = 2;   // 抗淡入淡出

    // ===== 跨帧状态 =====
    private final float barNominal;
    private float lastX = -1f, lastV = 0f;
    private long lastT = -1L;
    private int miss = 0;
    // 模式迟滞：形态切换连续 2 帧才生效，未确认时可点区取新旧交集。
    private BarMode stableMode = null;
    private BarMode modeCand = BarMode.NORMAL;
    private int modeCandCnt = 0;
    private float lastA = 0f;                 // 加速度
    // 失锁期间的增量外推状态：每帧按 dtStep 步进，不用「锚点+累积 dt」，
    // 后者在高速时二次项爆炸、且 miss>3 就冻结成"愣在原地"。
    private float exX = -1f, exV = 0f, exA = 0f;
    private long lastFrameMs = -1L, prevFrameMs = -1L;
    // 判定条上下沿一局里固定：前 8 帧取中位数锁定，之后整局不再重画，
    // 圆角轮廓不会忽长忽短。重框选 / 重开局由 reset() 清空。
    private float lockY0 = -1f, lockY1 = -1f;
    private final float[] yBuf0 = new float[8], yBuf1 = new float[8];
    private int yBufN = 0;
    // 橙区短暂被火焰/弹窗盖住时不许立刻切「无橙」放宽点整条；三态是持续状态。
    private int frameNo = 0, lastOrangeFrame = -100;
    private int lastGa = -1, lastGb = -1;
    private int lastWhiteHoldFrame = -100;
    // 横段（橙段会变窄）仍轻平滑。
    private float sVX0 = -1f, sVX1 = -1f;
    // 临时测试：开启后判定线完全走 2.0 首版识别（K_BALL 列投影 → 0.25×峰值
    // 最长连续段中心），不用金环/白锤双路、不预测选段、不加速度、不现代外推。
    private boolean legacyPointer = false;
    private boolean paperVisible = false;
    private int paperPending = 0;
    private boolean paperPendingVal = false;

    public RoiEngine(float barNominal) {
        this.barNominal = barNominal <= 0 ? 0.52f : barNominal;
    }

    /** 重新框选 / 重开一局时调。 */
    public void reset() {
        lastX = -1f; lastV = 0f; lastA = 0f; lastT = -1L; miss = 0;
        exX = -1f; exV = 0f; exA = 0f; lastFrameMs = -1L; prevFrameMs = -1L;
        stableMode = null; modeCand = BarMode.NORMAL; modeCandCnt = 0;
        lockY0 = -1f; lockY1 = -1f; yBufN = 0;
        sVX0 = -1f; sVX1 = -1f;
        paperVisible = false; paperPending = 0; paperPendingVal = false;
        frameNo = 0; lastOrangeFrame = -100; lastGa = -1; lastGb = -1;
        lastWhiteHoldFrame = -100;
    }

    public PaperSignal currentPaper() {
        return paperVisible ? PaperSignal.PAPER_VISIBLE : PaperSignal.PAPER_GONE;
    }

    /** 调试开关：切换后立即生效，清掉两套指针识别共用的跨帧状态。 */
    public void setLegacyPointer(boolean on) {
        if (legacyPointer == on) return;
        legacyPointer = on;
        lastX = -1f; lastV = 0f; lastA = 0f; lastT = -1L; miss = 0;
        exX = -1f; exV = 0f; exA = 0f;
    }

    /** 每帧一次。 */
    public Result feed(int[] argb, int w, int h, long nowMs) {
        Result o = new Result();
        o.sampleMs = nowMs;
        o.legacyPointer = legacyPointer;
        frameNo++;
        if (lastFrameMs < 0L) lastFrameMs = nowMs - 17L;
        prevFrameMs = lastFrameMs;
        lastFrameMs = nowMs;
        if (argb == null || argb.length < w * h || w < 8 || h < 8) {
            o.paper = currentPaper();   // 异常帧维持上一电平
            return o;
        }

        int warmCnt = 0, paperCnt = 0, sum = 0;
        int[] rowPaper = new int[h];
        int[] rowWarm = new int[h];
        int[] rowWhite = new int[h];
        for (int y = 0; y < h; ++y) {
            int row = y * w;
            for (int x = 0; x < w; ++x) {
                int p = argb[row + x];
                int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                sum += r + g + b;
                if (isOverlay(r, g, b)) continue;
                if (isWarm(r, g, b)) { warmCnt++; rowWarm[y]++; }
                if (isPaper(r, g, b)) { paperCnt++; rowPaper[y]++; }
                if (isWhiteMask(r, g, b)) rowWhite[y]++;
            }
        }
        float meanBrightness = sum / (3f * w * h);

        // 必须早于所有提前 return，保证每帧都带回电平。
        applyPaper(o, paperCnt, rowPaper, rowWarm, w, h);

        // 米白在（含防抖未翻电平的那帧）→ 挂起。消失帧会继续往下量判定条。
        if (o.paper == PaperSignal.PAPER_VISIBLE || o.hold) {
            o.hold = true;
            miss = 0;
            return o;
        }
        // 横贯的近白提示气泡：橙区被遮住，此时量不到橙绝不是「只剩黄」。
        // 直接挂起，不点、不识别，避免放宽成整条可点后连续误点。
        int wb = 0, wcur = 0;
        for (int y = 0; y < h; ++y) {
            if ((float) rowWhite[y] / w > 0.45f) { if (++wcur > wb) wb = wcur; }
            else wcur = 0;
        }
        if (wb >= Math.max(12, Math.round(0.20f * h))) {
            o.hold = true; miss = 0;
            lastWhiteHoldFrame = frameNo;
            return o;
        }

        // 旧压暗兜底，与 PAPER 不冲突。
        if ((float) warmCnt / (w * h) < 0.002f && meanBrightness < 110f) {
            o.hold = true;
            miss = 0;
            return o;
        }

        // 1) 先定判定条行带。旧版 K_WARM 列投影扫 0..h，条上方橙色火焰小团
        //    会一起进投影抢段；现在先用全高行投影找实心色块高台，再只在带内投影。
        int[] rpAll = rowProfile(argb, w, 0, w, 0);
        int rmaxAll = max(rpAll);
        int[] rrun = longestRun(where(rpAll, 0.30f * Math.max(1, rmaxAll)), 2);
        if (rrun == null || rrun[1] - rrun[0] < 0.04f * h) { miss++; return predict(o, nowMs); }
        int jy0 = rrun[0], jy1 = rrun[1] + 1;
        int bandH = jy1 - jy0;

        int[] cp = profile(argb, w, h, jy0, jy1, K_WARM, 0, w);
        int cmax = max(cp);
        if (cmax <= 0) { miss++; return predict(o, nowMs); }
        int[] run = longestRun(where(cp, 0.25f * cmax), 3);
        if (run == null || run[1] - run[0] < 0.03f * w) { miss++; return predict(o, nowMs); }
        int a = run[0], bx = run[1];
        int barW = bx - a + 1;

        // 色块外接 = 暖色核心 + 白色圆角轨道边。轨道不是暖色，用 warm 投影 lo=1
        // 只会把上方小球/UI 的零星暖像素包进来（同条两帧高度能差 68%），既不准也不稳。
        // 轨道横贯整条：投影限定 [a,bx]，阈值按本帧条宽自适应；小球是局部的，进不来。
        // 扩展范围按本帧条高自适应，不写死像素；决策仍用核心 jy0/jy1/a/bx，互不污染。
        // 联合投影：暖色核心行 + 白色轨道行都算命中，背景行不命中。
        // 暖色行必然命中，轨道行时有时无也不会让上沿跳；gap=1 不许跳过背景连到地面。
        // 限幅按本帧条高/条宽自适应，白边厚度相对条高稳定，不写死像素。
        int[] tr = componentRowProfile(argb, w, h, a, bx + 1);
        int thrR = Math.max(2, Math.round(0.55f * barW));
        int upLim = Math.max(2, Math.round(0.60f * bandH));
        int dnLim = Math.max(2, Math.round(0.35f * bandH));
        int[] yr = componentRun(tr, rrun, thrR, 1, upLim, dnLim);
        float ny0 = (float) yr[0] / h, ny1 = (float) (yr[1] + 1) / h;

        int[] tc = componentColProfile(argb, w, h, jy0, jy1);
        int thrC = Math.max(2, Math.round(0.45f * bandH));
        int sideLim = Math.max(2, Math.round(0.12f * barW));
        int[] xr = componentRun(tc, run, thrC, 1, sideLim, sideLim);
        float nx0 = (float) xr[0] / w, nx1 = (float) (xr[1] + 1) / w;
        // 上下沿：前 8 帧取中位数锁定，之后整局输出常量。逐帧重画会让圆角轮廓
        // 忽长忽短（列范围/横贯阈值随橙段变窄、小球扫过而变）。横段仍轻平滑。
        if (lockY0 < 0f) {
            yBuf0[yBufN] = ny0; yBuf1[yBufN] = ny1; yBufN++;
            if (yBufN >= 8) { lockY0 = medianN(yBuf0, 8); lockY1 = medianN(yBuf1, 8); }
        }
        if (sVX0 < 0f) { sVX0 = nx0; sVX1 = nx1; }
        else { sVX0 = 0.60f * nx0 + 0.40f * sVX0; sVX1 = 0.60f * nx1 + 0.40f * sVX1; }
        float outY0 = (lockY0 < 0f) ? ny0 : lockY0;
        float outY1 = (lockY0 < 0f) ? ny1 : lockY1;
        o.judgeY0 = outY0; o.judgeY1 = Math.max(outY0 + 0.02f, outY1);
        int va = Math.round(sVX0 * w);
        int vbx = Math.max(va, Math.round(sVX1 * w) - 1);

        // 2) 橙段：只在条带内取，且要求「实心列带」。火焰是零散小团，列命中稀疏，
        //    绝对行数阈值会把它滤掉；gap 容忍判定线竖柱切开的橙段。
        int[] op = profile(argb, w, h, jy0, jy1, K_ORANGE, a, bx + 1);
        int omax = max(op);
        int greatGap = Math.max(2, (int) (0.03f * w));
        int colThr = Math.max(2, (int) (0.30f * (jy1 - jy0)));
        int[] orun = null;
        if (omax > 0) {
            int[] cand = longestRun(where(op, colThr), greatGap);
            if (cand != null && (cand[1] - cand[0] + 1) >= Math.max(3, (int) (0.035f * barW))) orun = cand;
        }
        int ga = a, gb = a, ta = a, tb = bx + 1;
        int gva = a, gvb = a;                          // 橙段外接，只给绘制
        BarMode mode;
        if (orun == null) {
            // 刚量到过橙段、或本帧仍有橙像素痕迹（火焰/弹窗消退/竖柱切断把橙段
            // 打散）→ 都是临时漏检，沿用上次橙段，不放宽成整条可点。
            // 只有连续 20 帧既量不到橙段、又完全没有橙像素，才认「真的只剩黄」。
            boolean recentOrange = frameNo - lastOrangeFrame < 20;
            boolean orangeTrace = omax >= 2;
            if ((recentOrange || orangeTrace) && lastGa >= 0 && lastGb > lastGa) {
                ga = lastGa; gb = lastGb;
                gva = ga; gvb = gb;
                mode = BarMode.NORMAL;
            } else {
                mode = BarMode.YELLOW_ONLY;             // 黄色消失/无橙：允许点整条黄
            }
        } else {
            ga = a + orun[0]; gb = a + orun[1] + 1;
            lastOrangeFrame = frameNo; lastGa = ga; lastGb = gb;
            int loO = Math.max(1, Math.round(0.10f * omax));
            int[] ov = outerRun(op, orun, loO, greatGap, Math.max(4, (int) (0.10f * w)));
            gva = a + ov[0]; gvb = a + ov[1] + 1;
            if ((gb - ga) >= 0.85f * barW) { mode = BarMode.FULL_ORANGE; ta = a; tb = bx + 1; }
            else { mode = BarMode.NORMAL; ta = ga; tb = gb; }
        }

        // 3) POINTER：金色小球定判定线。临时测试开启时整段换成 2.0 首版原样实现。
        int py1 = Math.max(1, jy0);
        float px = -1f;
        if (legacyPointer) {
            // 老版先用全高 K_WARM 列投影定横段、再在横段内做行投影定条上沿，
            // 只取 y<py1 的金色小球列投影；与现代版「先行带后横段」顺序不同，
            // 这里完全按老版重算一遍，保证判定线 100% 是老版那颗球。
            int[] cpAll = profile(argb, w, h, 0, h, K_WARM, 0, w);
            int cmaxAll = max(cpAll);
            if (cmaxAll > 0) {
                int[] runAll = longestRun(where(cpAll, 0.25f * cmaxAll), 3);
                if (runAll != null) {
                    int[] rp = rowProfile(argb, w, runAll[0], runAll[1] + 1, 0);
                    int[] rr = longestRun(where(rp, 0.22f * Math.max(1, max(rp))), 2);
                    if (rr != null) py1 = Math.max(1, rr[0]);
                }
            }
            int[] pc = profile(argb, w, h, 0, py1, K_BALL, 0, w);
            int pmax = max(pc);
            if (pmax > 0) {
                int[] seg = longestRun(where(pc, 0.25f * pmax), 2);
                if (seg != null && (seg[1] - seg[0] + 1) <= 0.20f * w) {
                    px = (seg[0] + seg[1]) / 2f / w;
                }
            }
        } else {
        // 现代版：白色小锤定中心，金色小圆球只用来定窗。
        // 橙色火焰团 b 低，既不命中金环也不命中白锤，天然被排除。
        int[] rpBall = profile(argb, w, h, 0, py1, K_RING, 0, w);
        int rbmax = max(rpBall);
        if (rbmax >= 2) {
            // 阈值按带高固定，不随 rbmax 漂：发光/火焰抬高峰值会让真球段忽隐忽现。
            int ballThr = (int) clamp(Math.round(0.12f * py1), 2f, Math.max(2f, 0.30f * py1));
            int[] bidx = where(rpBall, ballThr);
            // 检测与预测分离：本帧位置只由本帧像素决定，绝不用上一帧速度/加速度
            // 去"选"候选段。2.0 首版就是纯逐帧取最长连续段，判定线与小球 100% 重合；
            // 后来把预测位置塞进选段打分，速度越快预测越偏、越容易选错段，正是
            // 后期跟不上的根因。速度只用于 shouldTap 提前量与失锁外推。
            // 这里按「段内投影总和」选最强的一坨，比首版最长段更抗火焰碎块。
            int[] best = null;
            long bestSum = -1L;
            int bi = 0;
            while (bi < bidx.length) {
                int bj = bi;
                long segSum = rpBall[bidx[bi]];
                while (bj + 1 < bidx.length && bidx[bj + 1] - bidx[bj] <= 4) {
                    bj++;
                    segSum += rpBall[bidx[bj]];
                }
                int segW = bidx[bj] - bidx[bi] + 1;
                if (segW <= 0.20f * w + 4 && segSum > bestSum) {
                    bestSum = segSum; best = new int[]{bidx[bi], bidx[bj]};
                }
                bi = bj + 1;
            }
            if (best != null) {
                float ringCx = (best[0] + best[1]) / 2f / w;
                int g0 = Math.max(0, (int) (ringCx * w) - (int) (0.10f * w));
                int g1 = Math.min(w, (int) (ringCx * w) + (int) (0.10f * w));
                int[] hp = profile(argb, w, h, 0, py1, K_HAMMER, g0, g1);
                if (max(hp) >= 2) {
                    long sx = 0; int tot = 0;
                    for (int i = 0; i < hp.length; ++i) { sx += (long) (g0 + i) * hp[i]; tot += hp[i]; }
                    px = (float) sx / tot / w;
                } else {
                    px = ringCx;          // 白锤被火焰短暂遮住，退回环心
                }
            }
        }
        }

        boolean hasTrack = exX >= 0f;
        if (!structureOK(a, bx, jy0, jy1, w, h, px, hasTrack)) {
            // 结构拒绝也保留外推位置：绘制层据此继续画线，不冻结、不跳回 x=0。
            if (legacyPointer) {
                // 老版没有结构守卫，不清它的 lastX/lastV/lastT，否则后续速度平滑序列
                // 会被现代守卫截断；只清现代外推状态。
                legacyPredict(o, nowMs);
                exX = -1f; exV = 0f; exA = 0f;
            } else {
                stepExtrapolation(o, nowMs);
                lastX = -1f; lastV = 0f; lastA = 0f; lastT = -1L; miss = 0;
            }
            o.reject = true; o.hold = true; o.ok = false;
            // 喂错/遮挡帧不清行带锁定：判定条还在原位，重锁只会让轮廓跳一下。
            sVX0 = -1f; sVX1 = -1f;
            return o;
        }

        // 模式迟滞：首帧直接采用；之后连续 2 帧一致才切，切换未确认时可点区取新旧交集。
        if (stableMode == null) { stableMode = mode; modeCand = mode; modeCandCnt = 0; }
        else if (mode == stableMode) { modeCand = mode; modeCandCnt = 0; }
        else {
            if (modeCand != mode) { modeCand = mode; modeCandCnt = 1; }
            else modeCandCnt++;
            if (modeCandCnt >= 2) { stableMode = mode; modeCandCnt = 0; }
        }
        BarMode eff = stableMode;

        int na = a, nb = bx + 1;
        if (mode == BarMode.NORMAL) { na = ga; nb = gb; }
        int ea = a, eb = bx + 1;
        if (eff == BarMode.NORMAL) { ea = ga; eb = gb; }
        int ca = Math.max(na, ea), cb = Math.min(nb, eb);
        if (cb < ca) cb = ca;
        o.ok = true;
        o.barMode = eff;
        o.tapX0 = (float) ca / w; o.tapX1 = (float) cb / w;
        // 白色系统提示气泡刚消退的前 4 帧：橙区多半还被半透明残影打散，
        // 此时量不到橙绝不能按「整条可点」点下去。等画面稳定再恢复。
        if (frameNo - lastWhiteHoldFrame < 4) o.tapX1 = o.tapX0;

        float vga = (float) Math.max(gva, va) / w;
        float vgb = (float) Math.min(gvb, vbx + 1) / w;
        if (vgb < vga) vgb = vga;
        if (eff == BarMode.YELLOW_ONLY) {
            o.greatX0 = 0f; o.greatX1 = 0f; o.greatW = 0f;
            for (int i = 0; i < 3; ++i) { o.zoneType[i] = 1; o.zoneX0[i] = (float) va / w; o.zoneX1[i] = (float) (vbx + 1) / w; }
        } else {
            o.greatX0 = vga; o.greatX1 = vgb;
            o.greatW  = vgb - vga;
            if (eff == BarMode.FULL_ORANGE) {
                for (int i = 0; i < 3; ++i) { o.zoneType[i] = 0; o.zoneX0[i] = (float) va / w; o.zoneX1[i] = (float) (vbx + 1) / w; }
            } else {
                o.zoneType[0] = 1; o.zoneX0[0] = (float) va / w;  o.zoneX1[0] = vga;
                o.zoneType[1] = 0; o.zoneX0[1] = vga;              o.zoneX1[1] = vgb;
                o.zoneType[2] = 1; o.zoneX0[2] = vgb;              o.zoneX1[2] = (float) (vbx + 1) / w;
            }
        }

        // 4) 速度：临时测试用老版 0.45/0.55 一阶平滑、无加速度、不写现代外推状态。
        if (px < 0f) { miss++; return predict(o, nowMs); }
        if (legacyPointer) {
            if (lastX >= 0f && lastT >= 0L && nowMs > lastT) {
                float dt = (nowMs - lastT) / 1000f;
                float v = (px - lastX) / dt;
                o.pointerVel = 0.45f * v + 0.55f * lastV;
            }
            o.pointerAcc = 0f;
            lastA = 0f; lastV = o.pointerVel; lastX = px; lastT = nowMs; miss = 0;
            o.pointerX = px; o.pointerConf = 0.95f; o.predicted = false;
        } else {
            // 现代版：快速平滑 + 加速度项，71ms 提前量才跟得住加速段。
            if (lastX >= 0f && lastT >= 0L && nowMs > lastT) {
                float dt = (nowMs - lastT) / 1000f;
                float v = clamp((px - lastX) / dt, -30f, 30f);
                o.pointerVel = clamp(0.85f * v + 0.15f * lastV, -30f, 30f);
                float acc = (v - lastV) / Math.max(dt, 0.001f);
                o.pointerAcc = clamp(0.70f * acc + 0.30f * lastA, -200f, 200f);
            } else {
                // 刚从失锁恢复：接续外推速度，别让重新锁定第一帧速度归零。
                o.pointerVel = clamp(exV, -30f, 30f);
                o.pointerAcc = clamp(exA, -200f, 200f);
            }
            lastA = o.pointerAcc; lastV = o.pointerVel; lastX = px; lastT = nowMs; miss = 0;
            exX = px; exV = o.pointerVel; exA = o.pointerAcc;
            o.pointerX = px; o.pointerConf = 0.95f; o.predicted = false;
        }

        // 5) BAR_FILL：避开上方蓝灰底衬与下方地面浅青，只取 0.745h~0.95h。
        int cy0 = Math.max(Math.min(h - 1, jy1 + 4), (int) (0.745f * h));
        int cy1 = Math.min(h, (int) (0.95f * h));
        if (cy1 - cy0 >= 4) {
            int[] cc = profile(argb, w, h, cy0, cy1, K_CYAN, 0, w);
            int cmax2 = max(cc);
            if (cmax2 > 0) {
                int[] cr = longestRun(where(cc, 0.30f * cmax2), 12);
                if (cr != null) {
                    float denom = Math.max(1f, barNominal * w);
                    o.barFill = clamp((cr[1] - cr[0]) / denom, 0f, 1f);
                }
            }
        }
        return o;
    }

    /** 只校验「这是不是用户框选的那一小块」，不再写死黄-橙-黄顺序。 */
    private static boolean structureOK(int a, int bx, int jy0, int jy1,
                                       int w, int h, float px, boolean hasTrack) {
        int barW = bx - a + 1;
        // 整帧喂法只在 0.052h 的 HUD 细条上量到暖带、且 barW 仅 0.089w；
        // 真 ROI 要么条高足够(紧框)，要么条宽足够(大白背景细条)。
        // 两个条件都不涉及颜色顺序，三种判定形态都能过。
        boolean solidBand = (jy1 - jy0) >= 0.09f * h || barW >= 0.15f * w;
        return jy0 >= 0.30f * h
            && jy1 > jy0 && (jy1 - jy0) >= 0.05f * h && solidBand
            && barW >= 0.06f * w && barW <= 0.92f * w
            && (px >= 0f || hasTrack);
    }

    /** 有橙优先点橙段；整条橙/只有黄则点整条。弹窗、被拒绝时一律不点。 */
    public static boolean shouldTap(Result r, long leadMs) {
        if (r == null || r.reject || r.hold || !r.ok) return false;
        if (r.legacyPointer ? r.pointerConf <= 0f : r.pointerConf < 0.70f) return false;
        if (r.paper == PaperSignal.PAPER_VISIBLE) return false;
        if (r.tapX1 <= r.tapX0) return false;
        float t = leadMs / 1000f;
        float pred = r.legacyPointer
            ? r.pointerX + r.pointerVel * t
            : r.pointerX + r.pointerVel * t + 0.5f * r.pointerAcc * t * t;
        return pred >= r.tapX0 && pred <= r.tapX1;
    }

    /** 填 paper 电平 + 翻转事件；用最长连续米白行带判定。 */
    private void applyPaper(Result o, int paperCnt, int[] rowPaper, int[] rowWarm, int w, int h) {
        float ratio = (float) paperCnt / (w * h);
        o.paperRatio = ratio;

        int bs = -1, be = -1, cs = -1, ce = -1;
        for (int y = 0; y < h; ++y) {
            float rr = (float) rowPaper[y] / w;
            if (rr >= PAPER_ROW_T) {
                if (cs < 0) cs = y;
                ce = y;
            } else if (cs >= 0) {
                if (ce - cs > be - bs) { bs = cs; be = ce; }
                cs = -1;
            }
        }
        if (cs >= 0 && ce - cs > be - bs) { bs = cs; be = ce; }
        int len = bs >= 0 ? be - bs + 1 : 0;
        float band = 0f;
        if (len > 0) {
            int c = 0;
            for (int y = bs; y <= be; ++y) c += rowPaper[y];
            band = (float) c / (len * w);
        }
        int minRows = Math.max(PAPER_MIN_ROWS, Math.round(PAPER_ROWS_FRAC * h));
        // 弹窗纸片会盖住判定条：判定条仍在（下半部横贯的暖色行带）却出现"米白带"，
        // 必是背景/火焰/余温误报。纸片上的橙色装饰在上半部，不算判定条，不抑制正例。
        int[] wi = where(rowWarm, Math.max(1, Math.round(0.12f * w)));
        int[] wr = longestRun(wi, 2);
        boolean barAlive = wr != null
            && (wr[1] - wr[0] + 1) >= 2
            && (wr[0] + wr[1]) / 2f >= 0.40f * h;
        boolean hit = len >= minRows && band >= PAPER_BAND_T && !barAlive;

        if (hit == paperVisible) {
            paperPending = 0;
        } else {
            if (paperPending == 0 || hit != paperPendingVal) {
                paperPendingVal = hit; paperPending = 1;
            } else {
                paperPending++;
            }
            // 已见米白但防抖未翻电平的这帧也挂起，不留误点窗口。
            if (paperPendingVal) o.hold = true;
            if (paperPending >= PAPER_DEBOUNCE) {
                boolean old = paperVisible;
                paperVisible = hit;
                paperPending = 0;
                o.paperEvent = (!old && paperVisible) ? PaperEvent.APPEARED
                             : (old && !paperVisible) ? PaperEvent.DISAPPEARED
                             : PaperEvent.NONE;
                if (o.paperEvent == PaperEvent.DISAPPEARED) {
                    // 清速度基准，否则恢复首帧会拿弹窗前旧位置算提前量。
                    lastX = -1f; lastV = 0f; lastA = 0f; lastT = -1L; miss = 0;
                    exX = -1f; exV = 0f; exA = 0f; lastFrameMs = -1L; prevFrameMs = -1L;
                    stableMode = null; modeCand = BarMode.NORMAL; modeCandCnt = 0;
                    lockY0 = -1f; lockY1 = -1f; yBufN = 0;
                    sVX0 = -1f; sVX1 = -1f;
                }
            }
        }
        o.paper = paperVisible ? PaperSignal.PAPER_VISIBLE : PaperSignal.PAPER_GONE;
    }

    // ===== 内部工具 =====
    private static final int K_WARM = 0, K_ORANGE = 1, K_CYAN = 3, K_BALL = 4, K_HAMMER = 5, K_RING = 6;

    /** 列投影，严格限定 [x0,x1)。GREAT 用 a..bx+1，避免右侧背景橙块抢段。 */
    private static int[] profile(int[] argb, int w, int h, int y0, int y1,
                                 int kind, int x0, int x1) {
        int n = x1 - x0;
        int[] p = new int[n];
        for (int y = y0; y < y1; ++y) {
            int row = y * w;
            for (int i = 0; i < n; ++i) {
                int v = argb[row + x0 + i];
                int r = (v >> 16) & 255, g = (v >> 8) & 255, b = v & 255;
                if (isOverlay(r, g, b)) continue;
                boolean hit;
                switch (kind) {
                    case K_ORANGE:  hit = isOrange(r, g, b); break;
                    case K_CYAN:    hit = isCyan(r, g, b);   break;
                    case K_BALL:    hit = isBall(r, g, b);   break;
                    case K_HAMMER:  hit = isHammer(r, g, b); break;
                    case K_RING:    hit = isRing(r, g, b);   break;
                    default:        hit = isWarm(r, g, b);   break;
                }
                if (hit) p[i]++;
            }
        }
        return p;
    }
    private static int[] rowProfile(int[] argb, int w, int x0, int x1, int kind) {
        int[] p = new int[argb.length / w];
        for (int y = 0; y < p.length; ++y) {
            int row = y * w, c = 0;
            for (int x = x0; x < x1; ++x) {
                int v = argb[row + x];
                int r = (v >> 16) & 255, g = (v >> 8) & 255, b = v & 255;
                if (isOverlay(r, g, b)) continue;
                if (isWarm(r, g, b)) c++;
            }
            p[y] = c;
        }
        return p;
    }
    private static int max(int[] a) { int m = 0; for (int v : a) if (v > m) m = v; return m; }
    private static int[] where(int[] p, float thr) {
        int c = 0; for (int v : p) if (v > thr) c++;
        int[] out = new int[c]; int j = 0;
        for (int i = 0; i < p.length; ++i) if (p[i] > thr) out[j++] = i;
        return out;
    }
    /** 最长连续段，允许 gap 像素断裂（抗 JPEG / 高光切缝）。 */
    private static int[] longestRun(int[] idx, int gap) {
        if (idx == null || idx.length == 0) return null;
        int bs = idx[0], be = idx[0], cs = idx[0], ce = idx[0];
        for (int i = 1; i < idx.length; ++i) {
            int v = idx[i];
            if (v - ce <= gap + 1) ce = v;
            else { if (ce - cs > be - bs) { bs = cs; be = ce; } cs = ce = v; }
        }
        if (ce - cs > be - bs) { bs = cs; be = ce; }
        return new int[]{bs, be};
    }
    private static float clamp(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }

    /** 像素级外接：只把「本帧确实有像素」的列/行包进来，最多容忍 gap 个空列。
     *  记录最后一个命中位置，避免把 gap 容忍吃进的空隙误当成边界。 */
    private static int[] outerRun(int[] p, int[] core, int lo, int gap, int maxExpand) {
        int L = core[0], lastL = L, bad = 0;
        for (int i = 0; i < maxExpand && L > 0; ++i) {
            L--;
            if (p[L] >= lo) { lastL = L; bad = 0; }
            else if (++bad > gap) break;
        }
        L = Math.min(core[0], lastL);
        int R = core[1], lastR = R;
        bad = 0;
        for (int i = 0; i < maxExpand && R < p.length - 1; ++i) {
            R++;
            if (p[R] >= lo) { lastR = R; bad = 0; }
            else if (++bad > gap) break;
        }
        R = Math.max(core[1], lastR);
        return new int[]{L, R};
    }

    /** 组件行投影：限定 [x0,x1)，暖色核心 + 白色轨道都命中；横贯整条才算，局部小球进不来。 */
    private static int[] componentRowProfile(int[] argb, int w, int h, int x0, int x1) {
        int[] p = new int[h];
        for (int y = 0; y < h; ++y) {
            int row = y * w, c = 0;
            for (int x = x0; x < x1; ++x) {
                int v = argb[row + x];
                int r = (v >> 16) & 255, g = (v >> 8) & 255, b = v & 255;
                if (isOverlay(r, g, b)) continue;
                if (isWarm(r, g, b) || isTrack(r, g, b)) c++;
            }
            p[y] = c;
        }
        return p;
    }
    private static int[] componentColProfile(int[] argb, int w, int h, int y0, int y1) {
        int[] p = new int[w];
        for (int x = 0; x < w; ++x) {
            int c = 0;
            for (int y = y0; y < y1; ++y) {
                int v = argb[y * w + x];
                int r = (v >> 16) & 255, g = (v >> 8) & 255, b = v & 255;
                if (isOverlay(r, g, b)) continue;
                if (isWarm(r, g, b) || isTrack(r, g, b)) c++;
            }
            p[x] = c;
        }
        return p;
    }
    /** 组件外接：从核心向上下各自扩到最后一个命中，容忍 gap 空洞，范围独立限幅。 */
    private static int[] componentRun(int[] p, int[] core, int lo, int gap, int upLim, int dnLim) {
        int L = core[0], lastL = L, bad = 0;
        for (int i = 0; i < upLim && L > 0; ++i) {
            L--;
            if (p[L] >= lo) { lastL = L; bad = 0; }
            else if (++bad > gap) break;
        }
        L = Math.min(core[0], lastL);
        int R = core[1], lastR = R;
        bad = 0;
        for (int i = 0; i < dnLim && R < p.length - 1; ++i) {
            R++;
            if (p[R] >= lo) { lastR = R; bad = 0; }
            else if (++bad > gap) break;
        }
        R = Math.max(core[1], lastR);
        return new int[]{L, R};
    }

    private static float medianN(float[] v, int n) {
        float[] t = new float[n];
        System.arraycopy(v, 0, t, 0, n);
        for (int i = 1; i < n; ++i) {
            float k = t[i]; int j = i - 1;
            while (j >= 0 && t[j] > k) { t[j + 1] = t[j]; j--; }
            t[j + 1] = k;
        }
        return t[n / 2];
    }

    private static float median3(float[] v, int n) {
        if (n <= 0) return 0f;
        if (n == 1) return v[0];
        if (n == 2) return 0.5f * (v[0] + v[1]);
        float a = v[0], b = v[1], c = v[2];
        return Math.max(Math.min(a, b), Math.min(Math.max(a, b), c));
    }

    /** 失锁增量外推：每帧按真实帧间隔步进，匀速+加速度；撞到框边折返（判定线往复扫描）。
     *  窗口 12 帧，conf 递减但始终 >0，绘制层持续画线，不会"愣在原地"。
     *  长期外推 conf=0.55 会被 shouldTap 挡住，只用于视觉跟随，不用于点击。 */
    private void stepExtrapolation(Result o, long nowMs) {
        if (exX < 0f) {
            o.pointerConf = 0f; o.pointerAcc = 0f;
            return;
        }
        float dt = (prevFrameMs >= 0L)
            ? clamp((nowMs - prevFrameMs) / 1000f, 0f, 0.10f) : 0.017f;
        if (dt <= 0f) dt = 0.017f;
        // 真实扫描是正弦，恒定加速度只在折返前一小段成立。超过 3 帧后
        // 让加速度快速衰减、速度收敛，外推退化成缓慢匀速，避免来回乱跳。
        if (miss > 3) { exA *= 0.55f; exV = clamp(exV * 0.96f, -8f, 8f); }
        exX += exV * dt + 0.5f * exA * dt * dt;
        exV += exA * dt;
        if (exX < 0f) { exX = -exX; exV = -exV * 0.85f; exA = 0f; }
        else if (exX > 1f) { exX = 2f - exX; exV = -exV * 0.85f; exA = 0f; }
        exX = clamp(exX, 0f, 1f);
        exV = clamp(exV, -12f, 12f);
        o.pointerX = exX; o.pointerVel = exV; o.pointerAcc = exA;
        // conf 始终 >0：绘制层一直画线，绝不"愣在原地"。低置信只用于视觉，
        // shouldTap 门槛 0.70 挡住长期外推，不会误点。
        o.pointerConf = (miss <= 3) ? 0.70f : (miss <= 10 ? 0.55f : 0.35f);
        o.predicted = true;
    }

    private Result predict(Result o, long nowMs) {
        if (legacyPointer) return legacyPredict(o, nowMs);
        stepExtrapolation(o, nowMs);
        return o;
    }

    /** 2.0 首版原样：遮住 ≤2 帧按 lastX+lastV*dt 一阶外推，conf=0.60；超过交 WAIT。 */
    private Result legacyPredict(Result o, long nowMs) {
        if (lastX >= 0f && miss <= 2 && lastT >= 0L) {
            float dt = Math.max(0f, (nowMs - lastT) / 1000f);
            o.pointerX = clamp(lastX + lastV * dt, 0f, 1f);
            o.pointerConf = 0.60f;
            o.pointerVel = lastV;
            o.pointerAcc = 0f;
            o.predicted = true;
        } else {
            if (lastX >= 0f) o.pointerX = lastX;   // 只是不跳回 x=0，不改变识别
            o.pointerConf = 0f; o.pointerAcc = 0f;
        }
        return o;
    }

    /** 一次标定：当前框内应显示满宽时间条。返回 亮青最长连续段宽 / 框宽；量不出返回 0。 */
    public static float measureBarNominal(int[] argb, int w, int h) {
        if (argb == null || argb.length < w * h || w < 8 || h < 8) return 0f;
        int y0 = Math.max(0, (int) (0.745f * h));
        int y1 = Math.min(h, (int) (0.95f * h));
        if (y1 - y0 < 4) return 0f;
        int[] p = profile(argb, w, h, y0, y1, K_CYAN, 0, w);
        int m = max(p);
        if (m <= 0) return 0f;
        int[] r = longestRun(where(p, 0.30f * m), 12);
        if (r == null) return 0f;
        return clamp((float) (r[1] - r[0]) / w, 0.05f, 1f);
    }
}
