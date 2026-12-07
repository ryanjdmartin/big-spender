package com.publabs.bigspender.ai

/** Why a Claude call failed, so the UI can pick an icon / action without parsing text. */
enum class AiErrorKind {
    /** The API key was rejected (401) or lacks permission (403). */
    AUTH,

    /** Billing problem on the Anthropic account (402), or its monthly spend cap was reached. */
    BILLING,

    /** The configured model name does not exist or is not available to this key (404). */
    MODEL_NOT_FOUND,

    /** Still rate limited after retrying (429). */
    RATE_LIMITED,

    /** Anthropic is overloaded or failing after retrying (5xx, 529). */
    OVERLOADED,

    /** No connection, or the request timed out. */
    NETWORK,

    /** The document or request is too big to send (413, or caught before sending). */
    TOO_LARGE,

    /** The API rejected the request (400). A bug or an unsupported model setting. */
    INVALID_REQUEST,

    /** The model declined to answer. */
    REFUSED,

    /** The answer was cut off at the output limit. */
    TRUNCATED,

    /** The answer could not be understood. */
    BAD_RESPONSE,
}

/**
 * Any failure of a Claude feature other than a missing key ([AiNotConfiguredException]).
 * [message] is a complete sentence that can be shown to the user as is; it never contains the key.
 */
class AiException(
    val kind: AiErrorKind,
    message: String,
    val httpStatus: Int? = null,
    /** Anthropic's request id, worth showing in small print for support. */
    val requestId: String? = null,
    cause: Throwable? = null,
) : Exception(message, cause) {
    override val message: String get() = super.message.orEmpty()
}
