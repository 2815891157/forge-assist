package com.forge.assist;

/**
 * 「测试」专用：只做一件事 —— 把喂进来的 ROI 裁图和用户上传的判定条特写做模板匹配。
 * 匹配成功（失配→命中的上升沿）就返回 true，调用方据此发一次点击。
 * 不做判定线、不做分段、不做 shouldTap、不输出 Result；与主引擎完全无关。
 * 模板已降采样成 20x30 亮度矩阵内嵌，纯 Java，不依赖 Android API。
 */
public final class TemplateEngine {
    private static final int TW = 20, TH = 30;
    private static final float[] T = new float[] { 210f, 210f, 211f, 211f, 212f, 215f, 218f, 221f, 222f, 223f, 222f, 222f, 221f, 218f, 217f, 215f, 213f, 212f, 211f, 211f, 248f, 248f, 248f, 245f, 245f, 242f, 240f, 237f, 236f, 234f, 234f, 234f, 237f, 240f, 243f, 246f, 247f, 248f, 248f, 249f, 244f, 242f, 241f, 241f, 239f, 238f, 237f, 234f, 231f, 231f, 231f, 231f, 234f, 236f, 237f, 239f, 242f, 243f, 243f, 243f, 208f, 207f, 207f, 207f, 209f, 213f, 216f, 218f, 219f, 219f, 219f, 219f, 216f, 216f, 213f, 209f, 209f, 207f, 206f, 207f, 172f, 171f, 171f, 174f, 179f, 186f, 194f, 200f, 205f, 208f, 207f, 205f, 201f, 193f, 186f, 179f, 174f, 172f, 170f, 171f, 160f, 160f, 162f, 165f, 169f, 178f, 187f, 196f, 200f, 203f, 203f, 201f, 196f, 185f, 177f, 168f, 164f, 159f, 159f, 159f, 158f, 158f, 160f, 163f, 167f, 176f, 185f, 194f, 201f, 202f, 202f, 201f, 194f, 185f, 176f, 167f, 161f, 159f, 158f, 158f, 158f, 158f, 160f, 163f, 167f, 176f, 185f, 194f, 201f, 203f, 202f, 201f, 194f, 185f, 176f, 167f, 161f, 159f, 158f, 158f, 158f, 158f, 159f, 162f, 167f, 176f, 186f, 195f, 201f, 202f, 202f, 200f, 195f, 186f, 175f, 167f, 161f, 159f, 158f, 159f, 159f, 158f, 159f, 162f, 167f, 176f, 186f, 195f, 201f, 203f, 202f, 200f, 195f, 186f, 175f, 167f, 161f, 159f, 158f, 159f, 159f, 158f, 159f, 162f, 167f, 176f, 187f, 194f, 200f, 203f, 202f, 199f, 195f, 185f, 175f, 166f, 162f, 158f, 158f, 159f, 159f, 158f, 159f, 162f, 167f, 176f, 187f, 194f, 200f, 203f, 202f, 199f, 195f, 185f, 175f, 166f, 162f, 158f, 158f, 159f, 158f, 158f, 159f, 163f, 167f, 176f, 186f, 195f, 200f, 203f, 202f, 199f, 194f, 186f, 175f, 167f, 161f, 158f, 158f, 159f, 158f, 158f, 159f, 163f, 167f, 176f, 186f, 195f, 200f, 203f, 202f, 199f, 194f, 186f, 175f, 167f, 161f, 158f, 158f, 159f, 158f, 159f, 161f, 163f, 167f, 176f, 186f, 195f, 200f, 203f, 202f, 199f, 195f, 184f, 175f, 167f, 162f, 158f, 158f, 158f, 158f, 159f, 161f, 163f, 167f, 176f, 186f, 194f, 200f, 203f, 202f, 199f, 195f, 184f, 175f, 166f, 162f, 158f, 158f, 158f, 158f, 159f, 161f, 163f, 167f, 176f, 185f, 194f, 199f, 202f, 202f, 199f, 195f, 185f, 176f, 166f, 162f, 158f, 158f, 158f, 158f, 159f, 161f, 163f, 167f, 176f, 185f, 194f, 199f, 202f, 202f, 199f, 195f, 184f, 175f, 166f, 161f, 158f, 158f, 158f, 158f, 159f, 161f, 163f, 167f, 176f, 185f, 194f, 199f, 202f, 202f, 200f, 195f, 184f, 174f, 166f, 161f, 159f, 158f, 158f, 158f, 159f, 161f, 163f, 167f, 176f, 185f, 194f, 199f, 202f, 202f, 200f, 195f, 184f, 174f, 166f, 161f, 159f, 158f, 158f, 158f, 159f, 161f, 163f, 167f, 176f, 186f, 195f, 199f, 203f, 202f, 199f, 194f, 184f, 174f, 166f, 163f, 159f, 158f, 158f, 158f, 159f, 161f, 163f, 167f, 176f, 186f, 195f, 199f, 203f, 202f, 199f, 194f, 184f, 174f, 166f, 163f, 159f, 158f, 158f, 158f, 159f, 161f, 163f, 167f, 176f, 186f, 195f, 201f, 203f, 202f, 200f, 194f, 185f, 175f, 167f, 163f, 159f, 158f, 158f, 158f, 159f, 161f, 163f, 167f, 176f, 186f, 195f, 201f, 203f, 202f, 200f, 195f, 185f, 175f, 167f, 163f, 159f, 158f, 158f, 158f, 159f, 160f, 163f, 167f, 176f, 186f, 195f, 201f, 203f, 202f, 199f, 195f, 184f, 175f, 167f, 162f, 159f, 158f, 158f, 158f, 159f, 162f, 165f, 169f, 178f, 186f, 195f, 202f, 203f, 203f, 200f, 195f, 185f, 176f, 167f, 164f, 160f, 159f, 159f, 174f, 172f, 174f, 178f, 182f, 189f, 196f, 205f, 208f, 209f, 208f, 205f, 201f, 193f, 185f, 179f, 176f, 172f, 172f, 171f, 210f, 208f, 210f, 210f, 211f, 215f, 219f, 221f, 221f, 220f, 220f, 221f, 219f, 214f, 213f, 212f, 210f, 207f, 208f, 208f, 245f, 243f, 241f, 240f, 241f, 239f, 237f, 234f, 234f, 232f, 232f, 234f, 237f, 239f, 239f, 240f, 241f, 241f, 241f, 241f, 101f, 101f, 101f, 100f, 99f, 99f, 98f, 98f, 95f, 95f, 96f, 97f, 97f, 98f, 99f, 100f, 100f, 100f, 101f, 101f };
    private static final float[] TCOL = new float[TW];
    private static final float[] TROW = new float[TH];
    static {
        for (int i = 0; i < TW; ++i) {
            float sum = 0f;
            for (int j = 0; j < TH; ++j) sum += T[j * TW + i];
            TCOL[i] = sum / TH;
        }
        for (int j = 0; j < TH; ++j) {
            float sum = 0f;
            for (int i = 0; i < TW; ++i) sum += T[j * TW + i];
            TROW[j] = sum / TW;
        }
    }

    private boolean wasMatched = false;
    /** 最近一帧的最高相关分数，便于调试状态行显示、调阈值。 */
    public volatile double lastBest = -2.0;

    public void reset() { wasMatched = false; lastBest = -2.0; }

    private static float lumi(int p) {
        int r = (p >> 16) & 255, g = (p >> 8) & 255, b = p & 255;
        return 0.30f * r + 0.59f * g + 0.11f * b;
    }

    /** ROI 降采样到最长边 <= MAX，避免多尺度滑窗在整帧分辨率上爆炸。 */
    private static final int MAX = 160;
    private static float[] shrink(int[] argb, int w, int h, int[] outWH) {
        float k = Math.min(1f, (float) MAX / Math.max(w, h));
        int sw = Math.max(8, Math.round(w * k));
        int sh = Math.max(8, Math.round(h * k));
        float[] s = new float[sw * sh];
        // 最近邻：O(sw*sh) 而不是对整 ROI 做 box 卷积，全分辨率下省掉几十万次逐像素。
        for (int y = 0; y < sh; ++y) {
            int sy = Math.min(h - 1, y * h / sh);
            int row = sy * w;
            for (int x = 0; x < sw; ++x) {
                int sx = Math.min(w - 1, x * w / sw);
                s[y * sw + x] = lumi(argb[row + sx]);
            }
        }
        outWH[0] = sw; outWH[1] = sh;
        return s;
    }

    private static double corr(float[] a, float[] b, int n) {
        double ma = 0, mb = 0;
        for (int i = 0; i < n; ++i) { ma += a[i]; mb += b[i]; }
        ma /= n; mb /= n;
        double num = 0, da = 0, db = 0;
        for (int i = 0; i < n; ++i) {
            double x = a[i] - ma, y = b[i] - mb;
            num += x * y; da += x * x; db += y * y;
        }
        return (da < 1e-3 || db < 1e-3) ? -1.0 : num / Math.sqrt(da * db);
    }

    /** 窗口内列/行投影与模板投影的相关。背景是常数，减均值后自动抵消，
     *  比逐像素二维 NCC 对"窗口比目标略大"鲁棒得多；且复用缓冲、不每窗分配数组。 */
    private static double score(float[] s, int sw, int sh, int x, int y, int bw, int bh,
                                float[] col, float[] row) {
        java.util.Arrays.fill(col, 0f);
        java.util.Arrays.fill(row, 0f);
        for (int j = 0; j < TH; ++j) {
            int sy = Math.min(sh - 1, y + j * bh / TH);
            int base = sy * sw;
            for (int i = 0; i < TW; ++i) {
                int sx = Math.min(sw - 1, x + i * bw / TW);
                float v = s[base + sx];
                col[i] += v; row[j] += v;
            }
        }
        for (int i = 0; i < TW; ++i) col[i] /= TH;
        for (int j = 0; j < TH; ++j) row[j] /= TW;
        return 0.62 * corr(col, TCOL, TW) + 0.38 * corr(row, TROW, TH);
    }

    /** 返回 true 仅在本帧「从没匹配到匹配」，避免模板持续可见时每帧狂点。 */
    public boolean match(int[] argb, int w, int h) {
        boolean hit = false;
        if (argb != null && argb.length >= w * h && w >= 16 && h >= 16) {
            int[] wh = new int[2];
            float[] s = shrink(argb, w, h, wh);
            int sw = wh[0], sh = wh[1];
            // 尺度按"窗宽 × 模板长宽比"生成，比固定百分比网格更能覆盖目标在 ROI 里的实际占比。
            int[] wf = { 16, 24, 34, 46, 60, 76, 94 };
            float[] ar = { 0.65f, 0.95f, 1.35f };
            float[] col = new float[TW], row = new float[TH];
            double best = -2.0;
            for (int a : wf) {
                int bw = Math.max(8, sw * a / 100);
                int stepX = Math.max(2, bw / 6);
                for (float k : ar) {
                    int bh = Math.min(sh, Math.max(8, Math.round(bw * (TH / (float) TW) * k)));
                    int stepY = Math.max(2, bh / 6);
                    for (int y = 0; y + bh <= sh; y += stepY) {
                        for (int x = 0; x + bw <= sw; x += stepX) {
                            double v = score(s, sw, sh, x, y, bw, bh, col, row);
                            if (v > best) best = v;
                        }
                    }
                }
            }
            lastBest = best;
            hit = best >= 0.75;
        }
        boolean fire = hit && !wasMatched;
        wasMatched = hit;
        return fire;
    }
}
