import com.forge.assist.ForgeDetector;
import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;

public class DetectorVideoTest {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.out.println("usage: DetectorVideoTest <framesDir> <outDir> [latencyMs] [toleranceSec]");
            return;
        }
        Path frames = Paths.get(args[0]);
        Path out = Paths.get(args[1]);
        Files.createDirectories(out);
        int latency = args.length > 2 ? Integer.parseInt(args[2]) : 50;
        float tol = args.length > 3 ? Float.parseFloat(args[3]) : 0.030f;

        List<Path> files;
        try (Stream<Path> s = Files.list(frames)) {
            files = s.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".png"))
                     .sorted().collect(Collectors.toList());
        }
        System.out.println("frames="+files.size());

        ForgeDetector det = new ForgeDetector();
        det.setLatencyMs(latency);
        det.setToleranceSec(tol);

        StringBuilder csv = new StringBuilder();
        csv.append("frameIndex,timestampMs,beamX_h,beamX_v,beamW,beamConf,beamX,vx,xPred,")
           .append("zoneAtBeam,zoneAtPred,cardMode,focusMode,tap,tapSide,reason\n");

        int idx=0;
        long prevBeam=-1; long prevT=-1;
        List<Double> speeds = new ArrayList<>();
        List<int[]> taps = new ArrayList<>();
        for (Path p : files) {
            idx++;
            BufferedImage im = ImageIO.read(p.toFile());
            final BufferedImage img = im;
            ForgeDetector.PixelSource src = new ForgeDetector.PixelSource() {
                public int width(){ return img.getWidth(); }
                public int height(){ return img.getHeight(); }
                public int rgb(int x,int y){ return img.getRGB(x,y) & 0xFFFFFF; }
            };
            long tMs = Math.round((idx-1) * (1000.0/60.0));
            ForgeDetector.FrameResult r = det.update(src, tMs);
            if (r.beamX>=0 && prevBeam>=0 && tMs>prevT) {
                long dt=tMs-prevT;
                if(dt>0) speeds.add((r.beamX-prevBeam)*1000.0/dt);
            }
            if (r.beamX>=0) { prevBeam=r.beamX; prevT=tMs; }
            if (r.tap) taps.add(new int[]{idx, r.predictedX});

            String zb = zoneName(r, r.beamX);
            String zp = zoneName(r, r.predictedX);
            csv.append(idx).append(',').append(tMs).append(',')
               .append(r.beamXh).append(',').append(r.beamXv).append(',')
               .append(r.beamW).append(',').append(r.beamConf).append(',')
               .append(r.beamX).append(',').append(String.format(Locale.US,"%.2f",r.beamVx)).append(',')
               .append(r.predictedX).append(',')
               .append(zb).append(',').append(zp).append(',')
               .append(r.cardMode).append(',').append(r.focusMode).append(',')
               .append(r.tap).append(',').append(r.tapSide).append(',')
               .append(r.reason.replace(","," ")).append('\n');

            BufferedImage ann = annotate(img, r, idx, tMs);
            int ow = Math.max(1, (int)(ann.getWidth()*0.5));
            int oh = Math.max(1, (int)(ann.getHeight()*0.5));
            BufferedImage small = new BufferedImage(ow, oh, BufferedImage.TYPE_INT_RGB);
            Graphics2D g2 = small.createGraphics();
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g2.drawImage(ann, 0, 0, ow, oh, null);
            g2.dispose();
            ImageIO.write(small, "jpg", out.resolve(String.format("%06d.jpg", idx)).toFile());
        }
        Files.write(out.resolve("summary.csv"), csv.toString().getBytes("UTF-8"));

        if (!speeds.isEmpty()) {
            Collections.sort(speeds);
            double p10=speeds.get(speeds.size()*10/100);
            double p50=speeds.get(speeds.size()/2);
            double p90=speeds.get(speeds.size()*90/100);
            System.out.printf(Locale.US,"speed px/s p10=%.1f p50=%.1f p90=%.1f%n",p10,p50,p90);
        }
        System.out.println("taps="+taps.size());
        for (int i=0;i<taps.size();i++) System.out.println("tap "+taps.get(i)[0]+" pred="+taps.get(i)[1]);
        System.out.println("wrote "+out.resolve("summary.csv"));
    }

    static String zoneName(ForgeDetector.FrameResult r, int x) {
        if (x<0) return "none";
        for (int i=0;i<r.zoneStart.length;i++) if (x>=r.zoneStart[i]&&x<=r.zoneEnd[i]) {
            int t=r.zoneType[i];
            return t==ForgeDetector.ZONE_ORANGE?"orange":t==ForgeDetector.ZONE_YELLOW?"yellow":t==ForgeDetector.ZONE_BLUE?"blue":"none";
        }
        return "none";
    }

    static BufferedImage annotate(BufferedImage img, ForgeDetector.FrameResult r, int idx, long tMs) {
        BufferedImage out = new BufferedImage(img.getWidth(), img.getHeight(), BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.drawImage(img,0,0,null);
        g.setStroke(new BasicStroke(3f));
        g.setColor(new Color(0,255,0,200));
        g.drawRect(r.barL, r.barT, r.barR-r.barL, r.barB-r.barT);
        g.setColor(new Color(0,255,0,70));
        g.fillRect(r.trackL, r.trackT, r.trackR-r.trackL, r.trackB-r.trackT);
        for (int i=0;i<r.zoneStart.length;i++) {
            Color c = r.zoneType[i]==ForgeDetector.ZONE_ORANGE ? new Color(255,140,0,110)
                    : r.zoneType[i]==ForgeDetector.ZONE_YELLOW ? new Color(255,255,0,100)
                    : new Color(0,160,255,90);
            g.setColor(c);
            g.fillRect(r.zoneStart[i], r.trackT, r.zoneEnd[i]-r.zoneStart[i], r.trackB-r.trackT);
        }
        if (r.maskL>=0) {
            g.setColor(new Color(120,120,120,110));
            g.fillRect(r.maskL, r.barT-30, r.maskR-r.maskL, r.barB-r.barT+60);
        }
        if (r.beamX>=0) { g.setColor(new Color(255,0,255,230)); g.fillRect(r.beamX-2, r.barT-40, 4, r.barB-r.barT+80); }
        if (r.predictedX>=0) { g.setColor(new Color(0,255,255,230)); g.fillRect(r.predictedX-1, r.barT-40, 2, r.barB-r.barT+80); }
        int by=(r.trackT+r.trackB)/2;
        int br=(int)(img.getWidth()*0.066f);
        int lx=(int)(img.getWidth()*0.148f), rx=(int)(img.getWidth()*0.854f);
        g.setColor(new Color(255,0,0,230));
        g.setStroke(new BasicStroke(4f));
        g.drawOval(lx-br,by-br,br*2,br*2);
        g.drawOval(rx-br,by-br,br*2,br*2);
        if (r.tap) {
            g.setColor(new Color(255,0,0,255));
            g.drawLine(r.tapSide==0?lx:rx, by, r.predictedX>=0?r.predictedX:r.beamX, by);
        }
        g.setColor(Color.WHITE);
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 22));
        g.drawString(String.format("f=%d t=%d beam=%d conf=%d pred=%d %s/%s tap=%s %s card=%b focus=%b",
                idx,tMs,r.beamX,r.beamConf,r.predictedX,
                zoneName(r,r.beamX),zoneName(r,r.predictedX),r.tap,r.reason,r.cardMode,r.focusMode), 20, 36);
        g.dispose();
        return out;
    }
}
