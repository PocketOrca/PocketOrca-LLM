package com.dawoer.npullm.mcp.notif;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 通知栏汇总被点开的标记（JS 取一次即清，用来跳到汇总卡）。
 *
 * vc215: 「汇总时自动启停推理服务」整块删除，模型参数快照与聊天活跃判定一并移除，
 * 这里只保留 focus 标记。文件而非 SharedPreferences：UI 在主进程写、:mcp 进程读，
 * 跨进程 SP 不共享（vc207/vc170b 同源坑）。
 */
public final class NotifModel {
    private static final String FOCUS_FILE = "mcp_notif.focus";

    private NotifModel() {}

    public static void markFocus(Context ctx) {
        write(ctx, FOCUS_FILE, "1");
    }

    /** 读一次即清：返回 true = 该跳到汇总卡了。 */
    public static boolean takeFocus(Context ctx) {
        if (ctx == null) return false;
        File f = new File(ctx.getFilesDir(), FOCUS_FILE);
        if (!f.exists()) return false;
        try { f.delete(); } catch (Throwable ignored) { }
        return true;
    }

    private static void write(Context ctx, String name, String s) {
        if (ctx == null) return;
        File dir = ctx.getFilesDir();
        File tmp = new File(dir, name + ".tmp");
        File dst = new File(dir, name);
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
