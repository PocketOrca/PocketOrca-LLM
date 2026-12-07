package com.dawoer.npullm.mcp.tools;

import android.content.Context;

import com.dawoer.npullm.mcp.McpSettingsLogic;
import com.dawoer.npullm.mcp.McpParamCheck;
import com.dawoer.npullm.mcp.McpResult;
import com.dawoer.npullm.mcp.McpToolDef;
import com.dawoer.npullm.mcp.McpTrace;
import com.dawoer.npullm.mcp.shell.ShellClient;

import org.json.JSONObject;

/**
 * vc197：4 个语义化设置工具（set_brightness / set_font_size /
 * set_screen_timeout / set_night_mode）。
 *
 * 设计裁决（VC197-PLAN §0.3，勿重议）：通用 settings_set 要求模型自带 Android
 * 领域知识（key 名/量纲/量程），写入类实测 3/12；参数改成用户语义后同一模型
 * 14/14 全对。本类参数 = 用户语义（percent/minutes/enum/bool），内部换算走
 * McpSettingsLogic 纯函数，执行路径完全复用 ToolSettings.Setter 的
 * 白名单 + 写后读回校验 + previous 返回。
 *
 * 描述只写「用户会怎么说」，不写 key 名/单位/量程（那是给模型挖坑）。
 */
public final class ToolSemanticSettings {

    private static final String BIN_SETTINGS = "/system/bin/settings";

    private ToolSemanticSettings() {}

    public static McpToolDef defBrightness(Context ctx, McpTrace trace) {
        JSONObject props = new JSONObject();
        try {
            props.put("percent", McpParamCheck.schemaInteger("想要的屏幕亮度，0 最暗、100 最亮", 0, 100, 50));
        } catch (Exception ignored) { }
        return new McpToolDef(
                "set_brightness",
                "调屏幕亮度",
                "【写入】用户想调屏幕亮度时用本工具。percent = 亮度百分比，0 最暗、100 最亮。"
                        + "例如「亮度调到 50%」→ percent:50。写入后读回校验，返回 previous（旧值）可回滚。",
                McpParamCheck.objectSchema(props, new String[]{"percent"}),
                McpToolDef.LEVEL_REVERSIBLE,
                new Semantic(ctx, trace, "set_brightness"),
                true,
                new ToolApps.ShizukuGate(ctx));
    }

    public static McpToolDef defFontSize(Context ctx, McpTrace trace) {
        JSONObject props = new JSONObject();
        try {
            org.json.JSONArray en = new org.json.JSONArray();
            en.put("small").put("default").put("large").put("xlarge").put("huge");
            // vc200: enum 必须挂在 size 自己的 schema 上。旧写法 props.put("enum", en)
            // 把数组塞进 properties → 非法 JSON Schema → llama.cpp 建 tool grammar 时
            // HTTP 500 "JSON schema error at #/properties/enum: schema must be an object"，
            // 一个坏工具拖垮整份工具表（真机实测）。顺带：enum 归位后参数校验才生效。
            JSONObject sizeSchema = McpParamCheck.schemaString("字号档位：small / default / large / xlarge / huge");
            sizeSchema.put("enum", en);
            props.put("size", sizeSchema);
        } catch (Exception ignored) { }
        return new McpToolDef(
                "set_font_size",
                "调系统字体大小",
                "【写入】用户想调系统显示字号时用本工具。size 取值：small / default / large / xlarge / huge。"
                        + "例如「字体调大」→ size:large，「调回正常」→ size:default。写入后读回校验。",
                McpParamCheck.objectSchema(props, new String[]{"size"}),
                McpToolDef.LEVEL_REVERSIBLE,
                new Semantic(ctx, trace, "set_font_size"),
                true,
                new ToolApps.ShizukuGate(ctx));
    }

    public static McpToolDef defScreenTimeout(Context ctx, McpTrace trace) {
        JSONObject props = new JSONObject();
        try {
            props.put("minutes", McpParamCheck.schemaInteger("屏幕无操作后自动息屏的分钟数", 1, 30, 1));
        } catch (Exception ignored) { }
        return new McpToolDef(
                "set_screen_timeout",
                "调自动息屏时间",
                "【写入】用户想改「多久不碰屏幕自动息屏」时用本工具。minutes = 分钟数（1-30）。"
                        + "例如「5分钟息屏」→ minutes:5。写入后读回校验。",
                McpParamCheck.objectSchema(props, new String[]{"minutes"}),
                McpToolDef.LEVEL_REVERSIBLE,
                new Semantic(ctx, trace, "set_screen_timeout"),
                true,
                new ToolApps.ShizukuGate(ctx));
    }

    public static McpToolDef defNightMode(Context ctx, McpTrace trace) {
        JSONObject props = new JSONObject();
        try {
            props.put("on", McpParamCheck.schemaBool("true=开启夜间（护眼）模式，false=关闭", true));
        } catch (Exception ignored) { }
        return new McpToolDef(
                "set_night_mode",
                "开关夜间模式",
                "【写入】用户想开/关夜间模式（护眼模式）时用本工具。on=true 开启、false 关闭。"
                        + "例如「开护眼」→ on:true。写入后读回校验。",
                McpParamCheck.objectSchema(props, new String[]{"on"}),
                McpToolDef.LEVEL_REVERSIBLE,
                new Semantic(ctx, trace, "set_night_mode"),
                true,
                new ToolApps.ShizukuGate(ctx));
    }

    /** 统一执行器：换算 → settings get/put/get（复用 ToolSettings.Setter 的语义）。 */
    static final class Semantic implements McpToolDef.Executor {
        private final Context ctx;
        private final McpTrace trace;
        private final String tool;

        Semantic(Context ctx, McpTrace trace, String tool) {
            this.ctx = ctx.getApplicationContext();
            this.trace = trace;
            this.tool = tool;
        }

        @Override
        public McpResult exec(JSONObject args) {
            McpSettingsLogic.Mapping m = McpSettingsLogic.map(tool, args);
            if (m == null) return McpResult.error("INVALID_ARGUMENT", "参数不合法或超出范围");

            ShellClient.Res before = ShellClient.run(ctx, BIN_SETTINGS, "get", m.ns, m.key);
            if (before == null) {
                return McpResult.error("NOT_AVAILABLE",
                        ShellClient.Res.unavailableHint(ShellClient.state(ctx)));
            }
            String prev = before.out.trim();
            boolean prevNull = prev.length() == 0 || "null".equals(prev);

            ShellClient.Res put = ShellClient.run(ctx, BIN_SETTINGS, "put", m.ns, m.key, m.value);
            if (put == null) {
                return McpResult.error("NOT_AVAILABLE",
                        ShellClient.Res.unavailableHint(ShellClient.state(ctx)));
            }

            // 读回校验：只认读回值（settings put 的 exit code 不代表生效）
            ShellClient.Res after = ShellClient.run(ctx, BIN_SETTINGS, "get", m.ns, m.key);
            String now = after == null ? "" : after.out.trim();
            boolean verified = now.equals(m.value);

            JSONObject o = new JSONObject();
            try {
                o.put("what", m.describe);
                o.put("previous", prevNull ? JSONObject.NULL : clip(prev));
                o.put("current", clip(now));
                o.put("verified", verified);
                if (put.code != 0) o.put("put_err", clip(put.err));
            } catch (Exception ignored) { }
            if (!verified) {
                return McpResult.error("INTERNAL",
                        "写入未生效：期望 \"" + m.value + "\"，读回 \"" + now + "\""
                                + (put.err.length() > 0 ? "（" + clip(put.err) + "）" : "")
                                + "。该 ROM 可能不允许改这项。");
            }
            if (trace != null) trace.proto(tool + " " + m.ns + "/" + m.key + " " + prev + "→" + now);
            return McpResult.json(o);
        }
    }

    private static String clip(String s) {
        if (s == null) return "";
        return s.length() > 512 ? s.substring(0, 512) + "…" : s;
    }
}
