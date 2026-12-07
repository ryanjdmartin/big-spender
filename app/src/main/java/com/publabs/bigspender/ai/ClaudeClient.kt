package com.publabs.bigspender.ai

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Which of the two configured models a request uses. */
internal enum class ModelTier { FAST, SMART }

/** What the client needs from the household settings; read again for every request. */
internal data class ClaudeConfig(val apiKey: String?, val fastModel: String, val smartModel: String) {
    fun model(tier: ModelTier): String = if (tier == ModelTier.FAST) fastModel else smartModel

    // The key must never end up in a log line or a crash report.
    override fun toString(): String = "ClaudeConfig(apiKey=${if (apiKey.isNullOrBlank()) "unset" else "set"}, " +
        "fastModel=$fastModel, smartModel=$smartModel)"
}

internal class SystemBlock(val text: String, val cache: Boolean = false)

/** One Messages API request, minus the model name and key. */
internal class ClaudeRequest(
    val feature: AiFeature,
    val tier: ModelTier,
    /** Stable blocks first; mark the last stable block with `cache = true`. */
    val system: List<SystemBlock>,
    val messages: JsonArray,
    /** `output_config.effort`: low / medium / high / xhigh / max. */
    val effort: String,
    val maxTokens: Int = DEFAULT_MAX_TOKENS,
    val tools: JsonArray? = null,
    /** `{"type":"none"}` to stop a tool loop; forced tool choice is rejected by current models. */
    val toolChoice: JsonObject? = null,
    /** JSON Schema for structured output (`output_config.format`). */
    val outputSchema: JsonObject? = null,
    /** Server-sent events: needed when the answer may be long, so the connection never sits idle. */
    val stream: Boolean = false,
    /** Top-level automatic caching of the growing conversation (for tool loops). */
    val cacheConversation: Boolean = false,
) {
    companion object {
        /** Non-streaming ceiling recommended by Anthropic's guidance; larger answers should stream. */
        const val DEFAULT_MAX_TOKENS = 16_000
        const val STREAMING_MAX_TOKENS = 64_000
    }
}

internal class ToolUse(val id: String, val name: String, val input: JsonObject)

/** A Messages API response. [content] keeps the raw blocks so a tool loop can send them back untouched. */
internal class ClaudeMessage(
    val id: String?,
    val model: String?,
    val stopReason: String?,
    /** `stop_details.category` when [stopReason] is "refusal". */
    val refusalCategory: String?,
    val content: List<JsonObject>,
    val usage: TokenUsage,
) {
    /** All text blocks joined. Responses can start with thinking blocks, so never read by position. */
    val text: String
        get() = content.filter { it.str("type") == "text" }.joinToString("") { it.str("text").orEmpty() }

    val toolUses: List<ToolUse>
        get() = content.filter { it.str("type") == "tool_use" }.mapNotNull { block ->
            val id = block.str("id") ?: return@mapNotNull null
            val name = block.str("name") ?: return@mapNotNull null
            ToolUse(id, name, block.obj("input") ?: JsonObject(emptyMap()))
        }
}

/**
 * Thin client for the Claude Messages API over OkHttp. No SDK: requests are JSON built with
 * kotlinx.serialization, shaped per Anthropic's API reference (version [API_VERSION]).
 *
 * - The key and model names are read through [config] on every call, so a key saved in Settings
 *   works immediately. No key -> [AiNotConfiguredException] before anything is sent.
 * - 408 / 429 / 5xx / 529 and connection failures are retried with exponential backoff
 *   (honouring `retry-after`); everything else becomes an [AiException] with a kind the UI can show.
 * - Nothing is logged, and the key only ever travels in the `x-api-key` header.
 *
 * Tests pass their own [callFactory] (an OkHttpClient whose interceptor answers from fixtures).
 */
internal class ClaudeClient(
    private val config: suspend () -> ClaudeConfig,
    private val callFactory: Call.Factory,
    private val usage: AiUsageTracker? = null,
    private val baseUrl: String = "https://api.anthropic.com",
    private val maxRetries: Int = 3,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    /** 0..1 jitter source; tests pin it. */
    private val random: () -> Double = Math::random,
) {
    /** Set once the API rejects the server-side fallback option, so it is not tried again. */
    @Volatile
    private var fallbacksRejected = false

    /** Sends [request] and returns the response, whatever its stop reason. */
    suspend fun send(request: ClaudeRequest): ClaudeMessage {
        val cfg = requireConfig()
        val model = cfg.model(request.tier)
        val withFallbacks = !fallbacksRejected && model in MODELS_WITH_SERVER_FALLBACK
        val message = try {
            withRetries { post(cfg.apiKey!!, buildBody(request, model, withFallbacks), withFallbacks, request.stream) }
        } catch (e: AiException) {
            // The fallback option is a beta that an account may not have. It is an extra, so when
            // the API calls the request invalid, repeat it once without the option before failing.
            if (!withFallbacks || e.kind != AiErrorKind.INVALID_REQUEST) throw e
            withRetries { post(cfg.apiKey!!, buildBody(request, model, false), false, request.stream) }
                .also { fallbacksRejected = true }
        }
        usage?.record(request.feature, message.usage)
        return message
    }

    /**
     * Sends a request that has an [ClaudeRequest.outputSchema] and returns the parsed JSON object.
     * A refusal or a cut-off answer is an error here, because partial JSON is worthless.
     */
    suspend fun structured(request: ClaudeRequest): JsonObject {
        requireNotNull(request.outputSchema) { "structured() needs an output schema" }
        val message = send(request)
        checkCompleted(message)
        val text = message.text.trim().removeSurrounding("```json", "```").removeSurrounding("```").trim()
        return runCatching { lenientJson.parseToJsonElement(text) as JsonObject }.getOrElse {
            throw AiException(AiErrorKind.BAD_RESPONSE, "Claude's answer could not be read. Please try again.", cause = it)
        }
    }

    /** Throws for a refusal or a response cut off at the output limit. */
    fun checkCompleted(message: ClaudeMessage) {
        when (message.stopReason) {
            "refusal" -> throw AiException(
                AiErrorKind.REFUSED,
                "Claude declined this request" + (message.refusalCategory?.let { " ($it)" } ?: "") + ".",
            )
            "max_tokens" -> throw AiException(
                AiErrorKind.TRUNCATED,
                "The answer was too long and got cut off. Try a smaller document or fewer items at once.",
            )
        }
    }

    /**
     * Validates the key and both model names with the Models API (no tokens are used).
     * Returns a line for the Settings screen.
     */
    suspend fun testConnection(): Result<String> = runCatching {
        val cfg = requireConfig()
        val names = listOf(cfg.fastModel, cfg.smartModel).distinct().associateWith { model ->
            withRetries { get(cfg.apiKey!!, "/v1/models/$model") }.str("display_name") ?: model
        }
        if (names.size == 1) {
            "Connected. Model: ${names.values.single()}."
        } else {
            "Connected. Fast model: ${names[cfg.fastModel]}; smart model: ${names[cfg.smartModel]}."
        }
    }

    private suspend fun requireConfig(): ClaudeConfig {
        val cfg = config()
        if (cfg.apiKey.isNullOrBlank()) throw AiNotConfiguredException()
        return cfg.copy(apiKey = cfg.apiKey.trim())
    }

    // ---- request ---------------------------------------------------------------------------------

    internal fun buildBody(request: ClaudeRequest, model: String, withFallbacks: Boolean): JsonObject = buildJsonObject {
        put("model", model)
        put("max_tokens", request.maxTokens)
        if (request.stream) put("stream", true)
        if (withFallbacks) put("fallbacks", "default")
        if (request.cacheConversation) put("cache_control", EPHEMERAL)
        if (request.system.isNotEmpty()) {
            put(
                "system",
                buildJsonArray {
                    request.system.forEach { block ->
                        add(
                            buildJsonObject {
                                put("type", "text")
                                put("text", block.text)
                                if (block.cache) put("cache_control", EPHEMERAL)
                            },
                        )
                    }
                },
            )
        }
        request.tools?.let { put("tools", it) }
        request.toolChoice?.let { put("tool_choice", it) }
        put(
            "output_config",
            buildJsonObject {
                put("effort", request.effort)
                request.outputSchema?.let { schema ->
                    put(
                        "format",
                        buildJsonObject {
                            put("type", "json_schema")
                            put("schema", schema)
                        },
                    )
                }
            },
        )
        put("messages", request.messages)
    }

    private suspend fun post(apiKey: String, body: JsonObject, withFallbacks: Boolean, stream: Boolean): ClaudeMessage {
        val request = Request.Builder()
            .url("$baseUrl/v1/messages")
            .header("x-api-key", apiKey)
            .header("anthropic-version", API_VERSION)
            .apply { if (withFallbacks) header("anthropic-beta", FALLBACK_BETA) }
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return execute(request) { response ->
            if (stream) readStream(response) else parseMessage(parseObject(response.body.string()))
        }
    }

    private suspend fun get(apiKey: String, path: String): JsonObject {
        val request = Request.Builder()
            .url(baseUrl + path)
            .header("x-api-key", apiKey)
            .header("anthropic-version", API_VERSION)
            .get()
            .build()
        return execute(request) { parseObject(it.body.string()) }
    }

    /** Runs the call off the caller's thread; cancelling the coroutine cancels the HTTP call. */
    private suspend fun <T> execute(request: Request, read: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = callFactory.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(HttpFailure(null, null, null, e))
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result = runCatching {
                            response.use {
                                if (!it.isSuccessful) throw httpFailure(it)
                                read(it)
                            }
                        }
                        if (!continuation.isActive) return
                        result.fold(
                            onSuccess = { continuation.resume(it) },
                            onFailure = {
                                continuation.resumeWithException(if (it is IOException) HttpFailure(null, null, null, it) else it)
                            },
                        )
                    }
                },
            )
        }

    // ---- retries and errors ------------------------------------------------------------------

    /** A failed attempt before it is decided whether to retry. */
    private class HttpFailure(
        val status: Int?,
        val retryAfterMs: Long?,
        val error: JsonObject?,
        cause: IOException? = null,
        val requestId: String? = null,
        val streamErrorType: String? = null,
    ) : Exception(cause)

    private fun httpFailure(response: Response): HttpFailure {
        val body = runCatching { parseObject(response.body.string()) }.getOrNull()
        val retryAfter = response.header("retry-after")?.trim()?.toDoubleOrNull()?.let { (it * 1000).toLong() }
        return HttpFailure(
            status = response.code,
            retryAfterMs = retryAfter,
            error = body?.obj("error"),
            requestId = body?.str("request_id") ?: response.header("request-id"),
        )
    }

    private suspend fun <T> withRetries(attempt: suspend () -> T): T {
        var tries = 0
        while (true) {
            try {
                return attempt()
            } catch (failure: HttpFailure) {
                if (!isRetryable(failure) || tries >= maxRetries) throw toAiException(failure)
                val backoff = BASE_BACKOFF_MS shl tries
                val wait = failure.retryAfterMs?.coerceIn(0, MAX_RETRY_AFTER_MS)
                    ?: (backoff + (backoff * 0.25 * random()).toLong())
                tries++
                sleep(wait)
            }
        }
    }

    private fun isRetryable(failure: HttpFailure): Boolean {
        val status = failure.status
            ?: return failure.streamErrorType?.let { it == "overloaded_error" || it == "api_error" } ?: true
        // A monthly spend cap is a 429 that waiting a few seconds will not fix.
        if (status == 429 && failure.error?.obj("details")?.str("error_code") == SPEND_LIMIT_CODE) return false
        return status == 408 || status == 429 || status >= 500
    }

    private fun toAiException(failure: HttpFailure): AiException {
        val detail = failure.error?.str("message")?.trim()?.takeIf(String::isNotEmpty)?.take(300)
        val status = failure.status
        val type = failure.error?.str("type") ?: failure.streamErrorType
        fun error(kind: AiErrorKind, message: String) = AiException(kind, message, status, failure.requestId, failure.cause)
        if (status == null && type == null) {
            return error(AiErrorKind.NETWORK, "Could not reach Claude. Check the internet connection and try again.")
        }
        return when {
            status == 401 -> error(AiErrorKind.AUTH, "The Claude API key was not accepted. Check it in Settings.")
            status == 403 -> error(AiErrorKind.AUTH, "This Claude API key is not allowed to do that" + suffix(detail))
            status == 402 -> error(AiErrorKind.BILLING, "There is a billing problem on the Anthropic account" + suffix(detail))
            status == 404 -> error(
                AiErrorKind.MODEL_NOT_FOUND,
                "The Claude model set in Settings was not found or is not available to this key" + suffix(detail),
            )
            status == 413 -> error(AiErrorKind.TOO_LARGE, "That is too large to send to Claude. Try a smaller file or fewer images.")
            status == 429 && failure.error?.obj("details")?.str("error_code") == SPEND_LIMIT_CODE ->
                error(AiErrorKind.BILLING, "The Anthropic account has reached its monthly spend limit.")
            status == 429 || type == "rate_limit_error" ->
                error(AiErrorKind.RATE_LIMITED, "Claude is rate limiting this key. Wait a minute and try again.")
            status == 400 || type == "invalid_request_error" ->
                error(AiErrorKind.INVALID_REQUEST, "Claude rejected the request" + suffix(detail))
            else -> error(AiErrorKind.OVERLOADED, "Claude is busy or having problems right now. Try again in a few minutes.")
        }
    }

    private fun suffix(detail: String?): String = if (detail == null) "." else ": $detail"

    // ---- responses -------------------------------------------------------------------------------

    private fun parseObject(text: String): JsonObject =
        runCatching { lenientJson.parseToJsonElement(text) as JsonObject }.getOrElse {
            throw AiException(AiErrorKind.BAD_RESPONSE, "Claude sent a response that could not be read.", cause = it)
        }

    private fun parseMessage(root: JsonObject): ClaudeMessage = ClaudeMessage(
        id = root.str("id"),
        model = root.str("model"),
        stopReason = root.str("stop_reason"),
        refusalCategory = root.obj("stop_details")?.str("category"),
        content = root.objects("content"),
        usage = parseUsage(root.obj("usage")),
    )

    private fun parseUsage(usage: JsonObject?, base: TokenUsage = TokenUsage()): TokenUsage = TokenUsage(
        inputTokens = usage?.long("input_tokens") ?: base.inputTokens,
        outputTokens = usage?.long("output_tokens") ?: base.outputTokens,
        cacheReadTokens = usage?.long("cache_read_input_tokens") ?: base.cacheReadTokens,
        cacheWriteTokens = usage?.long("cache_creation_input_tokens") ?: base.cacheWriteTokens,
    )

    /**
     * Reassembles a streamed response from its server-sent events. Text and tool-input deltas are
     * accumulated per block; other block types are kept as they started. A streamed message is
     * only used for its text, so it must not be replayed into a later request.
     */
    private fun readStream(response: Response): ClaudeMessage {
        val source = response.body.source()
        var id: String? = null
        var model: String? = null
        var stopReason: String? = null
        var refusalCategory: String? = null
        var usage = TokenUsage()
        val blocks = sortedMapOf<Int, JsonObject>()
        val text = HashMap<Int, StringBuilder>()
        var finished = false
        while (true) {
            val line = source.readUtf8Line() ?: break
            if (!line.startsWith("data:")) continue
            val event = runCatching { lenientJson.parseToJsonElement(line.removePrefix("data:").trim()) as JsonObject }
                .getOrNull() ?: continue
            when (event.str("type")) {
                "message_start" -> event.obj("message")?.let { message ->
                    id = message.str("id")
                    model = message.str("model")
                    usage = parseUsage(message.obj("usage"), usage)
                }
                "content_block_start" -> {
                    val index = event.long("index")?.toInt() ?: continue
                    blocks[index] = event.obj("content_block") ?: continue
                    text[index] = StringBuilder(blocks[index]?.str("text").orEmpty())
                }
                "content_block_delta" -> {
                    val index = event.long("index")?.toInt() ?: continue
                    val delta = event.obj("delta") ?: continue
                    when (delta.str("type")) {
                        "text_delta" -> text.getOrPut(index, ::StringBuilder).append(delta.str("text").orEmpty())
                        "input_json_delta" -> text.getOrPut(index, ::StringBuilder).append(delta.str("partial_json").orEmpty())
                    }
                }
                "message_delta" -> {
                    event.obj("delta")?.let { delta ->
                        stopReason = delta.str("stop_reason") ?: stopReason
                        refusalCategory = delta.obj("stop_details")?.str("category") ?: refusalCategory
                    }
                    usage = parseUsage(event.obj("usage"), usage)
                }
                "message_stop" -> finished = true
                "error" -> {
                    val error = event.obj("error")
                    throw HttpFailure(null, null, error, streamErrorType = error?.str("type") ?: "api_error")
                }
            }
        }
        if (!finished) throw IOException("The response stream ended early")
        val content = blocks.map { (index, block) ->
            when (block.str("type")) {
                "text" -> JsonObject(block + ("text" to kotlinx.serialization.json.JsonPrimitive(text[index].toString())))
                "tool_use" -> {
                    val input = runCatching { lenientJson.parseToJsonElement(text[index].toString().ifBlank { "{}" }) }
                        .getOrElse { throw AiException(AiErrorKind.BAD_RESPONSE, "Claude sent a response that could not be read.", cause = it) }
                    JsonObject(block + ("input" to input))
                }
                else -> block
            }
        }
        return ClaudeMessage(id, model, stopReason, refusalCategory, content, usage)
    }

    companion object {
        const val API_VERSION = "2026-10-21"

        /** Lets a request the model's safety classifier declines be re-run on Anthropic's recommended fallback model. */
        const val FALLBACK_BETA = "server-side-fallback-2026-07-01"

        /** Models that support `fallbacks`; Haiku does not, and older models never refuse this way. */
        val MODELS_WITH_SERVER_FALLBACK = setOf(
            "claude-opus-5-5", "claude-opus-5", "claude-sonnet-5-5", "claude-fable-5-2", "claude-fable-5-1",
        )

        private const val SPEND_LIMIT_CODE = "enforced_spend_limit_reached"
        private const val BASE_BACKOFF_MS = 1_000L
        private const val MAX_RETRY_AFTER_MS = 60_000L
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
        private val EPHEMERAL = buildJsonObject { put("type", "ephemeral") }
        private val lenientJson = Json { ignoreUnknownKeys = true; isLenient = true }

        /**
         * The production HTTP client. A non-streaming answer arrives in one piece after the model
         * has finished, so the read timeout has to cover the whole generation.
         */
        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(3, TimeUnit.MINUTES)
            .readTimeout(5, TimeUnit.MINUTES)
            .callTimeout(12, TimeUnit.MINUTES)
            .retryOnConnectionFailure(true)
            .build()
    }
}
