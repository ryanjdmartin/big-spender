package com.publabs.bigspender.domain.reconcile

import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.AccountType
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.Institution
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.domain.categorize.MerchantNormalizer
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DetectorsTest {

    private val accounts = listOf(
        Account(id = "visa", name = "CIBC Visa", institution = Institution.CIBC, type = AccountType.CREDIT_CARD),
        Account(id = "mc", name = "BMO Mastercard", institution = Institution.BMO, type = AccountType.CREDIT_CARD),
        Account(id = "td", name = "TD Chequing", institution = Institution.TD, type = AccountType.CHEQUING),
        Account(id = "scotia", name = "Scotiabank Chequing", institution = Institution.SCOTIABANK, type = AccountType.CHEQUING),
    ).associateBy { it.id }

    private val config = ReconciliationConfig()

    private fun context(
        singleLeg: Set<String> = emptySet(),
        rejected: List<Set<String>> = emptyList(),
        ai: Boolean = false,
    ) = DetectionContext(
        accounts = accounts,
        healthSubcategoryIds = setOf("dental", "vision"),
        incomeSubcategoryIds = setOf("salary"),
        config = config,
        singleLegIds = singleLeg,
        isRejected = { ids -> ids in rejected },
        includeAiOnlyCandidates = ai,
    )

    private fun out(id: String, description: String, cents: Long, date: String, account: String, sub: String? = null) =
        tx(id, description, cents, date, account, Direction.EXPENSE, sub)

    private fun inn(id: String, description: String, cents: Long, date: String, account: String, sub: String? = null) =
        tx(id, description, cents, date, account, Direction.INCOME, sub)

    private fun tx(id: String, description: String, cents: Long, date: String, account: String, direction: Direction, sub: String?): Transaction {
        val m = MerchantNormalizer.normalize(description)
        return Transaction(
            id = id, accountId = account, date = LocalDate.parse(date), amountCents = cents, direction = direction,
            rawDescription = description, merchant = m.display, normalizedMerchant = m.key, subcategoryId = sub,
        )
    }

    private fun detect(vararg rows: Transaction, context: DetectionContext = context()) =
        ReconciliationDetectors.detectAll(rows.toList(), context)

    // ---- card payments -----------------------------------------------------------------------

    @Test
    fun `card descriptors on a bank account are recognised`() {
        assertEquals(Institution.BMO, CardPaymentDetector.describe("BMO MC Z7J2Q5")?.institution)
        assertEquals("mastercard", CardPaymentDetector.describe("BMO MC Z7J2Q5")?.network)
        assertEquals(Institution.CIBC, CardPaymentDetector.describe("CIBC VISA")?.institution)
        assertEquals(Institution.CIBC, CardPaymentDetector.describe("CIBC CARD PRODUCTS")?.institution)
        assertNotNull(CardPaymentDetector.describe("MASTERCARD"))
        assertTrue(CardPaymentDetector.describe("RBC VISA PAYMENT")!!.otherIssuer)
        // Debit purchases and ordinary merchants are not card payments.
        assertNull(CardPaymentDetector.describe("VISA DEBIT PURCHASE EXAMPLE STORE"))
        assertNull(CardPaymentDetector.describe("INTERAC PURCHASE BMO FIELD"))
        assertNull(CardPaymentDetector.describe("EXAMPLE GROCER #12"))
        assertNull(CardPaymentDetector.describe("TD INSURANCE"))
    }

    @Test
    fun `a chequing payment pairs with the credit on the matching card`() {
        val links = detect(
            out("pay", "BMO MC Z7J2Q5", 152_340, "2026-03-20", "td"),
            inn("credit", "PAYMENT RECEIVED - THANK YOU", 152_340, "2026-03-22", "mc"),
            // Same amount credited to the other card must not be picked.
            inn("other", "PAYMENT RECEIVED - THANK YOU", 152_340, "2026-03-21", "visa"),
        )
        val pair = links.single { it.transactionIds.size == 2 }
        assertEquals(LinkType.CARD_PAYMENT, pair.type)
        assertEquals(listOf("pay", "credit"), pair.transactionIds)
        assertTrue(pair.confidence >= config.autoApplyThreshold)
        // The unmatched payment credit on the Visa is still not income: single-leg card payment.
        val single = links.single { it.transactionIds == listOf("other") }
        assertEquals(LinkType.CARD_PAYMENT, single.type)
    }

    @Test
    fun `with only the chequing leg it is still a card payment, at lower confidence`() {
        val link = detect(out("pay", "CIBC CARD PRODUCTS", 80_000, "2026-03-20", "scotia")).single()
        assertEquals(LinkType.CARD_PAYMENT, link.type)
        assertEquals(listOf("pay"), link.transactionIds)
        assertEquals(CardPaymentDetector.SINGLE_LEG_CONFIDENCE, link.confidence)
        assertTrue(link.confidence >= config.autoApplyThreshold && link.confidence < CardPaymentDetector.PAIR_CONFIDENCE)
        assertTrue(link.reason.contains("CIBC Visa"))
    }

    @Test
    fun `a single leg is upgraded, not duplicated, when the other leg arrives`() {
        val pay = out("pay", "CIBC VISA", 80_000, "2026-03-20", "td")
        // Already linked alone and nothing new: no proposal at all.
        assertTrue(detect(pay, context = context(singleLeg = setOf("pay"))).isEmpty())
        val upgraded = detect(
            pay, inn("credit", "PAYMENT THANK YOU", 80_000, "2026-03-21", "visa"),
            context = context(singleLeg = setOf("pay")),
        ).single()
        assertEquals(listOf("pay", "credit"), upgraded.transactionIds)
    }

    @Test
    fun `a card credit named only after the paying bank is a payment, not income or a refund`() {
        // CIBC's export shows a payment as the bank it came from, with no "payment" wording.
        val alone = detect(inn("credit", "TD CANADA TRUST TORONTO", 377_108, "2026-11-26", "visa")).single()
        assertEquals(LinkType.CARD_PAYMENT, alone.type)
        assertEquals(listOf("credit"), alone.transactionIds)
        assertTrue(alone.confidence >= config.autoApplyThreshold)

        // It pairs with the bank side whatever that side is called.
        val pair = detect(
            out("pay", "CIBC VISA", 377_108, "2026-11-25", "td"),
            inn("credit", "TD CANADA TRUST TORONTO", 377_108, "2026-11-26", "visa"),
        ).single()
        assertEquals(setOf("pay", "credit"), pair.transactionIds.toSet())
        val plain = detect(
            out("pay", "SEND MONEY 8842", 377_108, "2026-11-25", "td"),
            inn("credit", "TD CANADA TRUST TORONTO", 377_108, "2026-11-26", "visa"),
        ).single { it.type == LinkType.CARD_PAYMENT }
        assertEquals(setOf("pay", "credit"), plain.transactionIds.toSet())

        // A shop's refund and the card's cashback are not payments.
        assertFalse(CardPaymentDetector.isCardSidePayment("THE HOME DEPOT #7142 GUELPH, ON"))
        assertFalse(CardPaymentDetector.isCardSidePayment("CASHBACK/REMISE EN ARGENT"))
        assertFalse(CardPaymentDetector.isCardSidePayment("CIBC Dividend Visa Card, 1234 SOME GAS BAR"))
    }

    @Test
    fun `a payment to a card that is not tracked is only a suggestion`() {
        val link = detect(out("pay", "RBC VISA PAYMENT", 40_000, "2026-03-20", "td")).single()
        assertEquals(CardPaymentDetector.UNTRACKED_CARD_CONFIDENCE, link.confidence)
        assertTrue(link.confidence < config.autoApplyThreshold)
    }

    @Test
    fun `a card-side payment pairs with a plain bill payment of the same amount`() {
        val link = detect(
            out("pay", "INTERNET BILL PAY 004411", 61_250, "2026-03-19", "scotia"),
            inn("credit", "PAYMENT - THANK YOU", 61_250, "2026-03-20", "visa"),
        ).single()
        assertEquals(LinkType.CARD_PAYMENT, link.type)
        assertEquals(setOf("pay", "credit"), link.transactionIds.toSet())
        assertTrue(link.confidence >= config.autoApplyThreshold)
    }

    @Test
    fun `card payments need the same amount and nearby dates`() {
        val links = detect(
            out("pay", "BMO MC Z7J2Q5", 50_000, "2026-03-01", "td"),
            inn("late", "PAYMENT THANK YOU", 50_000, "2026-03-20", "mc"),
        )
        assertTrue(links.all { it.transactionIds.size == 1 })
        assertEquals(2, links.size)
    }

    // ---- internal transfers ------------------------------------------------------------------

    @Test
    fun `an equal outflow and inflow between own accounts is a transfer`() {
        val link = detect(
            out("o", "TRANSFER TO 1234-567", 100_000, "2026-03-10", "td"),
            inn("i", "TRANSFER FROM TD", 100_000, "2026-03-11", "scotia"),
        ).single()
        assertEquals(LinkType.INTERNAL_TRANSFER, link.type)
        assertEquals(listOf("o", "i"), link.transactionIds)
        assertTrue(link.confidence >= config.autoApplyThreshold)
    }

    @Test
    fun `without transfer wording it is only suggested`() {
        val link = detect(
            out("o", "WITHDRAWAL", 30_000, "2026-03-10", "td"),
            inn("i", "DEPOSIT", 30_000, "2026-03-10", "scotia"),
        ).single()
        assertEquals(LinkType.INTERNAL_TRANSFER, link.type)
        assertTrue(link.confidence < config.autoApplyThreshold && link.confidence >= config.minSuggestConfidence)
    }

    @Test
    fun `transfers need different accounts, equal amounts and a few days at most`() {
        assertTrue(detect(out("o", "TRANSFER", 100, "2026-03-10", "td"), inn("i", "TRANSFER", 100, "2026-03-10", "td")).isEmpty())
        assertTrue(detect(out("o", "TRANSFER", 100, "2026-03-10", "td"), inn("i", "TRANSFER", 101, "2026-03-10", "scotia")).isEmpty())
        assertTrue(detect(out("o", "TRANSFER", 100, "2026-03-10", "td"), inn("i", "TRANSFER", 100, "2026-03-20", "scotia")).isEmpty())
    }

    @Test
    fun `the closest pair wins and ambiguity lowers confidence`() {
        val links = detect(
            out("o1", "TRANSFER OUT", 50_000, "2026-03-10", "td"),
            out("o2", "TRANSFER OUT", 50_000, "2026-03-12", "td"),
            inn("i1", "TRANSFER IN", 50_000, "2026-03-12", "scotia"),
        )
        val link = links.single()
        assertEquals(listOf("o2", "i1"), link.transactionIds)
        assertTrue(link.confidence < 0.97f)
    }

    // ---- reimbursements ----------------------------------------------------------------------

    @Test
    fun `an insurer deposit nets against an earlier dental expense, as a suggestion`() {
        val link = detect(
            out("dentist", "WESTSIDE DENTAL GROUP", 20_000, "2026-02-10", "visa", sub = "dental"),
            inn("claim", "MANULIFE CLAIM PAYMENT", 16_000, "2026-02-24", "td"),
        ).single()
        assertEquals(LinkType.REIMBURSEMENT, link.type)
        assertEquals(listOf("dentist", "claim"), link.transactionIds)
        assertEquals(ReimbursementDetector.COMMON_COVERAGE_CONFIDENCE, link.confidence)
        assertTrue(link.confidence < config.autoApplyThreshold)
        assertTrue(link.reason.contains("80%"))
    }

    @Test
    fun `insurance premiums paid to the same insurer are expenses, never reimbursements`() {
        // The household pays Manulife premiums on a card AND receives Manulife claim deposits.
        val links = detect(
            out("premium1", "MANULIFE INDIVIDUAL HE", 8_450, "2026-03-15", "mc", sub = "opip"),
            out("premium2", "MANULIFE FINANCIAL", 8_450, "2026-03-15", "mc", sub = "opip"),
            out("premium3", "MANULIFE INDIVIDUAL HE", 8_450, "2026-03-15", "mc", sub = "opip"),
            out("dentist", "WESTSIDE DENTAL GROUP", 12_000, "2026-03-05", "visa", sub = "dental"),
            inn("claim", "MANULIFE CLAIM", 8_450, "2026-03-18", "td"),
        )
        val link = links.single()
        // The deposit equals a premium to the cent, yet it is matched with the dental visit.
        assertEquals(listOf("dentist", "claim"), link.transactionIds)
        assertTrue(links.none { l -> l.transactionIds.any { it.startsWith("premium") } })
    }

    @Test
    fun `premiums alone produce nothing, even with a premium refund on the card`() {
        assertTrue(
            detect(
                out("premium1", "MANULIFE INDIVIDUAL HE", 8_450, "2026-03-15", "mc"),
                out("premium2", "MANULIFE FINANCIAL", 8_450, "2026-04-15", "mc"),
            ).isEmpty(),
        )
        // A credit from the insurer on the card is a refund of that premium (same merchant), not a claim.
        val refund = detect(
            out("premium1", "MANULIFE INDIVIDUAL HE", 8_450, "2026-03-15", "mc"),
            inn("back", "MANULIFE INDIVIDUAL HE", 8_450, "2026-03-20", "mc"),
        ).single()
        assertEquals(listOf("premium1", "back"), refund.transactionIds)
        assertTrue(refund.reason.startsWith("Refund"))
    }

    @Test
    fun `one deposit can cover several expenses, and exact matches beat partial ones`() {
        val several = detect(
            out("e1", "CITY PHYSIO CLINIC", 9_000, "2026-03-02", "visa"),
            out("e2", "CITY PHYSIO CLINIC", 9_000, "2026-03-09", "visa"),
            out("e3", "VISION CENTRE", 30_000, "2026-03-04", "visa", sub = "vision"),
            inn("claim", "SUN LIFE CLAIM PMT", 18_000, "2026-03-20", "td"),
        ).single { it.type == LinkType.REIMBURSEMENT }
        assertEquals(setOf("e1", "e2", "claim"), several.transactionIds.toSet())
        assertEquals(ReimbursementDetector.MULTI_EXACT_CONFIDENCE, several.confidence)

        val exact = detect(
            out("e1", "WESTSIDE DENTAL", 20_000, "2026-03-02", "visa", sub = "dental"),
            out("e2", "WESTSIDE DENTAL", 25_000, "2026-03-09", "visa", sub = "dental"),
            inn("claim", "GREEN SHIELD CANADA", 20_000, "2026-03-20", "td"),
        ).single()
        assertEquals(listOf("e1", "claim"), exact.transactionIds)
        assertEquals(ReimbursementDetector.EXACT_CONFIDENCE, exact.confidence)
    }

    @Test
    fun `reimbursements look back about sixty days and only at health-like expenses`() {
        val deposit = inn("claim", "CANADA LIFE CLAIM", 5_000, "2026-06-01", "td")
        assertTrue(detect(out("old", "WESTSIDE DENTAL", 5_000, "2026-03-01", "visa", sub = "dental"), deposit).isEmpty())
        assertTrue(detect(out("later", "WESTSIDE DENTAL", 5_000, "2026-06-05", "visa", sub = "dental"), deposit).isEmpty())
        assertTrue(detect(out("grocer", "EXAMPLE GROCER", 5_000, "2026-05-20", "visa", sub = "grocery"), deposit).isEmpty())
        assertTrue(detect(out("small", "WESTSIDE DENTAL", 4_000, "2026-05-20", "visa", sub = "dental"), deposit).isEmpty())
        // "claim" is matched as a word: a clinic called Acclaim is a provider, not a payer.
        assertEquals(
            listOf("visit", "claim"),
            detect(out("visit", "ACCLAIM DENTAL CENTRE", 5_000, "2026-05-20", "visa"), deposit).single().transactionIds,
        )
    }

    @Test
    fun `an ordinary deposit is not a reimbursement`() {
        assertTrue(
            detect(
                out("dentist", "WESTSIDE DENTAL", 20_000, "2026-02-10", "visa", sub = "dental"),
                inn("pay", "EXAMPLE CORP PAYROLL", 20_000, "2026-02-12", "td", sub = "salary"),
            ).isEmpty(),
        )
    }

    // ---- fee rebates -------------------------------------------------------------------------

    @Test
    fun `a monthly fee and its balance rebate net out, month by month`() {
        val links = detect(
            out("fee1", "MONTHLY ACCOUNT FEE", 1_195, "2026-02-27", "td"),
            inn("reb1", "ACCT BAL REBATE", 1_195, "2026-02-27", "td"),
            out("fee2", "MONTHLY ACCOUNT FEE", 1_195, "2026-03-31", "td"),
            inn("reb2", "ACCT BAL REBATE", 1_195, "2026-03-31", "td"),
            out("other", "OTHER BANK FEES", 200, "2026-03-31", "td"),
        )
        assertEquals(listOf(listOf("fee1", "reb1"), listOf("fee2", "reb2")), links.map { it.transactionIds })
        assertTrue(links.all { it.type == LinkType.REIMBURSEMENT && it.confidence == FeeRebateDetector.EXACT_UNIQUE_CONFIDENCE })
        assertTrue(links.all { it.confidence >= config.autoApplyThreshold })
    }

    @Test
    fun `a rebate needs a fee on the same bank account, close by and at least as large`() {
        // Other detectors (an equal amount between two accounts is a transfer) are left out here.
        fun only(vararg rows: Transaction) = FeeRebateDetector.detect(rows.toList(), context())
        val rebate = inn("reb", "ACCT BAL REBATE", 1_195, "2026-03-31", "td")
        assertTrue(only(out("fee", "MONTHLY ACCOUNT FEE", 1_195, "2026-03-31", "scotia"), rebate).isEmpty())
        assertTrue(only(out("fee", "MONTHLY ACCOUNT FEE", 1_195, "2026-03-10", "td"), rebate).isEmpty())
        assertTrue(only(out("fee", "MONTHLY ACCOUNT FEE", 400, "2026-03-31", "td"), rebate).isEmpty())
        assertTrue(only(out("shop", "EXAMPLE GROCER", 1_195, "2026-03-31", "td"), rebate).isEmpty())
        val partial = only(out("fee", "MONTHLY ACCOUNT FEE", 1_695, "2026-03-31", "td"), rebate).single()
        assertEquals(FeeRebateDetector.PARTIAL_CONFIDENCE, partial.confidence)
    }

    // ---- refunds -----------------------------------------------------------------------------

    @Test
    fun `a credit from the merchant of an earlier purchase is a refund`() {
        val link = detect(
            out("buy", "EXAMPLE OUTFITTERS #204 GUELPH ON", 8_999, "2026-03-01", "visa"),
            inn("back", "EXAMPLE OUTFITTERS #204 GUELPH ON", 8_999, "2026-03-09", "visa"),
        ).single()
        assertEquals(LinkType.REIMBURSEMENT, link.type)
        assertEquals(listOf("buy", "back"), link.transactionIds)
        assertEquals(RefundDetector.EXACT_UNIQUE_CONFIDENCE, link.confidence)

        val partial = detect(
            out("buy", "EXAMPLE OUTFITTERS", 8_999, "2026-03-01", "visa"),
            inn("back", "EXAMPLE OUTFITTERS", 2_500, "2026-03-09", "visa"),
        ).single()
        assertEquals(RefundDetector.PARTIAL_CONFIDENCE, partial.confidence)
    }

    @Test
    fun `refunds need the same account, an earlier purchase and enough of it`() {
        val back = inn("back", "EXAMPLE OUTFITTERS", 8_999, "2026-03-09", "visa")
        assertTrue(detect(out("buy", "EXAMPLE OUTFITTERS", 8_999, "2026-03-01", "mc"), back).isEmpty())
        assertTrue(detect(out("buy", "EXAMPLE OUTFITTERS", 8_999, "2026-03-12", "visa"), back).isEmpty())
        assertTrue(detect(out("buy", "EXAMPLE OUTFITTERS", 5_000, "2026-03-01", "visa"), back).isEmpty())
        assertTrue(detect(out("buy", "OTHER SHOP", 8_999, "2026-03-01", "visa"), back).isEmpty())
    }

    // ---- shared behaviour --------------------------------------------------------------------

    @Test
    fun `a rejected pairing is never proposed again and the next best partner is tried`() {
        val rows = arrayOf(
            out("o", "TRANSFER TO SCOTIA", 100_000, "2026-03-10", "td"),
            inn("i1", "TRANSFER FROM TD", 100_000, "2026-03-10", "scotia"),
            inn("i2", "TRANSFER FROM TD", 100_000, "2026-03-12", "scotia"),
        )
        assertEquals(listOf("o", "i1"), detect(*rows).single().transactionIds)
        val afterReject = detect(*rows, context = context(rejected = listOf(setOf("o", "i1"))))
        assertEquals(listOf("o", "i2"), afterReject.single().transactionIds)
        assertTrue(detect(*rows, context = context(rejected = listOf(setOf("o", "i1"), setOf("o", "i2")))).isEmpty())
        // A rejected single-leg card payment stays rejected too.
        val pay = out("pay", "CIBC VISA", 80_000, "2026-03-20", "td")
        assertTrue(detect(pay, context = context(rejected = listOf(setOf("pay")))).isEmpty())
    }

    @Test
    fun `excluded rows, unknown accounts and each transaction's single use are respected`() {
        assertTrue(
            detect(
                out("o", "TRANSFER", 100, "2026-03-10", "td").copy(excluded = true),
                inn("i", "TRANSFER", 100, "2026-03-10", "scotia"),
            ).isEmpty(),
        )
        assertTrue(detect(out("o", "TRANSFER", 100, "2026-03-10", "td"), inn("i", "TRANSFER", 100, "2026-03-10", "elsewhere")).isEmpty())
        val links = detect(
            out("pay", "BMO MC Z7J2Q5", 70_000, "2026-03-20", "td"),
            inn("credit", "PAYMENT THANK YOU", 70_000, "2026-03-20", "mc"),
            inn("deposit", "TRANSFER FROM TD", 70_000, "2026-03-20", "scotia"),
        )
        // The outflow is a card payment; it is not also offered as a transfer.
        assertEquals(1, links.size)
        assertEquals(LinkType.CARD_PAYMENT, links.single().type)
    }

    @Test
    fun `e-transfer repayments are only offered as AI candidates`() {
        val rows = arrayOf(
            out("dinner", "BISTRO EXAMPLE", 12_000, "2026-03-10", "visa"),
            inn("friend", "INTERAC E-TRANSFER FROM A FRIEND", 6_000, "2026-03-12", "td"),
        )
        assertTrue(detect(*rows).isEmpty())
        val candidate = detect(*rows, context = context(ai = true)).single()
        assertEquals(listOf("dinner", "friend"), candidate.transactionIds)
        assertTrue(candidate.confidence < config.minSuggestConfidence)
    }
}
