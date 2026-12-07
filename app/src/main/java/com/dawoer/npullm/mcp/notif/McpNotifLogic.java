package com.dawoer.npullm.mcp.notif;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * vc207：通知归档的纯逻辑层（零 android 依赖，全部可在 JVM 断言）。
 *
 * 放这里的东西必须满足一个条件：只用 java.* 与 org.json。凡是需要 Context /
 * NotificationManager 的判断一律留在 NotificationCollector（取值层），
 * 这里只做「拿到值以后怎么判、怎么折叠、怎么出文本」。
 *
 * 设计真值源：VM ~/npu-llm-apk/DESIGN-vc207-notif-archive.md §2 §3 §3.5
 */
public final class McpNotifLogic {

    /** NotificationManager.IMPORTANCE_DEFAULT 的数值（纯类不引用 android 常量）。 */
    public static final int IMPORTANCE_DEFAULT = 3;

    public static final String DROP_SELF = "self";
    public static final String DROP_IMPORTANCE = "importance";
    public static final String DROP_ONGOING = "ongoing";
    public static final String DROP_GROUP = "group_summary";
    public static final String DROP_TYPE = "type:";

    /** 每会话最多列出的正文行数（§3.5.2 非群聊「每会话最多 3 条」）。 */
    public static final int CONV_LINES = 3;
    /** 单会话参与聚合的硬上限（§3.5.4，防单个刷屏群吃掉整窗预算）。 */
    public static final int CONV_HARD_CAP = 50;
    /** 单行正文裁剪长度。 */
    public static final int LINE_MAX = 120;

    /** ranking/channel 都拿不到 importance 时的 category 白名单（不写死任何中文文案）。 */
    private static final String[] CATEGORY_OK = {
            "msg", "email", "call", "social", "event", "alarm", "reminder", "err", "progress"};

    /** channelId 里出现这些片段视为「非内容型通道」（Android 无公开 type 字段，用 channelId 代理）。 */
    private static final String[] TYPE_BLOCK = {"media", "download", "foreground_service"};

    /** 含私密正文的包（§3.5.5：sensitive=1 只影响 agent 管道，本地照常出正文）。 */
    private static final String[] SENSITIVE_PKGS = {
            "com.tencent.mm", "com.tencent.mobileqq", "com.tencent.tim"};

    private McpNotifLogic() {}

    // ------------------------------------------------------------------ 显性判据

    /**
     * 是否收录（null = 收录；否则返回**丢弃原因**）。
     *
     * @param rankingImportance RankingMap 给的 importance；拿不到传 -1
     * @param channelImportance NotificationChannel 的 importance；拿不到传 -1
     * @param notifType         通道 id（Android 对通知没有公开的 type 字段，这里用 channelId 代理）
     */
    public static String dropReason(int rankingImportance, int channelImportance, String category,
                                    boolean ongoing, boolean groupSummary, String notifType,
                                    String pkg, String selfPkg) {
        if (pkg != null && pkg.length() > 0 && pkg.equals(selfPkg)) return DROP_SELF;
        if (groupSummary) return DROP_GROUP;

        int imp;
        if (rankingImportance >= 0) imp = rankingImportance;
        else if (channelImportance >= 0) imp = channelImportance;
        else imp = -1;

        if (imp >= 0) {
            if (imp < IMPORTANCE_DEFAULT) return DROP_IMPORTANCE;
        } else {
            // 两条都拿不到（部分 ROM 首个通知 ranking 缺失）：只认 category 白名单
            if (!categoryOk(category)) return DROP_IMPORTANCE;
        }

        String ty = notifType == null ? "" : notifType.toLowerCase(Locale.US);
        for (String b : TYPE_BLOCK) {
            if (ty.contains(b)) return DROP_TYPE + b;
        }
        // 来电/闹钟本来就 ongoing，不能一刀切掉
        if (ongoing && !("call".equals(category) || "alarm".equals(category))) return DROP_ONGOING;
        return null;
    }

    public static boolean isExplicit(int rankingImportance, int channelImportance, String category,
                                     boolean ongoing, boolean groupSummary, String notifType,
                                     String pkg, String selfPkg) {
        return dropReason(rankingImportance, channelImportance, category, ongoing, groupSummary,
                notifType, pkg, selfPkg) == null;
    }

    public static boolean categoryOk(String category) {
        if (category == null || category.length() == 0) return false;
        for (String c : CATEGORY_OK) if (c.equals(category)) return true;
        return false;
    }

    // ------------------------------------------------------------------ 去重 / 会话 / @我

    /**
     * 去重键 = pkg|key|sha1(text)。
     *
     * 不能按 ts 分桶：微信可能复用同一个 notification key 原地更新（同一 key 下多条真消息），
     * 按 key 或按时间合并都会丢消息（DESIGN §3.5.1 第 2 条）。
     */
    public static String dedupeKey(String pkg, String key, String text) {
        return nz(pkg) + "|" + nz(key) + "|" + sha1(nz(text));
    }

    public static String sha1(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] d = md.digest(nz(s).getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                int v = b & 0xff;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Throwable t) {
            return Integer.toHexString(nz(s).hashCode());
        }
    }

    /** 会话名：有 EXTRA_CONVERSATION_TITLE 用它，否则用 title（微信/QQ 的 title 就是联系人或群名）。 */
    public static String convTitle(String title, String conversationTitle) {
        if (conversationTitle != null && conversationTitle.length() > 0) return conversationTitle;
        return nz(title);
    }

    /**
     * @我 判据：含「有人@我」直接命中；有昵称时再判 "@昵称"。
     * 昵称未配置（空）时只走「有人@我」，不猜。
     */
    public static boolean atMe(String text, String nickname) {
        String t = nz(text);
        if (t.length() == 0) return false;
        if (t.contains("有人@我") || t.contains("有人 @我")) return true;
        String n = nz(nickname);
        if (n.length() > 0 && t.contains("@" + n)) return true;
        return false;
    }

    public static boolean sensitivePkg(String pkg) {
        String p = nz(pkg);
        for (String s : SENSITIVE_PKGS) if (s.equals(p)) return true;
        return false;
    }

    // ------------------------------------------------------------------ 折叠导出

    /** 折叠后可读文本（供 LLM 直接吃，不做三档分类——分类是管道层 vc208 的活）。 */
    public static String renderMarkdown(JSONArray rows, boolean collapse, int maxChars) {
        if (rows == null) rows = new JSONArray();
        int n = rows.length();

        Map<String, Group> groups = new LinkedHashMap<String, Group>();
        long minTs = 0L, maxTs = 0L;
        for (int i = 0; i < n; i++) {
            JSONObject o = rows.optJSONObject(i);
            if (o == null) continue;
            long ts = o.optLong("ts", 0L);
            if (minTs == 0L || ts < minTs) minTs = ts;
            if (ts > maxTs) maxTs = ts;

            String pkg = o.optString("pkg", "");
            String title = o.optString("title", "");
            if (title.length() == 0) title = o.optString("conv", "");
            if (title.length() == 0) title = o.optString("app_name", pkg);
            String ck = pkg + "\u0001" + title;
            Group g = groups.get(ck);
            if (g == null) {
                g = new Group(pkg, title, o.optString("app_name", pkg));
                groups.put(ck, g);
            }
            g.count++;
            if (ts > g.lastTs) g.lastTs = ts;
            if (o.optBoolean("at_me", false) && g.atMe.size() < CONV_HARD_CAP) g.atMe.add(o);
            if (g.all.size() < CONV_HARD_CAP) g.all.add(o);
        }

        StringBuilder sb = new StringBuilder(1024);
        sb.append("# 通知归档 · ").append(hhmm(minTs)).append(" → ").append(hhmm(maxTs))
                .append(" · 共 ").append(n).append(" 条 · ").append(groups.size()).append(" 个会话\n");

        // ① @我：最高优先，全部单列，不折叠
        boolean anyAt = false;
        for (Group g : groups.values()) {
            for (JSONObject o : g.atMe) {
                if (!anyAt) {
                    sb.append("\n## @我（需优先处理）\n");
                    anyAt = true;
                }
                sb.append("- ").append(hhmm(o.optLong("ts", 0L))).append(' ')
                        .append(g.app).append(" · ").append(g.title)
                        .append("：").append(line(o)).append('\n');
            }
        }

        // ② 会话：@我 在前的优先，其余按最后时间倒序
        List<Group> sorted = new ArrayList<Group>(groups.values());
        for (int i = 1; i < sorted.size(); i++) {   // 插入排序：d8 对 Comparator 泛型内部类会崩，不用
            Group cur = sorted.get(i);
            int j = i - 1;
            while (j >= 0 && before(cur, sorted.get(j))) {
                sorted.set(j + 1, sorted.get(j));
                j--;
            }
            sorted.set(j + 1, cur);
        }

        if (sorted.size() > 0) sb.append("\n## 会话\n");
        for (Group g : sorted) {
            sb.append("### ").append(g.app).append(" · ").append(g.title)
                    .append("（").append(g.count).append(" 条");
            if (g.atMe.size() > 0) sb.append("，含 @我 ").append(g.atMe.size()).append(" 条");
            sb.append("）\n");
            int take = collapse ? Math.min(CONV_LINES, g.all.size()) : g.all.size();
            for (int i = 0; i < take; i++) {
                JSONObject o = g.all.get(i);
                sb.append("- ").append(hhmm(o.optLong("ts", 0L))).append(' ')
                        .append(line(o)).append('\n');
            }
            if (g.count > take) sb.append("- 其余 ").append(g.count - take).append(" 条已省略\n");
        }

        return clip(sb.toString(), maxChars);
    }

    /** 纯函数：按行边界截断到 maxChars（保证「输出长度 ≤ max_chars」可被断言）。 */
    public static String clip(String s, int maxChars) {
        if (s == null) return "";
        if (maxChars <= 0 || s.length() <= maxChars) return s;
        int cut = s.lastIndexOf('\n', maxChars - 1);
        if (cut < 0) cut = maxChars - 1;
        String mark = "\n…（已截断）";
        if (cut + mark.length() > maxChars) cut = Math.max(0, maxChars - mark.length());
        return s.substring(0, cut) + mark;
    }

    private static boolean before(Group a, Group b) {
        boolean aa = a.atMe.size() > 0, bb = b.atMe.size() > 0;
        if (aa != bb) return aa;
        return a.lastTs > b.lastTs;
    }

    private static String line(JSONObject o) {
        String t = o.optString("text", "");
        if (t.length() == 0) t = o.optString("big_text", "");
        if (t.length() == 0) t = o.optString("title", "");
        return clipLine(t);
    }

    public static String clipLine(String s) {
        String t = nz(s).replace('\n', ' ').trim();
        if (t.length() <= LINE_MAX) return t;
        return t.substring(0, LINE_MAX) + "…";
    }

    private static String hhmm(long ts) {
        if (ts <= 0) return "--:--";
        return new SimpleDateFormat("MM-dd HH:mm", Locale.US).format(new Date(ts));
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** 命名静态嵌套（d8 零匿名类铁律）。 */
    static final class Group {
        final String pkg;
        final String title;
        final String app;
        int count;
        long lastTs;
        final List<JSONObject> all = new ArrayList<JSONObject>();
        final List<JSONObject> atMe = new ArrayList<JSONObject>();

        Group(String pkg, String title, String app) {
            this.pkg = pkg;
            this.title = title;
            this.app = app;
        }
    }
}
