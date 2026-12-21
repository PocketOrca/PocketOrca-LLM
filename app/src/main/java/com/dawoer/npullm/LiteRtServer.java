package com.dawoer.npullm;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import fi.iki.elonen.NanoHTTPD;

/**
 * vc262-B: LiteRT 引擎的 :8080 OpenAI 兼容壳（消费端零感知）。
 *
 * 面：
 *   GET  /health                → {"status":"ok","engine":"litert","model":…}（免 key）
 *   GET  /v1/models             → 当前 .litertlm 模型名
 *   POST /v1/chat/completions   → stream:true 走 SSE（data: chunk + [DONE]）；
 *                                 stream:false 同步整段。仅文本透传，不接 tools。
 *
 * key 门照抄 RagServer 形态：Bearer / X-Api-Key / ?key=，空 = 不启用；
 * /health 免门（不含正文）。
 *
 * 纯函数（parseChatBody/nextDelta/sseChunk/errorChunk）供 JVM testVc262 断言，
 * 均不触 android/litert 依赖。
 */
public class LiteRtServer extends NanoHTTPD {

    /** 生成最长等待：CPU 小模型 decode 慢，参照 ExtractClient 教训给 600s 级。 */
    static final long CHAT_TIMEOUT_S = 600;
    static final String ENGINE_TAG = "litert";

    private final LiteRtEngine engine;
    private volatile String apiKey = "";
    private volatile String modelName = "";

    public LiteRtServer(LiteRtEngine engine, int port) {
        super(port);
        this.engine = engine;
    }

    public void setApiKey(String k) { this.apiKey = k == null ? "" : k; }
    public void setModelName(String m) { this.modelName = m == null ? "" : m; }

    @Override public Response serve(IHTTPSession session) {
        String uri = session.getUri();
        if ("/health".equals(uri)) {
            int st = engine.state();
            JSONObject h = new JSONObject();
            try {
                h.put("status", st == LiteRtEngine.ST_READY ? "ok" : "idle");
                h.put("engine", ENGINE_TAG);
                h.put("model", modelName);
                h.put("state", st);
            } catch (Exception ignored) {}
            return plain(Response.Status.OK, h.toString());
        }
        if (!keyOk(session)) {
            Response r = plain(Response.Status.UNAUTHORIZED, "{\"error\":\"invalid key\"}");
            r.addHeader("WWW-Authenticate", "Bearer realm=\"po-litert\"");
            return r;
        }
        if ("/v1/models".equals(uri) && Method.GET.equals(session.getMethod())) {
            JSONObject j = new JSONObject();
            try {
                j.put("object", "list");
                JSONArray d = new JSONArray();
                JSONObject m = new JSONObject();
                m.put("id", modelName);
                m.put("object", "model");
                m.put("owned_by", "local");
                d.put(m);
                j.put("data", d);
            } catch (Exception ignored) {}
            return plain(Response.Status.OK, j.toString());
        }
        if ("/v1/chat/completions".equals(uri) && Method.POST.equals(session.getMethod())) {
            return handleChat(session);
        }
        return plain(Response.Status.NOT_FOUND, "{\"error\":\"not found\"}");
    }

    private boolean keyOk(IHTTPSession session) {
        if (apiKey.isEmpty()) return true;
        String h = session.getHeaders().get("authorization");
        if (h != null && h.replaceFirst("(?i)^Bearer\\s+", "").trim().equals(apiKey)) return true;
        h = session.getHeaders().get("x-api-key");
        if (h != null && h.trim().equals(apiKey)) return true;
        String q = session.getQueryParameterString();
        if (q != null) {
            for (String kv : q.split("&")) {
                if (kv.startsWith("key=") && kv.substring(4).equals(apiKey)) return true;
            }
        }
        return false;
    }

    private Response handleChat(IHTTPSession session) {
        String body = rawBody(session);
        if (body == null) {
            return plain(Response.Status.BAD_REQUEST, "{\"error\":\"无法读取请求体\"}");
        }
        JSONObject req = parseChatBody(body);
        if (req.has("error")) {
            return plain(Response.Status.BAD_REQUEST, errJson(req.optString("error")));
        }
        /** vc266: OpenAI 惯例默认 stream=false —— CLI/API 测试页 body 不带 stream，
         *  默认 true 会把整段 SSE 回给 JSON.parse 客户端（"Unexpected token 'd'"）。
         *  Chat 主链路显式发 stream:true，不受影响。 */
        final boolean stream = req.optBoolean("stream", false);
        final boolean thinking = req.optBoolean("thinking", false);
        final String lastUser = req.optString("last");
        final String system = req.optString("system", null);
        final List<String[]> turns = turnsOf(req);
        final List<com.google.ai.edge.litertlm.Message> history = LiteRtEngine.toHistory(turns);
        if (lastUser.isEmpty()) {
            return plain(Response.Status.BAD_REQUEST, "{\"error\":\"messages 末条必须是 user\"}");
        }
        modelName = engine.modelName();
        final String model = modelName;

        if (!stream) {
            final Object[] out = new Object[3]; // [sb, done, err]
            final StringBuilder sb = new StringBuilder();
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            LiteRtEngine.StateCb cb = new SyncCb(sb, latch, out);
            engine.chat(history, system, lastUser, thinking, cb);
            try {
                if (!latch.await(CHAT_TIMEOUT_S, TimeUnit.SECONDS)) {
                    engine.cancel();
                    return plain(Response.Status.REQUEST_TIMEOUT, "{\"error\":\"LiteRT 生成超时\"}");
                }
            } catch (InterruptedException e) {
                return plain(Response.Status.REQUEST_TIMEOUT, "{\"error\":\"已中断\"}");
            }
            if (out[2] != null) {
                return plain(Response.Status.INTERNAL_ERROR, errJson(String.valueOf(out[2])));
            }
            JSONObject resp = fullResponse(model, sb.toString());
            return plain(Response.Status.OK, resp.toString());
        }

        // SSE：管道队列 → NanoHTTPD chunked
        final LinkedBlockingQueue<String> q = new LinkedBlockingQueue<>();
        LiteRtEngine.StateCb cb = new QueueCb(q, model);
        engine.chat(history, system, lastUser, thinking, cb);
        InputStream in = new QueueInputStream(q);
        Response r = newChunkedResponse(Response.Status.OK, "text/event-stream", in);
        r.addHeader("Cache-Control", "no-cache");
        return r;
    }

    /** named static nested 回调（d8 零匿名类）。 */
    private static final class SyncCb implements LiteRtEngine.StateCb {
        private final StringBuilder sb;
        private final java.util.concurrent.CountDownLatch latch;
        private final Object[] out;
        SyncCb(StringBuilder sb, java.util.concurrent.CountDownLatch l, Object[] out) {
            this.sb = sb; this.latch = l; this.out = out;
        }
        @Override public void onState(int st, String msg) {}
        @Override public void onLog(String line) {}
        @Override public void onDelta(String text) { sb.append(text); }
        @Override public void onDone() { out[1] = Boolean.TRUE; latch.countDown(); }
        @Override public void onChatError(String err) { out[2] = err; latch.countDown(); }
    }

    /** SSE 队列回调：onDelta → data 帧，onDone → [DONE]，onError → error 帧 + [DONE]。 */
    private static final class QueueCb implements LiteRtEngine.StateCb {
        private final LinkedBlockingQueue<String> q;
        private final String model;
        QueueCb(LinkedBlockingQueue<String> q, String model) { this.q = q; this.model = model; }
        @Override public void onState(int st, String msg) {}
        @Override public void onLog(String line) { android.util.Log.i("litert", line); }
        @Override public void onDelta(String text) { q.offer(sseChunk(model, text)); }
        @Override public void onDone() { q.offer("data: [DONE]\n\n"); q.offer("\u0000"); }
        @Override public void onChatError(String err) {
            q.offer(errorChunk(err));
            q.offer("data: [DONE]\n\n");
            q.offer("\u0000");
        }
    }

    /** SSE 队列 → InputStream（哨兵 \u0000 结束）。named nested。 */
    static final class QueueInputStream extends InputStream {
        private final LinkedBlockingQueue<String> q;
        private ByteArrayInputStream cur;
        QueueInputStream(LinkedBlockingQueue<String> q) { this.q = q; }

        /** vc263: 覆写批量读 —— 默认 InputStream.read(byte[]) 会循环 read() 直到 EOF，
         *  NanoHTTPD sendBody 一次 read(16384) 就把整段 SSE 攒到 [DONE] 才发（流式名存实亡）。
         *  这里队列空则阻到下一帧，有多少给多少。 */
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            try {
                while (cur == null || cur.available() == 0) {
                    String s = q.poll(CHAT_TIMEOUT_S, TimeUnit.SECONDS);
                    if (s == null) return -1;
                    if ("\u0000".equals(s)) return -1;
                    cur = new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
                }
                return cur.read(b, off, len);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return -1;
            }
        }

        @Override public int read() throws IOException {
            try {
                while (cur == null || cur.available() == 0) {
                    String s = q.poll(CHAT_TIMEOUT_S, TimeUnit.SECONDS);
                    if (s == null) return -1;
                    if ("\u0000".equals(s)) return -1;
                    cur = new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
                }
                return cur.read();
            } catch (InterruptedException e) {
                return -1;
            }
        }
    }

    /** RagServer 同款 body 读取：parseBody(files) → postData（实测稳）。 */
    private static String rawBody(IHTTPSession session) {
        try {
            java.util.Map<String, String> files = new java.util.HashMap<>();
            session.parseBody(files);
            String raw = files.get("postData");
            return raw == null || raw.trim().isEmpty() ? null : raw;
        } catch (Exception e) {
            return null;
        }
    }

    private Response plain(Response.Status st, String body) {
        return newFixedLengthResponse(st, "application/json", body == null ? "" : body);
    }

    // ---------- 纯函数区（JVM testVc262 钉） ----------

    /**
     * OpenAI chat body → 归一结构：{"system":str|null,"turns":[[role,text]…],
     * "last":最后一条 user 正文}。末条不是 user 或 content 非文本 → {"error":…}。
     * tools/多模态一律忽略（本壳 v1 只透传文本）。
     */
    static JSONObject parseChatBody(String body) {
        JSONObject out = new JSONObject();
        try {
            JSONObject req = new JSONObject(body);
            JSONArray msgs = req.optJSONArray("messages");
            if (msgs == null || msgs.length() == 0) {
                out.put("error", "messages 为空");
                return out;
            }
            String system = null;
            List<String[]> turns = new ArrayList<>();
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                String role = m.optString("role", "user");
                Object c = m.opt("content");
                String text = "";
                if (c instanceof String) text = (String) c;
                else if (c instanceof JSONArray) {
                    JSONArray parts = (JSONArray) c;
                    StringBuilder sb = new StringBuilder();
                    for (int k = 0; k < parts.length(); k++) {
                        JSONObject p = parts.optJSONObject(k);
                        if (p != null && "text".equals(p.optString("type"))) {
                            sb.append(p.optString("text"));
                        }
                    }
                    text = sb.toString();
                }
                if ("system".equals(role)) {
                    system = system == null ? text : system + "\n" + text;
                    continue;
                }
                turns.add(new String[]{role, text});
            }
            while (!turns.isEmpty() && turns.get(turns.size() - 1)[1].isEmpty()) {
                turns.remove(turns.size() - 1);
            }
            if (turns.isEmpty() || !"user".equals(turns.get(turns.size() - 1)[0])) {
                out.put("error", "messages 末条必须是 user");
                return out;
            }
            String last = turns.remove(turns.size() - 1)[1];
            JSONArray tarr = new JSONArray();
            for (String[] t : turns) {
                JSONArray pair = new JSONArray();
                pair.put(t[0]);
                pair.put(t[1]);
                tarr.put(pair);
            }
            if (system != null) out.put("system", system);
            out.put("turns", tarr);
            out.put("last", last);
            if (req.has("stream")) out.put("stream", req.optBoolean("stream"));
            // vc266: thinking 跟随 chat 页「深度思考」开关（chat_template_kwargs.enable_thinking）。
            // 默认 false = vc262 起的旧行为；LiteRT 硬关 thinking 会让 Qwen3.5 回复特别短
            //（Gallery 默认 enableThinking=true，答案长）。
            boolean thinking = false;
            JSONObject ctk = req.optJSONObject("chat_template_kwargs");
            if (ctk != null) thinking = ctk.optBoolean("enable_thinking", false);
            out.put("thinking", thinking);
        } catch (Exception e) {
            try { out.put("error", "请求体不是合法 JSON：" + e.getMessage()); } catch (Exception ignored) {}
        }
        return out;
    }

    /** Android org.json 的 JSONException 是受检异常 → 统一在这里兜。 */
    static String errJson(String msg) {
        try { return new JSONObject().put("error", msg).toString(); }
        catch (Exception e) { return "{\"error\":\"\"}"; }
    }

    static List<String[]> turnsOf(JSONObject normalized) {
        List<String[]> out = new ArrayList<>();
        JSONArray tarr = normalized.optJSONArray("turns");
        if (tarr == null) return out;
        for (int i = 0; i < tarr.length(); i++) {
            JSONArray pair = tarr.optJSONArray(i);
            if (pair != null && pair.length() == 2) {
                out.add(new String[]{pair.optString(0), pair.optString(1)});
            }
        }
        return out;
    }

    /** SSE data 帧（choices[0].delta.content 形态）。 */
    static String sseChunk(String model, String delta) {
        JSONObject j = new JSONObject();
        try {
            j.put("id", "chatcmpl-litert");
            j.put("object", "chat.completion.chunk");
            j.put("model", model == null ? "" : model);
            JSONArray c = new JSONArray();
            JSONObject ch = new JSONObject();
            ch.put("index", 0);
            JSONObject d = new JSONObject();
            d.put("content", delta == null ? "" : delta);
            ch.put("delta", d);
            ch.put("finish_reason", JSONObject.NULL);
            c.put(ch);
            j.put("choices", c);
        } catch (Exception ignored) {}
        return "data: " + j + "\n\n";
    }

    /** vc263: OpenAI/llama.cpp 错误体形态 {"error":{"message":…}} —— 壳端 ServerChatStreamer
     *  只读嵌套 error.message，旧的字符串形态会被忽略并显示成"（空回复）"。 */
    static String errorChunk(String err) {
        JSONObject j = new JSONObject();
        try {
            JSONObject e = new JSONObject();
            e.put("message", err == null ? "" : err);
            e.put("type", "server_error");
            j.put("error", e);
        } catch (Exception ignored) {}
        return "data: " + j + "\n\n";
    }

    /** stream:false 整段响应（choices[0].message.content）。 */
    static JSONObject fullResponse(String model, String content) {
        JSONObject j = new JSONObject();
        try {
            j.put("id", "chatcmpl-litert");
            j.put("object", "chat.completion");
            j.put("model", model == null ? "" : model);
            JSONArray c = new JSONArray();
            JSONObject ch = new JSONObject();
            ch.put("index", 0);
            JSONObject m = new JSONObject();
            m.put("role", "assistant");
            m.put("content", content == null ? "" : content);
            ch.put("message", m);
            ch.put("finish_reason", "stop");
            c.put(ch);
            j.put("choices", c);
        } catch (Exception ignored) {}
        return j;
    }
}
