package com.dawoer.npullm

import com.google.ai.edge.litertlm.*
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

/** Text chat endpoint shared by PocketOrca's streaming chat and non-streaming CLI. */
@OptIn(ExperimentalApi::class)
internal class LiteRtServer(
    host: String, port: Int, modelPath: String, cacheDir: String, context: Int,
    private val apiKey: String?, useCpu: Boolean, threads: Int
) : NanoHTTPD(host, port) {
    private val model = File(modelPath).name
    private val gate = Semaphore(1)
    private val engineConfig = EngineConfig(modelPath = modelPath,
        backend = if (useCpu) Backend.CPU(threadCount = threads.takeIf { it > 0 }) else Backend.GPU(),
        maxNumTokens = context.takeIf { it > 0 }, cacheDir = cacheDir)
    private lateinit var engine: Engine
    @Volatile private var closing = false
    @Volatile private var active: Conversation? = null

    fun open() {
        try {
            ExperimentalFlags.enableBenchmark = true
            engine = Engine(engineConfig)
            engine.initialize()
            start(SOCKET_READ_TIMEOUT, false)
        } catch (e: Throwable) {
            runCatching { engine.close() }
            throw e
        }
    }

    fun shutdown() {
        closing = true
        active?.let { runCatching { it.cancelProcess() } }
        stop()
        gate.acquireUninterruptibly()
        try { engine.close() } finally { gate.release() }
    }

    private fun json(status: Response.Status, body: JSONObject) =
        newFixedLengthResponse(status, "application/json; charset=utf-8", body.toString())

    private fun error(status: Response.Status, message: String) =
        json(status, JSONObject().put("error", JSONObject().put("message", message)))

    // Compression can retain short SSE events until the response ends.
    override fun useGzipWhenAccepted(response: Response): Boolean =
        response.mimeType != "text/event-stream" && super.useGzipWhenAccepted(response)

    override fun serve(session: IHTTPSession): Response {
        if (session.uri == "/health") return json(Response.Status.OK, JSONObject().put("status","ok"))
        if (!apiKey.isNullOrEmpty() && session.headers["authorization"] != "Bearer $apiKey")
            return error(Response.Status.UNAUTHORIZED, "Invalid API key")
        if (session.uri == "/v1/models") return json(Response.Status.OK, JSONObject().put("object","list")
            .put("data", JSONArray().put(JSONObject().put("id", model).put("object","model"))))
        if (session.uri != "/v1/chat/completions" || session.method != Method.POST)
            return error(Response.Status.NOT_FOUND, "Unknown endpoint")
        if (!gate.tryAcquire()) return error(Response.Status.SERVICE_UNAVAILABLE, "Engine busy")
        var streamOwnsGate = false
        try {
            if (closing) return error(Response.Status.SERVICE_UNAVAILABLE, "Engine stopping")
            val fields = mutableMapOf<String, String>()
            if (session.headers["content-type"]?.contains("charset=", ignoreCase = true) != true)
                session.headers["content-type"] = "application/json; charset=utf-8"
            session.parseBody(fields)
            val body = JSONObject(fields["postData"] ?: "")
            require(body.optJSONArray("tools")?.length() ?: 0 == 0) { "LiteRT 当前仅支持文本对话，请关闭工具模式。" }
            val messages = body.getJSONArray("messages")
            val history = mutableListOf<Message>()
            val system = mutableListOf<String>()
            var prompt = ""
            for (i in 0 until messages.length()) {
                val message = messages.getJSONObject(i)
                val text = message.get("content") as? String ?: throw IllegalArgumentException("LiteRT currently accepts text only")
                val role = message.getString("role")
                if (i == messages.length() - 1) {
                    require(role == "user") { "Expected a final user message" }
                    prompt = text
                } else when (role) {
                    "system" -> system.add(text)
                    "assistant" -> history.add(Message.model(text))
                    "user" -> history.add(Message.user(text))
                    else -> throw IllegalArgumentException("Unsupported message role")
                }
            }
            require(prompt.isNotBlank()) { "Missing prompt" }
            val config = ConversationConfig(initialMessages = history,
                maxOutputToken = body.optInt("max_tokens", -1).takeIf { it > 0 },
                thinkingConfig = body.optJSONObject("chat_template_kwargs")?.let { ThinkingConfig(it.optBoolean("enable_thinking")) },
                systemInstruction = system.takeIf { it.isNotEmpty() }?.let { Contents.of(it.joinToString("\n")) },
                samplerConfig = SamplerConfig(topK = body.optInt("top_k", 40), topP = body.optDouble("top_p", 0.95),
                    temperature = body.optDouble("temperature", 0.7), seed = body.optInt("seed", 0)))
            val convo = engine.createConversation(config)
            active = convo
            if (!body.optBoolean("stream")) {
                try {
                    val answer = convo.sendMessage(prompt)
                    return json(Response.Status.OK, withStats(result("message", answer, "stop"), convo))
                } finally { active = null; convo.close() }
            }
            val pipe = PipedInputStream(65536)
            val output = PipedOutputStream(pipe)
            thread(name = "litert-stream") {
                try {
                    output.bufferedWriter().use { writer ->
                        fun event(data: String) { writer.write("data: " + data + "\n\n"); writer.flush() }
                        try {
                            runBlocking { convo.sendMessageAsync(prompt).collect { msg ->
                                event(result("delta", msg, null).toString())
                            } }
                            event(withStats(result("delta", null, "stop"), convo).toString())
                        } catch (e: Exception) {
                            event(JSONObject().put("error", JSONObject().put("message", e.message)).toString())
                        }
                        event("[DONE]")
                    }
                } finally {
                    try { active = null; convo.close() } finally { gate.release() }
                }
            }
            streamOwnsGate = true
            return newChunkedResponse(Response.Status.OK, "text/event-stream", pipe)
        } catch (e: Exception) {
            return error(Response.Status.BAD_REQUEST, e.message ?: "Inference failed")
        } finally { if (!streamOwnsGate) gate.release() }
    }

    private fun withStats(response: JSONObject, convo: Conversation): JSONObject {
        val stats = convo.getBenchmarkInfo()
        response.put("usage", JSONObject().put("prompt_tokens", stats.lastPrefillTokenCount)
            .put("completion_tokens", stats.lastDecodeTokenCount)
            .put("total_tokens", stats.lastPrefillTokenCount + stats.lastDecodeTokenCount))
        val timings = JSONObject().put("prompt_n", stats.lastPrefillTokenCount).put("predicted_n", stats.lastDecodeTokenCount)
        if (stats.lastDecodeTokensPerSecond.isFinite()) timings.put("predicted_per_second", stats.lastDecodeTokensPerSecond)
        if (stats.lastPrefillTokensPerSecond.isFinite()) timings.put("prompt_per_second", stats.lastPrefillTokensPerSecond)
        return response.put("timings", timings)
    }

    private fun result(field: String, part: Message?, finish: String?): JSONObject {
        val message = JSONObject().put("role", "assistant").put("content", part?.toString().orEmpty())
        part?.channels?.get("thought")?.let { message.put("reasoning_content", it) }
        val choice = JSONObject().put("index", 0).put(field, message).put("finish_reason", finish ?: JSONObject.NULL)
        return JSONObject().put("model", model).put("choices", JSONArray().put(choice))
    }
}
