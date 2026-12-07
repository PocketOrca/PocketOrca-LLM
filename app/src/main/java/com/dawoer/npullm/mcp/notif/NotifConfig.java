package com.dawoer.npullm.mcp.notif;

import android.content.Context;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * vc207/vc208：归档 + 管道配置（文件存储，不用 SharedPreferences——UI 在主进程写、
 * :mcp 进程读，跨进程不共享，v170b/vc182 同源坑）。
 *
 * vc207 只有 nick；vc208 增管道键：
 *   pipeline     off|local|agent|both（默认 off，用户显式开）
 *   period_min   30/60/180/360/720（默认 60）
 *   count        0/50/100/200/500（默认 100，0=定量关）
 *   min_gap_min  默认 15
 *   max_wakes    默认 6（每小时）
 *   last_push_ts 上次成功推送时刻（ms）
 *   agent_scope  用户关注范围（一句话，可空）
 *
 * 写入走 tmp+rename，另一进程永远读不到半截 JSON。
 */
public final class NotifConfig {

    private static final String FILE = "mcp_notif.json";

    private NotifConfig() {}

    // ------------------------------------------------------------------ 读

    public static JSONObject get(Context ctx) {
        JSONObject def = defaults();
        if (ctx == null) return def;
        String s = read(ctx);
        try {
            JSONObject o = new JSONObject(s);
            java.util.Iterator<String> it = def.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (!o.has(k)) o.put(k, def.opt(k));
            }
            return o;
        } catch (Throwable t) {
            return def;
        }
    }

    public static JSONObject defaults() {
        JSONObject o = new JSONObject();
        try {
            o.put("nick", "");
            o.put("pipeline", NotifPipeline.OFF);
            o.put("period_min", NotifPipeline.DEFAULT_PERIOD_MIN);
            o.put("count", NotifPipeline.DEFAULT_COUNT);
            o.put("min_gap_min", NotifPipeline.MIN_GAP_MIN);
            o.put("max_wakes", NotifPipeline.MAX_WAKES);
            o.put("last_push_ts", 0L);
            o.put("agent_scope", "");
        } catch (Exception ignored) { }
        return o;
    }

    public static String nick(Context ctx) {
        return cfg(ctx, "nick", "");
    }

    public static void setNick(Context ctx, String nick) {
        set(ctx, "nick", nick == null ? "" : nick);
    }

    public static String pipeline(Context ctx) {
        return NotifPipeline.normPipeline(cfg(ctx, "pipeline", NotifPipeline.OFF));
    }

    public static int periodMin(Context ctx) {
        return NotifPipeline.normPeriod(cfgInt(ctx, "period_min", NotifPipeline.DEFAULT_PERIOD_MIN));
    }

    public static int count(Context ctx) {
        return NotifPipeline.normCount(cfgInt(ctx, "count", NotifPipeline.DEFAULT_COUNT));
    }

    public static int minGapMin(Context ctx) {
        int v = cfgInt(ctx, "min_gap_min", NotifPipeline.MIN_GAP_MIN);
        return v < 0 ? NotifPipeline.MIN_GAP_MIN : Math.min(v, 120);
    }

    public static int maxWakes(Context ctx) {
        int v = cfgInt(ctx, "max_wakes", NotifPipeline.MAX_WAKES);
        return v < 0 ? NotifPipeline.MAX_WAKES : Math.min(v, 60);
    }

    public static long lastPushTs(Context ctx) {
        try {
            return get(ctx).optLong("last_push_ts", 0L);
        } catch (Throwable t) {
            return 0L;
        }
    }

    public static String agentScope(Context ctx) {
        return cfg(ctx, "agent_scope", "");
    }

    public static String cfg(Context ctx, String key, String def) {
        try {
            String v = get(ctx).optString(key, def);
            return v;
        } catch (Throwable t) {
            return def;
        }
    }

    public static int cfgInt(Context ctx, String key, int def) {
        try {
            return get(ctx).optInt(key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    // ------------------------------------------------------------------ 写

    /**
     * 白名单写入。返回是否接受（非法值一律拒，不写坏配置）。
     * 只给这六个键写入口——不给任意键写入口。
     */
    public static synchronized boolean set(Context ctx, String key, Object value) {
        if (ctx == null || key == null) return false;
        try {
            JSONObject o = get(ctx);
            if ("nick".equals(key)) {
                o.put("nick", value == null ? "" : String.valueOf(value));
            } else if ("pipeline".equals(key)) {
                String v = String.valueOf(value);
                if (!NotifPipeline.OFF.equals(v) && !NotifPipeline.LOCAL.equals(v)
                        && !NotifPipeline.AGENT.equals(v) && !NotifPipeline.BOTH.equals(v)) return false;
                o.put("pipeline", v);
            } else if ("period_min".equals(key)) {
                int v = toInt(value, -1);
                if (!inArray(NotifPipeline.PERIODS, v)) return false;
                o.put("period_min", v);
            } else if ("count".equals(key)) {
                int v = toInt(value, -1);
                if (!inArray(NotifPipeline.COUNTS, v)) return false;
                o.put("count", v);
            } else if ("min_gap_min".equals(key)) {
                int v = toInt(value, -1);
                if (v < 1 || v > 120) return false;
                o.put("min_gap_min", v);
            } else if ("max_wakes".equals(key)) {
                int v = toInt(value, -1);
                if (v < 1 || v > 60) return false;
                o.put("max_wakes", v);
            } else if ("agent_scope".equals(key)) {
                o.put("agent_scope", value == null ? "" : String.valueOf(value));
            } else if ("last_push_ts".equals(key)) {
                o.put("last_push_ts", (long) toInt(value, 0));
            } else {
                return false;
            }
            write(ctx, o.toString());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static synchronized void setLastPushTs(Context ctx, long ts) {
        if (ctx == null) return;
        try {
            JSONObject o = get(ctx);
            o.put("last_push_ts", ts);
            write(ctx, o.toString());
        } catch (Throwable ignored) { }
    }

    private static int toInt(Object v, int def) {
        try {
            if (v == null) return def;
            if (v instanceof Number) return ((Number) v).intValue();
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Throwable t) {
            return def;
        }
    }

    private static boolean inArray(int[] arr, int v) {
        for (int i = 0; i < arr.length; i++) if (arr[i] == v) return true;
        return false;
    }

    private static String read(Context ctx) {
        File f = new File(ctx.getFilesDir(), FILE);
        if (!f.exists()) return "{}";
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[512];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "{}";
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) { }
        }
    }

    private static void write(Context ctx, String s) {
        File dir = ctx.getFilesDir();
        File tmp = new File(dir, FILE + ".tmp");
        File dst = new File(dir, FILE);
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(tmp);
            out.write(s.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (Throwable ignored) {
        } finally {
            try { if (out != null) out.close(); } catch (Throwable ignored) { }
        }
        if (!tmp.renameTo(dst)) {
            try { if (dst.exists()) dst.delete(); } catch (Throwable ignored) { }
            tmp.renameTo(dst);
        }
    }
}
