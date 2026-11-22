package com.forge.assist;

import java.util.Arrays;

/**
 * v4 geometry-driven detector.
 *
 * Two phases:
 *  1) lock the FIXED geometry once (bar outline + the two hammer buttons) from the
 *     annotated fractions; refine by sampling the white outline locally, then cache.
 *  2) per frame only scan the DYNAMIC parts: the sliding gold pointer above the bar,
 *     and the colored segments inside the bar. No legend scan, no blue-time-bar scan,
 *     no full-frame edge maps -> cheap.
 *
 * Color classification is brightness-invariant (ratios R/G and B/G), so it works both
 * when the game is fully lit and when the recording is dimmed to ~37%. The blue time
 * bar and the bar's empty gray area both fall into ZONE_NONE and are never tapped.
 */
public final class ForgeDetector {
    public static final int ZONE_NONE = 0;
    public static final int ZONE_YELLOW = 1; // SUCCESS  +5/6%
    public static final int ZONE_ORANGE = 2; // BIG SUCCESS +8/10%
    public static final int ZONE_BLUE = 3;   // unused (kept for draw compatibility)

    public static final int CONF_NONE = 0;
    public static final int CONF_LOW = 1;
    public static final int CONF_HIGH = 2;

    // annotated geometry in the 1280x626 reference frame -> fractions
    private static final float BAR_X0 = 442f / 1280f, BAR_X1 = 856f / 1280f;
    private static final float BAR_Y0 = 459f / 626f, BAR_Y1 = 510f / 626f;
    private static final float BTN_L_X = 186.5f / 1280f, BTN_L_Y = 480f / 626f;
    private static final float BTN_R_X = 1092f / 1280f, BTN_R_Y = 482.5f / 626f;
    // pointer floats above the bar; search a band just above the bar top
    private static final float PTR_BAND_TOP = 392f / 626f;
    private static final float PTR_BAND_BOT = 458f / 626f;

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

        public int pointerX = -1, pointerY = -1, pointerConf = CONF_NONE;

        public int[] zoneStart = new int[0];
        public int[] zoneEnd = new int[0];
        public int[] zoneType = new int[0];

        // fixed button centers (capture-image coordinates)
        public int btnLX, btnLY, btnRX, btnRY;

        public boolean cardMode;
        public boolean focusMode;
        public boolean tap;
        public int tapX, tapY, tapSide;
        public String reason = "";
    }

    // configurable
    private int minTapIntervalMs = 110;
    private boolean preferOrange = false;
    private boolean allowYellowFallback = true;

    // fixed geometry cache
    private boolean calibrated;
    private int trackL, trackT, trackR, trackB;
    private int btnLX, btnLY, btnRX, btnRY;
    private int invalidCount = 0;

    // pointer smoothing / tap dedup
    private int lastPtrX = -1;
    private long lastPtrTimeMs = 0;
    private int lastTappedZoneId = Integer.MIN_VALUE;
    private long lastTapTimeMs = -1000;
    private int tapSide = 0;
    private boolean cardMode = false;

    public void setMinTapIntervalMs(int ms) { minTapIntervalMs = Math.max(0, ms); }
    public void setLatencyMs(int ms) { /* kept for API compatibility */ }
    public void setToleranceSec(float s) { /* kept for API compatibility */ }
    public void setPreferOrange(boolean v) { preferOrange = v; }
    public void setAllowYellowFallback(boolean v) { allowYellowFallback = v; }

    public FrameResult update(PixelSource src, long timeMs) {
        FrameResult r = new FrameResult();
        r.width = src.width(); r.height = src.height();

        // Fully per-frame: locate the bar from THIS frame only, no sticky state.
        // If the current picture has no forge bar (card/other screen), nothing is
        // reported and the draw layer naturally draws nothing.
        calibrateFixed(src);
        r.calibrated = calibrated;
        r.btnLX = btnLX; r.btnLY = btnLY; r.btnRX = btnRX; r.btnRY = btnRY;
        if (!calibrated) { r.reason = "no-bar"; return r; }

        r.trackL = trackL; r.trackT = trackT; r.trackR = trackR; r.trackB = trackB;
        r.barL = trackL; r.barT = trackT; r.barR = trackR; r.barB = trackB;
        r.outlineTopY = trackT; r.outlineBotY = trackB;

        detectPointer(src, timeMs, r);
        detectZones(src, r);
        decideTap(timeMs, r);
        return r;
    }

    // ---------------- helpers ----------------
    private static int R(int c){ return (c>>16)&255; }
    private static int G(int c){ return (c>>8)&255; }
    private static int B(int c){ return c&255; }
    private static int clamp(int v,int lo,int hi){ return v<lo?lo:(v>hi?hi:v); }

    /** Brightness-invariant segment classifier: only warm yellow/orange pass. */
    private static int classify(int c) {
        int rr=R(c), gg=G(c), bb=B(c);
        if (rr+gg+bb < 90) return ZONE_NONE;
        float rg = rr / (float)Math.max(1, gg);
        float bg = bb / (float)Math.max(1, gg);
        if (rg > 1.42f && bg < 0.42f) return ZONE_ORANGE;
        if (rg > 0.82f && rg <= 1.42f && bg < 0.86f) return ZONE_YELLOW;
        return ZONE_NONE; // gray empty bar, blue time bar, white outline, background
    }

    // ---------------- phase 1: fixed geometry ----------------
    private void calibrateFixed(PixelSource src) {
        int w=src.width(), h=src.height();
        int l0 = clamp(Math.round(BAR_X0*w),0,w-1), l1 = clamp(Math.round(BAR_X1*w),0,w-1);
        int t0 = clamp(Math.round(BAR_Y0*h),0,h-1), t1 = clamp(Math.round(BAR_Y1*h),0,h-1);
        if (l1-l0 < w*0.15f || t1-t0 < h*0.02f) return;

        btnLX = clamp(Math.round(BTN_L_X*w),0,w-1); btnLY = clamp(Math.round(BTN_L_Y*h),0,h-1);
        btnRX = clamp(Math.round(BTN_R_X*w),0,w-1); btnRY = clamp(Math.round(BTN_R_Y*h),0,h-1);

        int L=l0, T=t0, Rr=l1, Btm=t1;
        // refine top/bottom by the brightest horizontal run near expected rows
        int[] tb = refineBarTB(src, l0, l1, t0, t1);
        if (tb!=null) { T=tb[0]; Btm=tb[1]; }
        // refine left/right by warm/gray run at the vertical middle of the bar
        int midY = (T+Btm)/2;
        int mid = (l0+l1)/2;
        int L2=mid, R2=mid;
        while (L2>l0-25 && barLike(src.rgb(L2-1,midY))) L2--;
        while (R2<l1+25 && barLike(src.rgb(R2+1,midY))) R2++;
        L = clamp(L2,0,w-1); Rr = clamp(R2,0,w-1);
        if (Rr-L < w*0.12f) { L=l0; Rr=l1; T=t0; Btm=t1; }

        // validate THIS frame really is the forge bar: its interior must be mostly
        // gray empty-track and/or warm (yellow/orange) segment pixels. A card/menu
        // screen has almost none (<0.10), so it simply won't be drawn.
        int gray=0, warm=0, n=0;
        int yy=(T+Btm)/2;
        for (int x=L+8; x<=Rr-8; x+=3) {
            int c=src.rgb(x,yy); n++;
            if (isGray(c)) gray++;
            if (classify(c)!=ZONE_NONE) warm++;
        }
        float feat = n>0 ? (gray+warm)/(float)n : 0f;
        calibrated = feat >= 0.12f;
        if (calibrated) { trackL=L; trackT=T; trackR=Rr; trackB=Btm; }
    }

    private static boolean barLike(int c){ return classify(c)!=ZONE_NONE || isGray(c) || isWhite(c); }
    private static boolean isGray(int c){ int r=R(c),g=G(c),b=B(c); return b>=g-10 && g>=r-10 && r+g+b>90 && r+g+b<720; }
    private static boolean isWhite(int c){ return R(c)>195 && G(c)>195 && B(c)>175; }

    private int[] refineBarTB(PixelSource src,int l0,int l1,int t0,int t1){
        int w=src.width(),h=src.height();
        int yTop=-1, sTop=-1, yBot=-1, sBot=-1;
        for (int y=clamp(t0-14,0,h-1); y<=clamp(t0+14,0,h-1); y++){
            int s=0; for(int x=l0+5;x<=l1-5;x+=3){ int c=src.rgb(x,y); s+=R(c)+G(c)+B(c); }
            if(s>sTop){sTop=s;yTop=y;}
        }
        for (int y=clamp(t1-14,0,h-1); y<=clamp(t1+14,0,h-1); y++){
            int s=0; for(int x=l0+5;x<=l1-5;x+=3){ int c=src.rgb(x,y); s+=R(c)+G(c)+B(c); }
            if(s>sBot){sBot=s;yBot=y;}
        }
        if(yTop<0||yBot<0||yBot-yTop<h*0.02f||yBot-yTop>h*0.12f) return null;
        return new int[]{yTop,yBot};
    }

    private boolean barLooksValid(PixelSource src){
        if(!calibrated) return false;
        int w=src.width(),h=src.height();
        if(trackR<=trackL||trackB<=trackT||trackL<0||trackR>=w||trackT<0||trackB>=h) return false;
        int ok=0,n=0;
        for(int x=trackL+10;x<=trackR-10;x+=Math.max(6,(trackR-trackL)/12)){
            int c=src.rgb(x,(trackT+trackB)/2); n++;
            if(c!=0&&(R(c)+G(c)+B(c))>80) ok++;
        }
        return n>0&&ok>=n/2;
    }

    // ---------------- phase 2a: sliding gold pointer ----------------
    private void detectPointer(PixelSource src, long timeMs, FrameResult r){
        int w=src.width(),h=src.height();
        // Only the band just above the bar, and strictly within the bar's x-range.
        // The small gold ball + its pole always sit above the bar inside this range;
        // restricting x is what rejects the big white player ball to the right.
        int y0=clamp(trackT-Math.max(30,Math.round(0.075f*h)),0,h-1);
        int y1=clamp(trackT-2,0,h-1);
        if(y1<=y0){ r.beamVisible=false; return; }
        int x0=trackL, x1=trackR;
        int bestX=-1; int best=-1;
        int[] col=new int[w];
        for(int x=x0;x<=x1;x++){
            int s=0;
            for(int y=y0;y<=y1;y++){
                int c=src.rgb(x,y);
                int rr=R(c),gg=G(c),bb=B(c);
                // gold / warm-white of the ball and its pole
                if(rr>150&&gg>140&&rr>=gg-15&&gg>bb+10&&(rr-bb)>rr*0.06){
                    s += (rr-bb);
                }
            }
            col[x]=s; if(s>best){best=s;bestX=x;}
        }
        if(bestX<0||best<40){ r.beamVisible=false; r.pointerConf=CONF_NONE; return; }
        int lo=bestX,hi=bestX; int cut=best/2;
        while(lo>x0&&col[lo-1]>=cut&&bestX-lo<30) lo--;
        while(hi<x1&&col[hi+1]>=cut&&hi-bestX<30) hi++;
        long sum=0,wsum=0;
        for(int x=lo;x<=hi;x++){int s=col[x];if(s>=cut){sum+=s;wsum+=(long)x*s;}}
        int cx=sum>0?(int)(wsum/sum):bestX;
        cx=clamp(cx,trackL,trackR);

        r.beamVisible=true; r.beamX=cx; r.predictedX=cx;
        r.beamW=Math.max(12,hi-lo+1);
        r.beamConf=best>200?CONF_HIGH:CONF_LOW;
        r.pointerX=cx; r.pointerY=(y0+y1)/2; r.pointerConf=r.beamConf;
        r.maskL=clamp(cx-r.beamW/2-2,trackL,trackR);
        r.maskR=clamp(cx+r.beamW/2+2,trackL,trackR);

        if(lastPtrX>=0&&timeMs>lastPtrTimeMs&&timeMs-lastPtrTimeMs<250){
            float inst=(cx-lastPtrX)*1000f/(timeMs-lastPtrTimeMs);
            r.beamVx=inst;
        }
        lastPtrX=cx; lastPtrTimeMs=timeMs;
    }

    // ---------------- phase 2b: color segments in the bar ----------------
    private void detectZones(PixelSource src, FrameResult r){
        int h=trackB-trackT;
        int[] ys={
            clamp(trackT+h*30/100,trackT,trackB),
            clamp(trackT+h*50/100,trackT,trackB),
            clamp(trackT+h*70/100,trackT,trackB)
        };
        int w=src.width();
        int[] cls=new int[w];
        Arrays.fill(cls,ZONE_NONE);
        for(int x=trackL;x<=trackR;x++){
            int o=0,y=0;
            for(int yy:ys){int t=classify(src.rgb(x,yy));if(t==ZONE_ORANGE)o++;else if(t==ZONE_YELLOW)y++;}
            if(o>=2)cls[x]=ZONE_ORANGE;else if(y>=2)cls[x]=ZONE_YELLOW;
            else if(o==1&&y==0)cls[x]=ZONE_ORANGE;else if(y==1&&o==0)cls[x]=ZONE_YELLOW;
        }
        int[] zs=new int[24],ze=new int[24],zt=new int[24];int zn=0;
        int run=ZONE_NONE,start=trackL;
        int minRun=Math.max(3,(trackR-trackL)/90);
        for(int x=trackL;x<=trackR;x++){
            int t=cls[x];
            if(t!=run){
                if(run!=ZONE_NONE&&x-start>=minRun&&zn<24){zs[zn]=start;ze[zn]=x-1;zt[zn]=run;zn++;}
                run=t;start=x;
            }
        }
        if(run!=ZONE_NONE&&trackR-start+1>=minRun&&zn<24){zs[zn]=start;ze[zn]=trackR;zt[zn]=run;zn++;}
        // merge tiny same-type gaps
        int[] ms=new int[24],me=new int[24],mt=new int[24];int mn=0;
        for(int i=0;i<zn;i++){
            if(mn>0&&mt[mn-1]==zt[i]&&zs[i]-me[mn-1]<=Math.max(3,(trackR-trackL)/120)) me[mn-1]=ze[i];
            else{ms[mn]=zs[i];me[mn]=ze[i];mt[mn]=zt[i];mn++;}
        }
        r.zoneStart=Arrays.copyOf(ms,mn);
        r.zoneEnd=Arrays.copyOf(me,mn);
        r.zoneType=Arrays.copyOf(mt,mn);
    }

    // ---------------- phase 2c: tap decision ----------------
    private void decideTap(long timeMs, FrameResult r){
        r.tap=false;
        if(!r.beamVisible||r.pointerX<0||r.zoneStart.length==0){
            lastTappedZoneId=Integer.MIN_VALUE; return;
        }
        int px=r.pointerX;
        int seg=-1;
        for(int i=0;i<r.zoneStart.length;i++) if(px>=r.zoneStart[i]&&px<=r.zoneEnd[i]){seg=i;break;}
        if(seg<0){ lastTappedZoneId=Integer.MIN_VALUE; r.reason="pointer-on-gray"; return; }
        int type=r.zoneType[seg];
        if(type==ZONE_NONE||type==ZONE_BLUE){ r.reason="pointer-on-gray"; return; }

        int center=(r.zoneStart[seg]+r.zoneEnd[seg])/2;
        int zoneId=type*10000+center/Math.max(4,(trackR-trackL)/40);
        if(zoneId==lastTappedZoneId){ r.reason="already-tapped"; return; }
        if(lastTapTimeMs>=0&&timeMs-lastTapTimeMs<minTapIntervalMs){ r.reason="cooldown"; return; }

        boolean shouldTap=false;
        if(type==ZONE_ORANGE){ shouldTap=true; r.reason="tap-orange"; }
        else if(type==ZONE_YELLOW){
            if(preferOrange&&hasOrangeNear(r,seg)){ r.reason="wait-orange"; }
            else if(allowYellowFallback){ shouldTap=true; r.reason="tap-yellow"; }
            else r.reason="skip-yellow";
        }
        if(!shouldTap) return;

        r.tap=true;
        r.tapSide=tapSide; tapSide=1-tapSide;
        if(r.tapSide==0){ r.tapX=btnLX; r.tapY=btnLY; }
        else{ r.tapX=btnRX; r.tapY=btnRY; }
        lastTapTimeMs=timeMs; lastTappedZoneId=zoneId;
    }

    private boolean hasOrangeNear(FrameResult r,int seg){
        for(int i=0;i<r.zoneType.length;i++) if(r.zoneType[i]==ZONE_ORANGE) return true;
        return false;
    }
}
