package com.dawoer.npullm.mcp;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * vc192：UI → 本机 MCP 服务的自调用客户端（MCP 二级页的「工具测试」面板用）。
 *
 * 为什么走 HTTP 而不是进程内直调 registry：
 *   面板的价值是「UI 上点通 == 外部 agent 也能用」。进程内直调会让面板永远绿，
 *   却把鉴权、协议、序列化这几层真实链路全部跳过 —— 那是自欺。
 *   本类用的就是外部客户端那条路：127.0.0.1:8086/mcp + Bearer + JSON-RPC。
 *
 * 协议代：一律 HANDSHAKE（2025-06-18）。服务端 tools/list、tools/call 无状态、不要求
 *   initialize 或 session（vc186 起如此），所以面板一次 POST 就能拿到结果。
 *   MODERN 也行，但要多带 _meta 信封与 Mcp-Method/Mcp-Name 头，收益为零。
 */
public final class McpSelfClient {

    private static final int CONNECT_MS = 4000;
    /** ui_dump 本身 2-3s，截图 3-6s，留足余量。 */
    private static final int READ_MS = 20000;
    private static final String PROTO = "2025-06-18";

    private McpSelfClient() {}

    /** tools/list：返回 {"ok":true,"count":N,"tools":[...]} ；失败 {"ok":false,...}。 */
    public static String tools(Context ctx) {
        return rpc(ctx, "tools/list", null, 1);
    }

    /** tools/call：返回 {"ok":true,"status":200,"isError":bool,"ms":N,"content":[...]}。 */
    public static String call(Context ctx, String name, String argsJson) {
        if (name == null || name.trim().length() == 0) {
            return fail(false, 0, "缺少工具名");
        }
        JSONObject params = new JSONObject();
        JSONObject args = new JSONObject();
        try {
            params.put("name", name.trim());
            if (argsJson != null && argsJson.trim().length() > 0) {
                JSONObject parsed = new JSONObject(argsJson);
                args = parsed;
            }
            params.put("arguments", args);
        } catch (Throwable t) {
            return fail(true, 0, "参数不是合法 JSON 对象：" + t.getMessage());
        }
        return rpc(ctx, "tools/call", params, 2);
    }

    private static String rpc(Context ctx, String method, JSONObject params, int id) {
        String key = McpConfig.peekKey(ctx);
        if (key == null || key.length() == 0) {
            return fail(false, 0, "MCP Key 还没生成：先启动一次服务");
        }

        long t0 = System.currentTimeMillis();
        HttpURLConnection c = null;
        try {
            JSONObject body = new JSONObject();
            body.put("jsonrpc", "2.0");
            body.put("id", id);
            body.put("method", method);
            if (params != null) body.put("params", params);
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);

            URL u = new URL("http://127.0.0.1:" + McpConfig.PORT + "/mcp");
            c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(CONNECT_MS);
            c.setReadTimeout(READ_MS);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            c.setRequestProperty("Authorization", "Bearer " + key);
            c.setRequestProperty("MCP-Protocol-Version", PROTO);
            OutputStream os = c.getOutputStream();
            os.write(bytes);
            os.flush();
            os.close();

            int code = c.getResponseCode();
            InputStream is = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
            String resp = read(is);
            long ms = System.currentTimeMillis() - t0;

            if (code == 401 || code == 403) {
                return fail(true, code, "鉴权失败（" + code + "）：Key 不匹配，请到上一张卡重置 Key");
            }
            if (code < 200 || code >= 300) {
                return fail(true, code, "HTTP " + code + "：" + clip(resp, 300));
            }
            if (resp == null || resp.trim().length() == 0) {
                return fail(true, code, "服务返回空响应");
            }

            JSONObject r = new JSONObject(resp);
            JSONObject out = new JSONObject();
            out.put("ok", true);
            out.put("status", code);
            out.put("ms", ms);
            if (r.has("error")) {
                // JSON-RPC 层错误（方法不存在/参数错），不是业务失败
                JSONObject e = r.optJSONObject("error");
                out.put("ok", false);
                out.put("rpc_error", e == null ? "unknown" : e.optString("message", "unknown"));
                out.put("rpc_code", e == null ? 0 : e.optInt("code", 0));
                return out.toString();
            }
            JSONObject result = r.optJSONObject("result");
            if (result == null) {
                out.put("ok", false);
                out.put("error", "响应里没有 result");
                return out.toString();
            }
            if ("tools/list".equals(method)) {
                JSONArray tools = result.optJSONArray("tools");
                out.put("count", tools == null ? 0 : tools.length());
                out.put("tools", tools == null ? new JSONArray() : tools);
            } else {
                out.put("isError", result.optBoolean("isError", false));
                JSONArray content = result.optJSONArray("content");
                out.put("content", content == null ? new JSONArray() : content);
            }
            return out.toString();
        } catch (java.net.ConnectException e) {
            return fail(false, 0, "MCP 服务未运行：先在「MCP 服务」卡打开开关");
        } catch (java.net.SocketTimeoutException e) {
            return fail(true, 0, "请求超时（" + READ_MS + "ms）：工具可能卡住，检查日志");
        } catch (Throwable t) {
            return fail(false, 0, "连接失败：" + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : " · " + clip(t.getMessage(), 120)));
        } finally {
            try { if (c != null) c.disconnect(); } catch (Throwable ignored) { }
        }
    }

    private static String fail(boolean ran, int status, String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("running", ran);
            o.put("status", status);
            o.put("error", msg);
        } catch (Throwable ignored) { }
        return o.toString();
    }

    private static String read(InputStream is) {
        if (is == null) return "";
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        } finally {
            try { is.close(); } catch (Throwable ignored) { }
        }
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        s = s.trim();
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
