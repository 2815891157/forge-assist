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

    public static final class Result {
        public boolean ok;                       // 本帧是否量到判定条
        public boolean hold;                     // 挂起，零操作
        public boolean reject;                   // 喂进来的不像用户框选 ROI，拒绝输出
        public float[] zoneType;                 // 3 段：0=GREAT 1=OK
        public float[] zoneX0;
        public float[] zoneX1;
        public float greatX0, greatX1, greatW;
        public float judgeY0, judgeY1;           // 判定条上下沿（仅可视化）
        public float pointerX;                   // 判定线 x
        public float pointerConf;                // 0 / 0.60(外推) / 0.95(实测)
        public float pointerVel;                 // 归一化/秒，上层算提前量
        public boolean predicted;
        public float barFill;                    // 0..1
        public PaperSignal paper;
        public PaperEvent  paperEvent;
        public float       paperRatio;           // 仅调试回放，不参与判定

        Result() {
            zoneType = new float[3]; zoneX0 = new float[3]; zoneX1 = new float[3];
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
    private static boolean isCyan(int r, int g, int b) {
        return g > r + 18 && b > r + 6 && g > 140 && b > 120;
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
    private boolean paperVisible = false;
    private int paperPending = 0;
    private boolean paperPendingVal = false;

    public RoiEngine(float barNominal) {
        this.barNominal = barNominal <= 0 ? 0.52f : barNominal;
    }

    /** 重新框选 / 重开一局时调。 */
    public void reset() {
        lastX = -1f; lastV = 0f; lastT = -1L; miss = 0;
        paperVisible = false; paperPending = 0; paperPendingVal = false;
    }

    public PaperSignal currentPaper() {
        return paperVisible ? PaperSignal.PAPER_VISIBLE : PaperSignal.PAPER_GONE;
    }

    /** 每帧一次。 */
    public Result feed(int[] argb, int w, int h, long nowMs) {
        Result o = new Result();
        if (argb == null || argb.length < w * h || w < 8 || h < 8) {
            o.paper = currentPaper();   // 异常帧维持上一电平
            return o;
        }

        int warmCnt = 0, paperCnt = 0, sum = 0;
        int[] rowPaper = new int[h];
        for (int y = 0; y < h; ++y) {
            int row = y * w;
            for (int x = 0; x < w; ++x) {
                int p = argb[row + x];
                int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
                sum += r + g + b;
                if (isOverlay(r, g, b)) continue;
                if (isWarm(r, g, b)) warmCnt++;
                if (isPaper(r, g, b)) { paperCnt++; rowPaper[y]++; }
            }
        }
        float meanBrightness = sum / (3f * w * h);

        // 必须早于所有提前 return，保证每帧都带回电平。
        applyPaper(o, paperCnt, rowPaper, w, h);

        // 米白在（含防抖未翻电平的那帧）→ 挂起。消失帧会继续往下量判定条。
        if (o.paper == PaperSignal.PAPER_VISIBLE || o.hold) {
            o.hold = true;
            miss = 0;
            return o;
        }
        // 旧压暗兜底，与 PAPER 不冲突。
        if ((float) warmCnt / (w * h) < 0.002f && meanBrightness < 110f) {
            o.hold = true;
            miss = 0;
            return o;
        }

        // 1) JUDGE_BAR：框内 1D 列投影
        int[] cp = profile(argb, w, h, 0, h, K_WARM, 0, w);
        int cmax = max(cp);
        if (cmax <= 0) { miss++; return predict(o, nowMs); }
        int[] cols = where(cp, 0.25f * cmax);
        int[] run = longestRun(cols, 3);
        if (run == null || run[1] - run[0] < 0.03f * w) { miss++; return predict(o, nowMs); }
        int a = run[0], bx = run[1];

        // 行投影收紧到真实条高
        int[] rp = rowProfile(argb, w, a, bx + 1, 0);
        int rmax = max(rp);
        int[] rr = longestRun(where(rp, 0.22f * Math.max(1, rmax)), 2);
        int jy0 = rr != null ? rr[0] : 0;
        int jy1 = rr != null ? rr[1] + 1 : h;
        o.judgeY0 = (float) jy0 / h;
        o.judgeY1 = (float) jy1 / h;

        // 判定线移进橙区时会把橙段切成两截（缺口约 0.017w），gap 要够大连回整段。
        int[] op = profile(argb, w, h, jy0, jy1, K_ORANGE, a, bx + 1);
        int omax = max(op);
        int greatGap = Math.max(2, (int) (0.03f * w));
        int[] orun = omax > 0 ? longestRun(where(op, 0.35f * omax), greatGap) : null;
        int ga, gb;
        if (orun != null) { ga = a + orun[0]; gb = a + orun[1] + 1; }
        else { ga = a + (bx - a) / 3; gb = a + 2 * (bx - a) / 3; }

        // 判定条上方那个金色小球：颜色不随底色变，是整幅 ROI 最稳的锚点；
        // 纯白背景被 b<190 排掉，只在 y<jy0 找。提前到守卫之前算，守卫要用。
        int py1 = Math.max(1, jy0);
        int[] pc = profile(argb, w, h, 0, py1, K_BALL, 0, w);
        int pmax = max(pc);
        float px = -1f;
        if (pmax > 0) {
            int[] seg = longestRun(where(pc, 0.25f * pmax), 2);
            if (seg != null && (seg[1] - seg[0] + 1) <= 0.20f * w) {
                px = (seg[0] + seg[1]) / 2f / w;
            }
        }

        // 结构守卫：喂进来的必须是「严丝合缝圈住判定条的那一小块」。
        // 实机录屏里 APP 误把整帧喂进来，引擎把顶部 HUD 文字当判定条、
        // 把 HUD 橙色小方块当小球，照样 conf=0.95 自信输出。
        // 真 ROI jy0 0.374~0.646、小球实测；整帧喂法 jy0 0.000~0.026。
        // 别的界面即便下半部有暖条，也量不到判定条正上方那个小球。
        // 不卡 barW 下限到 0.10w：判定条会变窄，最窄档只有 0.056w。
        boolean hasTrack = lastX >= 0f && miss <= 2 && lastT >= 0L;
        if (!structureOK(a, bx, ga, gb, jy0, jy1, w, h, px, hasTrack)) {
            o.reject = true;
            o.hold = true;
            o.ok = false;
            o.pointerConf = 0f;
            lastX = -1f; lastV = 0f; lastT = -1L; miss = 0;
            return o;                       // zone 仍全 0，组件框全 0
        }

        o.ok = true;
        o.zoneType[0] = 1; o.zoneX0[0] = (float) a / w;  o.zoneX1[0] = (float) ga / w;
        o.zoneType[1] = 0; o.zoneX0[1] = (float) ga / w; o.zoneX1[1] = (float) gb / w;
        o.zoneType[2] = 1; o.zoneX0[2] = (float) gb / w; o.zoneX1[2] = (float) (bx + 1) / w;
        o.greatX0 = (float) ga / w; o.greatX1 = (float) gb / w;
        o.greatW  = (float) (gb - ga) / w;

        // 2) POINTER：px 已在守卫前算好。小球被裁/特效遮住时走 ≤2 帧外推。
        if (px < 0f) { miss++; return predict(o, nowMs); }
        if (lastX >= 0f && lastT >= 0L && nowMs > lastT) {
            float dt = (nowMs - lastT) / 1000f;
            float v = (px - lastX) / dt;
            o.pointerVel = 0.45f * v + 0.55f * lastV;
        }
        lastV = o.pointerVel; lastX = px; lastT = nowMs; miss = 0;
        o.pointerX = px; o.pointerConf = 0.95f; o.predicted = false;

        // 3) BAR_FILL：避开上方蓝灰底衬与下方地面浅青，只取 0.745h~0.95h。
        int cy0 = Math.max(Math.min(h - 1, jy1 + 4), (int) (0.745f * h));
        int cy1 = Math.min(h, (int) (0.95f * h));
        if (cy1 - cy0 >= 4) {
            int[] cc = profile(argb, w, h, cy0, cy1, K_CYAN, 0, w);
            int cmax2 = max(cc);
            if (cmax2 > 0) {
                // gap=12：白字/高光切缝要连回整条
                int[] cr = longestRun(where(cc, 0.30f * cmax2), 12);
                if (cr != null) {
                    float denom = Math.max(1f, barNominal * w);
                    o.barFill = clamp((cr[1] - cr[0]) / denom, 0f, 1f);
                }
            }
        }
        return o;
    }

    /** 判定条结构断言：不像用户框选 ROI 就拒绝，避免喂错内容还自信输出。 */
    private static boolean structureOK(int a, int bx, int ga, int gb,
                                       int jy0, int jy1, int w, int h,
                                       float px, boolean hasTrack) {
        int barW = bx - a + 1;
        return jy0 >= 0.30f * h                          // 判定条在框内下半部
            && jy1 > jy0 && (jy1 - jy0) >= 0.05f * h
            && barW >= 0.06f * w && barW <= 0.92f * w   // 太窄说明整条被判定线竖柱切断，
                                                          // 此时 GREAT 会漂到边上，宁可拒绝
            && ga > a                                    // 左侧有 OK 段
            && gb <= bx + 1                              // GREAT 不越过整条
            && gb > ga                                   // GREAT 非空
            && (gb - ga) <= 0.70f * barW                 // GREAT 不能占满整条
            && (px >= 0f || hasTrack);                   // 实测到小球；或有可信
                                                          // 跨帧基准可外推(≤2帧)；
                                                          // 全新 engine 量不到球 = 别的界面
    }

    /** 落进 GREAT 段才建议点；弹窗期间、被拒绝时一律不点。 */
    public static boolean shouldTap(Result r, long leadMs) {
        if (r == null || r.reject || r.hold || !r.ok || r.pointerConf <= 0f) return false;
        if (r.paper == PaperSignal.PAPER_VISIBLE) return false;
        float pred = r.pointerX + r.pointerVel * (leadMs / 1000f);
        return pred >= r.greatX0 && pred <= r.greatX1;
    }

    /** 填 paper 电平 + 翻转事件；用最长连续米白行带判定。 */
    private void applyPaper(Result o, int paperCnt, int[] rowPaper, int w, int h) {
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
        boolean hit = len >= minRows && band >= PAPER_BAND_T;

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
                    lastX = -1f; lastV = 0f; lastT = -1L; miss = 0;
                }
            }
        }
        o.paper = paperVisible ? PaperSignal.PAPER_VISIBLE : PaperSignal.PAPER_GONE;
    }

    // ===== 内部工具 =====
    private static final int K_WARM = 0, K_ORANGE = 1, K_CYAN = 3, K_BALL = 4;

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
                    case K_ORANGE: hit = isOrange(r, g, b); break;
                    case K_CYAN:   hit = isCyan(r, g, b);   break;
                    case K_BALL:   hit = isBall(r, g, b);   break;
                    default:       hit = isWarm(r, g, b);   break;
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

    private Result predict(Result o, long nowMs) {
        // 小球被遮 ≤2 帧用速度外推，超过就 conf=0 交 WAIT。
        if (lastX >= 0f && miss <= 2 && lastT >= 0L) {
            float dt = Math.max(0f, (nowMs - lastT) / 1000f);
            o.pointerX = clamp(lastX + lastV * dt, 0f, 1f);
            o.pointerConf = 0.60f;
            o.pointerVel = lastV;
            o.predicted = true;
        } else {
            o.pointerConf = 0f;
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