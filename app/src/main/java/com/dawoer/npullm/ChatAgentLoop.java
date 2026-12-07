package com.dawoer.npullm;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * vc197：chat 工具循环（ServerChatStreamer 的兄弟）。
 *
 * 形态：一次 start() 内循环 —— 请求(stream:true, tools) → 累积 delta.tool_calls
 * 分片（index/id/name/arguments 字符串拼接）→ finish_reason=tool_calls 时逐个
 * McpSelfClient.call（127.0.0.1:8086 真鉴权真协议，不进程内直调）→ 追加
 * assistant(tool_calls) + tool(tool_call_id, content) → 下一轮；无 tool_calls
 * 则走 onDone。流式分片拼装已由 1124 探针实测验证（三家模型均可）。
 *
 * 护栏（VC197-PLAN §2.4）：maxRounds=6；同工具同参连续 2 次熔断；chatAbort 连
 * 循环一起停（volatile flag + conn.disconnect）；工具结果不进 chat.db，只进本轮
 * 上下文。d8 铁律：named static nested，零匿名类，零 lambda 之外的枚举。
 */
final class ChatAgentLoop {

    interface Callbacks {
        void onChunk(String text);              // 正文 delta（也用于工具调用行：⟡ 前缀）
        void onReasoning(String text);          // 思考流（照 ServerChatStreamer 分流，不进正文）
        void onTool(String line);               // 工具调用一行：⟡ ui_tap(3)（UI 灰色显示，不混正文）
        void onDone(String status, String statsJson);
    }

    private static final int MAX_ROUNDS = 16;
    private static final int MAX_TOOL_RESULT_CHARS = 1500;
    /** vc203：历史瘦身——只保留最近 TOOL_KEEP 条工具结果原文，更早的替换占位（防 16 轮爆 ctx）。 */
    private static final int TOOL_KEEP = 6;
    static final String TOOL_OMITTED = "[早期工具结果已省略，助手调用记录保留]";

    /** vc203：多轮工具历史瘦身（纯静态，可 JVM 测试）。 */
    static void compactToolHistory(org.json.JSONArray messages) {
        try {
            if (messages == null) return;
            int count = 0;
            for (int i = 0; i < messages.length(); i++) {
                org.json.JSONObject m = messages.optJSONObject(i);
                if (m != null && "tool".equals(m.optString("role", ""))) count++;
            }
            int toOmit = count - TOOL_KEEP;
            if (toOmit <= 0) return;
            for (int i = 0; i < messages.length() && toOmit > 0; i++) {
                org.json.JSONObject m = messages.optJSONObject(i);
                if (m != null && "tool".equals(m.optString("role", ""))) {
                    m.put("content", TOOL_OMITTED);
                    toOmit--;
                }
            }
        } catch (Throwable t) { }
    }
    private static final int READ_MS = 60000;

    /** d8-safe: named static Runnable。 */
    static final class Job implements Runnable {
        private final ChatAgentLoop owner;
        private final String url;
        private final String bodyJson;
        private final String bearer;
        Job(ChatAgentLoop owner, String url, String bodyJson, String bearer) {
            this.owner = owner; this.url = url; this.bodyJson = bodyJson; this.bearer = bearer;
        }
        @Override public void run() { owner.execute(url, bodyJson, bearer); }
    }

    private volatile Callbacks callbacks;
    private volatile HttpURLConnection conn;
    private volatile boolean aborted;

    synchronized void setCallbacks(Callbacks c) { callbacks = c; }

    void start(String url, String bodyJson) { start(url, bodyJson, null); }

    void start(String url, String bodyJson, String bearer) {
        aborted = false;
        new Thread(new Job(this, url, bodyJson, bearer), "chat-agent").start();
    }

    void abort() {
        aborted = true;
        HttpURLConnection c = conn;
        if (c != null) try { c.disconnect(); } catch (Throwable ignored) {}
    }

    private void emit(String js) { Callbacks c = callbacks; if (c != null) c.onChunk(js); }
    private void emitReasoning(String js) { Callbacks c = callbacks; if (c != null) c.onReasoning(js); }
    private void emitTool(String line) { Callbacks c = callbacks; if (c != null) c.onTool(line); }

    private void done(int status, String statsJson) {
        Callbacks c = callbacks;
        if (c != null) c.onDone(String.valueOf(status), statsJson);
    }

    private void execute(String urlStr, String body, String bearer) {
        long t0 = System.currentTimeMillis();
        int tok = 0;
        try {
            JSONArray messages = new JSONObject(body).optJSONArray("messages");
            if (messages == null) messages = new JSONArray();
            for (int round = 0; round < MAX_ROUNDS; round++) {
                if (aborted) { done(200, "{\"aborted\":true}"); return; }
                compactToolHistory(messages);

                // ---- 一轮流式请求，拼装 tool_calls 分片 ----
                Round r = streamOnce(urlStr, body, bearer, messages);
                tok += r.tokens;
                if (r.error != null) {
                    done(r.status, "{\"error\":\"" + jesc(r.error) + "\"}");
                    return;
                }
                // 正文增量已在 streamOnce 内 emit
                if (r.reasoning.length() > 0) emitReasoning(r.reasoning.toString());

                if (r.toolCalls.isEmpty()) {
                    // 无工具调用 = 最终回答
                    done(200, stats(tok, t0));
                    return;
                }

                // ---- assistant(tool_calls) 追加进历史 ----
                JSONObject asst = new JSONObject();
                asst.put("role", "assistant");
                if (r.content.length() > 0) asst.put("content", r.content.toString());
                JSONArray tcs = new JSONArray();
                for (int i = 0; i < r.toolCalls.size(); i++) tcs.put(r.toolCalls.get(i));
                asst.put("tool_calls", tcs);
                messages.put(asst);

                // ---- 逐个执行工具 ----
                for (int i = 0; i < r.toolCalls.size(); i++) {
                    if (aborted) { done(200, "{\"aborted\":true}"); return; }
                    JSONObject tc = r.toolCalls.get(i);
                    JSONObject fn = tc.optJSONObject("function");
                    String name = fn == null ? "" : fn.optString("name", "");
                    String argsRaw = fn == null ? "{}" : fn.optString("arguments", "{}");
                    JSONObject args;
                    try { args = new JSONObject(argsRaw.length() == 0 ? "{}" : argsRaw); }
                    catch (Throwable bad) { args = new JSONObject(); }

                    emitTool("⟡ " + name + "(" + clip(args.toString(), 80) + ")");

                    // 熔断：同工具同参连续 2 次
                    if (sameCall(name, args)) {
                        String msg = "工具调用重复熔断：同一工具同一参数连续第二次，停止执行。"
                                + "请直接用已有信息回答，或换一种做法。";
                        messages.put(toolMsg(tc.optString("id", ""), msg));
                        emitTool("⟡ " + name + " — " + msg);
                        continue;
                    }

                    String res = com.dawoer.npullm.AppCtx.get() == null
                            ? "{\"ok\":false,\"error\":\"应用上下文未初始化，工具不可用\"}"
                            : com.dawoer.npullm.mcp.McpSelfClient.call(
                                    com.dawoer.npullm.AppCtx.get(), name, args.toString());
                    String content = slimResult(res, name);
                    messages.put(toolMsg(tc.optString("id", ""), content));
                }
                // 下一轮：模型带着工具结果继续
            }
            // 轮次超限
            String msg = "工具循环已达上限 " + MAX_ROUNDS + " 轮，停止。请基于已有信息回答。";
            emit(msg);
            done(200, stats(tok, t0));
        } catch (Throwable e) {
            android.util.Log.w("chatAgent", "loop fail url=" + urlStr, e);
            done(-1, "{\"error\":\"" + jesc(e.getClass().getSimpleName()
                    + (e.getMessage() != null ? ": " + e.getMessage() : "")) + "\"}");
        }
    }

    /** 一轮流式请求的结果。 */
    private static final class Round {
        final StringBuilder content = new StringBuilder();
        final StringBuilder reasoning = new StringBuilder();
        final List<JSONObject> toolCalls = new ArrayList<>();
        int tokens = 0;
        int status = 0;
        String error = null;
    }

    private Round streamOnce(String urlStr, String bodyTemplate, String bearer, JSONArray messages) {
        Round r = new Round();
        // 每轮重发全历史 + 同 tools（缓存红利：cache_n 命中，prefill 只 16-20 token）
        String body;
        try {
            JSONObject j = new JSONObject(bodyTemplate);
            j.put("messages", messages);
            body = j.toString();
            // vc202 取证：每轮的工具数量与消息条数（不含正文，隐私最小化）
            try {
                JSONArray tj = j.optJSONArray("tools");
                android.util.Log.i("chatAgent", "round body=" + body.length()
                        + " tools=" + (tj == null ? 0 : tj.length())
                        + " msgs=" + messages.length());
            } catch (Throwable ignoredLog) { }
        } catch (Throwable t) {
            r.error = "body 重建失败: " + t.getMessage();
            r.status = 400;
            return r;
        }
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(urlStr).openConnection();
            synchronized (this) { conn = c; }
            c.setRequestMethod("POST");
            c.setConnectTimeout(5000);
            c.setReadTimeout(READ_MS);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept", "text/event-stream");
            if (bearer != null && !bearer.isEmpty())
                c.setRequestProperty("Authorization", "Bearer " + bearer);
            OutputStream os = c.getOutputStream();
            os.write(body.getBytes(StandardCharsets.UTF_8));
            os.close();
            r.status = c.getResponseCode();
            if (r.status != 200) {
                String es = readAll(c.getErrorStream());
                r.error = "HTTP " + r.status + (es.isEmpty() ? "" : " · " + clip(es.replaceAll("\\s+", " "), 1200));
                // vc200: 服务端错误原文必须能被取证（vc199 的 500 只有一句话，没原文定位不了）
                android.util.Log.w("chatAgent", "HTTP " + r.status + " body=" + clip(es, 2000));
                return r;
            }
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
            String line;
            StringBuilder dataBuf = new StringBuilder();
            String finishReason = null;
            String errMsg = null;
            while ((line = br.readLine()) != null) {
                if (aborted) break;
                if (!line.startsWith("data:")) continue;
                dataBuf.setLength(0);
                dataBuf.append(line.substring(5).trim());
                String payload = dataBuf.toString();
                if (payload.equals("[DONE]")) break;
                try {
                    JSONObject j = new JSONObject(payload);
                    JSONObject errObj = j.optJSONObject("error");
                    if (errObj != null) {
                        String em = errObj.optString("message", "");
                        if (errMsg == null && !em.isEmpty()) errMsg = em;
                        continue;
                    }
                    JSONArray choices = j.optJSONArray("choices");
                    if (choices != null && choices.length() > 0) {
                        JSONObject ch = choices.getJSONObject(0);
                        JSONObject delta = ch.optJSONObject("delta");
                        if (delta != null) {
                            Object oRc = delta.opt("reasoning_content");
                            if (oRc instanceof String) r.reasoning.append((String) oRc);
                            Object oCt = delta.opt("content");
                            if (oCt instanceof String) {
                                String piece = (String) oCt;
                                if (!piece.isEmpty()) {
                                    r.content.append(piece);
                                    emit(piece);
                                }
                            }
                            // tool_calls 分片拼装（index 对齐）
                            JSONArray tcs = delta.optJSONArray("tool_calls");
                            if (tcs != null) {
                                for (int i = 0; i < tcs.length(); i++) {
                                    JSONObject frag = tcs.getJSONObject(i);
                                    int idx = frag.optInt("index", 0);
                                    while (r.toolCalls.size() <= idx) r.toolCalls.add(new JSONObject());
                                    JSONObject acc = r.toolCalls.get(idx);
                                    if (frag.has("id")) acc.put("id", frag.optString("id", ""));
                                    if (!acc.has("type")) acc.put("type", "function");
                                    JSONObject fAcc = acc.optJSONObject("function");
                                    if (fAcc == null) { fAcc = new JSONObject(); acc.put("function", fAcc); }
                                    JSONObject fFrag = frag.optJSONObject("function");
                                    if (fFrag != null) {
                                        if (fFrag.has("name")) {
                                            String old = fAcc.optString("name", "");
                                            fAcc.put("name", old + fFrag.optString("name", ""));
                                        }
                                        if (fFrag.has("arguments")) {
                                            String old = fAcc.optString("arguments", "");
                                            fAcc.put("arguments", old + fFrag.optString("arguments", ""));
                                        }
                                    }
                                }
                            }
                        }
                        String fr = ch.optString("finish_reason", "");
                        if (fr != null && fr.length() > 0) finishReason = fr;
                    }
                    // usage
                    JSONObject u = j.optJSONObject("usage");
                    if (u != null) r.tokens = u.optInt("completion_tokens", r.tokens);
                } catch (Throwable ignoredPiece) { }
            }
            try { br.close(); } catch (Throwable ignored) { }
            if (errMsg != null && r.content.length() == 0 && r.toolCalls.isEmpty()) {
                r.error = errMsg;
                r.status = 400;
            }
            if (finishReason != null && "tool_calls".equals(finishReason) && r.toolCalls.isEmpty()) {
                r.error = "模型声称要调工具但没有给出可解析的 tool_calls";
            }
        } catch (Throwable e) {
            if (aborted) r.error = null; else r.error = e.getClass().getSimpleName()
                    + (e.getMessage() != null ? ": " + e.getMessage() : "");
            if (aborted && r.error == null) r.status = 200;
        } finally {
            try { if (c != null) c.disconnect(); } catch (Throwable ignored) { }
            synchronized (this) { conn = null; }
        }
        return r;
    }

    private JSONObject toolMsg(String id, String content) {
        JSONObject m = new JSONObject();
        try {
            m.put("role", "tool");
            m.put("tool_call_id", id == null ? "" : id);
            m.put("content", content);
        } catch (Throwable ignored) { }
        return m;
    }

    private String lastCallSig = null;
    private int sameCallStreak = 0;

    private boolean sameCall(String name, JSONObject args) {
        String sig = name + "?" + args.toString();
        if (sig.equals(lastCallSig)) {
            sameCallStreak++;
        } else {
            lastCallSig = sig;
            sameCallStreak = 0;
        }
        return sameCallStreak >= 1; // 连续第 2 次（streak=1 表示上一轮同参已执行过 1 次）
    }

    /**
     * 工具结果瘦身（VC197-PLAN §2.5）：>1.5K 字符截断并提示改用 ui_tap 序号；
     * McpSelfClient 的 {"ok":false,"error":...} 转成模型能读的人话。
     */
    static String slimResult(String raw, String tool) {
        String s = raw == null ? "" : raw.trim();
        String hint = "";
        try {
            JSONObject o = new JSONObject(s);
            if (o.optBoolean("ok", true) && o.has("isError")) {
                if (o.optBoolean("isError", false)) {
                    JSONArray ct = o.optJSONArray("content");
                    String msg = ct != null && ct.length() > 0
                            ? ct.getJSONObject(0).optString("text", "") : "工具执行失败";
                    s = "工具执行失败: " + msg;
                } else {
                    JSONArray ct = o.optJSONArray("content");
                    StringBuilder sb = new StringBuilder();
                    if (ct != null) {
                        for (int i = 0; i < ct.length(); i++) {
                            JSONObject item = ct.getJSONObject(i);
                            if (item.has("text")) sb.append(item.optString("text", ""));
                            else if (item.has("type") && "image".equals(item.optString("type")))
                                sb.append("[图片结果已略]");
                        }
                    }
                    s = sb.length() > 0 ? sb.toString() : "{\"ok\":true}";
                }
            } else if (!o.optBoolean("ok", true)) {
                s = "工具不可用: " + o.optString("error", "未知原因") + "（MCP 服务可能未运行或工具未开通）";
            }
        } catch (Throwable notJson) {
            // 原样透传
        }
        if (s.length() > MAX_TOOL_RESULT_CHARS) {
            hint = tool != null && tool.startsWith("ui_")
                    ? " …[结果过长已截断，请改用 ui_tap 序号或缩小查询范围]"
                    : " …[结果过长已截断]";
            s = s.substring(0, MAX_TOOL_RESULT_CHARS);
        }
        return s + hint;
    }

    private static String stats(int tok, long t0) {
        return "{\"completion_tokens\":" + tok
                + ",\"total_ms\":" + (System.currentTimeMillis() - t0) + "}";
    }

    private static String jesc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String readAll(java.io.InputStream is) {
        if (is == null) return "";
        try {
            java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            is.close();
            return bo.toString("UTF-8");
        } catch (Throwable t) { return ""; }
    }
}
