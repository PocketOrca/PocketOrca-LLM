package com.dawoer.npullm.mcp.notif;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.StatFs;
import android.util.Log;

import com.dawoer.npullm.MainActivity;
import com.dawoer.npullm.mcp.outbox.McpOutboxLogic;
import com.dawoer.npullm.mcp.outbox.OutboxConfig;
import com.dawoer.npullm.mcp.outbox.OutboxStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * vc208：通知汇总的运行时（值层）。纯判据在 NotifPipeline，这里只做取数/出稿/上行/投递。
 *
 * 三态：
 *   LOCAL  本地模型（127.0.0.1:8080）出稿 → 通知栏 + 状态行，零 HTTP 出设备；
 *   AGENT  折叠摘要 POST {endpoint}/v1/runs，由 agent 成文投微信；
 *   BOTH   本地先粗筛 → 上行 = 粗筛稿 + 摘要原文（敏感行已清空）→ agent 精修。
 *
 * 消费语义（DESIGN §5）：三态全部投递成功才写 consumed_at；任一失败整批不消费，
 * 下轮用同一 push_id 重试（幂等走 Idempotency-Key 头，vc189 的坑）。
 *
 * 线程模型：本类只被 OutboxWorker 的 tick 间接触发（或桥的手动按钮）；
 * 推理/网络都在独立线程跑，绝不阻塞事件投递循环。
 */
public final class NotifRunner {

    private static final String TAG = "PoMcpNotifPipe";

    /** 本地模型固定端口（8080 是模型服务端口，UI 里不可改；改端口是 vc133 搜索服务的事）。 */
    private static final int LOCAL_PORT = 8080;
    /** vc214：自动起推理服务最长等待（4B NPU 冷启约 10-20s，留足余量）。 */
    /** vc214：自动起推理服务最长等待（4B NPU 冷启约 10-20s，留足余量）。 */

    /**
     * 通知通道名。Android 通道 importance 首次创建即冻结，改 importance 必须换通道 id
     * （SKILL 硬约束 #11）——所以 vc208 用全新通道名，别复用 outbox 的。
     */
    private static final String CHANNEL_ID = "notif_digest";
    private static final String STATE_FILE = "mcp_notif.state.json";

    /** vc218：定时汇总闹钟（:mcp 进程的 NotifAlarmReceiver 接；Doze 到点也能醒）。 */
    public static final String ACTION_ALARM = "com.dawoer.npullm.mcp.notif.ALARM";
    private static final int REQ_ALARM = 218;

    private static volatile boolean busy = false;
    private static volatile String lastErr = "";
    private static volatile long lastOkTs = 0L;

    private NotifRunner() {}

    // ================================================================ 对外入口

    /** worker 每轮调：不阻塞、失败吞掉（下一轮再来）。 */
    public static void tick(Context ctx) {
        if (ctx == null) return;
        if (NotifPipeline.OFF.equals(NotifConfig.pipeline(ctx))) return;
        pushAsync(ctx, "auto");
    }

    /** 归档批量入库后立即调：定量触发要即时，不能等 15s tick。 */
    public static void onEntriesAdded(final Context ctx, final int added) {
        if (ctx == null || added <= 0) return;
        try {
            String p = NotifConfig.pipeline(ctx);
            if (NotifPipeline.OFF.equals(p)) return;
            int count = NotifConfig.count(ctx);
            long cutoff = System.currentTimeMillis() - 24L * 3600000L;
            int due = OutboxStore.countNotifUnconsumed(ctx, cutoff);
            // 只有「定量已到」才踢醒 worker；定时由 tick 自己看
            if (count > 0 && due >= count) {
                com.dawoer.npullm.mcp.outbox.OutboxWorker.wakeNow();
            }
            // vc218：定量判定直接在本进程跑（纯回调，不依赖 OutboxWorker 的 Loop 存活；
            // decide() 自带定量阈值，未达标自动 wait，不额外判）
            pushAsync(ctx, "quant");
        } catch (Throwable ignored) { }
    }

    /**
     * vc218：按周期排下一次定时闹钟（一次性，到点由 NotifAlarmReceiver 拉起）。
     * 出稿后 / 配置变更后 / 闹钟到点后都要调，保证链不断。
     */
    public static void scheduleNext(Context ctx) {
        if (ctx == null) return;
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            PendingIntent pi = alarmIntent(ctx);
            if (am == null || pi == null) return;
            String pipeline = NotifConfig.pipeline(ctx);
            int period = NotifPipeline.normPeriod(NotifConfig.periodMin(ctx));
            if (NotifPipeline.OFF.equals(pipeline) || period <= 0) {
                am.cancel(pi);
                pi.cancel();
                return;
            }
            long now = System.currentTimeMillis();
            long at = NotifPipeline.nextAlarmTs(now, NotifConfig.lastPushTs(ctx), period);
            if (at <= 0L) { am.cancel(pi); return; }
            boolean exact = exactAlarmAllowed(ctx);
            if (exact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);  // Doze 到点也醒
            } else {
                // 系统不许精确定时（用户关了「闹钟和提醒」）→ 近似闹钟，可能被推迟
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            }
            Log.i(TAG, "alarm " + (exact ? "exact" : "inexact") + " at=" + hhmm(at)
                    + " next_in_s=" + ((at - now) / 1000L));
        } catch (Throwable t) {
            Log.w(TAG, "scheduleNext failed: " + t.getClass().getSimpleName());
        }
    }

    /** vc218：精确闹钟是否可用（SCHEDULE_EXACT_ALARM / USE_EXACT_ALARM 已授予）。 */
    static boolean exactAlarmAllowed(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT < 31) return true;
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            return am != null && am.canScheduleExactAlarms();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 闹钟的 PendingIntent（请求码固定，重复排程覆盖同一个）。 */
    private static PendingIntent alarmIntent(Context ctx) {
        try {
            Intent it = new Intent(ctx, NotifAlarmReceiver.class);
            it.setAction(ACTION_ALARM);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            return PendingIntent.getBroadcast(ctx, REQ_ALARM, it, flags);
        } catch (Throwable t) {
            return null;
        }
    }

    /** vc218：闹钟到点（:mcp 进程）——触发一次定时判定，出稿后 PushTask 里自动排下一次。 */
    public static void onAlarm(final Context ctx) {
        if (ctx == null) return;
        pushAsync(ctx, "timer");
    }

    /** 手动「立即汇总」（桥调用）：同步等结果，直接回 JSON 给 UI。 */
    public static JSONObject pushNow(Context ctx) {
        JSONObject r = maybePush(ctx, "manual");
        writeState(ctx, r);
        scheduleNext(ctx);   // vc218：手动推送也算一次边界，闹钟随后对齐重排
        return r;
    }

    private static void pushAsync(final Context ctx, final String trigger) {
        if (busy) return;
        busy = true;
        Thread t = new Thread(new PushTask(ctx.getApplicationContext(), trigger), "notif-push");
        t.setDaemon(true);
        t.start();
    }

    /** 命名静态嵌套（d8 零匿名类铁律）。 */
    static final class PushTask implements Runnable {
        private final Context ctx;
        private final String trigger;

        PushTask(Context ctx, String trigger) {
            this.ctx = ctx;
            this.trigger = trigger;
        }

        @Override
        public void run() {
            try {
                JSONObject r = maybePush(ctx, trigger);
                if (r.optBoolean("fire", false)) writeState(ctx, r);
            } catch (Throwable t) {
                lastErr = t.getClass().getSimpleName() + ": " + t.getMessage();
                Log.w(TAG, "push failed: " + lastErr);
            } finally {
                busy = false;
                scheduleNext(ctx);   // vc218：每次出稿/判定后都对齐排下一次（抑制时也前进到下一周期）
            }
        }
    }

    // ================================================================ 核心

    private static synchronized JSONObject maybePush(Context ctx, String trigger) {
        JSONObject out = new JSONObject();
        try {
            long now = System.currentTimeMillis();
            String pipeline = NotifConfig.pipeline(ctx);
            int period = NotifConfig.periodMin(ctx);
            int count = NotifConfig.count(ctx);
            int minGap = NotifConfig.minGapMin(ctx);
            int maxWakes = NotifConfig.maxWakes(ctx);
            long lastPush = NotifConfig.lastPushTs(ctx);
            long cutoff = now - 24L * 3600000L;

            int due = OutboxStore.countNotifUnconsumed(ctx, cutoff);
            int wakes = OutboxStore.wakeStamps(ctx, now).length;
            boolean manual = "manual".equals(trigger);

            JSONObject dec = NotifPipeline.decide(now, lastPush, due, pipeline, period, count,
                    minGap, wakes, maxWakes, manual);
            copy(dec, out);
            out.put("trigger", trigger);

            if (!dec.optBoolean("fire", false)) return out;

            JSONArray rows = OutboxStore.unconsumedNotif(ctx, cutoff, 2000);
            if (rows.length() == 0) {
                out.put("fire", false);
                out.put("suppressed", NotifPipeline.S_EMPTY);
                return out;
            }
            out.put("count", rows.length());
            String pushId = NotifPipeline.newPushId();
            out.put("push_id", pushId);

            boolean ok = true;
            String err = "";
            String coarse = "";
            boolean degraded = false;

            if (NotifPipeline.LOCAL.equals(pipeline) || NotifPipeline.BOTH.equals(pipeline)) {
                LocalResult lr = pushLocal(ctx, rows);
                coarse = lr.text;
                degraded = lr.degraded;
                if (lr.ok) out.put("text", coarse);
                if (!lr.ok) {
                    ok = false;
                    err = "local: " + lr.err;
                }
            }
            if (NotifPipeline.AGENT.equals(pipeline) || NotifPipeline.BOTH.equals(pipeline)) {
                String body = NotifPipeline.buildAgentBody(rows, NotifConfig.agentScope(ctx),
                        NotifPipeline.DEFAULT_MAX_CHARS);
                if (coarse.length() > 0) body = "本地粗筛稿：\n" + coarse + "\n\n" + body;
                String[] res = postRun(ctx, body, pushId);
                int code = res[0] == null ? 0 : parseInt(res[0], 0);
                if (code < 200 || code >= 300) {
                    ok = false;
                    err = (err.length() > 0 ? err + " · " : "") + "agent: HTTP " + code
                            + (res[1] == null || res[1].length() == 0 ? "" : " " + res[1]);
                }
            }

            out.put("degraded", degraded);
            if (ok) {
                int n = OutboxStore.markNotifConsumed(ctx, rows, pushId, now);
                out.put("consumed", n);
                NotifConfig.setLastPushTs(ctx, now);
                OutboxStore.addWake(ctx, now);   // 一批 = 一次唤醒（复用 vc189 预算语义）
                lastOkTs = now;
                lastErr = "";
                out.put("ok", true);
                Log.i(TAG, "pushed " + rows.length() + " notif reason=" + dec.optString("reason")
                        + " pipeline=" + pipeline + (degraded ? " degraded" : ""));
            } else {
                // 失败整批不消费：下轮重试（同一 push_id 保证 agent 侧幂等）
                lastErr = err;
                out.put("ok", false);
                out.put("error", err);
                Log.w(TAG, "push failed (batch kept): " + err);
            }
            return out;
        } catch (Throwable t) {
            lastErr = t.getClass().getSimpleName() + ": " + t.getMessage();
            try {
                out.put("ok", false);
                out.put("error", lastErr);
            } catch (Exception ignored) { }
            return out;
        }
    }

    // ================================================================ 本地管道

    static final class LocalResult {
        boolean ok;
        boolean degraded;
        String text = "";
        String err = "";
    }

    private static LocalResult pushLocal(Context ctx, JSONArray rows) {
        LocalResult r = new LocalResult();
        try {
            // vc215: 自动启停推理服务已删除（汇总不再拉/停模型，模型没跑就走降级出稿）
            String device = deviceLine(ctx);
            String text;
            String sys = NotifPipeline.localSystemPrompt();
            if (NotifPipeline.needMapReduce(rows)) {
                JSONArray segs = NotifPipeline.planSegments(rows, NotifPipeline.SEG_ROWS);
                List<String> parts = new ArrayList<String>();
                for (int i = 0; i < segs.length(); i++) {
                    JSONArray seg = segs.optJSONArray(i);
                    String segText = NotifPipeline.buildLocalText(seg, 4000);
                    String sum = localChat(ctx, NotifPipeline.segmentPrompt(), segText, 220);
                    if (sum == null || sum.length() == 0) {
                        sum = McpOutboxLogic.excerpt(segText, NotifPipeline.SEG_SUMMARY_CHARS);
                    }
                    parts.add(sum);
                }
                String merged = localChat(ctx, sys, NotifPipeline.mergeInput(parts, device), 700);
                if (merged == null || merged.length() == 0) {
                    r.degraded = true;
                    StringBuilder sb = new StringBuilder("（本地模型未就绪，以下为分段粗筛）\n");
                    for (int i = 0; i < parts.size(); i++) sb.append("\n[段 ").append(i + 1).append("]\n").append(parts.get(i));
                    merged = sb.toString();
                }
                text = merged;
            } else {
                String user = NotifPipeline.buildLocalText(rows, 6000)
                        + "\n\n设备状态：" + device;
                String sum = localChat(ctx, sys, user, 700);
                if (sum == null || sum.length() == 0) {
                    r.degraded = true;
                    text = "（本地模型未就绪，以下为原始汇总）\n"
                            + NotifPipeline.buildLocalText(rows, NotifPipeline.DEFAULT_MAX_CHARS);
                } else {
                    text = sum;
                }
            }
            // 设备状态兜底：模型没写就补一行（不许编造，值都是本机读的）
            if (text.indexOf("设备状态") < 0) text = text + "\n设备状态：" + device;
            r.text = text;
            r.ok = notifyLocal(ctx, text, rows.length());
            if (!r.ok) r.err = "通知栏投递失败";
        } catch (Throwable t) {
            r.ok = false;
            r.err = t.getClass().getSimpleName() + ": " + t.getMessage();
        }
        return r;
    }

    /** 本地成稿投递：App 内通知栏（不上云）。返回是否投出。 */
    private static boolean notifyLocal(Context ctx, String text, int n) {
        try {
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return false;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = nm.getNotificationChannel(CHANNEL_ID);
                if (ch == null) {
                    ch = new NotificationChannel(CHANNEL_ID, "通知汇总",
                            NotificationManager.IMPORTANCE_DEFAULT);
                    ch.setDescription("通知归档的定时/定量汇总（本地生成，不上云）");
                    nm.createNotificationChannel(ch);
                }
            }
            Intent it = new Intent(ctx, MainActivity.class);
            it.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(ctx, 208, it,
                    Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, CHANNEL_ID)
                    : new Notification.Builder(ctx);
            b.setContentTitle("通知汇总 · " + n + " 条")
                    .setContentText(McpOutboxLogic.excerpt(text, 120))
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setAutoCancel(true)
                    .setContentIntent(pi);
            NotifModel.markFocus(ctx);   // vc214: 点开这条通知就跳到「通知汇总」卡
            nm.notify(208, b.build());
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "notifyLocal failed: " + t);
            return false;
        }
    }

    /** 本机状态一行：电量/温度/存储（DESIGN §4 system prompt 要求，不编造）。 */
    static String deviceLine(Context ctx) {
        StringBuilder sb = new StringBuilder();
        try {
            Intent b = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (b != null) {
                int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int pct = scale > 0 ? (int) (level * 100L / scale) : level;
                int temp = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
                sb.append("电量 ").append(pct).append("%");
                if (temp > 0) sb.append(" · 温度 ").append(temp / 10).append(".")
                        .append(Math.abs(temp % 10)).append("°C");
            }
            try {
                StatFs sf = new StatFs(ctx.getFilesDir().getPath());
                long free = sf.getAvailableBytes() / (1024L * 1024L * 1024L);
                long total = sf.getTotalBytes() / (1024L * 1024L * 1024L);
                sb.append(" · 存储 ").append(free).append("/").append(total).append("GB");
            } catch (Throwable ignored) { }
        } catch (Throwable ignored) { }
        return sb.length() == 0 ? "未知" : sb.toString();
    }

    // ================================================================ 本地模型

    /**
     * 调本机 llama-server。返回 null = 没起/报错/空稿（调用方决定降级）。
     * model 字段 llama-server 不校验（单模型服务），统一写 local。
     */
    private static String localChat(Context ctx, String system, String user, int maxTokens) {
        HttpURLConnection c = null;
        try {
            JSONObject body = new JSONObject();
            body.put("model", "local");
            JSONArray msgs = new JSONArray();
            JSONObject m1 = new JSONObject();
            m1.put("role", "system");
            m1.put("content", system);
            msgs.put(m1);
            JSONObject m2 = new JSONObject();
            m2.put("role", "user");
            m2.put("content", user);
            msgs.put(m2);
            body.put("messages", msgs);
            body.put("max_tokens", maxTokens);
            body.put("temperature", 0.2);
            body.put("stream", false);
            JSONObject kw = new JSONObject();
            kw.put("enable_thinking", false);          // 汇总不要思考链（DESIGN §4）
            body.put("chat_template_kwargs", kw);

            URL u = new URL("http://127.0.0.1:" + LOCAL_PORT + "/v1/chat/completions");
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(3000);
            c.setReadTimeout(120000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            // 本机服务可能开了 --api-key（vc104）：:mcp 进程与主进程同 UID，Keystore 取得到同一把 key。
            // 不发就会 401 → 汇总永远降级，这是 vc208 首验收撞出的坑。
            String localKey = com.dawoer.npullm.LocalKeyAccess.localServiceKey(ctx);
            if (localKey != null && localKey.length() > 0) {
                c.setRequestProperty("Authorization", "Bearer " + localKey);
            }
            OutputStream os = c.getOutputStream();
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.close();
            if (c.getResponseCode() / 100 != 2) return null;
            String text = read(c.getInputStream());
            JSONObject o = new JSONObject(text);
            JSONArray ch = o.optJSONArray("choices");
            if (ch == null || ch.length() == 0) return null;
            JSONObject msg = ch.optJSONObject(0) == null ? null
                    : ch.optJSONObject(0).optJSONObject("message");
            if (msg == null) return null;
            String content = msg.optString("content", "");
            return content == null ? "" : content.trim();
        } catch (Throwable t) {
            Log.i(TAG, "local model unavailable: " + t.getClass().getSimpleName());
            return null;
        } finally {
            try { if (c != null) c.disconnect(); } catch (Throwable ignored) { }
        }
    }

    // ================================================================ 推理服务自动启停（vc214）

    /** /health 探活：800ms，超时当没起。 */
    static boolean healthUp() {
        HttpURLConnection c = null;
        try {
            URL u = new URL("http://127.0.0.1:" + LOCAL_PORT + "/health");
            c = (HttpURLConnection) u.openConnection();
            c.setConnectTimeout(800);
            c.setReadTimeout(800);
            return c.getResponseCode() == 200;
        } catch (Throwable t) {
            return false;
        } finally {
            try { if (c != null) c.disconnect(); } catch (Throwable ignored) { }
        }
    }

    // ================================================================ agent 上行

    /** POST {endpoint}/v1/runs（Hermes api_server）。返回 {code, errBody}。 */
    private static String[] postRun(Context ctx, String input, String pushId) {
        String[] out = new String[]{"0", ""};
        HttpURLConnection c = null;
        try {
            String endpoint = OutboxConfig.endpoint(ctx);
            if (endpoint == null || endpoint.length() == 0) {
                out[1] = "endpoint 未配置";
                return out;
            }
            JSONObject body = new JSONObject();
            body.put("input", input);
            body.put("idempotency_key", pushId);
            URL u = new URL(McpOutboxLogic.runUrl(endpoint));
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(6000);
            c.setReadTimeout(60000);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            String key = OutboxConfig.key(ctx);
            if (key != null && key.length() > 0) c.setRequestProperty("Authorization", "Bearer " + key);
            // vc189：幂等键必须走 header（api_server 只认 header）
            c.setRequestProperty("Idempotency-Key", pushId);
            OutputStream os = c.getOutputStream();
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.close();
            out[0] = String.valueOf(c.getResponseCode());
            InputStream is = out[0].startsWith("2") ? c.getInputStream() : c.getErrorStream();
            String text = read(is);
            if (!out[0].startsWith("2")) out[1] = McpOutboxLogic.excerpt(text, 120);
        } catch (Throwable t) {
            out[0] = "0";
            out[1] = t.getClass().getSimpleName() + ": " + t.getMessage();
        } finally {
            try { if (c != null) c.disconnect(); } catch (Throwable ignored) { }
        }
        return out;
    }

    // ================================================================ 状态

    /** UI 状态（桥同步调用，必须轻量：只读配置 + 两条 COUNT）。 */
    public static JSONObject status(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            if (ctx == null) return o;
            long now = System.currentTimeMillis();
            long cutoff = now - 24L * 3600000L;
            String pipeline = NotifConfig.pipeline(ctx);
            int period = NotifConfig.periodMin(ctx);
            int count = NotifConfig.count(ctx);
            int minGap = NotifConfig.minGapMin(ctx);
            int maxWakes = NotifConfig.maxWakes(ctx);
            long lastPush = NotifConfig.lastPushTs(ctx);
            int due = OutboxStore.countNotifUnconsumed(ctx, cutoff);
            int wakes = OutboxStore.wakeStamps(ctx, now).length;
            JSONObject st = readState(ctx);

            o.put("pipeline", pipeline);
            o.put("period_min", period);
            o.put("count", count);
            o.put("min_gap_min", minGap);
            o.put("max_wakes", maxWakes);
            o.put("last_push_ts", lastPush);
            o.put("due", due);
            o.put("wakes_last_hour", wakes);
            o.put("busy", busy);
            o.put("last_ok_ts", st.optLong("last_ok_ts", lastOkTs));
            o.put("last_reason", st.optString("last_reason", ""));
            o.put("last_count", st.optInt("last_count", 0));
            o.put("last_error", st.optString("last_error", lastErr));
            o.put("last_text", st.optString("last_text", ""));
            o.put("last_ts", st.optLong("updated_ts", 0L));
            // vc214: 周期关（0）→ -1 = 不定时
            long nextIn = period <= 0
                    ? (lastPush <= 0 ? 0L : -1L)
                    : (lastPush <= 0 ? 0L
                        : Math.max(0L, lastPush + period * 60000L - now) / 1000L);
            o.put("next_in_s", nextIn);
            // vc218：定时闹钟（0=不排；alarm_exact=false 表示系统降级成近似闹钟）
            long nextAlarm = NotifPipeline.OFF.equals(pipeline)
                    ? 0L : NotifPipeline.nextAlarmTs(now, lastPush, NotifPipeline.normPeriod(period));
            o.put("next_alarm_ts", nextAlarm);
            o.put("alarm_exact", nextAlarm > 0L && exactAlarmAllowed(ctx));
            o.put("line", line(pipeline, period, count, due, lastPush, minGap, maxWakes,
                    wakes, nextIn, st.optString("last_reason", ""), st.optInt("last_count", 0),
                    st.optString("last_error", lastErr)));
        } catch (Throwable ignored) { }
        return o;
    }

    private static String line(String pipeline, int period, int count, int due, long lastPush,
                               int minGap, int maxWakes, int wakes, long nextInS,
                               String lastReason, int lastCount, String err) {
        StringBuilder sb = new StringBuilder();
        if (NotifPipeline.OFF.equals(pipeline)) {
            sb.append("未开启 · 未消费 ").append(due).append(" 条");
        } else {
            sb.append("管道 ").append(zhPipeline(pipeline))
                    .append(" · 周期 ").append(period > 0 ? (period + "m") : "关")
                    .append(" · 定量 ").append(count > 0 ? count + " 条" : "关")
                    .append(" · 未消费 ").append(due).append(" 条");
            if (lastPush > 0) {
                sb.append(" · 上次 ").append(hhmm(lastPush));
                if (lastReason != null && lastReason.length() > 0) {
                    sb.append("(").append(zhReason(lastReason));
                    if (lastCount > 0) sb.append(lastCount);
                    sb.append(")");
                }
                sb.append(" · 下次 ").append(nextInS < 0 ? "不定时"
                        : (nextInS <= 0 ? "已到点" : (nextInS / 60) + "m 后"));
            } else {
                sb.append(" · 尚未推送");
            }
            sb.append(" · 近1h ").append(wakes).append("/").append(maxWakes)
                    .append(" · 间隔 ").append(minGap).append("m");
            if (due == 0) sb.append(" · 无新通知");
            if (err != null && err.length() > 0) sb.append(" · 错误 ").append(McpOutboxLogic.excerpt(err, 60));
        }
        return sb.toString();
    }

    private static String zhPipeline(String p) {
        if (NotifPipeline.LOCAL.equals(p)) return "本地";
        if (NotifPipeline.AGENT.equals(p)) return "Hermes Agent";
        if (NotifPipeline.BOTH.equals(p)) return "Both";
        return "关";
    }

    private static String zhReason(String r) {
        if (NotifPipeline.R_COUNT.equals(r)) return "定量";
        if (NotifPipeline.R_TIMER.equals(r)) return "定时";
        if (NotifPipeline.R_MANUAL.equals(r)) return "手动";
        return r;
    }

    /** 桥写配置（白名单在 NotifConfig.set 里）。 */
    public static JSONObject setConfig(Context ctx, String key, String value) {
        JSONObject o = new JSONObject();
        try {
            boolean ok = NotifConfig.set(ctx, key, value);
            o.put("ok", ok);
            if (!ok) o.put("error", "不支持的键或非法值: " + key + "=" + value);
            /* vc218：周期/管道/上次推送时间是闹钟输入 → 配置一变就重排（关掉则撤销） */
            if (ok) scheduleNext(ctx);
            JSONObject s = status(ctx);
            java.util.Iterator<String> it = s.keys();
            while (it.hasNext()) {
                String k = it.next();
                o.put(k, s.opt(k));
            }
        } catch (Throwable t) {
            try { o.put("ok", false); } catch (Exception ignored) { }
        }
        return o;
    }

    // ================================================================ 状态文件

    private static JSONObject readState(Context ctx) {
        try {
            File f = new File(ctx.getFilesDir(), STATE_FILE);
            if (!f.exists()) return new JSONObject();
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[512];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return new JSONObject(new String(bo.toByteArray(), StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return new JSONObject();
        }
    }

    private static void writeState(Context ctx, JSONObject r) {
        if (ctx == null || r == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("last_ok_ts", r.optBoolean("ok", false) ? System.currentTimeMillis()
                    : readState(ctx).optLong("last_ok_ts", lastOkTs));
            o.put("last_reason", r.optString("reason", ""));
            o.put("last_count", r.optInt("count", 0));
            o.put("last_error", r.optString("error", ""));
            o.put("last_text", r.optString("text", ""));
            o.put("last_suppressed", r.optString("suppressed", ""));
            o.put("updated_ts", System.currentTimeMillis());
            File dir = ctx.getFilesDir();
            File tmp = new File(dir, STATE_FILE + ".tmp");
            File dst = new File(dir, STATE_FILE);
            FileOutputStream out = new FileOutputStream(tmp);
            out.write(o.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.close();
            if (!tmp.renameTo(dst)) {
                try { if (dst.exists()) dst.delete(); } catch (Throwable ignored) { }
                tmp.renameTo(dst);
            }
        } catch (Throwable ignored) { }
    }

    // ================================================================ 小工具

    private static void copy(JSONObject from, JSONObject to) {
        if (from == null || to == null) return;
        try {
            java.util.Iterator<String> it = from.keys();
            while (it.hasNext()) {
                String k = it.next();
                to.put(k, from.opt(k));
            }
        } catch (Throwable ignored) { }
    }

    private static String read(InputStream is) {
        if (is == null) return "";
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        } finally {
            try { is.close(); } catch (Throwable ignored) { }
        }
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (Throwable t) { return def; }
    }

    private static String hhmm(long ts) {
        return new SimpleDateFormat("HH:mm", Locale.US).format(new Date(ts));
    }
}
