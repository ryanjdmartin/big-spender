package com.publabs.bigspender.ui.transactions

import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.entity.TransactionSplit
import com.publabs.bigspender.data.model.Direction
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransactionsLogicTest {
    private fun d(text: String) = LocalDate.parse(text)

    @Test
    fun defaultFilterHidesExcludedAndRestrictsNothingElse() {
        val query = TxFilterState().toQuery()
        assertEquals(false, query.excluded)
        assertNull(query.provisional)
        assertNull(query.text)
        assertFalse(query.uncategorizedOnly)
        assertEquals(0, TxFilterState().activeCount)
    }

    @Test
    fun filterMapsToTheRepositoryFilter() {
        val state = TxFilterState(
            text = "  costco ", from = d("2026-01-01"), to = d("2026-01-31"), accountId = "visa",
            categoryId = "food", subcategoryId = "grocery", direction = Direction.EXPENSE,
            provisionalOnly = true, excluded = ExcludedFilter.ONLY,
        )
        val query = state.toQuery()
        assertEquals("costco", query.text)
        assertEquals(d("2026-01-01"), query.from)
        assertEquals("visa", query.accountId)
        // A subcategory is narrower than its category, so only the subcategory is sent.
        assertNull(query.categoryId)
        assertEquals("grocery", query.subcategoryId)
        assertEquals(true, query.provisional)
        assertEquals(true, query.excluded)
        assertEquals(7, state.activeCount)
        assertNull(TxFilterState(excluded = ExcludedFilter.SHOW).toQuery().excluded)
    }

    @Test
    fun uncategorisedOnlyOverridesACategoryFilter() {
        val query = TxFilterState(categoryId = "food", uncategorizedOnly = true).toQuery()
        assertTrue(query.uncategorizedOnly)
        assertNull(query.categoryId)
        assertNull(query.subcategoryId)
    }

    @Test
    fun clearedKeepsOnlyTheSearchText() {
        val cleared = TxFilterState(text = "gas", accountId = "visa", uncategorizedOnly = true).cleared()
        assertEquals(TxFilterState(text = "gas"), cleared)
    }

    private fun tx(id: String, cents: Long, date: String, direction: Direction = Direction.EXPENSE, excluded: Boolean = false, link: String? = null) =
        TxRow(Transaction(id = id, amountCents = cents, date = d(date), direction = direction, excluded = excluded, linkGroupId = link), "Visa", 0)

    @Test
    fun daysAreNewestFirstAndNetLeavesOutExcludedAndLinkedRows() {
        val groups = groupByDay(
            listOf(
                tx("a", 2_000, "2026-03-02"),
                tx("b", 10_000, "2026-03-02", Direction.INCOME),
                tx("c", 500, "2026-03-02", excluded = true),
                tx("d", 70_000, "2026-03-02", link = "transfer"),
                tx("e", 1_500, "2026-03-01"),
            ),
        )
        assertEquals(listOf(d("2026-03-02"), d("2026-03-01")), groups.map { it.date })
        assertEquals(8_000L, groups[0].netCents)
        assertEquals(4, groups[0].rows.size)
        assertEquals(-1_500L, groups[1].netCents)
    }

    @Test
    fun splitRemainderIsLiveAndSaveNeedsAnExactSum() {
        var draft = SplitDraft.of(10_000, emptyList(), currentSubcategoryId = "grocery")
        // Starts as the whole amount on the current category plus an empty second part.
        assertEquals(listOf("grocery", null), draft.lines.map { it.subcategoryId })
        assertEquals(0L, draft.remainderCents)
        assertFalse(draft.isValid) // the second part is still empty

        draft = draft.update(0) { it.copy(amountText = "62.50") }
        assertEquals(3_750L, draft.remainderCents)
        draft = draft.update(1) { it.copy(amountText = "40", subcategoryId = "treats") }
        assertEquals(-250L, draft.remainderCents)
        assertFalse(draft.isValid)

        draft = draft.absorbRemainder(1)
        assertEquals("37.50", draft.lines[1].amountText)
        assertEquals(0L, draft.remainderCents)
        assertTrue(draft.isValid)
        assertEquals(listOf(6_250L, 3_750L), draft.toParts().map { it.amountCents })

        // A new part is offered whatever is left; unreadable text counts as nothing.
        draft = draft.update(0) { it.copy(amountText = "50") }.add()
        assertEquals("12.50", draft.lines[2].amountText)
        assertTrue(draft.isValid)
        assertFalse(draft.update(2) { it.copy(amountText = "abc") }.isValid)
        assertEquals(2, draft.remove(2).lines.size)
    }

    @Test
    fun splitDraftLoadsStoredPartsInOrder() {
        val stored = listOf(
            TransactionSplit(id = "2", transactionId = "t", subcategoryId = "b", amountCents = 300, sortOrder = 1, label = "gift"),
            TransactionSplit(id = "1", transactionId = "t", subcategoryId = "a", amountCents = 700, sortOrder = 0),
        )
        val draft = SplitDraft.of(1_000, stored, null)
        assertEquals(listOf("a", "b"), draft.lines.map { it.subcategoryId })
        assertEquals(listOf("7.00", "3.00"), draft.lines.map { it.amountText })
        assertEquals("gift", draft.toParts()[1].label)
        assertTrue(draft.isValid)
    }

    @Test
    fun triageGroupsByMerchantAndDirectionBiggestFirst() {
        fun t(id: String, key: String, cents: Long, date: String, direction: Direction = Direction.EXPENSE, raw: String = key) =
            Transaction(id = id, normalizedMerchant = key, merchant = key.replaceFirstChar(Char::uppercase), rawDescription = raw, amountCents = cents, date = d(date), direction = direction)
        val groups = triageGroups(
            listOf(
                t("1", "cafe", 500, "2026-03-01"),
                t("2", "hardware", 9_000, "2026-03-02"),
                t("3", "cafe", 700, "2026-03-05"),
                t("4", "cafe", 2_000, "2026-03-03", Direction.INCOME),
                t("5", "", 100, "2026-03-04", raw = "ATM  WITHDRAWAL"),
            ),
        )
        assertEquals(listOf("Hardware", "Cafe", "Cafe", "ATM  WITHDRAWAL"), groups.map { it.title })
        assertEquals(listOf(9_000L, 2_000L, 1_200L, 100L), groups.map { it.totalCents })
        // Within a group the newest row comes first.
        assertEquals(listOf("3", "1"), groups[2].rows.map { it.id })
    }

    @Test
    fun formValidationNamesTheFirstProblem() {
        assertEquals("Say what it was (merchant or description)", TxForm().problem())
        assertEquals("Enter an amount above zero", TxForm(description = "Cafe", amountText = "0").problem())
        assertEquals("Pick an account", TxForm(description = "Cafe", amountText = "4.50").problem())
        assertNull(TxForm(description = "Cafe", amountText = "4.50", accountId = "visa").problem())
    }

    @Test
    fun secretGiftsAreHiddenUnlessAskedFor() {
        assertEquals(SecretFilter.HIDE, TxFilterState().secret)
        assertEquals(0, TxFilterState().activeCount)
        assertEquals(1, TxFilterState(secret = SecretFilter.SHOW).activeCount)
        assertEquals(listOf(false, true), listOf(true, false).map(SecretFilter.HIDE::keeps))
        assertEquals(listOf(true, true), listOf(true, false).map(SecretFilter.SHOW::keeps))
        assertEquals(listOf(true, false), listOf(true, false).map(SecretFilter.ONLY::keeps))
    }

    @Test
    fun pairsThatCancelOutAreFoundFromTheirLegs() {
        fun leg(id: String, cents: Long, direction: Direction) =
            Transaction(id = id, amountCents = cents, date = d("2026-03-31"), direction = direction)
        fun link(id: String, type: com.publabs.bigspender.data.model.LinkType, vararg ids: String, status: com.publabs.bigspender.data.model.LinkStatus = com.publabs.bigspender.data.model.LinkStatus.AUTO_APPLIED) =
            com.publabs.bigspender.data.entity.ReconciliationLink(
                id = id, type = type, status = status, transactionIds = ids.joinToString(",", "[", "]") { "\"$it\"" },
            )
        val reimbursement = com.publabs.bigspender.data.model.LinkType.REIMBURSEMENT
        val legs = listOf(
            leg("fee", 1_195, Direction.EXPENSE), leg("rebate", 1_195, Direction.INCOME),
            leg("dentist", 20_000, Direction.EXPENSE), leg("claim", 16_000, Direction.INCOME),
            leg("out", 50_000, Direction.EXPENSE), leg("in", 50_000, Direction.INCOME),
            leg("buy", 4_000, Direction.EXPENSE), leg("refund", 4_000, Direction.INCOME),
        )
        val links = listOf(
            link("full", reimbursement, "fee", "rebate"),
            link("partial", reimbursement, "dentist", "claim"),
            link("transfer", com.publabs.bigspender.data.model.LinkType.INTERNAL_TRANSFER, "out", "in"),
            link("payment", com.publabs.bigspender.data.model.LinkType.CARD_PAYMENT, "out", "in"),
            // Recognised from one side only: nothing reconciles it yet, so it stays in the list.
            link("oneSided", com.publabs.bigspender.data.model.LinkType.CARD_PAYMENT, "buy"),
            link("otherSideGone", com.publabs.bigspender.data.model.LinkType.CARD_PAYMENT, "out", "gone"),
            link("undoneTransfer", com.publabs.bigspender.data.model.LinkType.INTERNAL_TRANSFER, "out", "in", status = com.publabs.bigspender.data.model.LinkStatus.UNDONE),
            link("undone", reimbursement, "buy", "refund", status = com.publabs.bigspender.data.model.LinkStatus.UNDONE),
            link("missing", reimbursement, "fee", "gone"),
        )
        assertEquals(setOf("full", "transfer", "payment"), cancelledOutLinkIds(links, legs))
        assertEquals(false, TxFilterState().showCancelledOut)
        assertEquals(1, TxFilterState(showCancelledOut = true).activeCount)
    }

    @Test
    fun `reset is offered for filters but not for search text alone`() {
        assertEquals(false, TxFilterState().canReset)
        assertEquals(false, TxFilterState(text = "gas").canReset)
        assertEquals(true, TxFilterState(text = "gas", accountId = "visa").canReset)
        assertEquals(true, TxFilterState(showCancelledOut = true).canReset)
    }

    @Test
    fun `hidden item choices are named`() {
        assertEquals(emptyList<String>(), TxFilterState().hiddenItemLabels)
        assertEquals(
            listOf("Only excluded", "With cancelled out", "With hidden"),
            TxFilterState(excluded = ExcludedFilter.ONLY, showCancelledOut = true, secret = SecretFilter.SHOW).hiddenItemLabels,
        )
    }
}
