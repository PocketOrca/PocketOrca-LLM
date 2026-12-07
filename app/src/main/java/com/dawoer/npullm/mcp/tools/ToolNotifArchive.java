package com.dawoer.npullm.mcp.tools;

import android.content.Context;

import com.dawoer.npullm.mcp.McpParamCheck;
import com.dawoer.npullm.mcp.McpResult;
import com.dawoer.npullm.mcp.McpScope;
import com.dawoer.npullm.mcp.McpToolDef;
import com.dawoer.npullm.mcp.access.NotificationCollector;
import com.dawoer.npullm.mcp.notif.McpNotifLogic;
import com.dawoer.npullm.mcp.notif.NotifConfig;
import com.dawoer.npullm.mcp.outbox.OutboxStore;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * vc207：通知归档三工具（只读，scope notif_archive **默认开**——它是只读事实源，
 * 不是不可逆操作；关掉只是让 agent 看不见历史，不产生风险）。
 *
 * 固定用法（写进工具描述，别让模型自己发明）：
 *  1. notifications_archive_stats 问「有什么」
 *  2. notifications_archive_export  取一个窗口的折叠文本（LLM 直接吃）
 *  3. notifications_archive_query   要结构化明细（分页）时才用
 *
 * notifications_list 保持原样（即时看最近，不动）。
 * 脱敏红线：入库已过 McpOutboxLogic.redactOut，本层**不提供**任何返回原文的能力
 * （include_sensitive 只为兼容保留，恒返回脱敏结果）。
 */
public final class ToolNotifArchive {

    private static final int QUERY_MAX = 500;
    private static final int EXPORT_MAX_ROWS = 2000;

    private ToolNotifArchive() {}

    // ================================================================ helper

    private static long fromOf(JSONObject args) {
        long from = args.optLong("from", 0L);
        int sinceMin = args.optInt("since_minutes", 0);
        if (from <= 0 && sinceMin > 0) {
            from = System.currentTimeMillis() - sinceMin * 60000L;
        }
        return from;
    }

    /** @我 判定：入口统一算好塞进行里（下游 render 只看 at_me，不再依赖昵称）。 */
    private static void markAtMe(JSONArray rows, String nick) {
        if (rows == null) return;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject o = rows.optJSONObject(i);
            if (o == null) continue;
            try {
                o.put("at_me", McpNotifLogic.atMe(
                        o.optString("title", "") + " " + o.optString("text", ""), nick));
            } catch (Exception ignored) { }
        }
    }

    // ================================================================ stats

    static final class NotifGate implements McpToolDef.Gate {
        private final Context ctx;

        NotifGate(Context ctx) {
            this.ctx = ctx;
        }

        @Override
        public boolean open() {
            return McpScope.enabledDefaultOn(ctx, McpScope.NOTIF);
        }
    }

    public static McpToolDef defStats(Context ctx) {
        return new McpToolDef(
                "notifications_archive_stats",
                "通知归档概况",
                "查看手机通知归档的概况：总量、最早/最新时间、未消费条数、敏感条数、"
                        + "top10 应用、近 24 小时按小时分布。归档只收用户可见的显性通知，保留 24 小时。"
                        + "看「过去一段时间有什么通知」先调本工具，再用 notifications_archive_export 取正文。",
                McpParamCheck.objectSchema(new JSONObject(), null),
                McpToolDef.LEVEL_READ,
                new StatsExec(ctx.getApplicationContext()), true, new NotifGate(ctx));
    }

    static final class StatsExec implements McpToolDef.Executor {
        private final Context ctx;

        StatsExec(Context ctx) {
            this.ctx = ctx;
        }

        @Override
        public McpResult exec(JSONObject args) {
            NotificationCollector.flushNow();
            long now = System.currentTimeMillis();
            JSONObject out = OutboxStore.notifStats(ctx, now);
            try {
                out.put("retention_hours", NotificationCollector.RETENTION_MS / 3600000L);
                out.put("ring_size", NotificationCollector.size());
                out.put("collector_connected", NotificationCollector.isConnected());
                out.put("last_decision", NotificationCollector.lastDropInfo());
                out.put("redacted", true);
                out.put("now", now);
            } catch (Exception ignored) { }
            return McpResult.json(out);
        }
    }

    // ================================================================ query

    public static McpToolDef defQuery(Context ctx) {
        JSONObject props = new JSONObject();
        try {
            props.put("from", McpParamCheck.schemaNumber("起始时间戳（毫秒，0=不限）", 0, 1.0e13, 0));
            props.put("to", McpParamCheck.schemaNumber("结束时间戳（毫秒，0=不限）", 0, 1.0e13, 0));
            props.put("since_minutes", McpParamCheck.schemaInteger("只看最近多少分钟（from=0 时生效）", 0, 1440, 0));
            props.put("pkg", McpParamCheck.schemaString("应用包名过滤，可选，如 com.tencent.mm"));
            props.put("limit", McpParamCheck.schemaInteger("返回条数", 1, QUERY_MAX, 100));
            props.put("offset", McpParamCheck.schemaInteger("分页偏移", 0, 100000, 0));
            props.put("include_sensitive", McpParamCheck.schemaBool(
                    "兼容参数：本版不返回原文，恒为脱敏结果（true 也只会拿到 ****）", false));
        } catch (Exception ignored) { }
        return new McpToolDef(
                "notifications_archive_query",
                "查询通知归档明细",
                "按时间窗口/应用查归档里的通知条目（结构化：时间/应用/标题/正文/分类/重要级/是否敏感）。"
                        + "验证码等数字串入库即被打成 ****，没有取回原文的接口。"
                        + "只要「一段时间内发生了什么」的摘要请改用 notifications_archive_export（更省 token）。",
                McpParamCheck.objectSchema(props, null),
                McpToolDef.LEVEL_READ,
                new QueryExec(ctx.getApplicationContext()), true, new NotifGate(ctx));
    }

    static final class QueryExec implements McpToolDef.Executor {
        private final Context ctx;

        QueryExec(Context ctx) {
            this.ctx = ctx;
        }

        @Override
        public McpResult exec(JSONObject args) {
            NotificationCollector.flushNow();
            long from = fromOf(args);
            long to = args.optLong("to", 0L);
            if (from > 0 && to > 0 && from > to) {
                return McpResult.error("INVALID_ARGUMENT", "from 不能晚于 to（from=" + from + " to=" + to + "）");
            }
            String pkg = args.optString("pkg", "");
            int limit = args.optInt("limit", 100);
            int offset = args.optInt("offset", 0);
            if (limit < 1 || limit > QUERY_MAX) {
                return McpResult.error("INVALID_ARGUMENT", "limit 必须在 1-" + QUERY_MAX + " 之间");
            }
            int total = OutboxStore.countNotifRange(ctx, from, to, pkg);
            if (offset > 0 && offset >= total) {
                return McpResult.error("INVALID_ARGUMENT",
                        "offset " + offset + " 超出窗口内条数（共 " + total + " 条）");
            }
            JSONArray rows = OutboxStore.queryNotif(ctx, from, to, pkg, limit, offset);
            markAtMe(rows, NotifConfig.nick(ctx));
            JSONObject out = new JSONObject();
            try {
                out.put("count", rows.length());
                out.put("total", total);
                out.put("offset", offset);
                out.put("limit", limit);
                out.put("redacted", true);
                out.put("items", rows);
            } catch (Exception ignored) { }
            return McpResult.json(out);
        }
    }

    // ================================================================ export

    public static McpToolDef defExport(Context ctx) {
        JSONObject props = new JSONObject();
        try {
            props.put("from", McpParamCheck.schemaNumber("起始时间戳（毫秒，0=不限）", 0, 1.0e13, 0));
            props.put("to", McpParamCheck.schemaNumber("结束时间戳（毫秒，0=不限）", 0, 1.0e13, 0));
            props.put("since_minutes", McpParamCheck.schemaInteger("只看最近多少分钟（from=0 时生效）", 0, 1440, 0));
            JSONObject fmt = McpParamCheck.schemaString("输出格式：md=折叠文本（推荐），json=结构化");
            fmt.put("enum", new JSONArray().put("md").put("json"));
            props.put("format", fmt);
            props.put("max_chars", McpParamCheck.schemaInteger("输出字符上限", 1000, 20000, 8000));
            props.put("collapse", McpParamCheck.schemaBool(
                    "true=按会话折叠（每会话最多 3 条，@我 全部单列）；false=每会话最多列 50 条", true));
        } catch (Exception ignored) { }
        return new McpToolDef(
                "notifications_archive_export",
                "导出通知归档（折叠）",
                "导出一段时间的通知归档，按会话折叠成可读文本：每个会话一行标题 + 最近几条正文，"
                        + "「@我」的消息全部单列在最前面的「需优先处理」档。"
                        + "微信/QQ 群刷屏用这个最省 token（1000 条原始通知折叠后约 6-8K token）。"
                        + "验证码等数字串恒为 ****。",
                McpParamCheck.objectSchema(props, null),
                McpToolDef.LEVEL_READ,
                new ExportExec(ctx.getApplicationContext()), true, new NotifGate(ctx));
    }

    static final class ExportExec implements McpToolDef.Executor {
        private final Context ctx;

        ExportExec(Context ctx) {
            this.ctx = ctx;
        }

        @Override
        public McpResult exec(JSONObject args) {
            NotificationCollector.flushNow();
            long from = fromOf(args);
            long to = args.optLong("to", 0L);
            if (from > 0 && to > 0 && from > to) {
                return McpResult.error("INVALID_ARGUMENT", "from 不能晚于 to");
            }
            String format = args.optString("format", "md");
            int maxChars = args.optInt("max_chars", 8000);
            boolean collapse = args.optBoolean("collapse", true);

            JSONArray rows = OutboxStore.queryNotif(ctx, from, to, "", EXPORT_MAX_ROWS, 0);
            markAtMe(rows, NotifConfig.nick(ctx));

            JSONObject out = new JSONObject();
            try {
                out.put("count", rows.length());
                out.put("format", format);
                out.put("redacted", true);
                if ("json".equals(format)) {
                    out.put("items", rows);
                    out.put("chars", rows.toString().length());
                } else {
                    String text = McpNotifLogic.renderMarkdown(rows, collapse, maxChars);
                    out.put("text", text);
                    out.put("chars", text.length());
                }
            } catch (Exception ignored) { }
            // 每次导出成功后 prune 一次（DESIGN §3 调用点之一）
            try { NotificationCollector.prune(ctx, System.currentTimeMillis()); } catch (Throwable ignored) { }
            return McpResult.json(out);
        }
    }
}
