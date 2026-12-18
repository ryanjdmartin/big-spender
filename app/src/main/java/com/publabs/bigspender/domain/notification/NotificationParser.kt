package com.publabs.bigspender.domain.notification

import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.Institution

/** What a bank alert said. */
data class ParsedNotification(
    /** Positive cents. */
    val amountCents: Long,
    val direction: Direction,
    /** Merchant / payer as written in the alert, or null when the alert names none. */
    val merchant: String?,
    /** Last four digits of the card or account, when the alert shows them. */
    val last4: String? = null,
    /** Name of the [NotificationPattern] that matched ("heuristic" for the fallback). */
    val matchedBy: String = "",
)

/**
 * One alert shape. [regex] must define the named group `amount` and may define `merchant` and
 * `last4`. Use the placeholders `{amount}` and `{merchant}` in [of] to get the shared sub-patterns.
 */
class NotificationPattern(val name: String, val direction: Direction, val regex: Regex) {
    companion object {
        /** A dollar amount: "$45.67", "$1,234.56", "CA$12", "$ 9.50". */
        const val AMOUNT = "(?:CA|CAD|CDN|C)?\\s?\\$\\s?(?<amount>\\d{1,3}(?:,\\d{3})+(?:\\.\\d{1,2})?|\\d+(?:\\.\\d{1,2})?)"

        /** A merchant name: runs up to "on your card", "with your", "ending", sentence punctuation or the end. */
        const val MERCHANT = "(?<merchant>\\S.*?)" +
            "(?=\\s+(?:on\\s+(?:your|the|\\d|[A-Z][a-z]{2}\\w*\\.?\\s+\\d)|with\\s+(?:your|the|card)|using\\b|ending\\b|" +
            "was\\b|has\\b|is\\b|for\\s+your|to\\s+your|from\\s+your|card\\s+ending|at\\s+\\d{1,2}:)" +
            "|[.;,!]?\\s*$|[.;!]\\s|,\\s|\\s+-\\s|\\s*\\()"

        fun of(name: String, direction: Direction, template: String): NotificationPattern = NotificationPattern(
            name,
            direction,
            Regex(template.replace("{amount}", AMOUNT).replace("{merchant}", MERCHANT), RegexOption.IGNORE_CASE),
        )
    }
}

interface BankNotificationParser {
    /** The transaction a notification announces, or null when it is not a transaction alert. */
    fun parse(title: String, text: String): ParsedNotification?
}

/**
 * Regex-driven parser: specific [patterns] first (first match wins), then a keyword heuristic.
 * One-time codes are rejected outright; balance / statement / marketing alerts are rejected before
 * the heuristic gets to guess.
 *
 * Nobody has given this app real alert texts from these banks yet. The patterns cover plausible
 * English wordings and are meant to be extended: add a [NotificationPattern] to [GENERIC_PATTERNS]
 * or to an institution's list in [NotificationParsers], with a test for the new wording.
 */
class PatternNotificationParser(private val patterns: List<NotificationPattern>) : BankNotificationParser {

    override fun parse(title: String, text: String): ParsedNotification? {
        val body = listOf(title.trim(), text.trim()).filter { it.isNotEmpty() }.joinToString(". ")
            .replace(Regex("\\s+"), " ")
        if (body.isEmpty() || NEVER_A_TRANSACTION.containsMatchIn(body)) return null
        val last4 = LAST4.find(body)?.groupValues?.get(1)

        // The text alone first: the title is often just the bank's or the alert's name.
        for (source in listOf(text.trim().replace(Regex("\\s+"), " "), body)) {
            for (pattern in patterns) {
                val match = pattern.regex.find(source) ?: continue
                val cents = parseCents(match.groups["amount"]?.value) ?: continue
                val merchant = runCatching { match.groups["merchant"]?.value }.getOrNull()?.let(::cleanMerchant)
                val ownLast4 = runCatching { match.groups["last4"]?.value }.getOrNull()
                return ParsedNotification(cents, pattern.direction, merchant, ownLast4 ?: last4, pattern.name)
            }
        }

        if (NOT_A_TRANSACTION.containsMatchIn(body)) return null
        return heuristic(body, last4)
    }

    private fun heuristic(body: String, last4: String?): ParsedNotification? {
        val cents = parseCents(AMOUNT_ONLY.find(body)?.groups?.get("amount")?.value) ?: return null
        // "credit card" / "debit card" are account names, not directions.
        val words = body.replace(CARD_NAMES, " ")
        val direction = when {
            INCOME_WORDS.containsMatchIn(words) -> Direction.INCOME
            EXPENSE_WORDS.containsMatchIn(words) -> Direction.EXPENSE
            else -> return null
        }
        val merchant = MERCHANT_AFTER_PREPOSITION.find(body)?.groups?.get("merchant")?.value?.let(::cleanMerchant)
        return ParsedNotification(cents, direction, merchant, last4, "heuristic")
    }

    companion object {
        private val NEVER_A_TRANSACTION = Regex(
            "verification code|security code|one[- ]time (?:pass|code|pin)|passcode|\\bOTP\\b|do not share|" +
                "never share|\\bcode\\s*(?:is|:)\\s*\\d{4,8}\\b|" +
                // Attempts that moved no money.
                "\\bdeclined\\b|was not (?:approved|completed|processed)|unsuccessful|could not be (?:completed|processed)",
            RegexOption.IGNORE_CASE,
        )
        private val NOT_A_TRANSACTION = Regex(
            "\\bbalance\\b|available credit|credit limit|payment (?:is )?due|\\bis due\\b|\\bdue (?:in|on|by)\\b|minimum payment|statement|e-?bill|" +
                "bill (?:is )?(?:due|ready)|reminder|\\boffer\\b|pre-?approved|limited time|\\bearn\\b|\\bwin\\b|" +
                "\\bapply\\b|interest rate|sign(?:ed)?[- ]in|log(?:ged)?[- ]in|password|new device|" +
                "\\bbudget\\b|insights?",
            RegexOption.IGNORE_CASE,
        )
        private val LAST4 = Regex(
            "(?:ending(?:\\s+in)?|\\*{2,}|x{2,}|•{2,}|\\.{3,})\\s*(\\d{4})(?!\\d)",
            RegexOption.IGNORE_CASE,
        )
        private val AMOUNT_ONLY = Regex(NotificationPattern.AMOUNT, RegexOption.IGNORE_CASE)
        private val CARD_NAMES = Regex("\\b(?:credit|debit)\\s+card\\b|\\bline of credit\\b", RegexOption.IGNORE_CASE)
        private val INCOME_WORDS = Regex(
            "\\b(?:deposit(?:ed)?|credit(?:ed)?|refund(?:ed)?|received|reversal|reversed|payroll|cash ?back)\\b",
            RegexOption.IGNORE_CASE,
        )
        private val EXPENSE_WORDS = Regex(
            "\\b(?:purchase[ds]?|spent|charged?|withdraw(?:al|n)|debit(?:ed)?|paid|payment|pre-?authori[sz](?:ed|ation)|" +
                "transaction|sent|bought)\\b",
            RegexOption.IGNORE_CASE,
        )
        private val MERCHANT_AFTER_PREPOSITION = Regex(
            "(?<![\\w$])(?:at|from|to|@)\\s+(?!your\\b|the\\b|\\d{1,2}:)${NotificationPattern.MERCHANT}",
            RegexOption.IGNORE_CASE,
        )

        /** Wordings any bank might use; tried after an institution's own patterns. */
        val GENERIC_PATTERNS: List<NotificationPattern> = listOf(
            // "A refund of $20.00 from AMAZON.CA was credited to your card"
            NotificationPattern.of(
                "refund-of-amount", Direction.INCOME,
                "\\b(?:refund|credit|deposit|reversal|e-?transfer)\\s+(?:of|for)\\s+{amount}(?:\\b.*?\\bfrom\\s+(?!your\\b){merchant})?",
            ),
            // "$20.00 was refunded by / deposited ... from EMPLOYER INC"
            NotificationPattern.of(
                "amount-was-credited", Direction.INCOME,
                "{amount}\\s+(?:was\\s+|has\\s+been\\s+|were\\s+)?(?:deposited|credited|refunded|received)" +
                    "(?:\\b.*?\\b(?:from|by)\\s+(?!your\\b){merchant})?",
            ),
            // "You received $50.00 from JANE DOE"
            NotificationPattern.of(
                "you-received", Direction.INCOME,
                "\\breceived\\s+(?:an?\\s+)?(?:e-?transfer\\s+(?:of|for)\\s+)?{amount}(?:\\s+from\\s+(?!your\\b){merchant})?",
            ),
            // "A purchase of $45.67 was made at FARM BOY #36 on your card ending in 1234"
            NotificationPattern.of(
                "purchase-of-amount-at", Direction.EXPENSE,
                "\\b(?:purchase|transaction|charge|payment|pre-?authori[sz]ation|pre-?authori[sz]ed\\s+\\w+|withdrawal|debit)\\s+" +
                    "(?:of|for)\\s+{amount}\\b.*?(?<![\\w$])(?:at|to|@)\\s+(?!your\\b|the\\s+amount){merchant}",
            ),
            // "You spent $12.50 at TIM HORTONS #1234" / "You paid $80.00 to HYDRO"
            NotificationPattern.of(
                "you-spent-at", Direction.EXPENSE,
                "\\b(?:spent|paid|charged|withdrew|sent)\\s+{amount}\\s+(?:at|to|@|from)\\s+(?!your\\b){merchant}",
            ),
            // "$45.67 was spent at FARM BOY" / "$45.67 purchase at FARM BOY" / "$200.00 was withdrawn from ATM 123"
            NotificationPattern.of(
                "amount-spent-at", Direction.EXPENSE,
                "{amount}\\s+(?:was\\s+|has\\s+been\\s+)?(?:spent|charged|purchase[ds]?|transaction|withdrawn|withdrawal|debited)" +
                    "\\b.*?(?<![\\w$])(?:at|to|@|from)\\s+(?!your\\b){merchant}",
            ),
            // "FARM BOY #36: $45.67 purchase" / "Purchase: $45.67 - FARM BOY #36"
            NotificationPattern.of(
                "purchase-colon-amount-dash-merchant", Direction.EXPENSE,
                "\\b(?:purchase|transaction|charge)[:\\s]+{amount}\\s+-\\s+{merchant}",
            ),
        )

        internal fun parseCents(text: String?): Long? {
            val clean = text?.replace(",", "")?.trim().orEmpty()
            if (clean.isEmpty()) return null
            val parts = clean.split('.')
            val dollars = parts[0].toLongOrNull() ?: return null
            val cents = when (val frac = parts.getOrNull(1).orEmpty()) {
                "" -> 0L
                else -> frac.padEnd(2, '0').take(2).toLongOrNull() ?: return null
            }
            val total = dollars * 100 + cents
            return total.takeIf { it > 0 && it < MAX_CENTS }
        }

        private const val MAX_CENTS = 100_000_000L // $1M: anything larger is not a card alert

        internal fun cleanMerchant(raw: String): String? =
            raw.trim().trim('.', ',', ';', ':', '-', '"', '\'', '!').trim().takeIf { it.length >= 2 && it.any(Char::isLetter) }
    }
}

/**
 * Parser per institution. Each bank has its own pattern list (empty until a real alert is seen) that is tried before
 * the generic wordings: when real alert texts are collected in `captured_notifications`, add the
 * exact shapes there.
 */
object NotificationParsers {
    /**
     * CIBC card alerts have no verb, just card name, last four digits, merchant and amount:
     * "CIBC Dividend Visa Card, 1234 SOME MERCHANT $35.12" (seen on a real phone, December 2026).
     * A refund or a released hold is the same line ending in "credit":
     * "CIBC Dividend Visa Card, 1234 SOME GAS BAR $250.00 credit" (also seen, December 2026).
     * The form with a minus sign has not been seen; it is kept as a guess.
     */
    val CIBC_PATTERNS: List<NotificationPattern> = listOf(
        NotificationPattern.of(
            "cibc-card-credit", Direction.INCOME,
            "^CIBC\\b[^,]*,\\s*(?<last4>\\d{4})\\s+(?<merchant>\\S.*?)\\s+{amount}\\s+credit\\s*$",
        ),
        NotificationPattern.of(
            "cibc-card-credit-minus", Direction.INCOME,
            "^CIBC\\b[^,]*,\\s*(?<last4>\\d{4})\\s+(?<merchant>\\S.*?)\\s+-\\s?{amount}\\s*$",
        ),
        NotificationPattern.of(
            "cibc-card-purchase", Direction.EXPENSE,
            "^CIBC\\b[^,]*,\\s*(?<last4>\\d{4})\\s+(?<merchant>\\S.*?)\\s+{amount}\\s*$",
        ),
    )
    val BMO_PATTERNS: List<NotificationPattern> = emptyList()
    val TD_PATTERNS: List<NotificationPattern> = emptyList()
    val SCOTIABANK_PATTERNS: List<NotificationPattern> = emptyList()

    val generic: BankNotificationParser = PatternNotificationParser(PatternNotificationParser.GENERIC_PATTERNS)

    private val byInstitution: Map<Institution, BankNotificationParser> = mapOf(
        Institution.CIBC to CIBC_PATTERNS,
        Institution.BMO to BMO_PATTERNS,
        Institution.TD to TD_PATTERNS,
        Institution.SCOTIABANK to SCOTIABANK_PATTERNS,
    ).mapValues { (_, own) -> PatternNotificationParser(own + PatternNotificationParser.GENERIC_PATTERNS) }

    fun forInstitution(institution: Institution?): BankNotificationParser = byInstitution[institution] ?: generic

    fun parse(institution: Institution?, title: String, text: String): ParsedNotification? =
        forInstitution(institution).parse(title, text)
}
