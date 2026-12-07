package com.dawoer.npullm.mcp.ui;

/**
 * vc191：screen_capture 的纯逻辑（帧预算与尺寸钳制）。
 *
 * 帧预算硬约束来自多模态那批的结论：每帧都要过一次解码 + 编码，
 * 1080x2340 原始 PNG 转 base64 约 2MB，客户端会被单条响应拖死。
 * 所以默认长边 720 + JPEG 75，超过 MAX_B64 再降一档，只降一次（不无限重试）。
 */
public final class McpScreenLogic {

    public static final int DEFAULT_WIDTH = 720;
    public static final int MIN_WIDTH = 240;
    public static final int MAX_WIDTH = 1440;

    public static final int DEFAULT_QUALITY = 75;
    public static final int MIN_QUALITY = 30;
    public static final int MAX_QUALITY = 95;

    /** base64 后长度上限（约 1.2MB 原图）。超过就降档，避免客户端读不完。 */
    public static final int MAX_B64 = 1600000;
    /** 降档目标（只降一次）。 */
    public static final int FALLBACK_WIDTH = 480;
    public static final int FALLBACK_QUALITY = 60;

    /** vc194 像素指纹网格（24 x 32）与顶部跳过比例（状态栏）。 */
    public static final int SIG_COLS = 24;
    public static final int SIG_ROWS = 32;
    public static final int SIG_TOP_SKIP_PCT = 6;

    private McpScreenLogic() {}

    /**
     * vc194：粗粒度像素指纹。同一个界面稳定、内容一变（换排序 / 换页 / 弹层）指纹必变。
     * 只采样每格内最多 8x8 个点，2.5M 像素的整屏也就几万次取值。
     * 参数非法或 topSkip 吃掉整屏 → null（调用方按「没有证据」处理）。
     */
    public static String pixelSig(int w, int h, int[] argb, int topSkip) {
        if (w <= 0 || h <= 0 || argb == null || argb.length < w * h) return null;
        if (topSkip >= h) return null;          // 顶部跳过吃掉整屏 = 没有可比区域
        int y0 = Math.max(0, topSkip);
        int bandH = h - y0;
        if (bandH <= 0) return null;
        StringBuilder sb = new StringBuilder(SIG_COLS * SIG_ROWS);
        for (int r = 0; r < SIG_ROWS; r++) {
            int ya = y0 + (int) ((long) bandH * r / SIG_ROWS);
            int yb = y0 + (int) ((long) bandH * (r + 1) / SIG_ROWS);
            if (yb <= ya) yb = ya + 1;
            for (int c = 0; c < SIG_COLS; c++) {
                int xa = (int) ((long) w * c / SIG_COLS);
                int xb = (int) ((long) w * (c + 1) / SIG_COLS);
                if (xb <= xa) xb = xa + 1;
                int stepY = Math.max(1, (yb - ya) / 8);
                int stepX = Math.max(1, (xb - xa) / 8);
                long sum = 0L;
                int n = 0;
                for (int y = ya; y < yb && y < h; y += stepY) {
                    int row = y * w;
                    for (int x = xa; x < xb && x < w; x += stepX) {
                        int v = argb[row + x];
                        int lum = (((v >> 16) & 0xFF) * 77 + ((v >> 8) & 0xFF) * 150 + (v & 0xFF) * 29) >> 8;
                        sum += lum;
                        n++;
                    }
                }
                int avg = n == 0 ? 0 : (int) (sum / n);
                sb.append((char) ('a' + Math.min(25, avg * 26 / 256)));
            }
        }
        return sb.toString();
    }

    public static int clampWidth(int w) {
        if (w <= 0) return DEFAULT_WIDTH;
        return Math.max(MIN_WIDTH, Math.min(MAX_WIDTH, w));
    }

    public static int clampQuality(int q) {
        if (q <= 0) return DEFAULT_QUALITY;
        return Math.max(MIN_QUALITY, Math.min(MAX_QUALITY, q));
    }

    /** 按长边缩放，保持宽高比；已经小于目标尺寸就原样返回。 */
    public static int[] scaleFor(int w, int h, int maxW) {
        int mw = clampWidth(maxW);
        if (w <= 0 || h <= 0) return new int[]{mw, mw};
        int longSide = Math.max(w, h);
        if (longSide <= mw) return new int[]{w, h};
        double k = (double) mw / (double) longSide;
        int nw = Math.max(1, (int) Math.round(w * k));
        int nh = Math.max(1, (int) Math.round(h * k));
        return new int[]{nw, nh};
    }
}
