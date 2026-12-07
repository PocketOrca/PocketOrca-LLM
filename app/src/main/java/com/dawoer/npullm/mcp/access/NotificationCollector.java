package com.dawoer.npullm.mcp.access;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import com.dawoer.npullm.mcp.notif.McpNotifLogic;
import com.dawoer.npullm.mcp.outbox.McpOutboxLogic;
import com.dawoer.npullm.mcp.outbox.OutboxIngest;
import com.dawoer.npullm.mcp.outbox.OutboxStore;

import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * 通知采集器：跑在 :mcp 进程（manifest 里 android:process=":mcp"），零 IPC。
 *
 * vc207 起两条路并行：
 *  1. RING（内存环 200 条）——notifications_list 的即时视图，行为不变，进程重启即空。
 *  2. 归档（SQLite notif 表，24h 保留）——只有**显性通知**入库，agent 用 archive_* 工具查。
 *     入库前过 McpOutboxLogic.redactOut（与 OutboxIngest 同源），验证码永不落原文。
 *
 * 显性判据必须拿 importance，而单参 onNotificationPosted 拿不到 →
 * 新增两参重载（Android 21+ 系统实际回调的是两参版）。
 *
 * 入库走「回调内只入队 + 单线程批量提交」，绝不阻塞 NLS 回调（DESIGN §3）。
 */
public final class NotificationCollector extends NotificationListenerService {

    private static final String TAG = "PoMcpNotif";
    public static final int RING_MAX = 200;

    /** 批量提交阈值：5 条或 500ms（先到先提交）。 */
    static final int FLUSH_COUNT = 5;
    static final long FLUSH_MS = 500L;
    /** 归档保留 24h（DESIGN §0 用户定稿）。 */
    public static final long RETENTION_MS = 24L * 3600000L;

    private static final ArrayDeque<JSONObject> RING = new ArrayDeque<>();
    private static final List<JSONObject> PENDING = new ArrayList<>();
    private static boolean timerArmed = false;
    private static long lastFlushMs = 0L;
    private static long lastPruneMs = 0L;
    private static volatile Context appCtx = null;
    private static volatile int archiveTotal = -1;
    private static volatile boolean connected = false;
    /** 最近一次归档写入的判据统计（诊断用，纯计数不含内容）。 */
    private static volatile String lastDrop = "";

    @Override
    public void onCreate() {
        super.onCreate();
        appCtx = getApplicationContext();
    }

    @Override
    public void onListenerConnected() {
        connected = true;
        appCtx = getApplicationContext();
        Log.i(TAG, "onListenerConnected");
        // vc218：进程起来先把定时闹钟补上（重启/被回收后闹钟不一定还在）
        try { com.dawoer.npullm.mcp.notif.NotifRunner.scheduleNext(appCtx); } catch (Throwable ignored) { }
    }

    @Override
    public void onListenerDisconnected() {
        connected = false;
        Log.i(TAG, "onListenerDisconnected");
    }

    /** 单参版（API < 21 才会走；留着兼容，拿不到 importance 走 channel 兜底）。 */
    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        handle(sbn, -1, -1);
    }

    /** 两参版：系统实际回调的是这个，能拿到 RankingMap → importance。 */
    @Override
    public void onNotificationPosted(StatusBarNotification sbn, RankingMap rankingMap) {
        int imp = -1;
        int chanImp = -1;
        try {
            if (rankingMap != null) {
                Ranking r = new Ranking();
                if (rankingMap.getRanking(sbn.getKey(), r)) {
                    imp = r.getImportance();
                    // 通道重要级必须从 Ranking 拿：NotificationManager.getNotificationChannel(id)
                    // 只查得到"本应用"的通道，对别的应用恒 null（vc207 首版实测 chan=-1 的坑）。
                    NotificationChannel rc = r.getChannel();
                    if (rc != null) chanImp = rc.getImportance();
                }
            }
        } catch (Throwable ignored) { }
        handle(sbn, imp, chanImp);
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        // 保留历史：移除不删缓存（agent 需要"刚才来过什么"）
    }

    private void handle(StatusBarNotification sbn, int rankingImportance, int channelImportance) {
        if (sbn == null) return;
        if (appCtx == null) appCtx = getApplicationContext();
        String pkg = sbn.getPackageName();
        if (pkg != null && pkg.equals(getPackageName())) return;   // 自己的通知不采

        try {
            Notification n = sbn.getNotification();
            String category = n != null ? n.category : null;
            String channelId = "";
            int channelImp = channelImportance;
            if (n != null && Build.VERSION.SDK_INT >= 26) {
                try {
                    channelId = n.getChannelId() == null ? "" : n.getChannelId();
                    if (channelImp < 0) {
                        NotificationManager nm = (NotificationManager)
                                getSystemService(Context.NOTIFICATION_SERVICE);
                        NotificationChannel ch = nm == null ? null : nm.getNotificationChannel(channelId);
                        if (ch != null) channelImp = ch.getImportance();
                    }
                } catch (Throwable ignored) { }
            }
            boolean summary = false;
            Bundle ex0 = n != null ? n.extras : null;
            // 注意：Notification 没有 EXTRA_IS_GROUP_SUMMARY 常量，extras 键是字面量
            if (ex0 != null) summary = ex0.getBoolean("android.isGroupSummary", false);

            String drop = McpNotifLogic.dropReason(rankingImportance, channelImp, category,
                    sbn.isOngoing(), summary, channelId, pkg, getPackageName());
            lastDrop = (drop == null ? "keep" : drop)
                    + " rank=" + rankingImportance + " chan=" + channelImp + " cat=" + category;
            if (drop != null) {
                Log.i(TAG, "skip " + pkg + " " + lastDrop);
                return;
            }
            Log.i(TAG, "importance=" + Math.max(rankingImportance, channelImp) + " pkg=" + pkg);

            // ---- 路 1：内存环（notifications_list 的即时视图，行为不变）----
            JSONObject o = new JSONObject();
            o.put("key", sbn.getKey());
            o.put("app", pkg);
            o.put("app_name", appLabel(pkg));
            o.put("time", sbn.getPostTime());
            o.put("ongoing", sbn.isOngoing());
            o.put("category", category == null ? JSONObject.NULL : category);

            if (ex0 != null) {
                o.put("title", str(ex0.getCharSequence(Notification.EXTRA_TITLE)));
                o.put("text", str(ex0.getCharSequence(Notification.EXTRA_TEXT)));
                CharSequence big = ex0.getCharSequence(Notification.EXTRA_BIG_TEXT);
                if (big != null) o.put("big_text", str(big));
            }
            // 分组摘要/空壳通知（title+text+big_text 全空）对 agent 零信息，灌进缓存只会
            // 挤掉真通知：S25 实测 shell 聚合摘要就是 5 条里占 1 条。
            boolean emptyShell = o.optString("title", "").length() == 0
                    && o.optString("text", "").length() == 0
                    && o.optString("big_text", "").length() == 0;
            if (!emptyShell) push(o);

            // ---- 路 2：归档入库（批量、脱敏、异步）----
            archive(sbn, pkg, category, rankingImportance, channelImp, ex0);

            // vc185：同一条通知顺手进 outbox（推是触发，拉是事实源）。
            // 回调路径不做网络、不做语义判断，所有规则闸都在 OutboxIngest 里，异常一律吞。
            try {
                JSONObject pl = new JSONObject();
                pl.put("app", pkg);
                pl.put("key", sbn.getKey());
                OutboxIngest.offer(this, "notification", "notif", pkg,
                        o.optString("app_name", pkg),
                        o.optString("title", ""), o.optString("text", ""), pl);
            } catch (Throwable ignored) { }
        } catch (Exception e) {
            Log.w(TAG, "collect failed: " + e);
        }
    }

    // ------------------------------------------------------------------ 归档入库

    /**
     * 采集侧两种形态都读（DESIGN §3.5.1 第 1 条）：
     *  - android.messages（Parcelable[] of Notification.MessagingStyle.Message）：群消息的
     *    发送者只有这里有结构化字段，getStringArray 读它恒 null；
     *  - 退回 EXTRA_TITLE/TEXT/BIG_TEXT/SUB_TEXT/CONVERSATION_TITLE。
     */
    private void archive(StatusBarNotification sbn, String pkg, String category,
                         int rankingImportance, int channelImp, Bundle ex) {
        try {
            String appName = appLabel(pkg);
            boolean sensitive = McpNotifLogic.sensitivePkg(pkg);
            int importance = Math.max(rankingImportance, channelImp);
            String key = sbn.getKey();

            String convExtra = "";
            if (ex != null) convExtra = str(ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE));

            List<JSONObject> rows = new ArrayList<JSONObject>();
            Parcelable[] msgs = null;
            if (ex != null) {
                try {
                    msgs = ex.getParcelableArray(Notification.EXTRA_MESSAGES);
                } catch (Throwable ignored) { }
            }
            if (msgs != null && msgs.length > 0) {
                // android.messages 的元素实际是 Message.toBundle() 出来的 Bundle
                // （不是 Notification.MessagingStyle.Message，那个类不实现 Parcelable）。
                // 键：text / time / sender_person（Person）/ sender（CharSequence）。
                for (int i = 0; i < msgs.length; i++) {
                    if (!(msgs[i] instanceof Bundle)) continue;
                    Bundle mb = (Bundle) msgs[i];
                    String body = str(mb.getCharSequence("text"));
                    String sender = "";
                    try {
                        Parcelable p = mb.getParcelable("sender_person");
                        if (p instanceof android.app.Person) {
                            sender = str(((android.app.Person) p).getName());
                        }
                        if (sender.length() == 0) sender = str(mb.getCharSequence("sender"));
                    } catch (Throwable ignored) { }
                    long ts = mb.getLong("time", 0L) > 0 ? mb.getLong("time", 0L) : sbn.getPostTime();
                    String title = McpNotifLogic.convTitle(convExtra.length() > 0 ? convExtra : sender, "");
                    String text = sender.length() > 0 && body.length() > 0
                            ? sender + ": " + body : body;
                    if (title.length() == 0 && text.length() == 0) continue;
                    rows.add(row(key, ts, pkg, appName, title, text, category, importance, sensitive));
                }
            } else {
                String title = "";
                String text = "";
                String big = "";
                String sub = "";
                if (ex != null) {
                    title = str(ex.getCharSequence(Notification.EXTRA_TITLE));
                    text = str(ex.getCharSequence(Notification.EXTRA_TEXT));
                    big = str(ex.getCharSequence(Notification.EXTRA_BIG_TEXT));
                    sub = str(ex.getCharSequence(Notification.EXTRA_SUB_TEXT));
                }
                if (text.length() == 0) text = sub;
                String ct = McpNotifLogic.convTitle(title, convExtra);
                if (ct.length() == 0 && text.length() == 0 && big.length() == 0) return;
                rows.add(row(key, sbn.getPostTime(), pkg, appName, ct, text, big, category,
                        importance, sensitive));
            }
            if (!rows.isEmpty()) enqueue(rows);
        } catch (Throwable t) {
            Log.w(TAG, "archive failed: " + t);
        }
    }

    private static JSONObject row(String key, long ts, String pkg, String appName, String title,
                                  String text, String category, int importance,
                                  boolean sensitive) throws Exception {
        return row(key, ts, pkg, appName, title, text, "", category, importance, sensitive);
    }

    private static JSONObject row(String key, long ts, String pkg, String appName, String title,
                                  String text, String bigText, String category, int importance,
                                  boolean sensitive) throws Exception {
        JSONObject r = new JSONObject();
        // 入库即脱敏：验证码/URL/金额/号码 → ****/[链接]……，与 OutboxIngest 同源处理
        String t = McpOutboxLogic.redactOut(title);
        String b = McpOutboxLogic.redactOut(text);
        String g = McpOutboxLogic.redactOut(bigText);
        r.put("ts", ts);
        r.put("pkg", pkg);
        r.put("app_name", appName);
        r.put("title", t);
        r.put("text", b);
        r.put("big_text", g);
        r.put("category", category == null ? "" : category);
        r.put("importance", importance);
        r.put("sensitive", sensitive ? 1 : 0);
        r.put("dedupe_key", McpNotifLogic.dedupeKey(pkg, key, t + "|" + b + "|" + g));
        return r;
    }

    private static void enqueue(List<JSONObject> rows) {
        boolean flush = false;
        boolean armTimer = false;
        synchronized (PENDING) {
            PENDING.addAll(rows);
            long now = System.currentTimeMillis();
            if (PENDING.size() >= FLUSH_COUNT || now - lastFlushMs >= FLUSH_MS) {
                flush = true;
            } else if (!timerArmed) {
                timerArmed = true;
                armTimer = true;
            }
        }
        if (armTimer) startFlusher(true);
        if (flush) startFlusher(false);
    }

    private static void startFlusher(boolean delayed) {
        Thread t = new Thread(delayed ? new DelayedFlusher() : new Flusher(), "notif-flush");
        t.setDaemon(true);
        t.start();
    }

    /** 命名静态嵌套（d8 零匿名类铁律）。 */
    static final class Flusher implements Runnable {
        @Override
        public void run() {
            flush();
        }
    }

    static final class DelayedFlusher implements Runnable {
        @Override
        public void run() {
            try { Thread.sleep(FLUSH_MS); } catch (Throwable ignored) { }
            flush();
        }
    }

    static void flush() {
        Context ctx = appCtx;
        if (ctx == null) return;
        List<JSONObject> batch;
        synchronized (PENDING) {
            if (PENDING.isEmpty()) {
                timerArmed = false;
                return;
            }
            batch = new ArrayList<JSONObject>(PENDING);
            PENDING.clear();
            timerArmed = false;
            lastFlushMs = System.currentTimeMillis();
        }
        long now = System.currentTimeMillis();
        try {
            int n = OutboxStore.insertNotifBatch(ctx, batch, now);
            Log.i(TAG, "archive flush=" + n + "/" + batch.size());
            // vc208：批量落库后立即判定量触发（不能等 15s tick）
            if (n > 0) com.dawoer.npullm.mcp.notif.NotifRunner.onEntriesAdded(ctx, n);
        } catch (Throwable t) {
            Log.w(TAG, "flush failed: " + t);
        }
        // 24h 节流 prune（设计写「每天 03:00 或导出后」；不新增 AlarmManager，按 6h 节流等价覆盖）
        if (now - lastPruneMs > 6L * 3600000L) {
            lastPruneMs = now;
            try { prune(ctx, now); } catch (Throwable ignored) { }
        }
        refreshTotal(ctx);
    }

    public static int prune(Context ctx, long now) {
        int n = OutboxStore.pruneNotif(ctx, now - RETENTION_MS);
        if (n > 0) Log.i(TAG, "prune removed=" + n);
        return n;
    }

    static void refreshTotal(Context ctx) {
        try {
            JSONObject st = OutboxStore.notifStats(ctx, System.currentTimeMillis());
            archiveTotal = st.optInt("total", -1);
        } catch (Throwable ignored) { }
    }

    /** 供 /health 用（无 Context 时的缓存计数；-1 = 还没统计过）。 */
    public static int archiveTotalCached() {
        return archiveTotal;
    }

    /** 诊断用：最近一次显性判定的原始输入（rank/chan/cat），证明是 importance 滤掉的。 */
    public static String lastDropInfo() {
        return lastDrop;
    }

    /**
     * 把正在排队的条目立即提交（工具/诊断调；保证「刚刷的通知」查得到）。
     */
    public static void flushNow() {
        flush();
    }

    private static void push(JSONObject o) {
        synchronized (RING) {
            RING.addFirst(o);
            while (RING.size() > RING_MAX) RING.removeLast();
        }
    }

    private String appLabel(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            return String.valueOf(pm.getApplicationLabel(ai));
        } catch (Exception e) {
            return pkg;
        }
    }

    private static String str(Object cs) {
        return cs == null ? "" : String.valueOf(cs);
    }

    // ---------------- 对外只读接口（供 tools 层调用）----------------

    public static boolean isConnected() {
        return connected;
    }

    public static int size() {
        synchronized (RING) { return RING.size(); }
    }

    /** 按时间倒序返回快照（未脱敏，脱敏由调用方按 include_sensitive 决定）。 */
    public static List<JSONObject> snapshot(int limit, long sinceMs, String pkgFilter) {
        List<JSONObject> out = new ArrayList<JSONObject>();
        synchronized (RING) {
            for (JSONObject o : RING) {
                if (out.size() >= limit) break;
                long t = o.optLong("time", 0L);
                if (sinceMs > 0 && t < sinceMs) continue;
                if (pkgFilter != null && pkgFilter.length() > 0
                        && !pkgFilter.equals(o.optString("app", ""))) continue;
                out.add(o);
            }
        }
        return out;
    }
}
