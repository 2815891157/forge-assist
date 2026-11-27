package com.forge.assist;

/**
 * 判定条 / 判定线识别引擎（真机录屏版）。
 *
 * 与旧版的根本区别：真机每次敲击都会在金环下方爆出约半秒的橙黄火焰特效，
 * 它和判定条黄段、橙段几乎同色，且横跨「条上方（判定线搜索区）」与「条内」。
 * 旧版用暖色总量找判定线、用暖色行剖面定条带，会被火焰拽偏、把色块染乱。
 *
 * 本版按真实录屏里可稳定复现的四条几何/颜色事实重写：
 *  1) 判定条是白色胶囊描边：横贯画面的上下两条亮白行，用它定 jy0/jy1；
 *     描边整条消失 = 选卡/结算过场（全片 367 帧，3 段）。
 *  2) 金环是「奶油金」：r>195,g>180,b>120（b 明显高）。火焰橙 b<110、
 *     火焰亮黄 b≈105、条黄 b≈104 全部被排除，不需要任何时序或外推。
 *  3) 色块只在条带中央几行按列投票：火焰主体在条上方，条内零散火星
 *     因不满半高被滤掉，黄-橙-黄 / 全橙边界能稳定还原。
 *  4) 位置一律取「响应段几何中点」，不做亮度加权，不受方向性打光影响。
 *
 * 仍然只认本帧真实观测：检不到就 pointerX=-1 + hold/reject，不递推旧位置、
 * 不做任何提前量推算、不绘制任何东西。所有坐标都相对当帧裁图，不写死比例。
 */
public final class RoiEngine {

    public enum PaperSignal { PAPER_VISIBLE, PAPER_GONE }
    public enum PaperEvent  { NONE, APPEARED, DISAPPEARED }
    public enum BarMode     { NORMAL, FULL_ORANGE, YELLOW_ONLY }

    public static final class Result {
        public boolean ok;
        public boolean hold;
        public boolean reject;
        public BarMode barMode;
        public float[] zoneType;
        public float[] zoneX0;
        public float[] zoneX1;
        public float greatX0, greatX1, greatW;
        public float tapX0, tapX1;
        public float judgeY0, judgeY1;
        public float pointerX;
        public float pointerConf;
        public float pointerVel;
        public float pointerAcc;
        public long   sampleMs;
        public boolean predicted;
        public float barFill;
        public PaperSignal paper;
        public PaperEvent  paperEvent;
        public float       paperRatio;

        Result() {
            zoneType = new float[3]; zoneX0 = new float[3]; zoneX1 = new float[3];
            barMode = BarMode.NORMAL;
            paper = PaperSignal.PAPER_GONE;
            paperEvent = PaperEvent.NONE;
            pointerX = -1f;
        }
    }

    // ---------------- 颜色谓词（真机采样所得） ----------------

    /** 纯色调试线：与 CaptureService.scrubDebugColors 的五个谓词逐字对齐。 */
    private static boolean isOverlay(int r, int g, int b) {
        return (r > 230 && g < 60 && b < 60) ||
               (g > 230 && r < 60 && b < 60) ||
               (r > 225 && g > 225 && b < 60) ||
               (r > 200 && b > 200 && g < 80) ||
               (g > 225 && b > 225 && r < 60);
    }

    /** 白色胶囊描边：横贯画面的上下两条亮白线。 */
    private static boolean isOutline(int r, int g, int b) {
        return r > 225 && g > 225 && b > 215;
    }

    /**
     * 金环（判定线）专用：奶油金，b 通道明显高。
     * 实测：金环 (251,242,190) / (214,200,147) 命中；
     *       火焰橙 (217,145,9)、火焰亮黄 (253,232,105)、条黄 (252,234,104) 全部不命中。
     */
    private static boolean isGold(int r, int g, int b) {
        return r > 195 && g > 180 && b > 120 && b < 220
            && r > b + 35 && g > b + 25;
    }

    /** 橙色：条内橙区与敲击火焰共用（火焰靠几何/位置排除，不靠颜色）。 */
    private static boolean isOrange(int r, int g, int b) {
        return r > 205 && g > 80 && g < 205 && b < 110 && r > g + 30;
    }

    /** 条内黄段。 */
    private static boolean isYellow(int r, int g, int b) {
        return r > 225 && g > 195 && b < 140 && r > b + 85;
    }

    /** 青色充能条。 */
    private static boolean isCyan(int r, int g, int b) {
        return g > r + 18 && b > r + 6 && g > 140 && b > 120;
    }

    /** 纸张/结算面板的米色。 */
    private static boolean isPaper(int r, int g, int b) {
        int d = r - b;
        return d >= 12 && d <= 85 && r > 140 && g > 125 && b > 100
            && r < 250 && g < 250 && Math.abs(r - g) < 45 && g > b + 3;
    }

    private static final int PAPER_DEBOUNCE = 2;

    private final float barNominal;

    // 观测差分：只作输出，绝不用于推算位置
    private float lastX = -1f, lastV = 0f;
    private long  lastT = -1L;
    private float exV = 0f, exA = 0f;
    private final float[] velHist = new float[3];
    private int velN = 0;

    private BarMode stableMode = null;
    private BarMode modeCand = BarMode.NORMAL;
    private int modeCandCnt = 0;
    private int lastGa = -1, lastGb = -1;
    private int frameNo = 0, lastOrangeFrame = -100;
    private int lastWhiteHoldFrame = -100;

    private boolean paperVisible = false;
    private int paperPending = 0;
    private boolean paperPendingVal = false;

    public RoiEngine(float barNominal) {
        this.barNominal = barNominal <= 0 ? 0.52f : barNominal;
    }

    public void reset() {
        lastX = -1f; lastV = 0f; lastT = -1L;
        exV = 0f; exA = 0f; velN = 0;
        stableMode = null; modeCand = BarMode.NORMAL; modeCandCnt = 0;
        lastGa = -1; lastGb = -1;
        frameNo = 0; lastOrangeFrame = -100; lastWhiteHoldFrame = -100;
        paperVisible = false; paperPending = 0; paperPendingVal = false;
    }

    public PaperSignal currentPaper() {
        return paperVisible ? PaperSignal.PAPER_VISIBLE : PaperSignal.PAPER_GONE;
    }

    // ---------------- 主入口 ----------------

    public Result feed(int[] argb, int w, int h, long nowMs) {
        Result o = new Result();
        o.sampleMs = nowMs;
        frameNo++;
        if (argb == null || argb.length < w * h || w < 8 || h < 8) {
            o.paper = currentPaper();
            return o;
        }

        // ① 一次全帧扫描：白色描边行剖面 + 条上方奶油金列剖面 + 纸色计数
        int[] rowOutline = new int[h];
        int[] goldTop    = new int[w];
        int paperCnt = 0;
        long goldTotal = 0L;
        for (int y = 0; y < h; ++y) {
            int row = y * w;
            for (int x = 0; x < w; ++x) {
                int p = argb[row + x];
                int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                if (isOverlay(r, g, b)) continue;
                if (isOutline(r, g, b)) rowOutline[y]++;
                if (isPaper(r, g, b)) paperCnt++;
            }
        }
        o.paperRatio = (float) paperCnt / (w * h);

        // ② 定条带：横贯白描边的最上/最下一行；描边消失 = 选卡过场
        int jy0 = -1, jy1 = -1;
        int whiteThr = Math.max(4, Math.round(0.45f * w));
        for (int y = 0; y < h; ++y) {
            if (rowOutline[y] >= whiteThr) {
                if (jy0 < 0) jy0 = y;
                jy1 = y + 1;
            }
        }
        if (jy0 < 0 || jy1 - jy0 < Math.max(6, Math.round(0.18f * h))) {
            jy0 = -1; jy1 = -1;
        }

        // 条内必须有成片的黄/橙，才算真的判定条（挡住选卡界面里的火焰特效白边）
        boolean barAlive = false;
        if (jy0 >= 0) {
            int ya = jy0 + Math.max(2, Math.round(0.15f * (jy1 - jy0)));
            int yb = jy1 - Math.max(2, Math.round(0.15f * (jy1 - jy0)));
            int warmCols = 0;
            for (int x = 0; x < w; ++x) {
                int n = 0;
                for (int y = ya; y < yb; ++y) {
                    int p = argb[y * w + x];
                    int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                    if (isOrange(r, g, b) || isYellow(r, g, b)) n++;
                }
                if (n >= Math.max(2, 0.5f * (yb - ya))) warmCols++;
            }
            barAlive = warmCols >= Math.max(3, Math.round(0.08f * w));
        }

        // ③ 过场消抖：条消失即 hold，不检测、不点击
        boolean hit = !barAlive;
        applyPaper(o, hit);
        if (o.paper == PaperSignal.PAPER_VISIBLE || o.hold) {
            o.hold = true;
            return o;
        }
        if (jy0 < 0) return degrade(o);

        o.judgeY0 = (float) jy0 / h;
        o.judgeY1 = (float) jy1 / h;

        // ④ 判定线：只在条上方搜奶油金，火焰/条黄全被颜色谓词挡掉
        int top = Math.max(4, jy0 - 2);
        for (int y = 0; y < top; ++y) {
            int row = y * w;
            for (int x = 0; x < w; ++x) {
                int p = argb[row + x];
                int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                if (isOverlay(r, g, b)) continue;
                if (isGold(r, g, b)) { goldTop[x]++; goldTotal++; }
            }
        }
        float[] det = detectPointer(goldTop, goldTotal, w, top);
        updateTrack(o, det, nowMs);

        // ⑤ 色块：条带中央行按列投票，零散火星因不满半高被滤掉
        int ya = jy0 + Math.max(2, Math.round(0.15f * (jy1 - jy0)));
        int yb = jy1 - Math.max(2, Math.round(0.15f * (jy1 - jy0)));
        int vh = Math.max(2, yb - ya);
        int[] oc = new int[w], yc = new int[w];
        for (int y = ya; y < yb; ++y) {
            int row = y * w;
            for (int x = 0; x < w; ++x) {
                int p = argb[row + x];
                int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                if (isOverlay(r, g, b)) continue;
                if (isOrange(r, g, b)) oc[x]++;
                else if (isYellow(r, g, b)) yc[x]++;
            }
        }
        int need = Math.max(2, Math.round(0.5f * vh));
        int a = -1, bx = -1;
        for (int x = 0; x < w; ++x) {
            if (oc[x] + yc[x] >= need) { if (a < 0) a = x; bx = x; }
        }
        if (a < 0 || bx - a < Math.max(3, Math.round(0.03f * w))) return degrade(o);
        int barW = bx - a + 1;

        int[] orangeHit = new int[w];
        for (int x = 0; x < w; ++x) orangeHit[x] = oc[x] >= need ? 1 : 0;
        int[] orun = longestRun(orangeHit, Math.max(2, Math.round(0.01f * w)));
        if (orun != null && orun[1] - orun[0] + 1 < Math.max(3, Math.round(0.035f * barW))) orun = null;

        int ga = a, gb = a, ta = a, tb = bx + 1;
        BarMode mode;
        if (orun == null) {
            boolean recentOrange = frameNo - lastOrangeFrame < 20;
            if (recentOrange && lastGa >= 0 && lastGb > lastGa) {
                ga = lastGa; gb = lastGb; ta = ga; tb = gb;
                mode = BarMode.NORMAL;
            } else {
                mode = BarMode.YELLOW_ONLY;
            }
        } else {
            ga = orun[0]; gb = orun[1] + 1;
            lastOrangeFrame = frameNo; lastGa = ga; lastGb = gb;
            if ((gb - ga) >= 0.60f * barW) {
                mode = BarMode.FULL_ORANGE; ta = a; tb = bx + 1;
            } else {
                mode = BarMode.NORMAL; ta = ga; tb = gb;
            }
        }

        // ⑥ 结构校验：只认本帧真实观测，不用任何整帧比例假设
        if (!structureOK(a, bx, jy0, jy1, w, det[0])) {
            o.reject = true; o.hold = true; o.ok = false;
            return o;
        }

        // 模式切换需连续 2 帧一致（防火焰单帧把橙区染没）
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
        o.tapX0 = (float) ca / w;
        o.tapX1 = (float) cb / w;
        if (frameNo - lastWhiteHoldFrame < 4) o.tapX1 = o.tapX0;

        o.greatX0 = (float) ga / w;
        o.greatX1 = (float) gb / w;
        o.greatW  = o.greatX1 - o.greatX0;
        if (eff == BarMode.YELLOW_ONLY) {
            o.greatX0 = 0f; o.greatX1 = 0f; o.greatW = 0f;
            for (int i = 0; i < 3; ++i) {
                o.zoneType[i] = 1;
                o.zoneX0[i] = (float) a / w;
                o.zoneX1[i] = (float) (bx + 1) / w;
            }
        } else if (eff == BarMode.FULL_ORANGE) {
            for (int i = 0; i < 3; ++i) {
                o.zoneType[i] = 0;
                o.zoneX0[i] = (float) a / w;
                o.zoneX1[i] = (float) (bx + 1) / w;
            }
        } else {
            o.zoneType[0] = 1; o.zoneX0[0] = (float) a / w;      o.zoneX1[0] = o.greatX0;
            o.zoneType[1] = 0; o.zoneX0[1] = o.greatX0;          o.zoneX1[1] = o.greatX1;
            o.zoneType[2] = 1; o.zoneX0[2] = o.greatX1;          o.zoneX1[2] = (float) (bx + 1) / w;
        }

        // ⑦ 青色充能条：从条下沿往下找，不写死 0.745*h / 0.95*h
        int cy0 = Math.min(h - 1, jy1 + Math.max(2, Math.round(0.10f * (jy1 - jy0))));
        if (h - cy0 >= 4) {
            int[] cc = new int[w];
            for (int y = cy0; y < h; ++y) {
                int row = y * w;
                for (int x = 0; x < w; ++x) {
                    int p = argb[row + x];
                    int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                    if (!isOverlay(r, g, b) && isCyan(r, g, b)) cc[x]++;
                }
            }
            int m = max(cc);
            if (m > 0) {
                int[] hit2 = new int[w];
                for (int x = 0; x < w; ++x) hit2[x] = cc[x] >= 0.30f * m ? 1 : 0;
                int[] cr = longestRun(hit2, 12);
                if (cr != null) {
                    o.barFill = clamp((cr[1] - cr[0]) / Math.max(1f, barNominal * w), 0f, 1f);
                }
            }
        }
        return o;
    }

    // ---------------- 判定线 ----------------

    /**
     * 由「条上方奶油金」列剖面定位金环：最长响应段的几何中点。
     * 火焰橙/亮黄、条黄都不进这个剖面，所以不需要任何火焰掩码或时序平滑。
     */
    private static float[] detectPointer(int[] col, long goldTotal, int w, int top) {
        float[] out = new float[]{-1f, 0f};
        if (goldTotal < Math.max(16L, Math.round(0.0005f * w * top))) return out;

        // 不做平滑：真机金环下方那条细黄竖线才是判定线的真实投影，
        // 平滑 + 大 gap 会把竖线和环右弧连成一片，选中偏右的段（实测偏 ~63px）。
        // 原始列响应 + 小 gap 取最长段，落到竖线上，且不受方向性打光影响。
        float pk = 0f;
        for (int x = 0; x < w; ++x) if (col[x] > pk) pk = col[x];
        if (pk < 2f) return out;

        float thr = Math.max(2f, 0.45f * pk);
        int gap = Math.max(2, Math.round(0.003f * w));
        int[] hit = new int[w];
        for (int x = 0; x < w; ++x) hit[x] = col[x] > thr ? 1 : 0;
        int[] run = longestRun(hit, gap);
        if (run == null) return out;
        int segW = run[1] - run[0] + 1;
        if (segW < Math.max(2, Math.round(0.008f * w))
                || segW > Math.max(6, Math.round(0.16f * w))) return out;

        // 位置 = 响应段几何中点，不做亮度加权；置信度只作输出，>0 即可。
        float conf = clamp(pk / Math.max(1f, 0.5f * top), 0.05f, 1f);
        out[0] = clamp((run[0] + run[1]) * 0.5f / w, 0f, 1f);
        out[1] = conf;
        return out;
    }

    /** 只接受本帧真实观测：有观测输出观测值，没观测全置无效，绝不递推旧位置。 */
    private void updateTrack(Result o, float[] det, long nowMs) {
        boolean got = det != null && det[0] >= 0f && det[1] > 0f;
        if (!got) {
            lastX = -1f; lastV = 0f; lastT = -1L; exV = 0f; exA = 0f; velN = 0;
            o.pointerX = -1f; o.pointerConf = 0f;
            o.pointerVel = 0f; o.pointerAcc = 0f;
            return;
        }
        float obs = det[0];
        if (lastX >= 0f && lastT >= 0L && nowMs > lastT) {
            float elapsed = Math.max(1f / 240f, (nowMs - lastT) / 1000f);
            float vObs = (obs - lastX) / elapsed;
            velHist[velN % 3] = vObs; velN++;
            float vSm = median3(velHist, Math.min(velN, 3));
            float aObs = clamp((vSm - lastV) / elapsed, -25f, 25f);
            exV = 0.55f * exV + 0.45f * vSm;
            exA = clamp(0.5f * exA + 0.5f * aObs, -25f, 25f);
            lastV = vSm;
        } else {
            exV = 0f; exA = 0f; lastV = 0f; velN = 0;
        }
        lastX = obs; lastT = nowMs;
        o.pointerX = obs;
        o.pointerConf = det[1];
        o.pointerVel = exV;
        o.pointerAcc = exA;
    }

    private static Result degrade(Result o) {
        o.ok = false; o.hold = true;
        return o;
    }

    private static boolean structureOK(int a, int bx, int jy0, int jy1, int w, float px) {
        int barW = bx - a + 1;
        int bandH = jy1 - jy0;
        return jy0 >= 0 && jy1 > jy0 && bandH >= 2
            && barW >= 3 && barW <= w && barW >= bandH
            && px >= 0f;
    }

    /** 只认本帧观测位置；leadMs 保留签名兼容，不做任何提前量推算。 */
    public static boolean shouldTap(Result r, long leadMs) {
        if (r == null || r.reject || r.hold || !r.ok) return false;
        if (r.paper == PaperSignal.PAPER_VISIBLE) return false;
        if (r.tapX1 <= r.tapX0) return false;
        if (r.pointerX < 0f || Float.isNaN(r.pointerX)) return false;
        return r.pointerX >= r.tapX0 && r.pointerX <= r.tapX1;
    }

    private void applyPaper(Result o, boolean hit) {
        if (hit == paperVisible) {
            paperPending = 0;
        } else {
            if (paperPending == 0 || hit != paperPendingVal) {
                paperPendingVal = hit; paperPending = 1;
            } else {
                paperPending++;
            }
            if (paperPendingVal) o.hold = true;
            if (paperPending >= PAPER_DEBOUNCE) {
                boolean old = paperVisible;
                paperVisible = hit;
                paperPending = 0;
                o.paperEvent = (!old && paperVisible) ? PaperEvent.APPEARED
                             : (old && !paperVisible) ? PaperEvent.DISAPPEARED
                             : PaperEvent.NONE;
                if (o.paperEvent == PaperEvent.DISAPPEARED) {
                    lastX = -1f; lastV = 0f; lastT = -1L; exV = 0f; exA = 0f; velN = 0;
                    stableMode = null; modeCand = BarMode.NORMAL; modeCandCnt = 0;
                    lastGa = -1; lastGb = -1; lastOrangeFrame = -100;
                    lastWhiteHoldFrame = frameNo;
                }
            }
        }
        o.paper = paperVisible ? PaperSignal.PAPER_VISIBLE : PaperSignal.PAPER_GONE;
    }

    // ---------------- 工具 ----------------

    private static int[] longestRun(int[] idx, int gap) {
        int bs = -1, be = -1, cs = -1, ce = -1;
        for (int x = 0; x < idx.length; ++x) {
            if (idx[x] > 0) {
                if (cs < 0) { cs = ce = x; }
                else if (x - ce <= gap + 1) { ce = x; }
                else {
                    if (ce - cs > be - bs) { bs = cs; be = ce; }
                    cs = ce = x;
                }
            }
        }
        if (cs >= 0 && ce - cs > be - bs) { bs = cs; be = ce; }
        return bs < 0 ? null : new int[]{bs, be};
    }

    private static int max(int[] a) {
        int m = 0;
        for (int v : a) if (v > m) m = v;
        return m;
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static float median3(float[] v, int n) {
        if (n <= 0) return 0f;
        if (n == 1) return v[0];
        if (n == 2) return 0.5f * (v[0] + v[1]);
        float a = v[0], b = v[1], c = v[2];
        return Math.max(Math.min(a, b), Math.min(Math.max(a, b), c));
    }

    /** 标定：满宽青条占裁图宽的比例。同样靠白描边定位，不写死行比例。 */
    public static float measureBarNominal(int[] argb, int w, int h) {
        if (argb == null || argb.length < w * h || w < 8 || h < 8) return 0f;
        int jy1 = -1;
        int whiteThr = Math.max(4, Math.round(0.45f * w));
        for (int y = h - 1; y >= 0; --y) {
            int c = 0;
            for (int x = 0; x < w; ++x) {
                int p = argb[y * w + x];
                int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                if (isOutline(r, g, b)) c++;
            }
            if (c >= whiteThr) { jy1 = y + 1; break; }
        }
        int y0 = jy1 > 0 ? Math.min(h - 1, jy1 + 2) : 0;
        if (h - y0 < 4) return 0f;
        int[] p = new int[w];
        for (int y = y0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                int v = argb[y * w + x];
                int r = (v >> 16) & 255, g = (v >> 8) & 255, b = v & 255;
                if (!isOverlay(r, g, b) && isCyan(r, g, b)) p[x]++;
            }
        }
        int m = max(p);
        if (m <= 0) return 0f;
        int[] hit = new int[w];
        for (int x = 0; x < w; ++x) hit[x] = p[x] >= 0.30f * m ? 1 : 0;
        int[] r = longestRun(hit, 12);
        if (r == null) return 0f;
        return clamp((float) (r[1] - r[0]) / w, 0.05f, 1f);
    }
}
