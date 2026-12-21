package com.dawoer.npullm;

import android.util.Log;

import com.google.ai.edge.litertlm.Backend;
import com.google.ai.edge.litertlm.Conversation;
import com.google.ai.edge.litertlm.ConversationConfig;
import com.google.ai.edge.litertlm.Content;
import com.google.ai.edge.litertlm.Contents;
import com.google.ai.edge.litertlm.Engine;
import com.google.ai.edge.litertlm.EngineConfig;
import com.google.ai.edge.litertlm.Message;
import com.google.ai.edge.litertlm.MessageCallback;
import com.google.ai.edge.litertlm.ThinkingConfig;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * vc262-B: LiteRT-LM 引擎持有层（in-process JNI，:8080 壳的数据面）。
 *
 * 职责：加载/卸载 .litertlm 模型、按请求建无状态 Conversation
 *（ConversationConfig(systemOrNull, history) 两参构造，历史经 initialMessages 注入，
 * 最后一条 user 消息走 sendMessageAsync）、把增量文本回调给上层。
 *
 * 硬约束：
 *  - thinking 跟随请求（vc266：ThinkingConfig(enableThinking) 由 chat 页「深度思考」开关驱动；
 *  - d8 零匿名类 → 回调用 named static nested（RtCallback/StateCb）+ WeakReference；
 *  - 三档互斥由 LlamaServerManager 把关，本类只管自己的 Engine 生命周期。
 *
 * 回调增量语义（litertlm MessageCallback 的 onMessage 可能是累计式或增量式，
 * 实测前两种都兼容）：nextDelta() 纯函数判定，见 JVM testVc262。
 */
final class LiteRtEngine {

    static final int ST_IDLE = 0;
    static final int ST_STARTING = 1;
    static final int ST_READY = 2;
    static final int ST_ERROR = 3;

    /** 状态/日志回调（named nested，d8 规则）。 */
    interface StateCb {
        void onState(int st, String msg);
        void onLog(String line);
        void onDelta(String text);
        void onDone();
        void onChatError(String err);
    }

    private volatile Engine engine;
    private volatile int state = ST_IDLE;
    private volatile String modelName = "";
    private volatile String errMsg = "";
    private volatile ChatJob job;
    private volatile Conversation lastConv;

    synchronized int state() { return state; }
    synchronized String modelName() { return modelName; }
    synchronized String error() { return errMsg; }
    synchronized boolean busy() { return job != null; }

    /** 取消进行中的生成（打断）。 */
    synchronized void cancel() {
        ChatJob j = job;
        if (j != null) {
            try { j.conversation.cancelProcess(); } catch (Throwable ignored) {}
        }
    }

    /**
     * 加载模型。backendKind = "cpu"/"gpu"/"npu"（vc269: GPU/NPU 接通；缺省 gpu，
     * 由 filesDir/litert_backend.txt 决定，normalizeBackendKind 兜底）。
     * nativeLibDir = applicationInfo.nativeLibraryDir（NPU 后端用它找 QNN 库）。
     * vc264: ctxSize = EngineConfig.maxNumTokens（<=0 传 null = 引擎默认）。
     * initialize() 是阻塞调用，须由调用方在工作线程触发。
     */
    synchronized void load(String modelPath, String backendKind, int threads,
                           int ctxSize, String cacheDir, String nativeLibDir, final StateCb cb) {
        if (state == ST_STARTING || state == ST_READY) {
            cb.onState(ST_ERROR, "LiteRT 引擎已加载，先停止再换模型");
            return;
        }
        state = ST_STARTING;
        errMsg = "";
        cb.onState(ST_STARTING, "正在加载 LiteRT 模型…");
        try {
            long t0 = System.nanoTime();
            Backend backend = backendOf(backendKind, threads, nativeLibDir);
            EngineConfig cfg = new EngineConfig(modelPath, backend, null, null,
                    ctxSize > 0 ? Integer.valueOf(ctxSize) : null, null, cacheDir);
            Engine e = new Engine(cfg);
            e.initialize();
            engine = e;
            modelName = new java.io.File(modelPath).getName();
            state = ST_READY;
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            cb.onLog("[litert] 模型就绪: " + modelName + " (initialize " + ms + "ms, " + backendKind + ")");
            cb.onState(ST_READY, "运行中");
        } catch (Throwable t) {
            state = ST_ERROR;
            errMsg = String.valueOf(t);
            engine = null;
            cb.onLog("[litert] 加载失败: " + t);
            cb.onState(ST_ERROR, "LiteRT 模型加载失败：" + t.getMessage());
        }
    }

    /** vc269: 合法后端名归一（非法/空 = 缺省 gpu）。纯函数，JVM 可测。
     * vc270: NPU 档隐藏不做（模型编译侧另案）——"npu" 一律归一 gpu。 */
    public static String normalizeBackendKind(String kind) {
        if ("cpu".equals(kind) || "gpu".equals(kind)) return kind;
        return "gpu";
    }

    /** vc269: 后端持久化文件（filesDir/litert_backend.txt，一行一个词）。 */
    public static java.io.File backendFile(java.io.File filesDir) {
        return new java.io.File(filesDir, "litert_backend.txt");
    }

    /** vc269: 读后端（文件缺失/不可读/非法 = gpu）。纯函数，JVM 可测。 */
    public static String readBackendKind(java.io.File filesDir) {
        try {
            byte[] b = java.nio.file.Files.readAllBytes(backendFile(filesDir).toPath());
            return normalizeBackendKind(new String(b, "UTF-8").trim());
        } catch (Throwable t) {
            return "gpu";
        }
    }

    /**
     * vc263-C 扩展点（vc269 接通）：GPU = Backend.GPU() 无参；
     * NPU = Backend.NPU(nativeLibraryDir)——无参重载传 ""，运行时找不到 QNN 库必挂，
     * 必须传 applicationInfo.nativeLibraryDir；CPU = Backend.CPU(threads, null)。
     */
    static Backend backendOf(String kind, int threads, String nativeLibDir) {
        if ("gpu".equals(kind)) return new Backend.GPU();
        if ("npu".equals(kind)) return new Backend.NPU(nativeLibDir == null ? "" : nativeLibDir);
        return new Backend.CPU(threads > 0 ? Integer.valueOf(threads) : null, null);
    }

    /** vc263: 上一轮 Conversation 在下一轮/卸载时关（native session 不随 GC 释放）。 */
    private void closeLastConv() {
        Conversation c = lastConv;
        lastConv = null;
        if (c != null) {
            try { c.close(); } catch (Throwable ignored) {}
        }
    }

    synchronized void unload() {
        cancel();
        closeLastConv();
        Engine e = engine;
        engine = null;
        state = ST_IDLE;
        modelName = "";
        errMsg = "";
        if (e != null) {
            try { e.close(); } catch (Throwable ignored) {}
        }
    }

    /**
     * 发起一轮对话（异步回调式）。history 为除最后一条 user 外的历史；
     * lastUser 为最后一条 user 正文。同一时刻只允许一个 job（重入闸）。
     */
    synchronized void chat(List<Message> history, String systemOrNull, String lastUser,
                           boolean thinkingOn, final StateCb cb) {
        if (state != ST_READY) { cb.onChatError("LiteRT 引擎未就绪"); return; }
        if (job != null) { cb.onChatError("上一个生成还没结束"); return; }
        Engine e = engine;
        if (e == null) { cb.onChatError("LiteRT 引擎未就绪"); return; }
        try {
            // vc263: Kotlin 非空参数（tools/extraContext）传 null 会被 Intrinsics 抛 NPE；
            // 一律用 emptyList/emptyMap（= Kotlin 默认值），Java 调用侧无编译期保护。
            closeLastConv();
            ConversationConfig cfg = new ConversationConfig(
                    systemOrNull == null ? null
                            : Contents.Companion.of(new Content.Text(systemOrNull)),
                    history, Collections.<com.google.ai.edge.litertlm.ToolProvider>emptyList(),
                    null, false, null, Collections.<String, Object>emptyMap(), null, false, null,
                    new ThinkingConfig(thinkingOn));
            Conversation conv = e.createConversation(cfg);
            ChatJob j = new ChatJob(conv, cb);
            job = j;
            conv.sendMessageAsync(lastUser, new RtCallback(this, j),
                    Collections.<String, Object>emptyMap(), null,
                    null, null, null, new ThinkingConfig(thinkingOn), null);
        } catch (Throwable t) {
            job = null;
            cb.onLog("[litert] 会话创建失败: " + t);
            cb.onChatError("LiteRT 会话创建失败：" + t.getMessage());
        }
    }

    /** 一次生成会话的句柄（conversation + 可见回调）。 */
    private static final class ChatJob {
        final Conversation conversation;
        final StateCb cb;
        final StringBuilder seen = new StringBuilder();
        ChatJob(Conversation c, StateCb cb) { this.conversation = c; this.cb = cb; }
    }

    /**
     * named static nested 回调（d8 零匿名类纪律）。持 WeakReference 防泄漏。
     */
    private static final class RtCallback implements MessageCallback {
        private final WeakReference<LiteRtEngine> owner;
        private final WeakReference<ChatJob> jobRef;
        RtCallback(LiteRtEngine o, ChatJob j) { owner = new WeakReference<>(o); jobRef = new WeakReference<>(j); }

        @Override public void onMessage(Message m) {
            ChatJob j = jobRef.get();
            LiteRtEngine o = owner.get();
            if (j == null || o == null) return;
            // vc268 根因修复（vc267 logcat 实锤）：MessageCallback 的 Message 是
            // 增量 chunk（contents=单个片段 / channels.thought=单个片段），不是累积全文。
            // 旧 nextDelta 前缀 diff 把不延续前缀的 chunk 全部丢弃 → LiteRT 回复特别短、
            // thinking 开时正文全丢。改为直接累积 contents chunk。
            String delta = extractText(m);
            if (!delta.isEmpty()) {
                j.seen.append(delta);
                j.cb.onDelta(delta);
            }
        }

        @Override public void onDone() {
            ChatJob j = jobRef.get();
            LiteRtEngine o = owner.get();
            if (o == null) return;
            if (j != null) o.lastConv = j.conversation; // 先挂 lastConv 再清 job（可见性顺序）
            o.job = null;
            if (j != null) j.cb.onDone();
        }

        @Override public void onError(Throwable t) {
            ChatJob j = jobRef.get();
            LiteRtEngine o = owner.get();
            if (o == null) return;
            if (j != null) o.lastConv = j.conversation;
            o.job = null;
            if (j != null) j.cb.onChatError(String.valueOf(t));
        }
    }

    /** 从 Message 提取正文文本（Content.Text 拼接；其他形态忽略）。 */
    static String extractText(Message m) {
        if (m == null || m.getContents() == null) return "";
        StringBuilder sb = new StringBuilder();
        List<Content> cs = m.getContents().getContents();
        if (cs == null) return "";
        for (int i = 0; i < cs.size(); i++) {
            Content c = cs.get(i);
            if (c instanceof Content.Text) {
                String t = ((Content.Text) c).getText();
                if (t != null) sb.append(t);
            }
        }
        return sb.toString();
    }

    /**
     * 增量判定（纯函数，JVM testVc262 钉）：
     *  - cur 以 seen 开头 → 累计式，返回新增尾部；
     *  - 否则视为增量式，cur 原样返回；
     *  - cur 短于 seen（重置/异常）→ 返回空并让调用方重建 seen。
     */
    static String nextDelta(StringBuilder seen, String cur) {
        if (cur == null || cur.isEmpty()) return "";
        String s = seen.toString();
        if (cur.equals(s)) return "";
        if (cur.length() < s.length()) return "";
        if (cur.startsWith(s)) return cur.substring(s.length());
        return cur;
    }

    /** OpenAI messages 数组 → litertlm 历史（纯函数式归一，供壳层调用）。 */
    static List<Message> toHistory(List<String[]> roles) {
        List<Message> out = new ArrayList<>();
        if (roles == null) return out;
        for (int i = 0; i < roles.size(); i++) {
            String[] r = roles.get(i);
            if (r == null || r.length < 2 || r[1] == null || r[1].isEmpty()) continue;
            if ("assistant".equals(r[0])) {
                // vc263: toolCalls/channels 同为 Kotlin 非空参数，不能传 null。
                out.add(Message.Companion.model(
                        Contents.Companion.of(new Content.Text(r[1])),
                        Collections.emptyList(), Collections.<String, String>emptyMap()));
            }
            else if ("system".equals(r[0])) out.add(Message.Companion.system(r[1]));
            else out.add(Message.Companion.user(r[1]));
        }
        return out;
    }
}
