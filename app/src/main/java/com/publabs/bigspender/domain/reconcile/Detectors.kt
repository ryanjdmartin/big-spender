package com.publabs.bigspender.domain.reconcile

import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.AccountType
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.Institution
import com.publabs.bigspender.data.model.LinkType
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs

/** Tunables for the detectors and the service. */
data class ReconciliationConfig(
    /** Links at or above this are applied without asking (status AUTO_APPLIED). */
    val autoApplyThreshold: Float = 0.85f,
    /** Links below this are not stored at all (unless Claude vouches for them). */
    val minSuggestConfidence: Float = 0.4f,
    val transferWindowDays: Long = 4,
    val cardPaymentWindowDays: Long = 7,
    val reimbursementWindowDays: Long = 60,
    val refundWindowDays: Long = 90,
    val repaymentWindowDays: Long = 14,
    /** Lower-case substrings that mark an inflow as coming from an insurer / benefits payer. */
    val reimbursementKeywords: List<String> = DEFAULT_REIMBURSEMENT_KEYWORDS,
    /** Lower-case substrings that mark a category name or a descriptor as health-like. */
    val healthKeywords: List<String> = DEFAULT_HEALTH_KEYWORDS,
) {
    /** How far before / after a date range the service must load transactions. */
    val lookaroundDays: Long
        get() = maxOf(transferWindowDays, cardPaymentWindowDays, reimbursementWindowDays, refundWindowDays, repaymentWindowDays)

    companion object {
        val DEFAULT_REIMBURSEMENT_KEYWORDS = listOf(
            "manulife", "sun life", "sunlife", "canada life", "green shield", "greenshield", "blue cross",
            "desjardins ins", "claim",
        )
        val DEFAULT_HEALTH_KEYWORDS = listOf(
            "health", "dental", "dentist", "medical", "vision", "optom", "optic", "eye", "physio", "massage",
            "chiro", "pharma", "prescription", "drug", "therap", "clinic", "orthodont", "psych", "naturopath",
        )
    }
}

/** A link a detector proposes. One id means a single-leg card payment (the other leg is not imported yet). */
data class ProposedLink(
    val type: LinkType,
    val transactionIds: List<String>,
    /** 0..1. */
    val confidence: Float,
    /** Shown to the user in the reconciliation inbox and the log. */
    val reason: String,
)

class DetectionContext(
    /** The household's own accounts by id. Transactions of unknown accounts are ignored. */
    val accounts: Map<String, Account>,
    val healthSubcategoryIds: Set<String> = emptySet(),
    val incomeSubcategoryIds: Set<String> = emptySet(),
    val config: ReconciliationConfig = ReconciliationConfig(),
    /** Transactions that already sit in a single-leg card-payment link (waiting for their other leg). */
    val singleLegIds: Set<String> = emptySet(),
    /** True when the user rejected or undid a link between exactly these transactions before. */
    val isRejected: (Set<String>) -> Boolean = { false },
    /** Also emit very-low-confidence e-transfer repayment candidates for Claude to judge. */
    val includeAiOnlyCandidates: Boolean = false,
)

interface ReconciliationDetector {
    /** Pure: proposes links among [transactions]; a transaction appears in at most one proposal. */
    fun detect(transactions: List<Transaction>, context: DetectionContext): List<ProposedLink>
}

internal fun money(cents: Long): String = String.format(Locale.CANADA, "$%,d.%02d", cents / 100, cents % 100)

internal fun daysBetween(a: Transaction, b: Transaction): Long = abs(ChronoUnit.DAYS.between(a.date, b.date))

/** Runs every detector in priority order; a transaction used by one is not offered to the next. */
object ReconciliationDetectors {
    val ALL: List<ReconciliationDetector> = listOf(
        CardPaymentDetector, InternalTransferDetector, RefundDetector, FeeRebateDetector, ReimbursementDetector, RepaymentCandidateDetector,
    )

    fun detectAll(
        transactions: List<Transaction>,
        context: DetectionContext,
        detectors: List<ReconciliationDetector> = ALL,
    ): List<ProposedLink> {
        var remaining = transactions.filter { !it.deleted && !it.excluded && it.accountId in context.accounts }
            .sortedWith(compareBy<Transaction> { it.date }.thenBy { it.id })
        val out = ArrayList<ProposedLink>()
        for (detector in detectors) {
            val found = detector.detect(remaining, context)
            if (found.isEmpty()) continue
            out += found
            val used = found.flatMapTo(HashSet()) { it.transactionIds }
            remaining = remaining.filter { it.id !in used }
        }
        return out
    }
}

/**
 * A payment from a bank account to one of the household's credit cards. The card's purchases are
 * tracked one by one, so the lump payment must count neither as spending nor as income.
 */
object CardPaymentDetector : ReconciliationDetector {
    const val PAIR_CONFIDENCE = 0.95f
    const val PAIR_WEAK_CONFIDENCE = 0.88f
    const val SINGLE_LEG_CONFIDENCE = 0.86f
    const val UNTRACKED_CARD_CONFIDENCE = 0.5f

    /** What a bank-account descriptor says about the card being paid. */
    data class CardDescriptor(val institution: Institution?, val otherIssuer: Boolean, val network: String?)

    private val TRACKED_ISSUERS: Map<Institution, Regex> = mapOf(
        Institution.BMO to Regex("\\bBMO\\b|BANK OF MONTREAL"),
        Institution.CIBC to Regex("\\bCIBC\\b"),
        Institution.TD to Regex("\\bTD\\b"),
        Institution.SCOTIABANK to Regex("\\bSCOTIA(BANK)?\\b"),
    )
    private val OTHER_ISSUERS = Regex(
        "\\b(RBC|ROYAL BANK|TANGERINE|PC FINANCIAL|PRESIDENT'?S CHOICE|CAPITAL ONE|AMEX|AMERICAN EXPRESS|" +
            "ROGERS BANK|MBNA|DESJARDINS|NATIONAL BANK|HSBC|CANADIAN TIRE|TRIANGLE|WALMART REWARDS|NEO FINANCIAL)\\b",
    )
    private val CARD_WORDS = Regex("\\b(MC|M/C|MASTERCARD|MASTER CARD|VISA|CARD|CARDS|CARD PRODUCTS|CREDIT CARD|AMEX)\\b")
    private val STANDALONE = Regex("\\b(CARD PRODUCTS|MASTERCARD|MASTER CARD|CREDIT CARD|AMEX|AMERICAN EXPRESS|MBNA|VISA)\\b")
    private val MASTERCARD = Regex("\\b(MC|M/C|MASTERCARD|MASTER CARD)\\b")
    private val VISA = Regex("\\bVISA\\b")
    /** Descriptors of debit purchases, which mention card networks without being card payments. */
    private val PURCHASE_WORDS = Regex("\\b(VISA DEBIT|DEBIT CARD|POS|PURCHASE|INTERAC|ATM|WITHDRAWAL|RETAIL)\\b")
    private val CARD_SIDE_PAYMENT = Regex("\\bPAYMENT\\b|\\bPAIEMENT\\b|\\bPYMT\\b|\\bPMT\\b|THANK YOU|\\bMERCI\\b")
    /**
     * A card statement can name a payment by the bank it came from and nothing else (CIBC shows
     * "TD CANADA TRUST TORONTO"). Only ever checked against credits on a card, and only the start
     * of the descriptor with the bank's full name counts: an alert or a shop can mention "CIBC".
     */
    private val PAYING_BANK = Regex(
        "^\\W*((TD )?CANADA TRUST|TD BANK|(RBC )?ROYAL BANK|(BMO )?BANK OF MONTREAL|SCOTIABANK|BANK OF NOVA SCOTIA|" +
            "TANGERINE|SIMPLII|DESJARDINS|NATIONAL BANK|BANQUE NATIONALE|EQ BANK)\\b",
    )
    private val BILL_PAY_WORDS = Regex("\\b(BILL PAY(MENT)?|PAYMENT|PYMT|PMT|PAY|TRANSFER|TFR|XFER)\\b")

    /** Reads a bank-account descriptor such as "BMO MC Z7J2Q5" or "CIBC CARD PRODUCTS"; null when it names no card. */
    fun describe(rawDescription: String): CardDescriptor? {
        val text = rawDescription.uppercase()
        if (PURCHASE_WORDS.containsMatchIn(text)) return null
        val institution = TRACKED_ISSUERS.entries.firstOrNull { it.value.containsMatchIn(text) }?.key
        val other = institution == null && OTHER_ISSUERS.containsMatchIn(text)
        val namesCard = if (institution != null || other) {
            CARD_WORDS.containsMatchIn(text) || STANDALONE.containsMatchIn(text)
        } else {
            STANDALONE.containsMatchIn(text)
        }
        if (!namesCard) return null
        val network = when {
            MASTERCARD.containsMatchIn(text) -> "mastercard"
            VISA.containsMatchIn(text) -> "visa"
            else -> null
        }
        return CardDescriptor(institution, other, network)
    }

    /**
     * True for the credit that a payment leaves on the card's own statement: "PAYMENT THANK YOU", or
     * just the name of the bank that paid. Only meaningful for a credit on a card.
     */
    fun isCardSidePayment(rawDescription: String): Boolean =
        rawDescription.uppercase().let { CARD_SIDE_PAYMENT.containsMatchIn(it) || PAYING_BANK.containsMatchIn(it) }

    private fun isBank(account: Account?) = account?.type == AccountType.CHEQUING || account?.type == AccountType.SAVINGS
    private fun isCard(account: Account?) = account?.type == AccountType.CREDIT_CARD

    /** The household cards a descriptor can mean; empty when it names a card that is not tracked. */
    private fun cardsFor(descriptor: CardDescriptor, context: DetectionContext): List<Account> {
        val cards = context.accounts.values.filter { isCard(it) && !it.deleted }
        if (descriptor.otherIssuer) return emptyList()
        if (descriptor.institution != null) return cards.filter { it.institution == descriptor.institution }
        if (descriptor.network != null) {
            val named = cards.filter { card ->
                val name = card.name.uppercase()
                if (descriptor.network == "visa") VISA.containsMatchIn(name) else MASTERCARD.containsMatchIn(name)
            }
            if (named.isNotEmpty()) return named
        }
        return cards
    }

    override fun detect(transactions: List<Transaction>, context: DetectionContext): List<ProposedLink> {
        val window = context.config.cardPaymentWindowDays
        val out = ArrayList<ProposedLink>()
        val used = HashSet<String>()
        val cardCredits = transactions.filter { it.direction == Direction.INCOME && isCard(context.accounts[it.accountId]) }

        // 1. Bank-account outflows whose descriptor names a card.
        val bankOutflows = transactions.filter { it.direction == Direction.EXPENSE && isBank(context.accounts[it.accountId]) }
        for (payment in bankOutflows) {
            val descriptor = describe(payment.rawDescription) ?: continue
            val cards = cardsFor(descriptor, context)
            val cardIds = cards.mapTo(HashSet()) { it.id }
            val bank = context.accounts.getValue(payment.accountId)
            val credit = cardCredits
                .filter {
                    it.id !in used && it.accountId in cardIds && it.amountCents == payment.amountCents &&
                        daysBetween(it, payment) <= window && !context.isRejected(setOf(payment.id, it.id))
                }
                .minWithOrNull(compareBy<Transaction> { daysBetween(it, payment) }.thenBy { it.id })
            if (credit != null) {
                val card = context.accounts.getValue(credit.accountId)
                val strong = descriptor.institution != null || isCardSidePayment(credit.rawDescription)
                used += payment.id
                used += credit.id
                out += ProposedLink(
                    LinkType.CARD_PAYMENT,
                    listOf(payment.id, credit.id),
                    if (strong) PAIR_CONFIDENCE else PAIR_WEAK_CONFIDENCE,
                    "Card payment: ${money(payment.amountCents)} left ${bank.name} (\"${payment.rawDescription}\") on " +
                        "${payment.date} and the same amount was credited to ${card.name} on ${credit.date}.",
                )
            } else if (payment.id !in context.singleLegIds && !context.isRejected(setOf(payment.id))) {
                used += payment.id
                out += if (cards.isNotEmpty()) {
                    ProposedLink(
                        LinkType.CARD_PAYMENT,
                        listOf(payment.id),
                        SINGLE_LEG_CONFIDENCE,
                        "Card payment: \"${payment.rawDescription}\" (${money(payment.amountCents)} from ${bank.name}) " +
                            "pays ${cards.joinToString(" or ") { it.name }}. The card's side has not been imported yet; " +
                            "its purchases are counted individually, so this payment is left out of spending.",
                    )
                } else {
                    ProposedLink(
                        LinkType.CARD_PAYMENT,
                        listOf(payment.id),
                        UNTRACKED_CARD_CONFIDENCE,
                        "\"${payment.rawDescription}\" (${money(payment.amountCents)} from ${bank.name}) looks like a " +
                            "payment to a credit card that is not one of your accounts. Confirm only if that card's " +
                            "purchases are tracked some other way; otherwise this payment is your spending.",
                    )
                }
            }
        }

        // 2. Payment credits on a card with no descriptor match on the bank side.
        for (credit in cardCredits) {
            if (credit.id in used || !isCardSidePayment(credit.rawDescription)) continue
            val card = context.accounts.getValue(credit.accountId)
            val payment = bankOutflows
                .filter {
                    it.id !in used && it.amountCents == credit.amountCents && daysBetween(it, credit) <= window &&
                        !PURCHASE_WORDS.containsMatchIn(it.rawDescription.uppercase()) &&
                        !context.isRejected(setOf(it.id, credit.id))
                }
                .minWithOrNull(compareBy<Transaction> { daysBetween(it, credit) }.thenBy { it.id })
            if (payment != null) {
                val bank = context.accounts.getValue(payment.accountId)
                val worded = BILL_PAY_WORDS.containsMatchIn(payment.rawDescription.uppercase())
                used += payment.id
                used += credit.id
                out += ProposedLink(
                    LinkType.CARD_PAYMENT,
                    listOf(payment.id, credit.id),
                    if (worded) 0.93f else PAIR_WEAK_CONFIDENCE,
                    "Card payment: ${card.name} shows \"${credit.rawDescription}\" for ${money(credit.amountCents)} on " +
                        "${credit.date}, and ${bank.name} paid out the same amount on ${payment.date} " +
                        "(\"${payment.rawDescription}\").",
                )
            } else if (credit.id !in context.singleLegIds && !context.isRejected(setOf(credit.id))) {
                used += credit.id
                out += ProposedLink(
                    LinkType.CARD_PAYMENT,
                    listOf(credit.id),
                    SINGLE_LEG_CONFIDENCE,
                    "Card payment: \"${credit.rawDescription}\" (${money(credit.amountCents)}) on ${card.name} is a " +
                        "payment towards the card, not income. The bank account it came from has not been imported yet.",
                )
            }
        }
        return out
    }
}

/** Money moved between two of the household's own (non-card) accounts. */
object InternalTransferDetector : ReconciliationDetector {
    private val TRANSFER_WORDS = Regex("\\b(TRANSFER|TFR|XFER|TRSF|VIREMENT)\\b")
    private val E_TRANSFER = Regex("E-?\\s?TRANSFER|E-?TFR|\\bINTERAC\\b")

    private fun wordScore(t: Transaction): Float {
        val text = t.rawDescription.uppercase()
        return when {
            E_TRANSFER.containsMatchIn(text) -> 0.05f
            TRANSFER_WORDS.containsMatchIn(text) -> 0.15f
            else -> 0f
        }
    }

    override fun detect(transactions: List<Transaction>, context: DetectionContext): List<ProposedLink> {
        val window = context.config.transferWindowDays
        fun eligible(t: Transaction): Boolean {
            val account = context.accounts[t.accountId] ?: return false
            return account.type != AccountType.CREDIT_CARD && t.id !in context.singleLegIds
        }
        val outflows = transactions.filter { it.direction == Direction.EXPENSE && eligible(it) }
        val inflows = transactions.filter { it.direction == Direction.INCOME && eligible(it) }
        fun compatible(o: Transaction, i: Transaction) =
            o.accountId != i.accountId && o.amountCents == i.amountCents && daysBetween(o, i) <= window &&
                !context.isRejected(setOf(o.id, i.id))

        class Pair(val o: Transaction, val i: Transaction)

        val pairs = outflows.flatMap { o -> inflows.filter { compatible(o, it) }.map { Pair(o, it) } }
            .sortedWith(compareBy<Pair> { daysBetween(it.o, it.i) }.thenBy { it.o.date }.thenBy { it.o.id }.thenBy { it.i.id })
        val used = HashSet<String>()
        val out = ArrayList<ProposedLink>()
        for (p in pairs) {
            if (p.o.id in used || p.i.id in used) continue
            used += p.o.id
            used += p.i.id
            val ambiguous = inflows.count { compatible(p.o, it) } > 1 || outflows.count { compatible(it, p.i) } > 1
            var confidence = 0.6f + wordScore(p.o) + wordScore(p.i)
            if (daysBetween(p.o, p.i) <= 1) confidence += 0.1f
            if (ambiguous) confidence -= 0.15f
            val from = context.accounts.getValue(p.o.accountId)
            val to = context.accounts.getValue(p.i.accountId)
            out += ProposedLink(
                LinkType.INTERNAL_TRANSFER,
                listOf(p.o.id, p.i.id),
                confidence.coerceIn(0f, 0.97f),
                "Transfer between your accounts: ${money(p.o.amountCents)} left ${from.name} on ${p.o.date} " +
                    "(\"${p.o.rawDescription}\") and arrived in ${to.name} on ${p.i.date} (\"${p.i.rawDescription}\").",
            )
        }
        return out
    }
}

/**
 * A credit from the merchant of an earlier purchase on the same credit card: a refund.
 * Bank accounts are left out on purpose: their descriptors are generic ("TRANSFER", "E-TRANSFER",
 * "DEPOSIT"), so "same merchant" means nothing there.
 */
object RefundDetector : ReconciliationDetector {
    const val EXACT_UNIQUE_CONFIDENCE = 0.9f
    const val EXACT_CONFIDENCE = 0.86f
    const val PARTIAL_CONFIDENCE = 0.7f

    override fun detect(transactions: List<Transaction>, context: DetectionContext): List<ProposedLink> {
        val window = context.config.refundWindowDays
        val used = HashSet<String>()
        val out = ArrayList<ProposedLink>()
        val expensesByKey = transactions
            .filter { it.direction == Direction.EXPENSE && it.normalizedMerchant.isNotBlank() }
            .groupBy { it.accountId to it.normalizedMerchant }
        val credits = transactions.filter {
            it.direction == Direction.INCOME && it.normalizedMerchant.isNotBlank() &&
                context.accounts[it.accountId]?.type == AccountType.CREDIT_CARD &&
                it.subcategoryId !in context.incomeSubcategoryIds && it.id !in context.singleLegIds &&
                !CardPaymentDetector.isCardSidePayment(it.rawDescription)
        }
        for (credit in credits) {
            val candidates = expensesByKey[credit.accountId to credit.normalizedMerchant].orEmpty().filter {
                it.id !in used && !it.date.isAfter(credit.date) && daysBetween(it, credit) <= window &&
                    it.amountCents >= credit.amountCents && !context.isRejected(setOf(it.id, credit.id))
            }
            if (candidates.isEmpty()) continue
            val exact = candidates.filter { it.amountCents == credit.amountCents }
            val pool = exact.ifEmpty { candidates }
            val purchase = pool.minWith(compareBy<Transaction> { daysBetween(it, credit) }.thenBy { it.id })
            val confidence = when {
                exact.size == 1 -> EXACT_UNIQUE_CONFIDENCE
                exact.isNotEmpty() -> EXACT_CONFIDENCE
                else -> PARTIAL_CONFIDENCE
            }
            used += purchase.id
            val account = context.accounts.getValue(credit.accountId)
            out += ProposedLink(
                LinkType.REIMBURSEMENT,
                listOf(purchase.id, credit.id),
                confidence,
                "Refund: ${credit.merchant.ifBlank { credit.rawDescription }} credited ${money(credit.amountCents)} to " +
                    "${account.name} on ${credit.date}, against the ${money(purchase.amountCents)} purchase on ${purchase.date}.",
            )
        }
        return out
    }
}

/**
 * A bank fee the bank gives straight back: the monthly account fee waived for keeping a minimum
 * balance ("MONTHLY ACCOUNT FEE" with "ACCT BAL REBATE" the same day), or a fee refunded a few days
 * later. Linked as a reimbursement, so the pair nets to nothing instead of showing as a fee and
 * as income. Only bank accounts, same account, and a rebate no larger than the fee.
 */
object FeeRebateDetector : ReconciliationDetector {
    const val EXACT_UNIQUE_CONFIDENCE = 0.92f
    const val EXACT_CONFIDENCE = 0.86f
    const val PARTIAL_CONFIDENCE = 0.6f
    const val WINDOW_DAYS = 5L

    private val REBATE = Regex("\\b(REBATE|REBATES|FEE WAIVER|FEE WAIVED|FEE REFUND|FEE REVERSAL|FEE REV)\\b", RegexOption.IGNORE_CASE)
    private val FEE = Regex("\\b(FEE|FEES|SERVICE CHARGE|SERVICE CHG|SVC CHG)\\b", RegexOption.IGNORE_CASE)

    fun isRebate(description: String): Boolean = REBATE.containsMatchIn(description)
    fun isFee(description: String): Boolean = FEE.containsMatchIn(description) && !isRebate(description)

    override fun detect(transactions: List<Transaction>, context: DetectionContext): List<ProposedLink> {
        fun onBankAccount(t: Transaction) = context.accounts[t.accountId]?.let { it.type != AccountType.CREDIT_CARD } == true
        val fees = transactions.filter { it.direction == Direction.EXPENSE && onBankAccount(it) && isFee(it.rawDescription) }
        val rebates = transactions.filter { it.direction == Direction.INCOME && onBankAccount(it) && isRebate(it.rawDescription) }
        val used = HashSet<String>()
        val out = ArrayList<ProposedLink>()
        for (rebate in rebates) {
            val candidates = fees.filter {
                it.id !in used && it.accountId == rebate.accountId && daysBetween(it, rebate) <= WINDOW_DAYS &&
                    it.amountCents >= rebate.amountCents && !context.isRejected(setOf(it.id, rebate.id))
            }
            if (candidates.isEmpty()) continue
            val exact = candidates.filter { it.amountCents == rebate.amountCents }
            val fee = exact.ifEmpty { candidates }.minWith(compareBy<Transaction> { daysBetween(it, rebate) }.thenBy { it.id })
            // Several equal fees near one rebate (two months imported at once never are: they are
            // a month apart) still pair the nearest, just with less certainty.
            val nearest = exact.count { daysBetween(it, rebate) == daysBetween(fee, rebate) }
            val confidence = when {
                exact.isEmpty() -> PARTIAL_CONFIDENCE
                nearest == 1 -> EXACT_UNIQUE_CONFIDENCE
                else -> EXACT_CONFIDENCE
            }
            used += fee.id
            val account = context.accounts.getValue(rebate.accountId)
            out += ProposedLink(
                LinkType.REIMBURSEMENT,
                listOf(fee.id, rebate.id),
                confidence,
                "Fee rebate: ${account.name} gave back ${money(rebate.amountCents)} on ${rebate.date} " +
                    "(${rebate.rawDescription.trim()}) against the ${money(fee.amountCents)} ${fee.rawDescription.trim()} on ${fee.date}.",
            )
        }
        return out
    }
}

/**
 * An insurer / benefits deposit that repays earlier health expenses, fully or in part.
 *
 * Premiums are the trap: a household can pay the same insurer (an EXPENSE such as "MANULIFE
 * INDIVIDUAL HE") and be repaid by it. Only inflows on a non-card account count as reimbursements,
 * and an expense that itself names the payer is never a claimable expense.
 */
object ReimbursementDetector : ReconciliationDetector {
    const val EXACT_CONFIDENCE = 0.8f
    const val MULTI_EXACT_CONFIDENCE = 0.75f
    const val COMMON_COVERAGE_CONFIDENCE = 0.7f
    const val MULTI_COVERAGE_CONFIDENCE = 0.6f
    const val PARTIAL_CONFIDENCE = 0.55f

    private val COMMON_COVERAGE = listOf(0.5, 0.6, 0.7, 0.75, 0.8, 0.85, 0.9)
    private const val MIN_COVERAGE = 0.2
    private const val MAX_COMBINATION_POOL = 10

    fun isPayer(rawDescription: String, config: ReconciliationConfig): Boolean {
        val text = rawDescription.lowercase()
        // Whole words only: "claim" must not match "ACCLAIM DENTAL".
        return config.reimbursementKeywords.any { keyword ->
            keyword.isNotBlank() &&
                Regex("(?<![a-z])" + Regex.escape(keyword.trim().lowercase()) + "(?![a-z])").containsMatchIn(text)
        }
    }

    fun isHealthLike(t: Transaction, context: DetectionContext): Boolean {
        if (t.subcategoryId != null && t.subcategoryId in context.healthSubcategoryIds) return true
        val text = "${t.rawDescription} ${t.merchant}".lowercase()
        return context.config.healthKeywords.any { it.isNotBlank() && text.contains(it.lowercase()) }
    }

    private fun isCoverage(reimbursed: Long, spent: Long): Boolean =
        COMMON_COVERAGE.any { abs(spent * it - reimbursed) <= 1.0 }

    private class Option(val expenses: List<Transaction>, val confidence: Float, val what: String)

    override fun detect(transactions: List<Transaction>, context: DetectionContext): List<ProposedLink> {
        val config = context.config
        val used = HashSet<String>()
        val out = ArrayList<ProposedLink>()
        val claimable = transactions.filter {
            it.direction == Direction.EXPENSE && !isPayer(it.rawDescription, config) && isHealthLike(it, context)
        }
        val deposits = transactions.filter {
            it.direction == Direction.INCOME && it.id !in context.singleLegIds &&
                context.accounts[it.accountId]?.type != AccountType.CREDIT_CARD && isPayer(it.rawDescription, config)
        }
        for (deposit in deposits) {
            val pool = claimable
                .filter {
                    it.id !in used && !it.date.isAfter(deposit.date) &&
                        daysBetween(it, deposit) <= config.reimbursementWindowDays &&
                        !context.isRejected(setOf(it.id, deposit.id))
                }
                .sortedWith(compareBy<Transaction> { daysBetween(it, deposit) }.thenBy { it.id })
            if (pool.isEmpty()) continue
            val best = options(deposit, pool, context).filter { o -> !context.isRejected(o.expenses.mapTo(HashSet()) { it.id } + deposit.id) }
                .maxWithOrNull(
                    compareBy<Option> { it.confidence }.thenBy { -it.expenses.sumOf { e -> daysBetween(e, deposit) } },
                ) ?: continue
            best.expenses.forEach { used += it.id }
            val listed = best.expenses.joinToString(", ") {
                "${it.merchant.ifBlank { it.rawDescription }} ${money(it.amountCents)} on ${it.date}"
            }
            out += ProposedLink(
                LinkType.REIMBURSEMENT,
                best.expenses.map { it.id } + deposit.id,
                best.confidence,
                "Reimbursement: \"${deposit.rawDescription}\" paid ${money(deposit.amountCents)} on ${deposit.date}, " +
                    "${best.what} $listed.",
            )
        }
        return out
    }

    private fun options(deposit: Transaction, pool: List<Transaction>, context: DetectionContext): List<Option> {
        val amount = deposit.amountCents
        val out = ArrayList<Option>()
        for (e in pool) {
            if (amount > e.amountCents) continue
            when {
                amount == e.amountCents -> out += Option(listOf(e), EXACT_CONFIDENCE, "the full amount of")
                isCoverage(amount, e.amountCents) ->
                    out += Option(listOf(e), COMMON_COVERAGE_CONFIDENCE, "${percent(amount, e.amountCents)} of")
                // An odd fraction is only believable against an expense filed under a health category.
                amount >= e.amountCents * MIN_COVERAGE && e.subcategoryId in context.healthSubcategoryIds ->
                    out += Option(listOf(e), PARTIAL_CONFIDENCE, "part (${percent(amount, e.amountCents)}) of")
            }
        }
        val near = pool.take(MAX_COMBINATION_POOL)
        for (i in near.indices) for (j in i + 1 until near.size) {
            considerGroup(listOf(near[i], near[j]), amount, out)
            for (k in j + 1 until near.size) considerGroup(listOf(near[i], near[j], near[k]), amount, out)
        }
        return out
    }

    private fun considerGroup(group: List<Transaction>, amount: Long, out: MutableList<Option>) {
        val total = group.sumOf { it.amountCents }
        when {
            total == amount -> out += Option(group, MULTI_EXACT_CONFIDENCE, "the full amount of ${group.size} expenses:")
            amount < total && isCoverage(amount, total) ->
                out += Option(group, MULTI_COVERAGE_CONFIDENCE, "${percent(amount, total)} of ${group.size} expenses:")
        }
    }

    private fun percent(part: Long, whole: Long): String = "${Math.round(part * 100.0 / whole)}%"
}

/**
 * E-transfers from people that may repay a shared expense (a friend's half of dinner). Far too
 * uncertain for a rule: these come out at a confidence below the suggestion floor and only exist
 * for Claude to judge ([DetectionContext.includeAiOnlyCandidates]). Manual linking covers the rest.
 */
object RepaymentCandidateDetector : ReconciliationDetector {
    const val CONFIDENCE = 0.3f
    private val E_TRANSFER = Regex("E-?\\s?TRANSFER|E-?TFR|\\bINTERAC\\b")

    override fun detect(transactions: List<Transaction>, context: DetectionContext): List<ProposedLink> {
        if (!context.includeAiOnlyCandidates) return emptyList()
        val used = HashSet<String>()
        val out = ArrayList<ProposedLink>()
        val expenses = transactions.filter { it.direction == Direction.EXPENSE }
        val inflows = transactions.filter {
            it.direction == Direction.INCOME && it.id !in context.singleLegIds &&
                it.subcategoryId !in context.incomeSubcategoryIds && E_TRANSFER.containsMatchIn(it.rawDescription.uppercase())
        }
        for (inflow in inflows) {
            val expense = expenses
                .filter {
                    it.id !in used && !it.date.isAfter(inflow.date) &&
                        daysBetween(it, inflow) <= context.config.repaymentWindowDays &&
                        isShare(inflow.amountCents, it.amountCents) && !context.isRejected(setOf(it.id, inflow.id))
                }
                .minWithOrNull(compareBy<Transaction> { daysBetween(it, inflow) }.thenBy { it.id }) ?: continue
            used += expense.id
            out += ProposedLink(
                LinkType.REIMBURSEMENT,
                listOf(expense.id, inflow.id),
                CONFIDENCE,
                "Possible repayment: \"${inflow.rawDescription}\" brought in ${money(inflow.amountCents)} on ${inflow.date}, " +
                    "${if (inflow.amountCents == expense.amountCents) "the same as" else "a share of"} the " +
                    "${money(expense.amountCents)} spent at ${expense.merchant.ifBlank { expense.rawDescription }} on ${expense.date}.",
            )
        }
        return out
    }

    /** The whole amount, or an even half / third / quarter of it (to the cent). */
    private fun isShare(repaid: Long, spent: Long): Boolean =
        repaid == spent || (2..4).any { n -> abs(spent - repaid * n) <= n.toLong() }
}
