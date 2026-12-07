package com.dawoer.npullm.mcp.ui;

/**
 * vc191：ui_type / clipboard_write 的纯逻辑（零 android 依赖，JVM 可测）。
 *
 * 为什么单独抽出来：文本输入的两条路径（`input text` 与「剪贴板+粘贴键」）都必须在
 * 真机上跑，但「哪些字符走哪条路、怎么转义、怎么判断输入成功」是可静态验证的，
 * 把它放进 android 类里就等于放弃了 JVM 回归。
 */
public final class McpTypeLogic {

    public static final int MAX_TEXT = 1000;
    public static final int MAX_CLIP = 5000;
    /** 校验探针取前 N 个非空白字符；太短会误判（单个字到处都有）。 */
    public static final int PROBE_CHARS = 6;

    private McpTypeLogic() {}

    /** 全 ASCII 才能走 `input text`；中文/emoji/全角标点一律走剪贴板粘贴。 */
    public static boolean isAscii(String s) {
        if (s == null) return true;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 127) return false;
        }
        return true;
    }

    /**
     * `input text` 的转义：空格必须写成 %s，% 自身写成 %%，
     * 换行不能被 input 接受（会把命令截断）→ 换成空格。
     */
    public static String escapeInputText(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%') sb.append("%%");
            else if (c == ' ') sb.append("%s");
            else if (c == '\n' || c == '\r' || c == '\t') sb.append(' ');
            else sb.append(c);
        }
        return sb.toString();
    }

    /** 校验探针：输入内容里前几个非空白字符（空白在 dump 里形态不稳定，不能拿来比对）。 */
    public static String probe(String typed) {
        if (typed == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < typed.length() && sb.length() < PROBE_CHARS; i++) {
            char c = typed.charAt(i);
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t') continue;
            sb.append(c);
        }
        return sb.toString();
    }

    /**
     * 输入后是否真的进了界面：屏面文本里出现探针。
     * 少于 2 个字符一律判「无法校验」——不要用 1 个字符的巧合冒充成功。
     */
    public static boolean verified(String screenText, String typed) {
        String p = probe(typed);
        if (p.length() < 2) return false;
        return screenText != null && screenText.contains(p);
    }

    /** 能否给出确定的校验结论（探针太短时只能报 verified=false + 原因）。 */
    public static boolean verifiable(String typed) {
        return probe(typed).length() >= 2;
    }
}
