package com.dawoer.npullm.mcp;

/**
 * 传输无关的响应：状态码 + 内容类型 + body。
 * 恒 application/json，永不起 SSE。
 */
public final class McpReply {

    /**
     * vc204 修复：显式带 charset。NanoHTTPD 生成响应时用 ContentType(mimeType).getEncoding()，
     * 不带 charset 会回退 US-ASCII，把中文按字节打成 '?'。JSON 恒 UTF-8（RFC 8259 §8.1）。
     */
    public static final String JSON = "application/json; charset=utf-8";

    public final int status;
    public final String contentType;
    public final String body;   // 202/405 允许为空串

    public McpReply(int status, String contentType, String body) {
        this.status = status;
        this.contentType = contentType;
        this.body = body == null ? "" : body;
    }

    public static McpReply json(String body) {
        return new McpReply(200, JSON, body);
    }

    public static McpReply json(int status, String body) {
        return new McpReply(status, JSON, body);
    }

    public static McpReply empty(int status) {
        return new McpReply(status, JSON, "");
    }
}
