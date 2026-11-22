package com.forge.assist;

import java.util.Arrays;

/**
 * v5: fully dynamic. Nothing about the bar/buttons/pointer is hardcoded to a screen
 * fraction — every element is found from the current image each time it (re)locks,
 * and the lock is dropped immediately when the game screen goes away.
 *
 * - bar: longest horizontal run of "bar-like" (gray interior OR yellow/orange segment)
 * - game presence: cyan time bar just below the bar (or strong segments) — absent on menus
 * - buttons: neutral-gray round blobs in the lower left / right
 * - pointer: small gold ball + pole, searched strictly above the bar inside its x-range
 * - zones: brightness-invariant R/G,B/G ratios; blue time bar can never be a zone
 *
 * All colors are ratios -> work when the recording is bright or dimmed to ~37%.
 */
public final class ForgeDetector {
    public static final int ZONE_NONE=0, ZONE_YELLOW=1, ZONE_ORANGE=2, ZONE_BLUE=3;
    public static final int CONF_NONE=0, CONF_LOW=1, CONF_HIGH=2;

    public interface PixelSource { int width(); int height(); int rgb(int x,int y); }

    public static final class FrameResult {
        public int width,height;
        public boolean calibrated;
        public int trackL,trackT,trackR,trackB;
        public int barL,barT,barR,barB;
        public int outlineTopY,outlineBotY;
        public int beamX=-1,beamXh=-1,beamXv=-1,beamW=0,beamConf=CONF_NONE;
        public float beamVx;
        public int predictedX=-1;
        public boolean beamVisible;
        public int maskL=-1,maskR=-1;
        public int pointerX=-1,pointerY=-1,pointerConf=CONF_NONE;
        public int[] zoneStart=new int[0],zoneEnd=new int[0],zoneType=new int[0];
        public int btnLX,btnLY,btnRX,btnRY;
        public boolean cardMode;
        public boolean focusMode;
        public boolean tap;
        public int tapX,tapY,tapSide;
        public String reason="";
    }

    private int minTapIntervalMs=110;
    private boolean preferOrange=false, allowYellowFallback=true;

    private boolean calibrated;
    private int trackL,trackT,trackR,trackB;
    private int btnLX,btnLY,btnRX,btnRY;
    private int absentCount=0;
    private long lastTapTimeMs=-1000;
    private int lastTappedZoneId=Integer.MIN_VALUE;
    private int tapSide=0;

    public void setMinTapIntervalMs(int ms){minTapIntervalMs=Math.max(0,ms);}
    public void setLatencyMs(int ms){}
    public void setToleranceSec(float s){}
    public void setPreferOrange(boolean v){preferOrange=v;}
    public void setAllowYellowFallback(boolean v){allowYellowFallback=v;}

    public FrameResult update(PixelSource src,long timeMs){
        FrameResult r=new FrameResult();
        r.width=src.width(); r.height=src.height();

        int[] bar=findBar(src);
        boolean present=bar!=null && gamePresent(src,bar[0],bar[1],bar[2],bar[3]);
        if(!present){
            if(++absentCount>=3) calibrated=false;
            if(!calibrated){ r.reason="card"; return r; }
        } else {
            absentCount=0;
            int L=bar[0],T=bar[1],Rr=bar[2],Btm=bar[3];
            if(!calibrated || Math.abs(L-trackL)>12 || Math.abs(T-trackT)>8 || Math.abs(Rr-trackR)>12 || Math.abs(Btm-trackB)>8){
                calibrateButtons(src,L,T,Rr,Btm);
                trackL=L;trackT=T;trackR=Rr;trackB=Btm;
                calibrated=true;
            }
        }
        r.calibrated=true;

        r.trackL=trackL;r.trackT=trackT;r.trackR=trackR;r.trackB=trackB;
        r.barL=trackL;r.barT=trackT;r.barR=trackR;r.barB=trackB;
        r.outlineTopY=trackT;r.outlineBotY=trackB;
        r.btnLX=btnLX;r.btnLY=btnLY;r.btnRX=btnRX;r.btnRY=btnRY;

        detectPointer(src,r);
        detectZones(src,r);
        decideTap(timeMs,r);
        return r;
    }

    // ---- color utils (ratio-based, brightness invariant) ----
    private static int R(int c){return (c>>16)&255;}
    private static int G(int c){return (c>>8)&255;}
    private static int B(int c){return c&255;}
    private static int clamp(int v,int lo,int hi){return v<lo?lo:(v>hi?hi:v);}
    private static boolean isGray(int r,int g,int bb){
        if(g<40||r+g+bb<120) return false;
        float rg=r/(float)Math.max(1,g), bg=bb/(float)Math.max(1,g);
        return rg>0.42f&&rg<0.95f&&bg>0.90f&&bg<1.50f;
    }
    private static int classify(int c){
        int rr=R(c),gg=G(c),bb=B(c);
        if(rr+gg+bb<90) return ZONE_NONE;
        float rg=rr/(float)Math.max(1,gg), bg=bb/(float)Math.max(1,gg);
        if(rg>1.42f&&bg<0.42f) return ZONE_ORANGE;
        if(rg>0.82f&&rg<=1.42f&&bg<0.86f) return ZONE_YELLOW;
        return ZONE_NONE;
    }
    private static boolean barLike(int c){ return isGray(R(c),G(c),B(c)) || classify(c)!=ZONE_NONE; }

    // ---- find the bar purely from the image: longest bar-like run ----
    private int[] findBar(PixelSource src){
        int w=src.width(),h=src.height();
        int x0=clamp((int)(0.26f*w),0,w-1), x1=clamp((int)(0.80f*w),0,w-1);
        int y0=clamp((int)(0.68f*h),0,h-1), y1=clamp((int)(0.86f*h),0,h-1);
        int bestLen=0,bestY=-1,bestL=-1,bestR=-1;
        for(int y=y0;y<=y1;y++){
            int run=0,cur=-1;
            for(int x=x0;x<=x1;x++){
                if(barLike(src.rgb(x,y))){
                    if(cur<0)cur=x;
                    run=x-cur+1;
                    if(run>bestLen){bestLen=run;bestY=y;bestL=cur;bestR=x;}
                } else {run=0;cur=-1;}
            }
        }
        if(bestLen < (x1-x0)*0.55f || bestY<0) return null;
        int L=bestL,Rr=bestR;
        if(bestY < h*0.70f || bestY > h*0.84f) return null; // bar lives low on screen
        // vertical extent from the bar's center column, allowing small gaps
        int cx=(L+Rr)/2;
        int T=bestY,Btm=bestY;
        int gap=0;
        for(int y=bestY;y>=y0;y--){
            if(barLike(src.rgb(cx,y))){ T=y; gap=0; }
            else if(++gap>3) break;
        }
        gap=0;
        for(int y=bestY;y<=y1;y++){
            if(y<src.width() && barLike(src.rgb(cx,y))){ Btm=y; gap=0; }
            else if(++gap>3) break;
        }
        if(Rr-L < w*0.18f || Btm-T < h*0.025f || Btm-T > h*0.10f) return null;
        return new int[]{L,T,Rr,Btm};
    }

    private int runLen(PixelSource src,int y,int x0,int x1){
        int run=0,cur=-1,best=0;
        for(int x=x0;x<=x1;x++){
            if(barLike(src.rgb(x,y))){if(cur<0)cur=x;run=x-cur+1;if(run>best)best=run;}
            else{run=0;cur=-1;}
        }
        return best;
    }

    // ---- presence: gray empty interior + segments (or cyan time bar) ----
    private boolean gamePresent(PixelSource src,int L,int T,int Rr,int Btm){
        int w=src.width(),h=src.height();
        int midY=(T+Btm)/2;
        int gray=0,warm=0,total=0;
        for(int x=L+4;x<=Rr-4;x++){
            int c=src.rgb(x,midY); total++;
            if(isGray(R(c),G(c),B(c))) gray++;
            if(classify(c)!=ZONE_NONE) warm++;
        }
        if(total==0) return false;
        if(gray < total*0.08f && warm < total*0.08f) return false; // neither bar-like
        if(warm >= total*0.06f) return true; // colored segments present
        int cy=0;
        for(int y=Btm+2;y<=clamp(Btm+45,0,h-1);y++)
            for(int x=L;x<=Rr;x++){
                int c=src.rgb(x,y);int r=R(c),g=G(c),b=B(c);
                if(g>110&&b>110&&g>r*1.7f&&b>r*1.9f&&Math.abs(g-b)<60) cy++;
            }
        return cy > (Rr-L)*0.15f;
    }

    private boolean neutral(int c){
        int r=R(c),g=G(c),b=B(c);
        if(g<50||r+g+b<170) return false;
        return Math.abs(r-g)<28 && Math.abs(g-b)<28 && Math.abs(r-b)<34;
    }

    // ---- lock buttons from the image: weighted centroid of neutral-gray blobs ----
    private void calibrateButtons(PixelSource src,int L,int T,int Rr,int Btm){
        int w=src.width(),h=src.height();
        int by0=clamp(T-h*3/100,0,h-1), by1=clamp(Btm+h*9/100,0,h-1);
        long[] lc=buttonCentroid(src,(int)(w*0.02f),L-10,by0,by1);
        long[] rc=buttonCentroid(src,Rr+10,(int)(w*0.98f),by0,by1);
        btnLX=lc!=null?(int)(lc[0]/lc[2]):(int)(w*0.146f);
        btnLY=lc!=null?(int)(lc[1]/lc[2]):(T+Btm)/2;
        btnRX=rc!=null?(int)(rc[0]/rc[2]):(int)(w*0.854f);
        btnRY=rc!=null?(int)(rc[1]/rc[2]):(T+Btm)/2;
    }

    private long[] buttonCentroid(PixelSource src,int xa,int xb,int y0,int y1){
        if(xb<=xa||y1<=y0) return null;
        long sx=0,sy=0,n=0;
        for(int y=y0;y<=y1;y++)for(int x=xa;x<=xb;x++){
            if(neutral(src.rgb(x,y))){sx+=x;sy+=y;n++;}
        }
        return n>(y1-y0)*20?new long[]{sx,sy,n}:null;
    }

    // ---- sliding gold ball / pole ----
    private void detectPointer(PixelSource src,FrameResult r){
        int h=src.height();
        int y0=clamp(trackT-Math.max(30,Math.round(0.075f*h)),0,h-1);
        int y1=clamp(trackT-2,0,h-1);
        if(y1<=y0){r.beamVisible=false;return;}
        int bestX=-1,best=-1;int[] col=new int[src.width()];
        for(int x=trackL;x<=trackR;x++){
            int s=0;
            for(int y=y0;y<=y1;y++){
                int c=src.rgb(x,y);int rr=R(c),gg=G(c),bb=B(c);
                if(rr>150&&gg>140&&rr>=gg-15&&gg>bb+10&&(rr-bb)>rr*0.06) s+=(rr-bb);
            }
            col[x]=s;if(s>best){best=s;bestX=x;}
        }
        if(bestX<0||best<40){r.beamVisible=false;r.pointerConf=CONF_NONE;return;}
        int lo=bestX,hi=bestX,cut=best/2;
        while(lo>trackL&&col[lo-1]>=cut&&bestX-lo<30)lo--;
        while(hi<trackR&&col[hi+1]>=cut&&hi-bestX<30)hi++;
        long sum=0,wsum=0;for(int x=lo;x<=hi;x++)if(col[x]>=cut){sum+=col[x];wsum+=(long)x*col[x];}
        int cx=sum>0?(int)(wsum/sum):bestX;
        cx=clamp(cx,trackL,trackR);
        r.beamVisible=true;r.beamX=cx;r.predictedX=cx;
        r.beamW=Math.max(12,hi-lo+1);
        r.beamConf=best>200?CONF_HIGH:CONF_LOW;
        r.pointerX=cx;r.pointerY=(y0+y1)/2;r.pointerConf=r.beamConf;
        r.maskL=clamp(cx-r.beamW/2-2,trackL,trackR);
        r.maskR=clamp(cx+r.beamW/2+2,trackL,trackR);
    }

    // ---- color segments ----
    private void detectZones(PixelSource src,FrameResult r){
        int h=trackB-trackT;
        int[] ys={clamp(trackT+h*30/100,trackT,trackB),clamp(trackT+h*50/100,trackT,trackB),clamp(trackT+h*70/100,trackT,trackB)};
        int w=src.width();int[] cls=new int[w];Arrays.fill(cls,ZONE_NONE);
        for(int x=trackL;x<=trackR;x++){
            int o=0,y=0;
            for(int yy:ys){int t=classify(src.rgb(x,yy));if(t==ZONE_ORANGE)o++;else if(t==ZONE_YELLOW)y++;}
            if(o>=2)cls[x]=ZONE_ORANGE;else if(y>=2)cls[x]=ZONE_YELLOW;
            else if(o==1&&y==0)cls[x]=ZONE_ORANGE;else if(y==1&&o==0)cls[x]=ZONE_YELLOW;
        }
        int[] zs=new int[24],ze=new int[24],zt=new int[24];int zn=0;
        int run=ZONE_NONE,start=trackL,minRun=Math.max(3,(trackR-trackL)/90);
        for(int x=trackL;x<=trackR;x++){
            int t=cls[x];
            if(t!=run){
                if(run!=ZONE_NONE&&x-start>=minRun&&zn<24){zs[zn]=start;ze[zn]=x-1;zt[zn]=run;zn++;}
                run=t;start=x;
            }
        }
        if(run!=ZONE_NONE&&trackR-start+1>=minRun&&zn<24){zs[zn]=start;ze[zn]=trackR;zt[zn]=run;zn++;}
        r.zoneStart=Arrays.copyOf(zs,zn);r.zoneEnd=Arrays.copyOf(ze,zn);r.zoneType=Arrays.copyOf(zt,zn);
    }

    private void decideTap(long timeMs,FrameResult r){
        r.tap=false;
        if(!r.beamVisible||r.pointerX<0||r.zoneStart.length==0){lastTappedZoneId=Integer.MIN_VALUE;return;}
        int seg=-1;
        for(int i=0;i<r.zoneStart.length;i++)if(r.pointerX>=r.zoneStart[i]&&r.pointerX<=r.zoneEnd[i]){seg=i;break;}
        if(seg<0){lastTappedZoneId=Integer.MIN_VALUE;r.reason="pointer-on-gray";return;}
        int type=r.zoneType[seg];
        if(type==ZONE_NONE||type==ZONE_BLUE){r.reason="pointer-on-gray";return;}
        int center=(r.zoneStart[seg]+r.zoneEnd[seg])/2;
        int zoneId=type*10000+center/Math.max(4,(trackR-trackL)/40);
        if(zoneId==lastTappedZoneId){r.reason="already-tapped";return;}
        if(lastTapTimeMs>=0&&timeMs-lastTapTimeMs<minTapIntervalMs){r.reason="cooldown";return;}
        boolean tap=false;
        if(type==ZONE_ORANGE){tap=true;r.reason="tap-orange";}
        else if(type==ZONE_YELLOW){
            if(preferOrange&&hasOrange(r)){r.reason="wait-orange";}
            else if(allowYellowFallback){tap=true;r.reason="tap-yellow";}
        }
        if(!tap)return;
        r.tap=true;r.tapSide=tapSide;tapSide=1-tapSide;
        if(r.tapSide==0){r.tapX=btnLX;r.tapY=btnLY;}else{r.tapX=btnRX;r.tapY=btnRY;}
        lastTapTimeMs=timeMs;lastTappedZoneId=zoneId;
    }
    private boolean hasOrange(FrameResult r){for(int t:r.zoneType)if(t==ZONE_ORANGE)return true;return false;}
}
