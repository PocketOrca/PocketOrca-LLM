package com.dawoer.npullm.mcp.tools;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;

import com.dawoer.npullm.mcp.McpParamCheck;
import com.dawoer.npullm.mcp.McpResult;
import com.dawoer.npullm.mcp.McpToolDef;
import com.dawoer.npullm.mcp.ui.McpTypeLogic;

import org.json.JSONObject;

/**
 * vc191：clipboard_write —— 把文本放进剪贴板（中文输入的唯一实战解之一）。
 *
 * 只做写侧，理由有实证（1118 核实官方文档）：
 * Android 10+ 起「除非应用是默认输入法或当前持有焦点，否则读不到剪贴板」，
 * 后台 FGS 不算焦点 → 读取接口恒空。唯一绕法是无障碍服务（我们明确不做），
 * 所以本服务**永不提供读取剪贴板**，也不假装能读回校验。
 *
 * 写侧 `setPrimaryClip` 不受该限制，L0 零权限。
 */
public final class ToolClipboard implements McpToolDef.Executor {

    private final Context ctx;

    private ToolClipboard(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    public static McpToolDef def(Context ctx) {
        JSONObject props = new JSONObject();
        try {
            props.put("text", McpParamCheck.schemaString(
                    "要写入剪贴板的文本（≤" + McpTypeLogic.MAX_CLIP + " 字）"));
        } catch (Exception ignored) { }
        return new McpToolDef(
                "clipboard_write",
                "把文本放进剪贴板",
                "把一段文本写入手机剪贴板：之后可在任意输入框长按粘贴，或由 ui_type 用于中文输入。"
                        + "本工具只写不读——Android 10+ 起后台应用无法读取剪贴板（只允许默认输入法或持有焦点的应用），"
                        + "因此本服务永远不提供读取能力，也不谎报读回校验结果。",
                McpParamCheck.objectSchema(props, new String[]{"text"}),
                McpToolDef.LEVEL_REVERSIBLE,
                new ToolClipboard(ctx));
    }

    @Override
    public McpResult exec(JSONObject args) {
        String text = args == null ? null : args.optString("text", null);
        if (text == null) return McpResult.error("INVALID_ARGUMENT", "缺少 text");
        if (text.length() == 0) return McpResult.error("INVALID_ARGUMENT", "text 不能为空");
        if (text.length() > McpTypeLogic.MAX_CLIP) {
            return McpResult.error("INVALID_ARGUMENT", "text 过长（上限 " + McpTypeLogic.MAX_CLIP + " 字）");
        }

        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return McpResult.error("NOT_AVAILABLE", "系统剪贴板服务不可用");
            cm.setPrimaryClip(ClipData.newPlainText("PocketOrca", text));
        } catch (Throwable t) {
            return McpResult.error("INTERNAL", "写入剪贴板失败: " + t.getClass().getSimpleName());
        }

        JSONObject o = new JSONObject();
        try {
            o.put("written", true);
            o.put("chars", text.length());
            o.put("lines", countLines(text));
            o.put("verified", false);
            o.put("readback", "unavailable");
            o.put("note", "Android 10+ 限制：后台读不到剪贴板，写入结果无法自校验；请在粘贴处确认");
        } catch (Exception ignored) { }
        return McpResult.json(o);
    }

    private static int countLines(String s) {
        int n = 1;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\n') n++;
        return n;
    }
}
