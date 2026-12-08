package com.publabs.bigspender.ai

import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

/**
 * Stands in for api.anthropic.com: an OkHttp interceptor that records each request and answers
 * from a queue of canned responses, so the real OkHttp call path runs without a network.
 * Fixtures follow the Messages API shapes (content blocks, stop_reason, usage, SSE events).
 */
internal class FakeClaudeApi : Interceptor {
    class Recorded(val method: String, val path: String, val headers: Map<String, String>, val body: JsonObject?) {
        val messages: List<JsonObject> get() = body!!.objects("messages")
        val systemBlocks: List<JsonObject> get() = body!!.objects("system")

        /** The text of a message's content, whether it is a plain string or text blocks. */
        fun textOf(message: JsonObject): String = message.str("content")
            ?: message.objects("content").filter { it.str("type") == "text" }.joinToString("\n") { it.str("text").orEmpty() }
        val lastUserText: String get() = textOf(messages.last())
    }

    private class Canned(val status: Int, val body: String, val headers: Map<String, String>, val contentType: String, val failure: IOException?)

    val requests = ArrayList<Recorded>()

    /**
     * Answers a request from its content instead of from the queue (used when requests run in
     * parallel, so their order is not fixed): the returned text is streamed back as the answer.
     * Return null to fall back to the queue.
     */
    var responder: ((Recorded) -> String?)? = null
    private val queue = ArrayDeque<Canned>()

    val http: OkHttpClient = OkHttpClient.Builder().addInterceptor(this).build()

    fun enqueue(body: String, status: Int = 200, headers: Map<String, String> = emptyMap(), contentType: String = "application/json") {
        queue += Canned(status, body, headers, contentType, null)
    }

    fun enqueueFailure(e: IOException = IOException("simulated connection failure")) {
        queue += Canned(0, "", emptyMap(), "", e)
    }

    /** A complete (non-streamed) assistant message. */
    fun enqueueMessage(vararg content: JsonObject, stopReason: String = "end_turn", usage: JsonObject = usage()) =
        enqueue(message(content.toList(), stopReason, usage).toString())

    /** A structured-output answer: thinking block first (as current models return), then the JSON text. */
    fun enqueueJson(json: String, usage: JsonObject = usage()) = enqueueMessage(thinking(), text(json), usage = usage)

    fun enqueueError(status: Int, type: String, message: String, headers: Map<String, String> = emptyMap(), errorCode: String? = null) =
        enqueue(
            buildJsonObject {
                put("type", "error")
                put(
                    "error",
                    buildJsonObject {
                        put("type", type)
                        put("message", message)
                        if (errorCode != null) put("details", buildJsonObject { put("error_code", errorCode) })
                    },
                )
                put("request_id", "req_test123")
            }.toString(),
            status,
            headers,
        )

    /** The same answer as server-sent events, split into several text deltas. */
    fun enqueueStream(text: String, stopReason: String = "end_turn", inputTokens: Int = 900, outputTokens: Int = 120) =
        enqueue(sse(text, stopReason, inputTokens, outputTokens), contentType = "text/event-stream")

    private fun sse(text: String, stopReason: String = "end_turn", inputTokens: Int = 900, outputTokens: Int = 120): String {
        val chunks = text.chunked(maxOf(1, text.length / 3))
        val events = buildList {
            add("message_start" to """{"type":"message_start","message":{"id":"msg_stream1","type":"message","role":"assistant","model":"claude-opus-5-5","content":[],"stop_reason":null,"usage":{"input_tokens":$inputTokens,"cache_creation_input_tokens":0,"cache_read_input_tokens":0,"output_tokens":1}}}""")
            add("content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""")
            add("content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"c2ln"}}""")
            add("content_block_stop" to """{"type":"content_block_stop","index":0}""")
            add("content_block_start" to """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""")
            add("ping" to """{"type":"ping"}""")
            chunks.forEach { chunk ->
                val delta = buildJsonObject {
                    put("type", "content_block_delta")
                    put("index", 1)
                    put("delta", buildJsonObject { put("type", "text_delta"); put("text", chunk) })
                }
                add("content_block_delta" to delta.toString())
            }
            add("content_block_stop" to """{"type":"content_block_stop","index":1}""")
            add("message_delta" to """{"type":"message_delta","delta":{"stop_reason":"$stopReason"},"usage":{"output_tokens":$outputTokens}}""")
            add("message_stop" to """{"type":"message_stop"}""")
        }
        return events.joinToString("") { (name, data) -> "event: $name\ndata: $data\n\n" }
    }

    fun enqueueRawStream(sse: String) = enqueue(sse, contentType = "text/event-stream")

    @Synchronized
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val bodyText = request.body?.let { body -> Buffer().also(body::writeTo).readUtf8() }
        val recorded = Recorded(
            request.method,
            request.url.encodedPath,
            // OkHttp adds Content-Type from the body after application interceptors have run.
            request.headers.names().associateWith { request.header(it).orEmpty() } +
                listOfNotNull(request.body?.contentType()?.let { "content-type" to it.toString() }),
            bodyText?.takeIf { it.isNotEmpty() }?.let { Json.parseToJsonElement(it) as JsonObject },
        )
        requests += recorded
        val scripted = responder?.invoke(recorded)?.let { Canned(200, sse(it), emptyMap(), "text/event-stream", null) }
        val canned = scripted ?: queue.removeFirstOrNull() ?: error("No canned response left for ${request.method} ${request.url.encodedPath}")
        canned.failure?.let { throw it }
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(canned.status)
            .message("status ${canned.status}")
            .apply { canned.headers.forEach { (k, v) -> header(k, v) } }
            .body(canned.body.toResponseBody(canned.contentType.toMediaType()))
            .build()
    }

    companion object {
        const val TEST_KEY = "sk-ant-test-0000-not-a-real-key"

        fun usage(input: Int = 100, output: Int = 20, cacheRead: Int = 0, cacheWrite: Int = 0) = buildJsonObject {
            put("input_tokens", input)
            put("output_tokens", output)
            put("cache_read_input_tokens", cacheRead)
            put("cache_creation_input_tokens", cacheWrite)
        }

        fun text(text: String) = buildJsonObject {
            put("type", "text")
            put("text", text)
        }

        /** Thinking text is omitted by default on current models; the signature must be echoed back. */
        fun thinking(signature: String = "EqQBCkYIAxgCIkD0signature") = buildJsonObject {
            put("type", "thinking")
            put("thinking", "")
            put("signature", signature)
        }

        fun toolUse(id: String, name: String, input: JsonObject) = buildJsonObject {
            put("type", "tool_use")
            put("id", id)
            put("name", name)
            put("input", input)
        }

        fun message(content: List<JsonObject>, stopReason: String = "end_turn", usage: JsonObject = usage(), model: String = "claude-opus-5-5") =
            buildJsonObject {
                put("id", "msg_01TestFixture")
                put("type", "message")
                put("role", "assistant")
                put("model", model)
                put("content", JsonArray(content))
                put("stop_reason", stopReason)
                put("stop_sequence", null as String?)
                put("usage", usage)
            }

        fun json(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject

        fun array(vararg elements: JsonElement): JsonArray = buildJsonArray { elements.forEach { add(it) } }

        /** A client over [api] with a key set, instant retries and no jitter. */
        fun client(
            api: FakeClaudeApi,
            usage: AiUsageTracker? = null,
            sleeps: MutableList<Long> = ArrayList(),
            config: () -> ClaudeConfig = { ClaudeConfig(TEST_KEY, "claude-haiku-5-5", "claude-opus-5-5") },
        ) = ClaudeClient(
            config = { config() },
            callFactory = api.http,
            usage = usage,
            sleep = { sleeps += it },
            random = { 0.0 },
        )

        /** Sends images and PDFs through untouched, so tests do not need the Android bitmap stack. */
        val passThroughPreparer = DocumentPreparer { documents ->
            PreparedDocuments(documents.mapIndexed { i, d -> PreparedPart(d.bytes, d.mimeType, "Document ${i + 1} of ${documents.size}") })
        }
    }
}
