package com.publabs.bigspender.ai

import com.publabs.bigspender.ai.FakeClaudeApi.Companion.TEST_KEY
import com.publabs.bigspender.ai.FakeClaudeApi.Companion.client
import com.publabs.bigspender.ai.FakeClaudeApi.Companion.text
import com.publabs.bigspender.ai.FakeClaudeApi.Companion.thinking
import com.publabs.bigspender.ai.FakeClaudeApi.Companion.usage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ClaudeClientTest {
    private val api = FakeClaudeApi()
    private val schema = Schema.obj("answer" to Schema.string())

    private fun request(
        tier: ModelTier = ModelTier.FAST,
        stream: Boolean = false,
        outputSchema: JsonObject? = schema,
        cacheConversation: Boolean = false,
    ) = ClaudeRequest(
        feature = AiFeature.CATEGORIZE,
        tier = tier,
        system = listOf(SystemBlock("Stable instructions."), SystemBlock("Stable list.", cache = true), SystemBlock("Today is 2026-03-04.")),
        messages = userMessage("Hello"),
        effort = "low",
        outputSchema = outputSchema,
        stream = stream,
        cacheConversation = cacheConversation,
    )

    private fun failure(block: suspend () -> Unit): AiException = try {
        runBlocking { block() }
        fail("Expected an AiException")
        throw AssertionError()
    } catch (e: AiException) {
        e
    }

    @Test
    fun `builds the request the Messages API expects and reads text after a thinking block`() = runBlocking {
        val tracker = AiUsageTracker(UsageStore.InMemory())
        api.enqueueMessage(thinking(), text("""{"answer":"hi"}"""), usage = usage(input = 40, output = 12, cacheRead = 600, cacheWrite = 30))

        val answer = client(api, tracker).structured(request())

        assertEquals("hi", answer.str("answer"))
        val sent = api.requests.single()
        assertEquals("POST", sent.method)
        assertEquals("/v1/messages", sent.path)
        assertEquals(TEST_KEY, sent.headers["x-api-key"])
        assertEquals("2026-10-21", sent.headers["anthropic-version"])
        assertTrue(sent.headers["content-type"]!!.startsWith("application/json"))
        // Haiku has no server-side fallback: neither the parameter nor the beta header is sent.
        assertNull(sent.headers["anthropic-beta"])
        val body = sent.body!!
        assertNull(body["fallbacks"])
        assertEquals("claude-haiku-5-5", body.str("model"))
        assertEquals(16_000L, body.long("max_tokens"))
        // Sampling parameters and manual thinking budgets are rejected by current models.
        listOf("temperature", "top_p", "top_k", "thinking", "stream", "tool_choice", "cache_control").forEach { assertNull(it, body[it]) }
        assertEquals("low", body.obj("output_config")!!.str("effort"))
        val format = body.obj("output_config")!!.obj("format")!!
        assertEquals("json_schema", format.str("type"))
        assertEquals(schema, format.obj("schema"))
        assertEquals(false, schema.bool("additionalProperties"))
        // The cache marker sits on the last stable system block only.
        val system = sent.systemBlocks
        assertEquals(listOf("text", "text", "text"), system.map { it.str("type") })
        assertEquals(listOf(null, "ephemeral", null), system.map { it.obj("cache_control")?.str("type") })
        assertEquals("user", sent.messages.single().str("role"))

        val used = tracker.snapshot.value.byFeature.getValue(AiFeature.CATEGORIZE)
        assertEquals(AiFeatureUsage(requests = 1, inputTokens = 40, outputTokens = 12, cacheReadTokens = 600, cacheWriteTokens = 30), used)
        assertEquals(670L, used.totalInputTokens)
    }

    @Test
    fun `smart model opts into server-side fallbacks and drops them when the API rejects the option`() = runBlocking {
        val claude = client(api)
        api.enqueueMessage(text("""{"answer":"a"}"""))
        claude.structured(request(ModelTier.SMART, cacheConversation = true))
        val first = api.requests.single()
        assertEquals("claude-opus-5-5", first.body!!.str("model"))
        assertEquals("default", first.body!!.str("fallbacks"))
        assertEquals("server-side-fallback-2026-07-01", first.headers["anthropic-beta"])
        assertEquals("ephemeral", first.body!!.obj("cache_control")!!.str("type"))

        api.enqueueError(400, "invalid_request_error", "Unexpected value(s) `server-side-fallback-2026-07-01` for the `anthropic-beta` header.")
        api.enqueueMessage(text("""{"answer":"b"}"""))
        api.enqueueMessage(text("""{"answer":"c"}"""))
        assertEquals("b", claude.structured(request(ModelTier.SMART)).str("answer"))
        assertEquals("c", claude.structured(request(ModelTier.SMART)).str("answer"))
        assertEquals(4, api.requests.size)
        api.requests.drop(2).forEach {
            assertNull(it.body!!["fallbacks"])
            assertNull(it.headers["anthropic-beta"])
        }
    }

    @Test
    fun `a genuinely invalid request still fails after the retry without fallbacks`() {
        api.enqueueError(400, "invalid_request_error", "messages: roles must alternate")
        api.enqueueError(400, "invalid_request_error", "messages: roles must alternate")
        val e = failure { client(api).send(request(ModelTier.SMART)) }
        assertEquals(AiErrorKind.INVALID_REQUEST, e.kind)
        assertEquals(400, e.httpStatus)
        assertEquals("req_test123", e.requestId)
        assertTrue(e.message.contains("roles must alternate"))
    }

    @Test
    fun `no key means not configured and nothing is sent, and a key added later works`() = runBlocking {
        var key: String? = "  "
        val claude = client(api) { ClaudeConfig(key, "claude-haiku-5-5", "claude-opus-5-5") }
        try {
            claude.send(request())
            fail("Expected AiNotConfiguredException")
        } catch (e: AiNotConfiguredException) {
            assertTrue(e.message!!.contains("Settings"))
        }
        assertTrue(claude.testConnection().exceptionOrNull() is AiNotConfiguredException)
        assertTrue(api.requests.isEmpty())

        key = " $TEST_KEY\n"
        api.enqueueMessage(text("ok"))
        assertEquals("ok", claude.send(request(outputSchema = null)).text)
        assertEquals(TEST_KEY, api.requests.single().headers["x-api-key"])
    }

    @Test
    fun `retries overload, rate limit and connection failures with backoff then succeeds`() = runBlocking {
        val sleeps = ArrayList<Long>()
        api.enqueueError(529, "overloaded_error", "Overloaded")
        api.enqueueError(429, "rate_limit_error", "Slow down", headers = mapOf("retry-after" to "3"))
        api.enqueueFailure()
        api.enqueueMessage(text("done"))

        val message = client(api, sleeps = sleeps).send(request(outputSchema = null))

        assertEquals("done", message.text)
        assertEquals(4, api.requests.size)
        // Exponential backoff, except where the server says how long to wait.
        assertEquals(listOf(1_000L, 3_000L, 4_000L), sleeps)
    }

    @Test
    fun `gives up after the retry limit with an error the UI can show`() {
        val sleeps = ArrayList<Long>()
        repeat(4) { api.enqueueError(500, "api_error", "Internal server error") }
        val e = failure { client(api, sleeps = sleeps).send(request()) }
        assertEquals(AiErrorKind.OVERLOADED, e.kind)
        assertEquals(4, api.requests.size)
        assertEquals(listOf(1_000L, 2_000L, 4_000L), sleeps)

        repeat(4) { api.enqueueFailure() }
        assertEquals(AiErrorKind.NETWORK, failure { client(api).send(request()) }.kind)
    }

    @Test
    fun `errors that retrying cannot fix fail at once and never reveal the key`() {
        val cases = listOf(
            Triple(401, "authentication_error", AiErrorKind.AUTH),
            Triple(403, "permission_error", AiErrorKind.AUTH),
            Triple(402, "billing_error", AiErrorKind.BILLING),
            Triple(404, "not_found_error", AiErrorKind.MODEL_NOT_FOUND),
            Triple(413, "request_too_large", AiErrorKind.TOO_LARGE),
        )
        cases.forEach { (status, type, kind) ->
            val sleeps = ArrayList<Long>()
            val before = api.requests.size
            api.enqueueError(status, type, "detail from the API")
            val e = failure { client(api, sleeps = sleeps).send(request()) }
            assertEquals(kind, e.kind)
            assertEquals(status, e.httpStatus)
            assertEquals(1, api.requests.size - before)
            assertTrue(sleeps.isEmpty())
            assertFalse(e.message.contains(TEST_KEY))
            assertFalse(e.toString().contains(TEST_KEY))
        }
        assertFalse(ClaudeConfig(TEST_KEY, "a", "b").toString().contains(TEST_KEY))
    }

    @Test
    fun `a monthly spend cap is a billing error, not something to retry`() {
        api.enqueueError(429, "rate_limit_error", "Spend limit reached", errorCode = "enforced_spend_limit_reached")
        val e = failure { client(api).send(request()) }
        assertEquals(AiErrorKind.BILLING, e.kind)
        assertEquals(1, api.requests.size)
    }

    @Test
    fun `reassembles a streamed response from its events`() = runBlocking {
        val tracker = AiUsageTracker(UsageStore.InMemory())
        api.enqueueStream("""{"answer":"streamed, in several pieces"}""", inputTokens = 900, outputTokens = 120)

        val answer = client(api, tracker).structured(request(stream = true))

        assertEquals("streamed, in several pieces", answer.str("answer"))
        assertEquals(true, api.requests.single().body!!.bool("stream"))
        assertEquals(AiFeatureUsage(1, 900, 120, 0, 0), tracker.snapshot.value.byFeature[AiFeature.CATEGORIZE])
    }

    @Test
    fun `an error event or a cut-off stream is retried`() = runBlocking {
        api.enqueueRawStream(
            "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"usage\":{\"input_tokens\":5,\"output_tokens\":1}}}\n\n" +
                "event: error\ndata: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}\n\n",
        )
        api.enqueueRawStream("event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"m\",\"usage\":{\"input_tokens\":5,\"output_tokens\":1}}}\n\n")
        api.enqueueStream("""{"answer":"third time"}""")
        assertEquals("third time", client(api).structured(request(stream = true)).str("answer"))
        assertEquals(3, api.requests.size)
    }

    @Test
    fun `structured answers reject refusals, truncation and unreadable output`() {
        api.enqueue(
            """{"id":"msg_1","type":"message","role":"assistant","model":"claude-haiku-5-5","content":[],"stop_reason":"refusal","stop_details":{"type":"refusal","category":"general_harms","explanation":null},"usage":{"input_tokens":10,"output_tokens":0}}""",
        )
        val refused = failure { client(api).structured(request()) }
        assertEquals(AiErrorKind.REFUSED, refused.kind)
        assertTrue(refused.message.contains("general_harms"))

        api.enqueueMessage(thinking(), text("""{"answer":"cut o"""), stopReason = "max_tokens")
        assertEquals(AiErrorKind.TRUNCATED, failure { client(api).structured(request()) }.kind)

        api.enqueueMessage(text("Sorry, here is prose instead of JSON."))
        assertEquals(AiErrorKind.BAD_RESPONSE, failure { client(api).structured(request()) }.kind)

        api.enqueue("<html>gateway error page</html>")
        assertEquals(AiErrorKind.BAD_RESPONSE, failure { client(api).send(request()) }.kind)
    }

    @Test
    fun `test connection checks both models without spending tokens`() = runBlocking {
        api.enqueue("""{"id":"claude-haiku-5-5","type":"model","display_name":"Claude Haiku 5.5","max_input_tokens":1000000,"max_tokens":128000}""")
        api.enqueue("""{"id":"claude-opus-5-5","type":"model","display_name":"Claude Opus 5.5","max_input_tokens":1000000,"max_tokens":128000}""")
        val tracker = AiUsageTracker(UsageStore.InMemory())

        val result = client(api, tracker).testConnection()

        assertEquals("Connected. Fast model: Claude Haiku 5.5; smart model: Claude Opus 5.5.", result.getOrThrow())
        assertEquals(listOf("GET /v1/models/claude-haiku-5-5", "GET /v1/models/claude-opus-5-5"), api.requests.map { "${it.method} ${it.path}" })
        assertEquals(TEST_KEY, api.requests.first().headers["x-api-key"])
        assertTrue(tracker.snapshot.value.byFeature.isEmpty())

        api.enqueueError(401, "authentication_error", "invalid x-api-key")
        val failed = client(api).testConnection().exceptionOrNull() as AiException
        assertEquals(AiErrorKind.AUTH, failed.kind)

        api.enqueue("""{"id":"claude-haiku-5-5","display_name":"Claude Haiku 5.5"}""")
        api.enqueueError(404, "not_found_error", "model: claude-opus-9")
        val missing = client(api) { ClaudeConfig(TEST_KEY, "claude-haiku-5-5", "claude-opus-9") }.testConnection().exceptionOrNull() as AiException
        assertEquals(AiErrorKind.MODEL_NOT_FOUND, missing.kind)
    }

    @Test
    fun `usage counters survive a restart and can be reset`() {
        val store = UsageStore.InMemory()
        var clock = 1_000L
        val first = AiUsageTracker(store) { clock }
        first.record(AiFeature.CHAT, TokenUsage(100, 20, 5, 7))
        clock = 2_000L
        first.record(AiFeature.CHAT, TokenUsage(10, 2, 0, 0))
        first.record(AiFeature.EXTRACT, TokenUsage(3_000, 400, 0, 0))

        val reloaded = AiUsageTracker(store).snapshot.value
        assertEquals(1_000L, reloaded.sinceMs)
        assertEquals(AiFeatureUsage(2, 110, 22, 5, 7), reloaded.byFeature[AiFeature.CHAT])
        assertEquals(AiFeatureUsage(3, 3_110, 422, 5, 7), reloaded.total)

        AiUsageTracker(store).reset()
        assertTrue(AiUsageTracker(store).snapshot.value.byFeature.isEmpty())
        // A corrupt store must not break the features.
        assertTrue(AiUsageTracker(UsageStore.InMemory("not json")).snapshot.value.byFeature.isEmpty())
    }
}
