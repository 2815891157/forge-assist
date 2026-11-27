package com.forge.assist;

public final class RoiEngine {

    public enum PaperSignal { PAPER_VISIBLE, PAPER_GONE }
    
    public enum PaperEvent { NONE, APPEARED, DISAPPEARED }
    
    public enum BarMode { NORMAL, FULL_ORANGE, YELLOW_ONLY }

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

    private static boolean isOverlay(int r, int g, int b) {
        return (r > 230 && g < 60 && b < 60) ||
               (g > 230 && r < 60 && b < 60) ||
               (r > 225 && g > 225 && b < 60) ||
               (r > 200 && b > 200 && g < 80) ||
               (g > 225 && b > 225 && r < 60);
    }
    
    private static boolean isWarm(int r, int g, int b) {
        return r > 170 && g > 110 && b < 140 && r > b + 50;
    }
    private static boolean isOrange(int r, int g, int b) {
        return r > 200 && g > 110 && g < 190 && b < 100 && r > g + 55;
    }
    private static boolean isBall(int r, int g, int b) {
        return r > 190 && g > 165 && b < 190 && r > b + 40;
    }
    
    private static boolean isHammer(int r, int g, int b) {
        int mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
        return mn > 160 && (mx - mn) < 62 && r >= b - 6 && b > 120;
    }
    
    private static boolean isRing(int r, int g, int b) {
        return r > 185 && g > 155 && b > 105 && b < 205 && r > b + 22 && g > b + 6;
    }
    private static boolean isCyan(int r, int g, int b) {
        return g > r + 18 && b > r + 6 && g > 140 && b > 120;
    }

    private static boolean isWhiteMask(int r, int g, int b) {
        int mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
        return mn > 185 && (mx - mn) < 40;
    }

    private static boolean isTrack(int r, int g, int b) {
        int mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
        return mn > 135 && (mx - mn) < 80 && b <= r + 14 && r > 130 && g > 130;
    }

    private static boolean isPaper(int r, int g, int b) {
        int d = r - b;
        return d >= 12 && d <= 85
            && r > 140 && g > 125 && b > 100
            && r < 250 && g < 250
            && Math.abs(r - g) < 45
            && g > b + 3;
    }

    private static final float PAPER_ROW_T     = 0.20f;
    private static final float PAPER_BAND_T    = 0.40f;
    private static final float PAPER_ROWS_FRAC = 0.05f;
    private static final int   PAPER_MIN_ROWS  = 8;
    private static final int   PAPER_DEBOUNCE  = 2;   

    private final float barNominal;
    private float lastX = -1f, lastV = 0f;
    private long lastT = -1L;
    private int miss = 0;
    
    private BarMode stableMode = null;
    private BarMode modeCand = BarMode.NORMAL;
    private int modeCandCnt = 0;
    private float lastA = 0f;                 

    // exX 只保存本帧真实观测；exV/exA 为观测差分，仅作输出，不用于推算位置
    private float exX = -1f, exV = 0f, exA = 0f;
    private long lastFrameMs = -1L, prevFrameMs = -1L;
    private final float[] velHist = new float[3];
    private int velN = 0;
    private int lastBandY0 = -1;   // 上一帧条带上沿，用于自适应界定指针搜索区

    private float lockY0 = -1f, lockY1 = -1f;
    private final float[] yBuf0 = new float[8], yBuf1 = new float[8];
    private int yBufN = 0;
    
    private int frameNo = 0, lastOrangeFrame = -100;
    private int lastGa = -1, lastGb = -1;
    private int lastWhiteHoldFrame = -100;
    
    private float sVX0 = -1f, sVX1 = -1f;
    private boolean paperVisible = false;
    private int paperPending = 0;
    private boolean paperPendingVal = false;

    public RoiEngine(float barNominal) {
        this.barNominal = barNominal <= 0 ? 0.52f : barNominal;
    }

    public void reset() {
        exX = -1f; exV = 0f; exA = 0f; lastFrameMs = -1L; prevFrameMs = -1L;
        lastX = -1f; lastV = 0f; lastA = 0f; lastT = -1L; miss = 0;
        lastBandY0 = -1; velN = 0;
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

    public Result feed(int[] argb, int w, int h, long nowMs) {
        Result o = new Result();
        o.sampleMs = nowMs;
        frameNo++;
        if (lastFrameMs < 0L) lastFrameMs = nowMs - 17L;
        prevFrameMs = lastFrameMs;
        lastFrameMs = nowMs;
        if (argb == null || argb.length < w * h || w < 8 || h < 8) {
            o.paper = currentPaper();   
            return o;
        }

        int warmCnt = 0, paperCnt = 0, sum = 0;
        int[] rowPaper = new int[h];
        int[] rowWhite = new int[h];
        for (int y = 0; y < h; ++y) {
            int row = y * w;
            for (int x = 0; x < w; ++x) {
                int p = argb[row + x];
                int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                sum += r + g + b;
                if (isOverlay(r, g, b)) continue;
                if (isWarm(r, g, b)) warmCnt++;
                if (isPaper(r, g, b)) { paperCnt++; rowPaper[y]++; }
                if (isWhiteMask(r, g, b)) rowWhite[y]++;
            }
        }
        float meanBrightness = sum / (3f * w * h);

        // ① 先在本帧内定出判定条带：只靠暖色行剖面的相对峰值，不假设条在画面哪一行。
        int[] rpAll = rowProfile(argb, w, 0, w, 0);
        int rmaxAll = max(rpAll);
        int[] rrun = null;
        if (rmaxAll >= Math.max(4, (int) (0.03f * w))) {
            rrun = longestRun(where(rpAll, 0.30f * rmaxAll), 2);
            if (rrun != null && rrun[1] - rrun[0] + 1 < 2) rrun = null;
        }
        int jy0 = -1, jy1 = -1, bandH = 0;
        if (rrun != null) {
            jy0 = rrun[0]; jy1 = rrun[1] + 1; bandH = jy1 - jy0;
            lastBandY0 = jy0;
        }

        // ② 判定线搜索区上界 = 本帧条带上沿；定条失败退到上一帧，再不行扫全高。
        //    不再写死 0.62*h 之类的比例。
        int ptrY1;
        if (jy0 > 0) ptrY1 = Math.max(8, jy0 - 2);
        else if (lastBandY0 > 0) ptrY1 = Math.max(8, lastBandY0 - 2);
        else ptrY1 = h;
        float[] det = detectPointer(argb, w, h, Math.min(ptrY1, h));
        updateTrack(o, det, nowMs);

        // ③ 过场检测：条是否还活着由「本帧是否定出条带」直接给出，不用绝对行位置。
        applyPaper(o, paperCnt, rowPaper, w, h, rrun != null);

        if (o.paper == PaperSignal.PAPER_VISIBLE || o.hold) {
            o.hold = true;
            return o;
        }

        int wb = 0, wcur = 0;
        for (int y = 0; y < h; ++y) {
            if ((float) rowWhite[y] / w > 0.45f) { if (++wcur > wb) wb = wcur; }
            else wcur = 0;
        }
        if (wb >= Math.max(12, Math.round(0.20f * h))) {
            o.hold = true;
            lastWhiteHoldFrame = frameNo;
            return o;
        }

        if ((float) warmCnt / (w * h) < 0.002f && meanBrightness < 110f) {
            o.hold = true;
            return o;
        }

        if (rrun == null) return degrade(o);

        int[] cp = profile(argb, w, h, jy0, jy1, K_WARM, 0, w);
        int cmax = max(cp);
        if (cmax <= 0) return degrade(o);
        int[] run = longestRun(where(cp, 0.25f * cmax), 3);
        if (run == null || run[1] - run[0] + 1 < 3) return degrade(o);
        int a = run[0], bx = run[1];
        int barW = bx - a + 1;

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
        int gva = a, gvb = a;                          
        BarMode mode;
        if (orun == null) {

            boolean recentOrange = frameNo - lastOrangeFrame < 20;
            boolean orangeTrace = omax >= 2;
            if ((recentOrange || orangeTrace) && lastGa >= 0 && lastGb > lastGa) {
                ga = lastGa; gb = lastGb;
                gva = ga; gvb = gb;
                mode = BarMode.NORMAL;
            } else {
                mode = BarMode.YELLOW_ONLY;             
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

        float px = det[0];   // 本帧判定线观测位置：>=0 表示检测成功

        if (!structureOK(a, bx, jy0, jy1, w, h, px)) {
            o.reject = true; o.hold = true; o.ok = false;
            
            sVX0 = -1f; sVX1 = -1f;
            return o;
        }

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

        // 青条窗口从条下沿起算、大小随条高缩放，不再写死 0.745*h / 0.95*h
        int cy0 = Math.min(h - 1, jy1 + Math.max(2, (int) (0.10f * bandH)));
        int cy1 = h;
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

    /**
     * 判定线检测：只认金环(isRing) + 环内亮球(isBall)，不再把白色轮廓(isHammer)算进来。
     * y1 = 本帧条带上沿，由调用方自适应给出；取「最强峰」而非「最长连通段」，
     * 置信度用 峰/(峰-背景) 的相对突出度，与搜索区高度、裁图留白都无关。
     * 返回 {归一化 x, 置信度}；无观测返回 {-1, 0}。
     */
    private static float[] detectPointer(int[] argb, int w, int h, int y1) {
        float[] out = new float[]{-1f, 0f};
        y1 = Math.max(8, Math.min(y1, h));
        int[] ringCol = new int[w];
        int[] ballCol = new int[w];
        long ringTotal = 0L;
        for (int y = 0; y < y1; ++y) {
            int row = y * w;
            for (int x = 0; x < w; ++x) {
                int v = argb[row + x];
                int r = (v >> 16) & 255, g = (v >> 8) & 255, b = v & 255;
                if (isOverlay(r, g, b)) continue;
                if (isRing(r, g, b)) { ringCol[x] += 2; ringTotal++; }
                else if (isBall(r, g, b)) ballCol[x] += 1;
            }
        }
        // 金环像素密度太低 = 判定线不在裁图内（只框了判定条）或被遮挡。
        // 用「占搜索区的比例」而不是绝对像素数，换分辨率/换裁图形状都成立；
        // 此时直接判无观测，绝不拿静态金色装饰或白色轮廓凑一个假位置。
        if (ringTotal < Math.max(24L, Math.round(0.004f * w * y1))) return out;

        float[] col = new float[w];
        for (int x = 0; x < w; ++x) col[x] = ringCol[x] + ballCol[x];
        float[] sm = new float[w];
        float pk = 0f;
        int peakX = 0;
        for (int x = 0; x < w; ++x) {
            float s = 0f; int n = 0;
            for (int k = -2; k <= 2; ++k) {
                int j = x + k;
                if (j >= 0 && j < w) { s += col[j]; n++; }
            }
            sm[x] = s / n;
            if (sm[x] > pk) { pk = sm[x]; peakX = x; }
        }
        if (pk < 2f) return out;

        // 取 >= 0.25*pk 的最长连通段。真机若有静态金色装饰形成次峰，
        // 它通常是另一座孤岛；取最长段比取最高峰更稳（最长段几乎总是金环+竖线）。
        float thr = Math.max(2f, 0.25f * pk);
        int gap = Math.max(2, (int) (0.006f * w));
        int bs = -1, be = -1, cs = -1, ce = -1;
        for (int x = 0; x < w; ++x) {
            if (sm[x] > thr) {
                if (cs < 0) { cs = ce = x; }
                else if (x - ce <= gap + 1) { ce = x; }
                else {
                    if (ce - cs > be - bs) { bs = cs; be = ce; }
                    cs = ce = x;
                }
            }
        }
        if (cs >= 0 && ce - cs > be - bs) { bs = cs; be = ce; }
        if (bs < 0) return out;

        // 背景 = 段外（含两侧各半段宽缓冲）的最强响应，排除窗口随金环实际宽度走，
        // 与裁图宽高、上方留白都无关。
        int margin = Math.max(3, (be - bs) / 2);
        int ex0 = Math.max(0, bs - margin), ex1 = Math.min(w - 1, be + margin);
        float bg = 0f;
        for (int x = 0; x < w; ++x) {
            if ((x < ex0 || x > ex1) && sm[x] > bg) bg = sm[x];
        }
        // 段内必须确有主峰，且主峰明显压制段外次峰；整片亮背景会被这里挡掉。
        float segPk = 0f;
        for (int x = bs; x <= be; ++x) if (sm[x] > segPk) segPk = sm[x];
        if (segPk < 1.10f * bg) return out;
        float conf = clamp((segPk - bg) / Math.max(1f, segPk), 0f, 1f);
        if (conf < 0.05f) conf = 0.05f;   // 有效观测的置信度必须 > 0

        double wsum = 0.0, xsum = 0.0;
        for (int x = bs; x <= be; ++x) { wsum += sm[x]; xsum += sm[x] * x; }
        float cx = (float) (xsum / Math.max(1e-6, wsum));
        out[0] = clamp(cx / w, 0f, 1f);
        out[1] = conf;
        return out;
    }

    /** 只接受本帧真实观测：有观测就输出观测值，没观测就全部置无效，不做任何位置推算。 */
    private void updateTrack(Result o, float[] det, long nowMs) {
        boolean got = det != null && det[0] >= 0f && det[1] > 0f;
        if (!got) {
            miss++;
            // 无观测 = 无结果：清空状态，下一帧从干净状态重新起算，绝不递推旧位置
            exX = -1f; exV = 0f; exA = 0f;
            lastX = -1f; lastV = 0f; lastA = 0f; lastT = -1L;
            velN = 0;
            o.pointerX = -1f;
            o.pointerConf = 0f;
            o.pointerVel = 0f;
            o.pointerAcc = 0f;
            return;
        }
        float obs = det[0];
        miss = 0;
        if (lastX >= 0f && lastT >= 0L && nowMs > lastT) {
            // 速度/加速度仅由相邻两次真实观测差分得到，只作输出，不反推位置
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
        exX = clamp(obs, 0f, 1f);
        lastX = obs; lastT = nowMs; lastA = exA;
        o.pointerX = exX;
        o.pointerConf = det[1];
        o.pointerVel = exV;
        o.pointerAcc = exA;
    }

    /** 条带结构本帧不可靠：直接降级，不出点击，也不拿旧位置兜底。 */
    private Result degrade(Result o) {
        o.ok = false;
        o.hold = true;
        return o;
    }

    /** 只用条自身的宽高关系做校验，不再假设条在裁图的哪一行、占多大比例。 */
    private static boolean structureOK(int a, int bx, int jy0, int jy1,
                                       int w, int h, float px) {
        int barW = bx - a + 1;
        int bandH = jy1 - jy0;
        return jy0 >= 0 && jy1 > jy0 && bandH >= 2
            && barW >= 3 && barW <= w
            && barW >= bandH          // 判定条是横向的：宽不小于高（相对自身，与裁图形状无关）
            && px >= 0f;              // 必须本帧真实观测到判定线
    }

    /** 只认本帧真实观测位置；leadMs 保留签名兼容，不做任何提前量位置推算。 */
    public static boolean shouldTap(Result r, long leadMs) {
        if (r == null || r.reject || r.hold || !r.ok) return false;
        if (r.paper == PaperSignal.PAPER_VISIBLE) return false;
        if (r.tapX1 <= r.tapX0) return false;
        if (r.pointerX < 0f || Float.isNaN(r.pointerX)) return false;
        return r.pointerX >= r.tapX0 && r.pointerX <= r.tapX1;
    }

    private void applyPaper(Result o, int paperCnt, int[] rowPaper, int w, int h, boolean barAlive) {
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

        // barAlive 由调用方按「本帧是否定出条带」给出，不再用条带中心的绝对行位置判断
        boolean hit = len >= minRows && band >= PAPER_BAND_T && !barAlive;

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
                    
                    lastX = -1f; lastV = 0f; lastA = 0f; lastT = -1L; miss = 0;
                    velN = 0; lastBandY0 = -1;
                    exX = -1f; exV = 0f; exA = 0f; lastFrameMs = -1L; prevFrameMs = -1L;
                    stableMode = null; modeCand = BarMode.NORMAL; modeCandCnt = 0;
                    lockY0 = -1f; lockY1 = -1f; yBufN = 0;
                    sVX0 = -1f; sVX1 = -1f;
                }
            }
        }
        o.paper = paperVisible ? PaperSignal.PAPER_VISIBLE : PaperSignal.PAPER_GONE;
    }

    private static final int K_WARM = 0, K_ORANGE = 1, K_CYAN = 3, K_BALL = 4, K_HAMMER = 5, K_RING = 6;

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

    public static float measureBarNominal(int[] argb, int w, int h) {
        if (argb == null || argb.length < w * h || w < 8 || h < 8) return 0f;
        // 先按暖色行剖面定出条带，青条只从条下沿往下找，不写死 0.745*h / 0.95*h
        int[] rp = rowProfile(argb, w, 0, w, 0);
        int rm = max(rp);
        int y0 = 0, y1 = h;
        if (rm > 0) {
            int[] rr = longestRun(where(rp, 0.30f * rm), 2);
            if (rr != null) {
                int bh = rr[1] - rr[0] + 1;
                y0 = Math.min(h - 1, rr[1] + 1 + Math.max(2, bh / 5));
            }
        }
        if (y1 - y0 < 4) return 0f;
        int[] p = profile(argb, w, h, y0, y1, K_CYAN, 0, w);
        int m = max(p);
        if (m <= 0) return 0f;
        int[] r = longestRun(where(p, 0.30f * m), 12);
        if (r == null) return 0f;
        return clamp((float) (r[1] - r[0]) / w, 0.05f, 1f);
    }
}
