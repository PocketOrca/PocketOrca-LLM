package com.dawoer.npullm.mcp;

import org.json.JSONObject;

/**
 * vc197：语义化设置工具的纯换算逻辑（零 android 依赖，JVM 可测）。
 *
 * 背景（VC197-PLAN §0 裁决 3）：通用 settings_set{key,value} 要求模型自带 Android
 * 领域知识（键名/单位/量程），小模型写入类实测 3/12。把参数改成用户语义后同一
 * 模型 14/14 全对。本类只做「语义参数 → settings 命令三元组」的换算，
 * 白名单/写后读回校验仍由 ToolSettings.Setter / McpShellLogic 承担。
 */
public final class McpSettingsLogic {

    private McpSettingsLogic() {}

    /** 一条换算结果：namespace + key + value，全部过 McpShellLogic 白名单。 */
    public static final class Mapping {
        public final String ns;
        public final String key;
        public final String value;
        public final String describe;

        Mapping(String ns, String key, String value, String describe) {
            this.ns = ns;
            this.key = key;
            this.value = value;
            this.describe = describe;
        }
    }

    /**
     * 亮度 percent 0-100 → screen_brightness 1-255。
     * Android 的 0 实际是「关屏到最低」，shell 写 0 部分机型直接熄屏且拉不回来，
     * 所以下限钳到 1；percent=0 视为最暗而非熄屏。
     */
    public static Mapping brightness(int percent) {
        if (percent < 0 || percent > 100) return null;
        int v = Math.max(1, (int) Math.round(percent * 255.0 / 100.0));
        return new Mapping("system", "screen_brightness", String.valueOf(v),
                "亮度 " + percent + "%");
    }

    /** 字号 enum → font_scale（float，写成字符串）。 */
    public static Mapping fontSize(String size) {
        if (size == null) return null;
        String s = size.trim().toLowerCase();
        String scale;
        if ("small".equals(s)) scale = "0.85";
        else if ("default".equals(s) || "normal".equals(s) || "medium".equals(s)) scale = "1.0";
        else if ("large".equals(s)) scale = "1.15";
        else if ("xlarge".equals(s)) scale = "1.3";
        else if ("huge".equals(s)) scale = "1.5";
        else return null;
        return new Mapping("system", "font_scale", scale, "字号 " + s + "（font_scale " + scale + "）");
    }

    /** 息屏 minutes 1-30 → screen_off_timeout 毫秒。 */
    public static Mapping screenTimeout(int minutes) {
        if (minutes < 1 || minutes > 30) return null;
        return new Mapping("system", "screen_off_timeout", String.valueOf(minutes * 60000L),
                "息屏 " + minutes + " 分钟");
    }

    /** 夜间模式 bool → display_night_theme。 */
    public static Mapping nightMode(boolean on) {
        return new Mapping("system", "display_night_theme", on ? "1" : "0",
                on ? "开启夜间模式" : "关闭夜间模式");
    }

    /** 统一入口：语义工具名 + args JSON → Mapping；不认识的组合返回 null。 */
    public static Mapping map(String tool, JSONObject args) {
        if (tool == null || args == null) return null;
        if ("set_brightness".equals(tool)) {
            if (!args.has("percent")) return null;
            return brightness(args.optInt("percent", -1));
        }
        if ("set_font_size".equals(tool)) {
            Object o = args.opt("size");
            return fontSize(o instanceof String ? (String) o : null);
        }
        if ("set_screen_timeout".equals(tool)) {
            if (!args.has("minutes")) return null;
            return screenTimeout(args.optInt("minutes", -1));
        }
        if ("set_night_mode".equals(tool)) {
            Object o = args.opt("on");
            return nightMode(Boolean.TRUE.equals(o));
        }
        return null;
    }
}
