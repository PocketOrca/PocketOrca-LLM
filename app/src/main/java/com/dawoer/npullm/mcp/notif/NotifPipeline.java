package com.dawoer.npullm.mcp.notif;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.UUID;

/**
 * vc208：通知汇总管道的纯逻辑层（零 android 依赖，全部可在 JVM 断言）。
 *
 * 设计真值源：VM ~/npu-llm-apk/DESIGN-vc207-notif-archive.md §4（管道层）/§5（消费语义）/§9（预算）。
 *
 * 这里只做「拿到数据以后怎么判、怎么切、怎么出文本」；取数（SQLite）、出稿（本地模型）、
 * 上行（HTTP）、投递（通知栏）全部在 NotifRunner（值层）。
 *
 * 三条定稿语义（勿改）：
 *  1. 定量优先于定时：同时满足时 reason=count。
 *  2. 定量受 min_gap 与「每小时 ≤max_wakes 次」双重约束，被拦下的数据不丢，等下一触发点合并。
 *  3. 手动「立即汇总」= 人的主动动作，不受 min_gap/预算约束（否则手点没反应）。
 */
public final class NotifPipeline {

    public static final String OFF = "off";
    public static final String LOCAL = "local";
    public static final String AGENT = "agent";
    public static final String BOTH = "both";

    /** 定时档（分钟）：30m/1h/3h/6h/12h（1128 用户定稿，取消 24h 档）。 */
    // vc214: 0 = 关（不定时，只由定量/手动触发）
    public static final int[] PERIODS = {0, 30, 60, 180, 360, 720};
    /** 定量档：0=关；默认 100。 */
    public static final int[] COUNTS = {0, 10, 50, 100, 200, 500};   // vc214: +10

    public static final int DEFAULT_PERIOD_MIN = 60;
    public static final int DEFAULT_COUNT = 100;
    public static final int MIN_GAP_MIN = 15;
    public static final int MAX_WAKES = 6;

    /** map-reduce：单段条数（DESIGN §9：60 条/段）。 */
    public static final int SEG_ROWS = 60;
    /** 每段粗筛后的字符上限。 */
    public static final int SEG_SUMMARY_CHARS = 200;
    /** 上行/本地成稿的默认字符上限。 */
    public static final int DEFAULT_MAX_CHARS = 8000;

    public static final String R_COUNT = "count";
    public static final String R_TIMER = "timer";
    public static final String R_MANUAL = "manual";
    public static final String R_NONE = "none";

    public static final String S_OFF = "off";
    public static final String S_EMPTY = "empty";
    public static final String S_MIN_GAP = "min_gap";
    public static final String S_BUDGET = "budget";
    public static final String S_WAIT = "wait";

    private NotifPipeline() {}

    // ------------------------------------------------------------------ 参数归一

    public static String normPipeline(String v) {
        if (LOCAL.equals(v) || AGENT.equals(v) || BOTH.equals(v)) return v;
        return OFF;
    }

    public static int normPeriod(int v) {
        for (int i = 0; i < PERIODS.length; i++) if (PERIODS[i] == v) return v;
        return DEFAULT_PERIOD_MIN;
    }

    public static int normCount(int v) {
        for (int i = 0; i < COUNTS.length; i++) if (COUNTS[i] == v) return v;
        return DEFAULT_COUNT;
    }

    // ------------------------------------------------------------------ 触发判定

    /**
     * vc218：下一次定时触发的绝对时刻（毫秒）。0 = 不定时（周期关）。
     *
     * 以「上次成功推送 + k×周期」对齐边界：被 min_gap/预算抑制、或进程/Doze 错过边界时，
     * 下一个闹钟落在「下一个周期边界」而不是「每分钟一次」——否则无新通知时会空转闹钟。
     */
    public static long nextAlarmTs(long now, long lastPushTs, int periodMin) {
        if (periodMin <= 0) return 0L;
        long p = periodMin * 60000L;
        long base = lastPushTs > 0 ? lastPushTs : now;
        long t = base + p;
        if (t <= now) {
            long k = (now - base) / p + 1L;
            t = base + k * p;
        }
        return t;
    }

    /**
     * 是否该推一次。
     *
     * @param lastPushTs    上次成功推送时刻（0 = 从未推过）
     * @param dueCount      未消费条数
     * @param wakesLastHour 近一小时成功推送次数（预算）
     * @param manual        true = 用户点了「立即汇总」
     * @return {fire, reason, suppressed, due, next_in_s, gap_left_s}
     */
    public static JSONObject decide(long now, long lastPushTs, int dueCount, String pipeline,
                                    int periodMin, int countThreshold, int minGapMin,
                                    int wakesLastHour, int maxWakes, boolean manual) {
        JSONObject o = new JSONObject();
        try {
            String p = normPipeline(pipeline);
            int period = normPeriod(periodMin);
            int count = normCount(countThreshold);
            int gapMin = minGapMin < 0 ? MIN_GAP_MIN : minGapMin;
            int maxW = maxWakes < 0 ? MAX_WAKES : maxWakes;
            long periodMs = period * 60000L;
            long gapMs = gapMin * 60000L;

            o.put("due", dueCount);
            o.put("pipeline", p);
            o.put("reason", R_NONE);
            o.put("fire", false);
            o.put("suppressed", S_WAIT);
            // 距离下次定时触发还有多久（UI 状态行用；0 = 已到点）
            // vc214: period=0 是「不定时」→ next_in_s=-1（UI 靠它区分「不定时」和「已到点」）
            long nextIn = lastPushTs <= 0 ? 0L
                    : (period <= 0 ? -1L : Math.max(0L, lastPushTs + periodMs - now));
            o.put("next_in_s", nextIn < 0L ? -1L : nextIn / 1000L);   // vc214: -1=不定时

            if (OFF.equals(p)) {
                o.put("suppressed", S_OFF);
                return o;
            }
            if (dueCount <= 0) {
                o.put("suppressed", S_EMPTY);
                return o;
            }
            if (manual) {
                o.put("fire", true);
                o.put("reason", R_MANUAL);
                o.put("suppressed", "");
                return o;
            }

            String reason = null;
            if (count > 0 && dueCount >= count) reason = R_COUNT;          // 定量优先
            else if (period > 0 && (lastPushTs <= 0 || now - lastPushTs >= periodMs)) reason = R_TIMER;

            if (reason == null) {
                o.put("suppressed", S_WAIT);
                return o;
            }
            if (wakesLastHour >= maxW) {
                o.put("suppressed", S_BUDGET);
                return o;
            }
            long gapLeft = lastPushTs <= 0 ? 0L : Math.max(0L, lastPushTs + gapMs - now);
            o.put("gap_left_s", gapLeft / 1000L);
            if (gapLeft > 0L) {
                o.put("suppressed", S_MIN_GAP);
                return o;
            }
            o.put("fire", true);
            o.put("reason", reason);
            o.put("suppressed", "");
        } catch (Exception ignored) { }
        return o;
    }

    // ------------------------------------------------------------------ map-reduce

    /** 按 segSize 切段（保持原顺序；空行返回空数组）。 */
    public static JSONArray planSegments(JSONArray rows, int segSize) {
        JSONArray out = new JSONArray();
        if (rows == null || rows.length() == 0) return out;
        int size = segSize <= 0 ? SEG_ROWS : segSize;
        int i = 0;
        while (i < rows.length()) {
            JSONArray seg = new JSONArray();
            for (int k = 0; k < size && i < rows.length(); k++, i++) {
                JSONObject r = rows.optJSONObject(i);
                if (r != null) seg.put(r);
            }
            if (seg.length() > 0) out.put(seg);
        }
        return out;
    }

    /** 是否必须走 map-reduce（单窗超 60 条）。 */
    public static boolean needMapReduce(JSONArray rows) {
        return rows != null && rows.length() > SEG_ROWS;
    }

    // ------------------------------------------------------------------ 出稿

    /** 本地/参数化的折叠正文（复用 vc207 的会话折叠与 @我 分档）。 */
    public static String buildLocalText(JSONArray rows, int maxChars) {
        return McpNotifLogic.renderMarkdown(rows, true,
                maxChars <= 0 ? DEFAULT_MAX_CHARS : maxChars);
    }

    /**
     * 上行前的隐私过滤：sensitive=1（微信/QQ 等）或敏感包的行，**正文一律清空**，
     * 只保留 pkg/app_name/ts 用于「某应用有 N 条」的聚合。原文永不出设备。
     */
    public static JSONArray redactRowsForAgent(JSONArray rows) {
        JSONArray out = new JSONArray();
        if (rows == null) return out;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.optJSONObject(i);
            if (r == null) continue;
            try {
                boolean sensitive = r.optBoolean("sensitive", false)
                        || McpNotifLogic.sensitivePkg(r.optString("pkg", ""));
                JSONObject c = new JSONObject(r.toString());
                if (sensitive) {
                    c.put("title", "");
                    c.put("text", "");
                    c.put("big_text", "");
                    c.put("at_me", false);
                    c.put("sensitive", true);
                }
                out.put(c);
            } catch (Exception ignored) { }
        }
        return out;
    }

    /** 敏感行按应用聚合：{pkg: count}（上行只给计数，不给内容）。 */
    public static JSONObject sensitiveCounts(JSONArray rows) {
        JSONObject out = new JSONObject();
        if (rows == null) return out;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.optJSONObject(i);
            if (r == null) continue;
            boolean sensitive = r.optBoolean("sensitive", false)
                    || McpNotifLogic.sensitivePkg(r.optString("pkg", ""));
            if (!sensitive) continue;
            String pkg = r.optString("pkg", "");
            try {
                out.put(pkg, out.optInt(pkg, 0) + 1);
            } catch (Exception ignored) { }
        }
        return out;
    }

    /**
     * agent 管道的 payload：折叠正文（敏感行已清空）+ 敏感计数 + 用户关注范围 + 一句话指令。
     * 指令写死在代码里，不让模型自己发明格式（与 DESIGN §4 固定 system prompt 同源）。
     */
    public static String buildAgentBody(JSONArray rows, String scope, int maxChars) {
        JSONArray safe = redactRowsForAgent(rows);
        int cap = maxChars <= 0 ? DEFAULT_MAX_CHARS : maxChars;
        String md = McpNotifLogic.renderMarkdown(safe, true, Math.max(500, cap - 300));

        StringBuilder sb = new StringBuilder(md.length() + 512);
        sb.append("【手机通知汇总】共 ").append(rows == null ? 0 : rows.length()).append(" 条\n");
        sb.append(md);
        JSONObject sens = sensitiveCounts(rows);
        if (sens.length() > 0) {
            sb.append("\n## 敏感应用（内容不上行，只报条数）\n");
            java.util.Iterator<String> it = sens.keys();
            while (it.hasNext()) {
                String k = it.next();
                sb.append("- ").append(k).append("：").append(sens.optInt(k, 0)).append(" 条\n");
            }
        }
        if (scope != null && scope.length() > 0) {
            sb.append("\n关注范围：").append(scope).append("\n");
        }
        sb.append("\n请按三档归纳，只输出三档：①需要我处理（有截止/要回复/要付钱/异常告警）"
                + "②值得知道（新闻、物流、到账、行程）③可忽略（营销、推送）。每条一句话，不复制原文。"
                + "最后一行给设备状态（温度/电量/存储），不编造。");
        return McpNotifLogic.clip(sb.toString(), cap);
    }

    /** 本地管道固定 system prompt（写死在代码常量，不做 UI 可编辑）。 */
    public static String localSystemPrompt() {
        return "你收到一段时间内的手机通知。按三档归纳，只输出三档："
                + "①需要我处理（有截止/要回复/要付钱/异常告警）②值得知道（新闻、物流、到账、行程）"
                + "③可忽略（营销、推送）。每条一句话，不复制原文。"
                + "最后一行输出设备状态：温度/电量/存储。不编造。";
    }

    /** map-reduce 的分段粗筛 prompt。 */
    public static String segmentPrompt() {
        return "把下面这段手机通知压成不超过 200 字的要点。保留「要回复/要付钱/有截止/告警」的条目，"
                + "营销与推送只保留应用名与条数。不要复制原文，不要编造。";
    }

    /**
     * 把多段粗筛稿合并成终稿的输入（第二 pass 的用户文本）。
     */
    public static String mergeInput(java.util.List<String> parts, String deviceLine) {
        StringBuilder sb = new StringBuilder();
        sb.append("以下是同一时间窗内分段粗筛后的要点，请合并去重，仍按三档输出：\n");
        if (parts != null) {
            for (int i = 0; i < parts.size(); i++) {
                sb.append("\n[段 ").append(i + 1).append("]\n").append(parts.get(i));
            }
        }
        if (deviceLine != null && deviceLine.length() > 0) {
            sb.append("\n设备状态（原样输出，不要改写）：").append(deviceLine);
        }
        return sb.toString();
    }

    public static String newPushId() {
        try {
            return UUID.randomUUID().toString();
        } catch (Throwable t) {
            return "p" + System.currentTimeMillis();
        }
    }
}
