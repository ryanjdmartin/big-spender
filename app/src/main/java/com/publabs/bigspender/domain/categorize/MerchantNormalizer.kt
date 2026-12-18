package com.publabs.bigspender.domain.categorize

/**
 * @property display cleaned merchant name for the UI ("Bulk Barn").
 * @property key lower-case key for the merchant index ("bulk barn"): letters, digits and `&` only,
 *   single spaces. Two descriptors for the same merchant should produce the same key.
 */
data class NormalizedMerchant(val display: String, val key: String)

/**
 * Turns a bank descriptor into a display name and a merchant-index key by removing the noise
 * banks add: payment-processor prefixes ("SP ", "SQ *"), store numbers ("#497"), trailing
 * city / province ("GUELPH ON"), reference codes ("***UGk", "Z7J2Q5", Amazon order suffixes) and
 * bank suffixes ("BPY", "PAY").
 *
 * Heuristic by nature: it only has to be stable (same merchant -> same key) and readable. The raw
 * descriptor is always kept on the transaction, and rules match against the raw text, not this.
 */
object MerchantNormalizer {

    fun normalize(rawDescription: String): NormalizedMerchant {
        val collapsed = rawDescription.trim().replace(WHITESPACE, " ")
        if (collapsed.isEmpty()) return NormalizedMerchant("", "")

        // Amazon marketplace: the order id follows with or without an asterisk ("CA*BB49..", "Cabb49..").
        if (AMZN_MKTP.containsMatchIn(collapsed)) return NormalizedMerchant("Amzn Mktp", "amzn mktp")

        processorCode(collapsed)?.let { return it }

        var s = collapsed
        s = stripPrefixes(s)
        s = stripAsteriskReferences(s)

        val storeNumber = STORE_NUMBER.find(s)
        if (storeNumber != null) {
            val before = s.substring(0, storeNumber.range.first).trim()
            // Whatever follows a store number is the location.
            s = before.ifEmpty { s.removeRange(storeNumber.range).trim() }
        } else {
            s = stripLocationSuffix(s)
        }

        s = stripTrailingNoise(s)
        s = s.trim().trim('-', ',', '/', '*').trim().replace(WHITESPACE, " ")
        if (s.isEmpty()) s = collapsed

        return NormalizedMerchant(display = toDisplay(s), key = keyOf(s))
    }

    /**
     * "PAYPAL * TFSAR8UJ": a payment processor followed by nothing but a code. The code is the
     * processor's own name for the merchant and repeats on every purchase from it, so it is kept
     * ("PayPal TFSAR8UJ"): dropping it would merge every such merchant into one "PayPal", and
     * dropping the processor would leave a meaningless name. Null for any other descriptor.
     */
    fun processorCode(rawDescription: String): NormalizedMerchant? {
        val collapsed = rawDescription.trim().replace(WHITESPACE, " ")
        val m = PROCESSOR_PREFIX.find(collapsed) ?: return null
        val rest = collapsed.substring(m.range.last + 1).trim()
        if (' ' in rest || !looksLikeReference(rest)) return null
        val processor = when (m.value.trim().trimEnd('*').trim().uppercase()) {
            "SQ" -> "Square"
            "TST" -> "Toast"
            else -> "PayPal"
        }
        val code = rest.uppercase()
        return NormalizedMerchant(display = "$processor $code", key = keyOf("$processor $code"))
    }

    /** Names an earlier build gave such a descriptor: the processor alone, or the code alone. */
    fun staleProcessorKeys(current: NormalizedMerchant): Set<String> {
        val (processor, code) = current.key.split(' ', limit = 2).let { it.first() to it.last() }
        return setOf(processor, code)
    }

    /** The index key for an already clean merchant name (e.g. one the user typed). */
    fun keyOf(name: String): String =
        name.lowercase()
            .replace("'", "")
            .replace("’", "")
            .replace(NON_KEY_CHARS, " ")
            .replace(WHITESPACE, " ")
            .trim()

    private fun stripPrefixes(input: String): String {
        var s = input
        PROCESSOR_PREFIX.find(s)?.let { m ->
            val rest = s.substring(m.range.last + 1).trim()
            if (rest.isNotEmpty()) s = rest
        }
        // Shopify descriptors: upper-case "SP " followed by the shop name.
        if (s.startsWith("SP ") && s.length > 3) s = s.substring(3).trim()
        GENERIC_PREFIX.find(s)?.let { m ->
            val rest = s.substring(m.range.last + 1).trim()
            if (rest.isNotEmpty()) s = rest
        }
        return s
    }

    private fun stripAsteriskReferences(input: String): String {
        // Stand-alone reference tokens: " ***UGk", " *TRIP".
        var s = input.replace(STANDALONE_ASTERISK_TOKEN, " ")
        // "NAME*REF": drop the tail when it looks like a reference, otherwise it is a separator.
        s = ATTACHED_ASTERISK.replace(s) { m ->
            val tail = m.groupValues[1]
            if (tail.isEmpty() || tail.any(Char::isDigit)) "" else " $tail"
        }
        return s.replace(WHITESPACE, " ").trim()
    }

    private fun stripLocationSuffix(input: String): String {
        val tokens = input.split(' ').toMutableList()
        if (tokens.size < 3) return input
        val last = tokens.last()
        // Province codes are only trusted in upper case, so "... move on" is left alone.
        if (last !in PROVINCES) return input
        tokens.removeAt(tokens.lastIndex)

        val upper = tokens.map { it.uppercase() }
        val cityLength = (3 downTo 2).firstOrNull { n ->
            tokens.size > n && upper.takeLast(n).joinToString(" ") in MULTI_WORD_CITIES
        } ?: 1
        val city = upper.takeLast(cityLength)
        repeat(cityLength) { tokens.removeAt(tokens.lastIndex) }
        // Some descriptors repeat the city ("GUELPH GUELPH ON").
        if (cityLength == 1 && tokens.size > 1 && tokens.last().uppercase() == city.single()) {
            tokens.removeAt(tokens.lastIndex)
        }
        return tokens.joinToString(" ")
    }

    private fun stripTrailingNoise(input: String): String {
        val tokens = input.split(' ').filter { it.isNotEmpty() }.toMutableList()
        while (tokens.size > 1 && looksLikeReference(tokens.last())) tokens.removeAt(tokens.lastIndex)
        if (tokens.size > 1 && tokens.last() in BANK_SUFFIXES &&
            tokens[tokens.lastIndex - 1].uppercase() !in WALLET_BRANDS
        ) {
            tokens.removeAt(tokens.lastIndex)
        }
        return tokens.joinToString(" ")
    }

    private fun looksLikeReference(token: String): Boolean {
        if (!token.all(Char::isLetterOrDigit)) return false
        val digits = token.count(Char::isDigit)
        return when {
            digits == token.length -> token.length >= 6
            digits > 0 -> token.length >= 5
            else -> false
        }
    }

    private fun toDisplay(s: String): String {
        val hasLower = s.any(Char::isLowerCase)
        val hasUpper = s.any(Char::isUpperCase)
        if (hasLower && hasUpper) return s
        return s.split(' ').joinToString(" ") { token ->
            if (token.uppercase() in ACRONYMS) {
                token.uppercase()
            } else {
                WORD_START.replace(token.lowercase()) { m -> m.groupValues[1] + m.groupValues[2].uppercase() }
            }
        }
    }

    private val WHITESPACE = Regex("\\s+")
    private val NON_KEY_CHARS = Regex("[^a-z0-9&]+")
    private val AMZN_MKTP = Regex("^amzn\\s*mktp\\b", RegexOption.IGNORE_CASE)
    private val PROCESSOR_PREFIX = Regex("^(?:SQ|TST|PP|PAYPAL)\\s*\\*\\s*", RegexOption.IGNORE_CASE)
    private val GENERIC_PREFIX = Regex("^(?:miscellaneous|misc\\.?)\\s+payment\\s+", RegexOption.IGNORE_CASE)
    private val STANDALONE_ASTERISK_TOKEN = Regex("(?:^|\\s)\\*+\\S*")
    private val ATTACHED_ASTERISK = Regex("\\*+(\\S*)")
    private val STORE_NUMBER = Regex("#\\s*\\d+")
    private val WORD_START = Regex("(^|[^\\p{L}'’.])(\\p{L})")

    private val PROVINCES = setOf("ON", "QC", "BC", "AB", "MB", "SK", "NS", "NB", "NL", "PE", "YT", "NT", "NU")
    private val MULTI_WORD_CITIES = setOf(
        "NORTH YORK", "RICHMOND HILL", "ST CATHARINES", "NIAGARA FALLS", "THUNDER BAY", "NORTH BAY",
        "OWEN SOUND", "ST THOMAS", "FORT ERIE", "NEW HAMBURG", "ST JACOBS", "ST MARYS", "PORT ELGIN",
        "WASAGA BEACH", "SAULT STE MARIE", "NIAGARA ON THE LAKE", "QUEBEC CITY", "NORTH VANCOUVER",
        "ST JOHNS", "RED DEER",
    )
    private val BANK_SUFFIXES = setOf("BPY", "PAY", "MSP")
    private val WALLET_BRANDS = setOf("APPLE", "GOOGLE", "SAMSUNG")
    private val ACRONYMS = setOf(
        "BMO", "TD", "CIBC", "RBC", "MC", "ATM", "LCBO", "IGA", "KFC", "A&W", "M&M", "CAA", "UPS", "DQ",
        "CRA", "GST", "HST", "USA", "CDN", "LLC",
    )
}
