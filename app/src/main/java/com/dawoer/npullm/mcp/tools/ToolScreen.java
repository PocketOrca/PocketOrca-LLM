package com.dawoer.npullm.mcp.tools;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import com.dawoer.npullm.mcp.McpParamCheck;
import com.dawoer.npullm.mcp.McpResult;
import com.dawoer.npullm.mcp.McpToolDef;
import com.dawoer.npullm.mcp.shell.ShellClient;
import com.dawoer.npullm.mcp.ui.McpScreenLogic;
import com.dawoer.npullm.mcp.ui.McpUiLogic;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;

/**
 * vc191：screen_capture —— 看一眼当前屏幕（单帧，不是录屏）。
 *
 * 为什么必须有它：ui_dump 只能看**原生控件树**，实测我们自己的 WebView 页面 dump 出来
 * 只有 801B、无子节点；Flutter / 游戏 / Canvas 同理。这类界面除截图外没有任何观察手段。
 *
 * 采集路径（零 MediaProjection，不弹授权）：
 *   1. 首选：Shizuku shell 把 PNG 写到**应用自己的外部目录**
 *      `/sdcard/Android/data/<pkg>/files/mcp_shot/`，:mcp 进程直接读（同应用、无权限）
 *   2. 兜底：写 /data/local/tmp 后 shell `base64 -w0` 走 stdout 回传
 *      （shell_data_file 对 untrusted_app 通常不可读，所以只在首选失败时用）
 * 两路都在结果里回 `via`，不猜、不静默。
 *
 * 护栏与 ui.* 同源：息屏/锁屏拒、黑名单应用（微信/支付/银行）拒、帧预算钳制。
 * FLAG_SECURE 界面截出来是全黑，系统层无解 —— 结果里固定说明，避免被当成工具坏了。
 */
public final class ToolScreen {

    private static final String SHOT_DIR = "mcp_shot";
    private static final String EXT_NAME = "shot.png";
    private static final String TMP_PATH = "/data/local/tmp/po_shot.png";
    private static final String BIN_SH = "/system/bin/sh";

    private ToolScreen() {}

    public static McpToolDef def(Context ctx) {
        JSONObject props = new JSONObject();
        try {
            props.put("max_width", McpParamCheck.schemaInteger(
                    "长边像素上限（默认 720，范围 240-1440；越小越快、越省 token）",
                    McpScreenLogic.MIN_WIDTH, McpScreenLogic.MAX_WIDTH, McpScreenLogic.DEFAULT_WIDTH));
            props.put("quality", McpParamCheck.schemaInteger(
                    "JPEG 质量（默认 75，范围 30-95）",
                    McpScreenLogic.MIN_QUALITY, McpScreenLogic.MAX_QUALITY, McpScreenLogic.DEFAULT_QUALITY));
        } catch (Exception ignored) { }
        return new McpToolDef(
                "screen_capture",
                "看一眼当前屏幕",
                "截取当前屏幕一帧并以图片返回。用于 ui_dump 看不到的界面（WebView / Flutter / 游戏 / 自绘 UI），"
                        + "或需要判断颜色、是否变灰、进度条这类视觉状态时。"
                        + "微信/支付宝/银行等应用会被拒绝；启用了 FLAG_SECURE 的界面（银行、支付、部分安全页）"
                        + "会返回全黑图，这是系统保护，无解。单帧，不要用于连续录像。",
                McpParamCheck.objectSchema(props, null),
                McpToolDef.LEVEL_READ,
                new Capturer(ctx),
                true,
                new ToolUi.UiGate(ctx));
    }

    static final class Capturer implements McpToolDef.Executor {
        private final Context ctx;

        Capturer(Context ctx) {
            this.ctx = ctx.getApplicationContext();
        }

        @Override
        public McpResult exec(JSONObject args) {
            int maxW = McpScreenLogic.clampWidth(args == null ? 0 : args.optInt("max_width", 0));
            int quality = McpScreenLogic.clampQuality(args == null ? 0 : args.optInt("quality", 0));

            String blocked = ToolUi.precheck(ctx);
            if (blocked != null) return McpResult.error("NOT_AVAILABLE", blocked);

            String pkg = ToolUi.currentPkg(ctx);
            if (McpUiLogic.blockedPkg(pkg)) {
                return McpResult.error("BLOCKED", McpUiLogic.blockReason(pkg));
            }

            long t0 = System.currentTimeMillis();
            Shot shot = grab();
            if (shot == null) return McpResult.error("INTERNAL", "截图失败：拿不到屏幕数据");
            if (shot.error != null) return McpResult.error(shot.error, shot.message);

            Bitmap bmp = null;
            try {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(shot.png, 0, shot.png.length, o);
                int sw = o.outWidth;
                int sh = o.outHeight;
                if (sw <= 0 || sh <= 0) return McpResult.error("INTERNAL", "截图数据无法解码");

                int[] dim = McpScreenLogic.scaleFor(sw, sh, maxW);
                bmp = BitmapFactory.decodeByteArray(shot.png, 0, shot.png.length);
                if (bmp == null) return McpResult.error("INTERNAL", "截图数据无法解码");

                byte[] jpg = encode(bmp, dim[0], dim[1], quality);
                String b64 = Base64.encodeToString(jpg, Base64.NO_WRAP);

                int outW = dim[0];
                int outH = dim[1];
                boolean downscaled = false;
                if (b64.length() > McpScreenLogic.MAX_B64 && dim[0] > McpScreenLogic.FALLBACK_WIDTH) {
                    int[] d2 = McpScreenLogic.scaleFor(sw, sh, McpScreenLogic.FALLBACK_WIDTH);
                    byte[] jpg2 = encode(bmp, d2[0], d2[1], McpScreenLogic.FALLBACK_QUALITY);
                    if (jpg2 != null) {
                        String b64b = Base64.encodeToString(jpg2, Base64.NO_WRAP);
                        if (b64b.length() < b64.length()) {
                            b64 = b64b;
                            jpg = jpg2;
                            outW = d2[0];
                            outH = d2[1];
                            downscaled = true;
                        }
                    }
                }

                JSONObject meta = new JSONObject();
                try {
                    meta.put("width", outW);
                    meta.put("height", outH);
                    meta.put("source_width", sw);
                    meta.put("source_height", sh);
                    meta.put("bytes", jpg.length);
                    meta.put("quality", downscaled ? McpScreenLogic.FALLBACK_QUALITY : quality);
                    meta.put("downscaled", downscaled);
                    meta.put("via", shot.via);
                    meta.put("took_ms", System.currentTimeMillis() - t0);
                    meta.put("app", pkg == null ? "" : pkg);
                    meta.put("note", "若图像全黑，通常是该界面启用了 FLAG_SECURE（银行/支付/安全页），系统保护无解");
                } catch (Exception ignored) { }
                return McpResult.imageWithMeta("image/jpeg", b64, meta);
            } catch (OutOfMemoryError e) {
                return McpResult.error("INTERNAL", "内存不足：把 max_width 调小（如 480）再试");
            } catch (Throwable t) {
                return McpResult.error("INTERNAL", "截图处理失败: " + t.getClass().getSimpleName());
            } finally {
                if (bmp != null) bmp.recycle();
            }
        }

        private byte[] encode(Bitmap src, int w, int h, int q) {
            Bitmap out = src;
            if (w != src.getWidth() || h != src.getHeight()) {
                out = Bitmap.createScaledBitmap(src, w, h, true);
            }
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            out.compress(Bitmap.CompressFormat.JPEG, q, bo);
            if (out != src) out.recycle();
            return bo.toByteArray();
        }

        /** vc194：静态入口 —— ToolUi 的像素证据与 screen_capture 共用同一条采集路。 */
        static Shot capture(Context c) {
            if (c == null) return null;
            return new Capturer(c).grab();
        }

        /** 两路采集，先应用外部目录、再 /data/local/tmp + stdout base64。 */
        private Shot grab() {
            Shot s = new Shot();
            File dir = ctx.getExternalFilesDir(SHOT_DIR);
            if (dir != null) {
                try {
                    if (!dir.exists()) dir.mkdirs();
                    File f = new File(dir, EXT_NAME);
                    if (f.exists()) f.delete();
                    ShellClient.Res r = ShellClient.run(ctx, BIN_SH, "-c",
                            "/system/bin/screencap -p " + f.getAbsolutePath() + " 2>/dev/null");
                    if (r != null && f.exists() && f.length() > 0) {
                        byte[] b = readAll(f);
                        if (b != null && b.length > 0) {
                            s.png = b;
                            s.via = "external";
                            return s;
                        }
                    }
                } catch (Throwable ignored) { }
            }

            ShellClient.Res r2 = ShellClient.run(ctx, BIN_SH, "-c",
                    "/system/bin/screencap -p " + TMP_PATH
                            + " 2>/dev/null && /system/bin/base64 -w0 " + TMP_PATH);
            if (r2 == null) {
                s.error = "NOT_AVAILABLE";
                s.message = ShellClient.Res.unavailableHint(ShellClient.state(ctx));
                return s;
            }
            String out = r2.out == null ? "" : r2.out.trim();
            if (r2.code != 0 || out.length() == 0) {
                s.error = "INTERNAL";
                s.message = "截图命令失败: " + clip(r2.err, 200);
                return s;
            }
            try {
                s.png = Base64.decode(out, Base64.DEFAULT);
                s.via = "stdout-b64";
            } catch (Throwable t) {
                s.error = "INTERNAL";
                s.message = "截图回传解码失败";
                return s;
            }
            return s;
        }

        private static byte[] readAll(File f) {
            FileInputStream in = null;
            try {
                in = new FileInputStream(f);
                ByteArrayOutputStream bo = new ByteArrayOutputStream((int) Math.min(f.length(), 8 * 1024 * 1024));
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                return bo.toByteArray();
            } catch (Throwable t) {
                return null;
            } finally {
                if (in != null) try { in.close(); } catch (Exception ignored) { }
            }
        }

        private static String clip(String s, int max) {
            if (s == null) return "";
            s = s.trim();
            return s.length() <= max ? s : s.substring(0, max) + "…";
        }
    }

    /**
     * vc194：屏幕像素指纹 —— 自绘界面（WebView / Flutter / Canvas）没有无障碍节点，
     * ui_dump 前后签名相同不等于「没反应」，那是没有证据。这里给像素证据：
     * 截一帧 PNG，跳过顶部状态栏（时钟/电量随时在变，会把整屏误判成「变了」），
     * 按 24x32 网格量化平均亮度成指纹，比整屏 md5 抗噪、比节点树真实。
     * 失败返回 null（上层当「没有证据」，绝不冒充成功）。
     */
    public static String screenSig(Context ctx) {
        try {
            Shot s = Capturer.capture(ctx);
            if (s == null || s.png == null) return null;
            Bitmap bmp = BitmapFactory.decodeByteArray(s.png, 0, s.png.length);
            if (bmp == null) return null;
            try {
                int w = bmp.getWidth();
                int h = bmp.getHeight();
                if (w <= 0 || h <= 0) return null;
                int[] px = new int[w * h];
                bmp.getPixels(px, 0, w, 0, 0, w, h);
                int skip = h * McpScreenLogic.SIG_TOP_SKIP_PCT / 100;
                return McpScreenLogic.pixelSig(w, h, px, skip);
            } finally {
                bmp.recycle();
            }
        } catch (Throwable t) {
            return null;
        }
    }

    static final class Shot {
        byte[] png;
        String via = "";
        String error;
        String message;
    }
}
