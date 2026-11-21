package com.forge.assist;

import java.util.Arrays;

/**
 * v3: HAMMER+VERTPOLE primary, outline fallback, legend-calibrated zones, mask-before-classify.
 * Hard constraints from PATCH BRIEF v3: no hardcoded zone geometry/count/vx/tolerance; all zones per-frame.
 * [UNDECIDED] values are marked and kept configurable; defaults are regression-safe starting points only.
 */
public final class ForgeDetector {
    public static final int ZONE_NONE = 0;
    public static final int ZONE_YELLOW = 1; // SUCCESS
    public static final int ZONE_ORANGE = 2; // BIG_SUCCESS
    public static final int ZONE_BLUE = 3;   // DAMAGE (legend blue; bar may show empty)

    public static final int CONF_NONE = 0;
    public static final int CONF_LOW = 1;
    public static final int CONF_HIGH = 2;

    public interface PixelSource {
        int width();
        int height();
        int rgb(int x, int y); // 0xRRGGBB
    }

    public static final class FrameResult {
        public int width, height;
        public boolean calibrated;
        public int trackL, trackT, trackR, trackB;
        public int barL, barT, barR, barB;
        public int outlineTopY, outlineBotY;

        public int beamX = -1, beamXh = -1, beamXv = -1;
        public int beamW = 0;
        public int beamConf = CONF_NONE;
        public float beamVx;
        public int predictedX = -1;
        public boolean beamVisible;
        public int maskL = -1, maskR = -1;

        public int[] zoneStart = new int[0];
        public int[] zoneEnd = new int[0];
        public int[] zoneType = new int[0];

        public boolean cardMode;
        public boolean focusMode;
        public boolean tap;
        public int tapX, tapY, tapSide;
        public String reason = "";
    }

    // --- configurable (UNDECIDED defaults, regression-safe starting points) ---
    private int latencyMs = 50;                // U4
    private float toleranceSec = 0.030f;       // U4
    private int minTapIntervalMs = 90;         // U5
    private boolean preferOrange = true;
    private boolean allowYellowFallback = true;

    // --- calibration cache ---
    private boolean calibrated;
    private int trackL, trackT, trackR, trackB;
    private int outlineTopY, outlineBotY;
    private int[] baseTop, baseBot;
    private int[] scoreBuf;
    private int[] hasOutline; // 0/1 per x
    private int cachedTrackT = -1, cachedTrackB = -1, cachedTrackL = -1, cachedTrackR = -1;

    // --- legend colors (per-frame) ---
    private int legendOrange = 0xFA8904;
    private int legendYellow = 0xFCF174;
    private int legendBlue = 0x6EA6C0;
    private boolean legendOk = false;

    // --- beam / click state ---
    private int lastBeamX = -1;
    private long lastBeamTimeMs = 0;
    private float vx = 0f;
    private final float[] vxHist = new float[5];
    private int vxHistN = 0, vxHistPos = 0;
    private int lastTappedZoneId = Integer.MIN_VALUE;
    private boolean missedBigThisPass = false;
    private long lastTapTimeMs = -1000;
    private int tapSide = 0;
    private boolean cardMode = false;
    private boolean focusMode = false;
    private final int[] prevInnerRow = null; // not used in this compact build
    private int[] prevInner;

    public void setLatencyMs(int ms) { latencyMs = Math.max(0, ms); }
    public void setToleranceSec(float s) { toleranceSec = Math.max(0.005f, s); }
    public void setMinTapIntervalMs(int ms) { minTapIntervalMs = Math.max(0, ms); }
    public void setPreferOrange(boolean v) { preferOrange = v; }
    public void setAllowYellowFallback(boolean v) { allowYellowFallback = v; }

    public FrameResult update(PixelSource src, long timeMs) {
        FrameResult r = new FrameResult();
        r.width = src.width(); r.height = src.height();
        ensureBufs(r.width);

        detectLegend(src);
        detectCardMode(src, r);
        if (r.cardMode) {
            cardMode = true;
            r.reason = "card";
            return r;
        }
        if (cardMode) {
            // wait for re-calibration after card
            calibrated = false;
            cardMode = false;
        }

        if (!calibrated) calibrate(src);
        r.calibrated = calibrated;
        if (!calibrated) {
            r.reason = "not-calibrated";
            return r;
        }
        // sanity: if track invalidated by scene change, recalibrate once
        if (!trackLooksValid(src)) {
            calibrated = false;
            calibrate(src);
            r.calibrated = calibrated;
            if (!calibrated) { r.reason = "recalibrate-failed"; return r; }
        }

        int pad = Math.max(3, (trackB - trackT) / 6);
        r.trackL = trackL; r.trackT = trackT; r.trackR = trackR; r.trackB = trackB;
        r.barL = Math.max(0, trackL - pad * 2);
        r.barR = Math.min(src.width() - 1, trackR + pad * 2);
        r.barT = Math.max(0, trackT - pad);
        r.barB = Math.min(src.height() - 1, trackB + pad);
        r.outlineTopY = outlineTopY; r.outlineBotY = outlineBotY;

        detectBeam(src, timeMs, r);
        detectZonesMaskFirst(src, r);
        decideTap(src, timeMs, r);

        cacheTrack();
        return r;
    }

    private void ensureBufs(int w) {
        if (baseTop == null || baseTop.length != w) {
            baseTop = new int[w];
            baseBot = new int[w];
            scoreBuf = new int[w];
            hasOutline = new int[w];
            prevInner = new int[w];
        }
    }

    private void cacheTrack() {
        cachedTrackL = trackL; cachedTrackR = trackR; cachedTrackT = trackT; cachedTrackB = trackB;
    }

    // ---------------- color utils ----------------
    private static int R(int c){ return (c>>16)&255; }
    private static int G(int c){ return (c>>8)&255; }
    private static int B(int c){ return c&255; }
    private static int clamp(int v,int lo,int hi){ return v<lo?lo:(v>hi?hi:v); }
    private static double warm(int c){ return (R(c)+G(c))*0.5 - B(c); }
    private static boolean isWarmBright(int c){ int r=R(c),g=G(c),b=B(c); return r>200 && g>170 && b<200; }

    private static boolean isTrack(int c){
        int r=R(c),g=G(c),b=B(c);
        return r>=60 && r<=200 && g>=120 && g<=225 && b>=135 && b<=245 && b>r+5;
    }
    private static boolean isYellowRaw(int c){
        int r=R(c),g=G(c),b=B(c);
        return r>=200 && g>=185 && b<=210 && (r-g)<=55 && (g-b)>=35;
    }
    private static boolean isOrangeRaw(int c){
        int r=R(c),g=G(c),b=B(c);
        return r>=200 && g>=90 && g<=215 && b<=130 && (r-g)>=40;
    }
    private static boolean isBarInterior(int c){ return isTrack(c) || isYellowRaw(c) || isOrangeRaw(c); }
    private static boolean isWhiteBand(int c){ int r=R(c),g=G(c),b=B(c); return r>200 && g>190 && b>140; }

    // ---------------- legend calibration (P5) ----------------
    private void detectLegend(PixelSource src) {
        int W = src.width(), H = src.height();
        int[] ox = pickLegendDot(src, (int)(0.3825*W), (int)(0.905*H), 2);
        int[] yx = pickLegendDot(src, (int)(0.4677*W), (int)(0.905*H), 1);
        int[] bx = pickLegendDot(src, (int)(0.5494*W), (int)(0.905*H), 3);
        int found = 0;
        if (ox != null) { legendOrange = ox[0]; found++; }
        if (yx != null) { legendYellow = yx[0]; found++; }
        if (bx != null) { legendBlue = bx[0]; found++; }
        legendOk = found >= 2;
    }
    // type: 1 yellow,2 orange,3 blue
    private int[] pickLegendDot(PixelSource src, int cx, int cy, int type) {
        int W = src.width(), H = src.height();
        int x0 = clamp(cx - 45, 0, W-1), x1 = clamp(cx + 45, 0, W-1);
        int y0 = clamp(cy - 30, 0, H-1), y1 = clamp(cy + 30, 0, H-1);
        long sr=0,sg=0,sb=0,n=0;
        for (int y=y0;y<=y1;y++) for (int x=x0;x<=x1;x++) {
            int c = src.rgb(x,y);
            boolean m = false;
            if (type==2) m = R(c)>200 && G(c)>80 && G(c)<190 && B(c)<120;
            else if (type==1) m = R(c)>210 && G(c)>190 && B(c)<185 && (R(c)-B(c))>50;
            else if (type==3) m = R(c)<190 && G(c)>100 && B(c)>130 && B(c)>R(c)+10;
            if (m) { sr+=R(c); sg+=G(c); sb+=B(c); n++; }
        }
        if (n < 20) return null;
        int rgb = ((int)(sr/n)<<16)|((int)(sg/n)<<8)|((int)(sb/n));
        return new int[]{rgb};
    }

    // ---------------- P7 card detection ----------------
    private void detectCardMode(PixelSource src, FrameResult r) {
        int W = src.width(), H = src.height();
        int x0 = (int)(W*0.20), x1 = (int)(W*0.80);
        int y0 = (int)(H*0.12), y1 = (int)(H*0.88);
        int[] e = new int[W];
        int maxE = 0;
        for (int x = Math.max(x0+1,1); x <= Math.min(x1-1,W-2); x++) {
            int sum = 0;
            for (int y = y0; y <= y1; y += 2) {
                int c1 = src.rgb(x-1,y), c2 = src.rgb(x+1,y);
                sum += Math.abs(R(c1)-R(c2)) + Math.abs(G(c1)-G(c2)) + Math.abs(B(c1)-B(c2));
            }
            e[x] = sum;
            if (sum > maxE) maxE = sum;
        }
        if (maxE < 5000) { r.cardMode = false; return; }
        int thr = maxE / 3;
        // find peaks
        int[] peaks = new int[32]; int pn = 0;
        for (int x=x0+2; x<=x1-2 && pn<32; x++) {
            if (e[x] >= thr && e[x] >= e[x-1] && e[x] >= e[x+1]) {
                if (pn==0 || x - peaks[pn-1] > (int)(W*0.03)) peaks[pn++] = x;
                else if (e[x] > e[peaks[pn-1]]) peaks[pn-1] = x;
            }
        }
        if (pn < 6) { r.cardMode = false; return; }
        // try to form 3 pairs with similar widths and equal spacing
        for (int i=0; i<=pn-6; i++) {
            int a1=peaks[i], a2=peaks[i+1], b1=peaks[i+2], b2=peaks[i+3], c1p=peaks[i+4], c2p=peaks[i+5];
            int wA=a2-a1, wB=b2-b1, wC=c2p-c1p;
            if (wA < W*0.08 || wA > W*0.25) continue;
            if (Math.abs(wA-wB) > wA*0.12 || Math.abs(wA-wC) > wA*0.12) continue;
            int gap1=b1-a2, gap2=c1p-b2;
            if (gap1 < W*0.01 || gap2 < W*0.01) continue;
            if (Math.abs(gap1-gap2) > Math.max(gap1,gap2)*0.20) continue;
            // vertical closure check: top/bottom edges around middle of card
            int cardCX = (a1+a2)/2;
            if (hasHorizontalClosure(src, cardCX, y0, y1, wA) && hasHorizontalClosure(src, (b1+b2)/2, y0, y1, wB)) {
                r.cardMode = true;
                return;
            }
        }
        r.cardMode = false;
    }
    private boolean hasHorizontalClosure(PixelSource src, int cx, int y0, int y1, int cardW) {
        int W = src.width(), H = src.height();
        int xl = clamp(cx - cardW/3, 0, W-2), xr = clamp(cx + cardW/3, 1, W-1);
        int topEdges=0, botEdges=0;
        int mid = (y0+y1)/2;
        for (int y=y0+2; y<mid; y++) {
            int d = edgeY(src,xl,xr,y);
            if (d > 80) { topEdges=y; break; }
        }
        for (int y=y1-2; y>mid; y--) {
            int d = edgeY(src,xl,xr,y);
            if (d > 80) { botEdges=y; break; }
        }
        if (topEdges==0 || botEdges==0) return false;
        int h = botEdges - topEdges;
        return h > cardW*1.1 && h < cardW*2.5;
    }
    private int edgeY(PixelSource src, int xl, int xr, int y) {
        int H = src.height();
        if (y<=0 || y>=H-1) return 0;
        int s=0;
        for (int x=xl; x<=xr; x+=2) {
            int c1=src.rgb(x,y-1), c2=src.rgb(x,y+1);
            s += Math.abs(R(c1)-R(c2))+Math.abs(G(c1)-G(c2))+Math.abs(B(c1)-B(c2));
        }
        return s / Math.max(1, (xr-xl)/2+1);
    }

    // ---------------- P1 calibration ----------------
    private boolean trackLooksValid(PixelSource src) {
        if (!calibrated) return false;
        int w=src.width(), h=src.height();
        if (trackR<=trackL || trackB<=trackT) return false;
        if (trackL<0||trackR>=w||trackT<0||trackB>=h) return false;
        int tw=trackR-trackL, th=trackB-trackT;
        if (tw < w*0.12 || tw > w*0.60 || th < h*0.015 || th > h*0.12) return false;
        // sample a few interior points: should be bar-like
        int ok=0, total=0;
        int y = (trackT+trackB)/2;
        for (int i=1;i<=4;i++) {
            int x = trackL + tw*i/5;
            int c = src.rgb(x,y);
            total++;
            if (isBarInterior(c) || isWhiteBand(src.rgb(x, outlineTopY)) || isWhiteBand(src.rgb(x, outlineBotY))) ok++;
        }
        return ok >= 2;
    }

    private void calibrate(PixelSource src) {
        int w = src.width(), h = src.height();
        int x0=(int)(w*0.20), x1=(int)(w*0.80);
        int y0=(int)(h*0.45), y1=(int)(h*0.95);
        int bestY=-1, bestScore=0;
        for (int y=y0; y<=y1; y+=2) {
            int sc = warmRun(src,y,x0,x1);
            if (sc > bestScore) { bestScore=sc; bestY=y; }
        }
        if (bestScore < w*0.04 || bestY < 0) { fallbackTrack(); return; }

        int zl=-1, zr=-1;
        for (int x=x0;x<=x1;x++) {
            int c = src.rgb(x,bestY);
            if (isYellowRaw(c)||isOrangeRaw(c)) { if(zl<0) zl=x; zr=x; }
        }
        if (zl < 0) { fallbackTrack(); return; }

        // left/right by outline white run on a row near track middle (approx bestY)
        int[] lr = findTrackLRByOutline(src, bestY);
        int tl = lr!=null ? lr[0] : expandByInterior(src,bestY,zl,-1);
        int tr = lr!=null ? lr[1] : expandByInterior(src,bestY,zr, 1);
        // refine around outline estimate: walk outward while interior, then stop at white cap
        int probeY = clamp(bestY,0,h-1);
        int tl2 = tl;
        while (tl2>1 && isBarInterior(src.rgb(tl2-1,probeY))) tl2--;
        int tr2 = tr;
        while (tr2<w-2 && isBarInterior(src.rgb(tr2+1,probeY))) tr2++;
        // trust the broader of outline/refined estimates, but cap by raw interior scan
        int rawL = expandByInterior(src,probeY,zl,-1);
        int rawR = expandByInterior(src,probeY,zr, 1);
        tl = Math.min(tl2, Math.min(tl,rawL));
        tr = Math.max(tr2, Math.max(tr,rawR));

        // top/bottom by empty-track vertical scan
        int[] tbRes = findTrackTB(src, bestY, zl, zr, tl, tr);
        if (tbRes == null) { fallbackTrack(); return; }
        int tt = tbRes[0], tb = tbRes[1];

        int tw = tr-tl, th = tb-tt;
        if (tw < w*0.12 || tw > w*0.60 || th < h*0.015 || th > h*0.12) { fallbackTrack(); return; }
        trackL=tl; trackR=tr; trackT=tt; trackB=tb;

        findOutlineRows(src);
        initBaselines(src);
        calibrated = true;
    }

    private void fallbackTrack() {
        if (cachedTrackL>=0 && cachedTrackR>cachedTrackL && cachedTrackB>cachedTrackT) {
            trackL=cachedTrackL; trackR=cachedTrackR; trackT=cachedTrackT; trackB=cachedTrackB;
            // keep outline/baselines as best effort; don't mark calibrated false if they exist
            calibrated = (outlineTopY>=0 && outlineBotY>outlineTopY && baseTop!=null);
        } else {
            calibrated = false;
        }
    }

    private int warmRun(PixelSource src,int y,int x0,int x1){
        int best=0, run=0, gap=0;
        for (int x=x0;x<=x1;x++){
            int c=src.rgb(x,y);
            if (isYellowRaw(c)||isOrangeRaw(c)) { run += 1+gap; gap=0; }
            else if (run>0 && gap<8) { gap++; }
            else { if(run>best) best=run; run=0; gap=0; }
        }
        if(run>best) best=run;
        return best;
    }

    private int[] findTrackLRByOutline(PixelSource src, int yHint) {
        int w=src.width(), h=src.height();
        int[] ys = new int[]{yHint, yHint-12, yHint+12, yHint-20, yHint+20};
        int bestL=-1, bestR=-1, bestScore=0;
        for (int yy : ys) {
            yy = clamp(yy,0,h-1);
            int x0=(int)(w*0.20), x1=(int)(w*0.75);
            int curL=-1;
            for (int x=x0; x<=x1; x++) {
                int c = src.rgb(x,yy);
                boolean wht = R(c)>245 && G(c)>245 && B(c)>245;
                if (wht) {
                    if (curL<0) curL=x;
                    int len = x-curL+1;
                    if (len > bestScore) { bestScore=len; bestL=curL; bestR=x; }
                } else {
                    curL=-1;
                }
            }
        }
        if (bestScore > w*0.25) {
            int l = clamp(bestL+8, 0, w-1);
            int r = clamp(bestR-8, 0, w-1);
            if (r-l > w*0.20) return new int[]{l,r};
        }
        return null;
    }

    private int expandByInterior(PixelSource src, int y, int x, int dir) {
        int w=src.width(), cur=x;
        while (true) {
            int nx=cur+dir;
            if (nx<0||nx>=w) break;
            if (isBarInterior(src.rgb(nx,y))) { cur=nx; continue; }
            boolean jumped=false;
            for (int k=2;k<=3;k++) {
                int nn=cur+dir*k;
                if (nn>=0&&nn<w && isBarInterior(src.rgb(nn,y))) { cur=nn; jumped=true; break; }
            }
            if (!jumped) break;
        }
        return cur;
    }

    private int[] findTrackTB(PixelSource src, int bestY, int zl, int zr, int tl, int tr) {
        int w=src.width(), h=src.height();
        int gapL = zl - tl;
        int gapR = tr - zr;
        int[] cand = buildVScanCandidates(zl, zr, gapL, gapR, tl, tr, w);
        int[] tops = new int[cand.length], bots = new int[cand.length];
        int n=0;
        int expectedH = (cachedTrackB>cachedTrackT) ? (cachedTrackB-cachedTrackT) : Math.max(20, h/20);
        for (int x : cand) {
            if (x<0||x>=w) continue;
            if (x < tl+8 || x > tr-8) continue;
            int c0 = src.rgb(x,bestY);
            if (!isBarInterior(c0)) continue;
            int t=bestY, b=bestY;
            while (t>0 && isTrackLikeForV(src.rgb(x,t-1))) t--;
            while (b<h-1 && isTrackLikeForV(src.rgb(x,b+1))) b++;
            // validity: must not have blasted into background (check just outside)
            boolean aboveOk = t<=0 || isWhiteBand(src.rgb(x,t-1)) || (R(src.rgb(x,t-1))+G(src.rgb(x,t-1))+B(src.rgb(x,t-1)) < 720);
            boolean belowOk = b>=h-1 || isWhiteBand(src.rgb(x,b+1)) || (R(src.rgb(x,b+1))+G(src.rgb(x,b+1))+B(src.rgb(x,b+1)) < 720);
            int th = b-t;
            if (!aboveOk || !belowOk) continue;
            if (th < expectedH*0.6 || th > expectedH*1.6) continue;
            tops[n]=t; bots[n]=b; n++;
        }
        if (n < 2) {
            if (cachedTrackT>=0 && cachedTrackB>cachedTrackT) return new int[]{cachedTrackT,cachedTrackB};
            return null;
        }
        Arrays.sort(tops,0,n); Arrays.sort(bots,0,n);
        int tt = tops[n/2], tb = bots[n/2];
        // reject outliers: if median far from cached, prefer cached
        if (cachedTrackT>=0 && (Math.abs(tt-cachedTrackT)>15 || Math.abs(tb-cachedTrackB)>15)) {
            // but only if cached still looks plausible
            // keep median if it has enough support
        }
        return new int[]{tt,tb};
    }

    private boolean isTrackLikeForV(int c) {
        // vertical scan: allow track/zone/beam-warm, stop at white outline or dark background
        if (isTrack(c) || isYellowRaw(c) || isOrangeRaw(c)) return true;
        int r=R(c),g=G(c),b=B(c);
        // beam-tinted warm (bright, not white outline)
        if (r>=200 && g>=160 && b<190 && (r-g)<=70) return true;
        return false;
    }

    private int[] buildVScanCandidates(int zl, int zr, int gapL, int gapR, int tl, int tr, int w) {
        int[] tmp = new int[12]; int n=0;
        n = addGapCands(tmp,n,zl,-1,gapL,tl);
        n = addGapCands(tmp,n,zr, 1,gapR,tr);
        int mid = (zl+zr)/2;
        tmp[n++] = mid;
        // dedupe / bounds
        int[] out = new int[n]; int m=0;
        for (int i=0;i<n;i++) {
            int x=tmp[i]; if (x<0||x>=w) continue;
            boolean dup=false; for(int j=0;j<m;j++) if(Math.abs(out[j]-x)<3){dup=true;break;}
            if(!dup) out[m++]=x;
        }
        return Arrays.copyOf(out,m);
    }
    private int addGapCands(int[] tmp, int n, int edge, int dir, int gap, int limit) {
        if (gap > 60) {
            tmp[n++] = edge + dir*20;
            tmp[n++] = edge + dir*40;
        } else if (gap > 25) {
            tmp[n++] = edge + dir*Math.max(10, gap/2);
        } else {
            // gap too small, skip this side
        }
        return n;
    }

    private void findOutlineRows(PixelSource src) {
        int w=src.width(), h=src.height();
        // sample columns in mid 40..60% of track
        int x0 = trackL + (trackR-trackL)*40/100;
        int x1 = trackL + (trackR-trackL)*60/100;
        int step = Math.max(2, (x1-x0)/20);
        int[] topYs = new int[64], botYs = new int[64]; int tn=0, bn=0;
        for (int x=x0; x<=x1 && tn<64; x+=step) {
            int top = findWhiteBandMid(src, x, trackT, -1);
            int bot = findWhiteBandMid(src, x, trackB,  1);
            if (top >= 0) topYs[tn++] = top;
            if (bot >= 0) botYs[bn++] = bot;
        }
        if (tn > 0) { Arrays.sort(topYs,0,tn); outlineTopY = topYs[tn/2]; }
        else outlineTopY = clamp(trackT - Math.max(2,(trackB-trackT)/20), 0, h-1);
        if (bn > 0) { Arrays.sort(botYs,0,bn); outlineBotY = botYs[bn/2]; }
        else outlineBotY = clamp(trackB + Math.max(2,(trackB-trackT)/20), 0, h-1);
    }

    private int findWhiteBandMid(PixelSource src, int x, int from, int dir) {
        int h = src.height();
        int first=-1, last=-1;
        for (int i=1; i<=10; i++) {
            int y = from + dir*i;
            if (y<0 || y>=h) break;
            int c = src.rgb(x,y);
            if (isWhiteBand(c)) {
                if (first<0) first=y;
                last=y;
            } else if (first>=0) {
                break;
            }
        }
        if (first<0) return -1;
        return (first+last)/2;
    }

    private void initBaselines(PixelSource src) {
        int w=src.width();
        Arrays.fill(hasOutline, 0);
        int[] topVals = new int[Math.max(1, trackR-trackL+1)];
        int[] botVals = new int[Math.max(1, trackR-trackL+1)];
        int n=0;
        for (int x=trackL; x<=trackR; x++) {
            int ct = src.rgb(x, outlineTopY);
            int cb = src.rgb(x, outlineBotY);
            int bt = B(ct), bb = B(cb);
            baseTop[x]=bt; baseBot[x]=bb;
            boolean hoTop = R(ct)>200 && G(ct)>190 && bt>140;
            boolean hoBot = R(cb)>200 && G(cb)>190 && bb>140;
            hasOutline[x] = (hoTop || hoBot) ? 1 : 0;
            topVals[n]=bt; botVals[n]=Math.min(bt,bb); n++;
        }
        Arrays.sort(topVals,0,n); Arrays.sort(botVals,0,n);
        int med = botVals[n/2];
        if (med > 170) {
            for (int x=trackL; x<=trackR; x++) {
                if (hasOutline[x]==1) {
                    baseTop[x] = Math.max(baseTop[x], med);
                    baseBot[x] = Math.max(baseBot[x], med);
                } else {
                    // keep observed, but cap to avoid extreme background
                    baseTop[x] = Math.min(baseTop[x], med);
                    baseBot[x] = Math.min(baseBot[x], med);
                }
            }
        }
    }

    // ---------------- P2+P3+P4 beam detection ----------------
    private void detectBeam(PixelSource src, long timeMs, FrameResult r) {
        int W = src.width(), H = src.height();
        BeamCand hammer = detectHammer(src, W, H);
        BeamCand pole = detectVertPole(src, W, H);
        BeamCand outline = detectOutlineBeam(src, W, H);

        BeamCand chosen = fuseBeam(hammer, pole, outline);
        if (chosen != null && chosen.conf != CONF_NONE) {
            r.beamVisible = true;
            r.beamX = chosen.x;
            r.beamW = chosen.w;
            r.beamConf = chosen.conf;
            r.beamXh = hammer!=null ? hammer.x : -1;
            r.beamXv = pole!=null ? pole.x : -1;
            if (lastBeamX>=0 && timeMs>lastBeamTimeMs && timeMs-lastBeamTimeMs < 250) {
                float inst = (chosen.x - lastBeamX) * 1000f / (timeMs-lastBeamTimeMs);
                if (Math.abs(inst) < 8000f) { // no hardcoded vx cap beyond sanity; U? not in list, keep generous
                    vx = vx*0.65f + inst*0.35f;
                    pushVx(vx);
                }
            }
            lastBeamX = chosen.x; lastBeamTimeMs = timeMs;
        } else {
            r.beamVisible = false;
            r.beamX = lastBeamX;
            r.beamXh = hammer!=null ? hammer.x : -1;
            r.beamXv = pole!=null ? pole.x : -1;
            r.beamConf = CONF_NONE;
            vx *= 0.95f;
        }
        r.beamVx = vxSmoothed();
        if (r.beamX >= 0) {
            int pred = predictX(r.beamX, r.beamVx, timeMs);
            r.predictedX = clamp(pred, trackL, trackR);
            int maskPad = Math.max(4, r.beamW/2 + 4);
            r.maskL = clamp(r.beamX - maskPad, trackL, trackR);
            r.maskR = clamp(r.beamX + maskPad, trackL, trackR);
        } else {
            r.predictedX = -1;
        }
    }

    private void pushVx(float v) {
        vxHist[vxHistPos] = v;
        vxHistPos = (vxHistPos + 1) % vxHist.length;
        if (vxHistN < vxHist.length) vxHistN++;
    }
    private float vxSmoothed() {
        if (vxHistN == 0) return vx;
        float[] tmp = Arrays.copyOf(vxHist, vxHistN);
        Arrays.sort(tmp);
        return tmp[tmp.length/2];
    }
    private int predictX(int beamX, float vSm, long timeMs) {
        float maxAbs = 1f;
        for (int i=0;i<vxHistN;i++) maxAbs = Math.max(maxAbs, Math.abs(vxHist[i]));
        if (Math.abs(vSm) < 0.3f * maxAbs) {
            return beamX; // endpoint freeze
        }
        long dt = (lastBeamTimeMs>0 && timeMs>=lastBeamTimeMs) ? (timeMs-lastBeamTimeMs) : 0;
        float pred = beamX + vSm * (latencyMs + dt) / 1000f;
        return Math.round(pred);
    }

    private static final class BeamCand { int x,w,conf; double score; BeamCand(int x,int w,int conf,double score){this.x=x;this.w=w;this.conf=conf;this.score=score;} }

    private BeamCand detectHammer(PixelSource src, int W, int H) {
        int roiY0 = clamp(trackT - (int)(0.12*H), 0, H-1);
        int roiY1 = clamp(trackT - (int)(0.015*H), 0, H-1);
        int roiX0 = clamp(trackL - (int)(0.18*W), 0, W-1);
        int roiX1 = clamp(trackR + (int)(0.18*W), 0, W-1);
        if (roiY1<=roiY0 || roiX1<=roiX0) return null;
        int bestX=-1, bestCnt=0;
        int[] col = new int[W];
        for (int x=roiX0; x<=roiX1; x++) {
            int cnt=0;
            for (int y=roiY0; y<=roiY1; y++) {
                if (isWarmBright(src.rgb(x,y))) cnt++;
            }
            col[x]=cnt;
            if (cnt>bestCnt) { bestCnt=cnt; bestX=x; }
        }
        if (bestCnt < Math.max(8, (roiY1-roiY0)/8)) return null;
        // centroid around peak
        int lo=clamp(bestX-40,roiX0,roiX1), hi=clamp(bestX+40,roiX0,roiX1);
        long sum=0, wsum=0;
        int thr = Math.max(3, bestCnt/3);
        int minX=W,maxX=0;
        for (int x=lo;x<=hi;x++) if (col[x]>=thr) { sum+=col[x]; wsum+=(long)x*col[x]; minX=Math.min(minX,x); maxX=Math.max(maxX,x); }
        if (sum==0) return null;
        int cx = (int)(wsum/sum);
        int bw = Math.max(20, maxX-minX+1);
        return new BeamCand(cx, bw, CONF_LOW, bestCnt);
    }

    private BeamCand detectVertPole(PixelSource src, int W, int H) {
        int[] rows = new int[] {
                clamp(trackT - Math.max(8, (trackB-trackT)*2/3), 0, H-1),
                clamp(trackT - Math.max(4, (trackB-trackT)/6), 0, H-1),
                clamp(trackT + (trackB-trackT)*30/100, 0, H-1),
                clamp(trackT + (trackB-trackT)*70/100, 0, H-1),
                clamp(trackB + Math.max(4, (trackB-trackT)/6), 0, H-1),
                clamp(trackB + Math.max(8, (trackB-trackT)*2/3), 0, H-1)
        };
        int x0 = clamp(trackL - (trackR-trackL)/10, 0, W-1);
        int x1 = clamp(trackR + (trackR-trackL)/10, 0, W-1);
        double[] sVert = new double[W];
        int bestX=-1; double bestScore=0;
        for (int x=x0; x<=x1; x++) {
            int pos=0; double sum=0;
            for (int y : rows) {
                double base = rowWarmMedian(src, y, trackL, trackR);
                double dw = warm(src.rgb(x,y)) - base;
                sum += dw;
                if (dw > 0) pos++;
            }
            double score = pos>=4 ? sum : 0;
            sVert[x] = score;
            if (score > bestScore) { bestScore=score; bestX=x; }
        }
        if (bestX < 0 || bestScore < 80) return null;
        // envelope width via valleys
        int lo=bestX, hi=bestX;
        double thr = bestScore * 0.25;
        while (lo>x0 && sVert[lo-1] > thr) lo--;
        while (hi<x1 && sVert[hi+1] > thr) hi++;
        int cx = (lo+hi)/2;
        int bw = Math.max(10, hi-lo+1);
        return new BeamCand(cx, bw, CONF_LOW, bestScore);
    }

    private double rowWarmMedian(PixelSource src, int y, int l, int r) {
        int n = Math.max(1, r-l+1);
        int step = Math.max(1, n/64);
        double[] vals = new double[64]; int k=0;
        for (int x=l; x<=r && k<64; x+=step) vals[k++] = warm(src.rgb(x,y));
        if (k==0) return 0;
        Arrays.sort(vals,0,k);
        return vals[k/2];
    }

    private BeamCand detectOutlineBeam(PixelSource src, int W, int H) {
        Arrays.fill(scoreBuf, 0);
        int x0 = clamp(trackL+2,0,W-1), x1 = clamp(trackR-2,0,W-1);
        int bestX=-1, bestScore=0;
        for (int x=x0; x<=x1; x++) {
            if (x < trackL+10 || x > trackR-10) { scoreBuf[x]=0; continue; }
            int ct = src.rgb(x, outlineTopY);
            int cb = src.rgb(x, outlineBotY);
            int bT=B(ct), bB=B(cb);
            boolean hoTop = R(ct)>200 && G(ct)>190 && bT>140;
            boolean hoBot = R(cb)>200 && G(cb)>190 && bB>140;
            if (hoTop && bT > baseTop[x]) baseTop[x]=bT;
            if (hoBot && bB > baseBot[x]) baseBot[x]=bB;
            int score = Math.max(0, baseTop[x]-bT) + Math.max(0, baseBot[x]-bB);
            boolean warmish = (R(ct)>=200&&G(ct)>=170) || (R(cb)>=200&&G(cb)>=170);
            if (!warmish) score /= 2;
            if (hasOutline[x]==0 && !hoTop && !hoBot) score /= 2;
            scoreBuf[x]=score;
            if (score>bestScore) { bestScore=score; bestX=x; }
        }
        if (bestX < 0) return null;
        // adaptive threshold
        int[] samp = new int[Math.max(1,x1-x0+1)]; int n=0;
        for (int x=x0;x<=x1;x++) if (scoreBuf[x]>=0) samp[n++]=scoreBuf[x];
        Arrays.sort(samp,0,n);
        int p50 = samp[n/2];
        int p95 = samp[Math.min(n-1, n*95/100)];
        if (p95-p50 < 10) return null;
        int dynThr = Math.max(12, p50 + (p95-p50)/2);
        if (bestScore < dynThr) return null;
        int lo=bestX, hi=bestX;
        int cut = bestScore/2;
        while (lo>x0 && scoreBuf[lo-1]>=cut && (bestX-lo)<20) lo--;
        while (hi<x1 && scoreBuf[hi+1]>=cut && (hi-bestX)<20) hi++;
        long sum=0, wsum=0;
        for (int x=lo;x<=hi;x++) { int s=scoreBuf[x]; if(s>=cut){sum+=s; wsum+=(long)x*s;} }
        int cx = sum>0 ? (int)(wsum/sum) : bestX;
        return new BeamCand(cx, Math.max(8,hi-lo+1), CONF_LOW, bestScore);
    }

    private BeamCand fuseBeam(BeamCand hammer, BeamCand pole, BeamCand outline) {
        BeamCand h = hammer, p = pole, o = outline;
        if (h!=null && p!=null && Math.abs(h.x-p.x) <= 12) {
            int x = (int)(h.x*0.6 + p.x*0.4);
            int w = Math.max(h.w, p.w);
            double sc = h.score + p.score*0.7 + (o!=null?o.score*0.3:0);
            return new BeamCand(x,w,CONF_HIGH,sc);
        }
        if (h!=null) {
            h.conf = (p==null && o==null) ? CONF_LOW : CONF_LOW;
            return new BeamCand(h.x, h.w, (p!=null||o!=null)?CONF_LOW:CONF_LOW, h.score + (p!=null?p.score*0.5:0) + (o!=null?o.score*0.3:0));
        }
        if (p!=null) return new BeamCand(p.x,p.w,CONF_LOW,p.score+(o!=null?o.score*0.3:0));
        if (o!=null && o.score > 30) return new BeamCand(o.x,o.w,CONF_LOW,o.score);
        return null;
    }

    // ---------------- P5 zones: mask-first, legend nearest-neighbor ----------------
    private void detectZonesMaskFirst(PixelSource src, FrameResult r) {
        int h = trackB-trackT;
        int y1 = trackT + h*30/100;
        int y2 = trackT + h*50/100;
        int y3 = trackT + h*70/100;
        int W = src.width();
        int[] cls = new int[W];
        Arrays.fill(cls, ZONE_NONE);

        int mL = r.maskL>=0 ? r.maskL : -1;
        int mR = r.maskR>=0 ? r.maskR : -1;
        for (int x=trackL; x<=trackR; x++) {
            if (mL>=0 && x>=mL && x<=mR) { cls[x] = ZONE_NONE; continue; }
            cls[x] = classifyByLegend(src, x, y1, y2, y3);
        }
        // fill mask by nearest non-masked neighbors (for display/tap context only)
        if (mL>=0) {
            int leftType = ZONE_NONE, rightType = ZONE_NONE;
            for (int x=mL-1; x>=trackL; x--) if (cls[x]!=ZONE_NONE) { leftType=cls[x]; break; }
            for (int x=mR+1; x<=trackR; x++) if (cls[x]!=ZONE_NONE) { rightType=cls[x]; break; }
            int fill = (leftType!=ZONE_NONE) ? leftType : rightType;
            if (leftType!=ZONE_NONE && rightType!=ZONE_NONE) fill = leftType; // prefer left
            for (int x=mL; x<=mR && x<=trackR; x++) cls[x] = fill;
        }

        // runs
        int[] zs=new int[24], ze=new int[24], zt=new int[24]; int zn=0;
        int runType=ZONE_NONE, runStart=trackL;
        int minRun = Math.max(3, (trackR-trackL)/80);
        for (int x=trackL; x<=trackR; x++) {
            int t = cls[x];
            if (t!=runType) {
                if (runType!=ZONE_NONE && x-runStart>=minRun && zn<24) { zs[zn]=runStart; ze[zn]=x-1; zt[zn]=runType; zn++; }
                runType=t; runStart=x;
            }
        }
        if (runType!=ZONE_NONE && trackR-runStart+1>=minRun && zn<24) { zs[zn]=runStart; ze[zn]=trackR; zt[zn]=runType; zn++; }
        // merge adjacent same type (no dark-gap merge needed, mask already filled)
        int[] mzs=new int[24], mze=new int[24], mzt=new int[24]; int mzn=0;
        for (int i=0;i<zn;i++) {
            if (mzn>0 && mzt[mzn-1]==zt[i] && zs[i]-mze[mzn-1] <= Math.max(2,(trackR-trackL)/120)) {
                mze[mzn-1]=ze[i];
            } else { mzs[mzn]=zs[i]; mze[mzn]=ze[i]; mzt[mzn]=zt[i]; mzn++; }
        }

        r.zoneStart = Arrays.copyOf(mzs,mzn);
        r.zoneEnd = Arrays.copyOf(mze,mzn);
        r.zoneType = Arrays.copyOf(mzt,mzn);
    }

    private int classifyByLegend(PixelSource src, int x, int y1, int y2, int y3) {
        int[] ys = {y1,y2,y3};
        int o=0,y=0,bl=0,none=0;
        for (int yy : ys) {
            int c = src.rgb(x,yy);
            int t = classifyPixel(c);
            if (t==ZONE_ORANGE) o++;
            else if (t==ZONE_YELLOW) y++;
            else if (t==ZONE_BLUE) bl++;
            else none++;
        }
        if (o>=2) return ZONE_ORANGE;
        if (y>=2) return ZONE_YELLOW;
        if (bl>=2) return ZONE_BLUE;
        if (o==1 && y==0 && bl==0) return ZONE_ORANGE;
        if (y==1 && o==0 && bl==0) return ZONE_YELLOW;
        return ZONE_NONE;
    }

    private int classifyPixel(int c) {
        int r=R(c), g=G(c), b=B(c);
        if (legendOk) {
            double dO = colorDist(r,g,b, legendOrange);
            double dY = colorDist(r,g,b, legendYellow);
            double dB = colorDist(r,g,b, legendBlue);
            double dN = colorDist(r,g,b, 0x6DA9C3); // empty track fallback
            double min = Math.min(Math.min(dO,dY), Math.min(dB,dN));
            if (min == dO && dO < 12000) return ZONE_ORANGE;
            if (min == dY && dY < 12000) return ZONE_YELLOW;
            if (min == dB && dB < 14000) return ZONE_BLUE;
            if (min == dN) return ZONE_NONE;
            return ZONE_NONE;
        }
        if (isOrangeRaw(c)) return ZONE_ORANGE;
        if (isYellowRaw(c)) return ZONE_YELLOW;
        if (isTrack(c)) return ZONE_NONE;
        return ZONE_NONE;
    }

    private static double colorDist(int r,int g,int b,int rgb2) {
        int r2=(rgb2>>16)&255, g2=(rgb2>>8)&255, b2=rgb2&255;
        int dr=r-r2, dg=g-g2, db=b-b2;
        return dr*dr*0.3 + dg*dg*0.59 + db*db*0.11; // cheap weighted RGB
    }

    // ---------------- P8 tap decision ----------------
    private void decideTap(PixelSource src, long timeMs, FrameResult r) {
        r.tap = false;
        if (!r.beamVisible || r.predictedX < 0 || r.zoneStart.length == 0) {
            resetPassIfOutside(r);
            return;
        }
        int px = r.predictedX;
        int seg = findSegAt(r, px);
        if (seg < 0) {
            lastTappedZoneId = Integer.MIN_VALUE;
            missedBigThisPass = false;
            return;
        }
        int type = r.zoneType[seg];
        if (type == ZONE_BLUE) {
            missedBigThisPass = true;
            return;
        }
        int zoneId = zoneId(r, seg);
        if (zoneId == lastTappedZoneId) return;
        if (lastTapTimeMs >= 0 && timeMs - lastTapTimeMs < minTapIntervalMs) return;

        boolean shouldTap = false;
        String reason = "";
        if (type == ZONE_ORANGE) {
            int center = (r.zoneStart[seg]+r.zoneEnd[seg])/2;
            int halfW = Math.max(1, (r.zoneEnd[seg]-r.zoneStart[seg])/2);
            float vxS = r.beamVx;
            float ttc = (center - r.beamX) / Math.max(1f, Math.abs(vxS)); // ms-ish in px units? better use sec
            // time-based tolerance: use seconds
            float ttcSec = (center - r.beamX) / (Math.abs(vxS) < 1f ? 1f : vxS); // can be negative
            boolean inTime = Math.abs(ttcSec) <= toleranceSec*1000f; // vx is px/s? we store px/s
            // our vx is px/s (see detectBeam)
            float ttcSec2 = (center - r.beamX) / (Math.abs(vxS) < 1f ? 1f : vxS);
            inTime = Math.abs(ttcSec2) <= toleranceSec;
            boolean inPix = Math.abs(px-center) <= Math.max(8, halfW*0.60f);
            if (inTime || inPix) { shouldTap = true; reason = "tap-orange"; }
            else { reason = "orange-wait"; }
            if (shouldTap) missedBigThisPass = false;
        } else if (type == ZONE_YELLOW) {
            boolean hasOrange = hasOrangeInBlock(r, seg);
            if (preferOrange && hasOrange && !missedBigThisPass) {
                reason = "wait-orange";
            } else if (allowYellowFallback) {
                shouldTap = true; reason = "tap-yellow";
            } else {
                reason = "skip-yellow";
            }
        }
        if (shouldTap) {
            r.tap = true;
            r.tapSide = tapSide; tapSide = 1-tapSide;
            r.tapX = (r.tapSide==0) ? (int)(src.width()*0.148f) : (int)(src.width()*0.854f);
            r.tapY = (trackT+trackB)/2;
            r.reason = reason;
            lastTapTimeMs = timeMs;
            lastTappedZoneId = zoneId;
        } else {
            r.reason = reason;
            if (type == ZONE_ORANGE && Math.abs((r.zoneStart[seg]+r.zoneEnd[seg])/2 - r.beamX) > (r.zoneEnd[seg]-r.zoneStart[seg])) {
                missedBigThisPass = true;
            }
        }
    }

    private void resetPassIfOutside(FrameResult r) {
        int px = r.predictedX>=0 ? r.predictedX : r.beamX;
        if (px < 0) { missedBigThisPass=false; lastTappedZoneId=Integer.MIN_VALUE; return; }
        if (findSegAt(r, px) < 0) { missedBigThisPass=false; lastTappedZoneId=Integer.MIN_VALUE; }
    }

    private int findSegAt(FrameResult r, int x) {
        for (int i=0;i<r.zoneStart.length;i++) if (x>=r.zoneStart[i] && x<=r.zoneEnd[i]) return i;
        return -1;
    }
    private boolean hasOrangeInBlock(FrameResult r, int seg) {
        int l=seg, rr2=seg;
        int gap = Math.max(6, (trackR-trackL)/20);
        while (l>0 && r.zoneStart[l]-r.zoneEnd[l-1] <= gap) l--;
        while (rr2<r.zoneStart.length-1 && r.zoneStart[rr2+1]-r.zoneEnd[rr2] <= gap) rr2++;
        for (int i=l;i<=rr2;i++) if (r.zoneType[i]==ZONE_ORANGE) return true;
        return false;
    }
    private int zoneId(FrameResult r, int seg) {
        // stable id: type + quantized center
        int c = (r.zoneStart[seg]+r.zoneEnd[seg])/2;
        int q = c / Math.max(4, (trackR-trackL)/40);
        return r.zoneType[seg]*10000 + q;
    }
}
