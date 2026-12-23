package com.publabs.bigspender.domain.report

import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkStatus
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.data.model.ReportRow
import java.time.LocalDate
import java.time.YearMonth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportEngineTest {

    private val catalog = ReportCatalog(
        listOf(
            SubcategoryInfo("grocery", "Grocery", "food", "Food", CategoryKind.EXPENSE, 90_000),
            SubcategoryInfo("restaurant", "Restaurant", "food", "Food", CategoryKind.EXPENSE, 27_500),
            SubcategoryInfo("dental", "Dental", "health", "Health", CategoryKind.EXPENSE, 7_500),
            SubcategoryInfo("vision", "Vision", "health", "Health", CategoryKind.EXPENSE, null),
            SubcategoryInfo("clothing", "Clothing", "goods", "Goods", CategoryKind.EXPENSE, 10_000),
            SubcategoryInfo("salary", "Work", "income", "Income", CategoryKind.INCOME, null),
        ),
    )
    private val categoryOf = catalog.subcategories.mapValues { it.value.categoryId }

    private var seq = 0

    private fun row(
        cents: Long,
        date: String,
        sub: String? = null,
        direction: Direction = Direction.EXPENSE,
        id: String = "t${seq++}",
        split: String? = null,
        total: Long = cents,
        merchant: String = "Shop",
        account: String = "visa",
        excluded: Boolean = false,
        secretOwner: String? = null,
        provisional: Boolean = false,
        link: String? = null,
        linkType: LinkType? = null,
    ) = ReportRow(
        transactionId = id, splitId = split, date = LocalDate.parse(date), accountId = account, direction = direction,
        amountCents = cents, transactionAmountCents = total, subcategoryId = sub, categoryId = sub?.let(categoryOf::get),
        merchant = merchant, excluded = excluded, provisional = provisional, secretOwnerUid = secretOwner,
        linkGroupId = link, linkType = linkType, linkStatus = linkType?.let { LinkStatus.CONFIRMED },
    )

    private fun income(cents: Long, date: String, sub: String? = "salary", link: String? = null, linkType: LinkType? = null, id: String = "t${seq++}") =
        row(cents, date, sub, Direction.INCOME, id = id, link = link, linkType = linkType, account = "td")

    private val march = DateRange.ofMonth(YearMonth.of(2026, 3))
    private val q1 = DateRange.ofMonths(YearMonth.of(2026, 1), YearMonth.of(2026, 3))

    private fun build(rows: List<ReportRow>, range: DateRange = march, options: ReportOptions = ReportOptions()) =
        ReportEngine.build(rows, range, options, catalog)

    private fun ReportData.expense(key: String?, by: GroupBy = GroupBy.SUBCATEGORY) =
        totalsBy(by).firstOrNull { it.key == key }?.amountCents ?: 0L

    // ---- what counts -------------------------------------------------------------------------

    @Test
    fun `income, spending and net`() {
        val data = build(listOf(row(4_000, "2026-03-02", "grocery"), row(1_500, "2026-03-05"), income(300_000, "2026-03-15")))
        assertEquals(Summary(incomeCents = 300_000, expenseCents = 5_500), data.summary())
        assertEquals(294_500, data.summary().netCents)
    }

    @Test
    fun `hidden rows are out of the totals until they are revealed`() {
        val rows = listOf(row(1_000, "2026-03-01", "grocery"), row(7_500, "2026-03-02", "grocery", secretOwner = "me"))
        assertEquals(1_000L, build(rows).summary().expenseCents)
        assertEquals(8_500L, build(rows, q1, ReportOptions(includeSecret = true)).summary().expenseCents)
    }

    @Test
    fun `excluded rows are out and provisional rows are optional`() {
        val rows = listOf(
            row(4_000, "2026-03-02", "grocery"),
            row(900, "2026-03-03", "grocery", excluded = true),
            row(700, "2026-03-04", "grocery", provisional = true),
        )
        assertEquals(4_700, build(rows).summary().expenseCents)
        assertEquals(4_000, build(rows, options = ReportOptions(includeProvisional = false)).summary().expenseCents)
        assertEquals(5_600, build(rows, options = ReportOptions(includeExcluded = true)).summary().expenseCents)
    }

    @Test
    fun `both legs of a transfer or card payment count as neither spending nor income`() {
        val data = build(
            listOf(
                row(150_000, "2026-03-20", account = "td", link = "pay", linkType = LinkType.CARD_PAYMENT),
                income(150_000, "2026-03-21", sub = null, link = "pay", linkType = LinkType.CARD_PAYMENT),
                row(50_000, "2026-03-10", account = "td", link = "move", linkType = LinkType.INTERNAL_TRANSFER),
                income(50_000, "2026-03-10", sub = null, link = "move", linkType = LinkType.INTERNAL_TRANSFER),
                // A single-leg card payment (the card statement is not imported yet).
                row(80_000, "2026-03-25", account = "td", link = "solo", linkType = LinkType.CARD_PAYMENT),
                row(4_000, "2026-03-02", "grocery"),
            ),
        )
        assertEquals(Summary(incomeCents = 0, expenseCents = 4_000), data.summary())
    }

    @Test
    fun `a reimbursement nets against the expense category and is not income`() {
        // Expense 200 dental, reimbursed 160 -> dental spending 40, and the 160 is not income.
        val data = build(
            listOf(
                row(20_000, "2026-03-05", "dental", link = "claim", linkType = LinkType.REIMBURSEMENT),
                income(16_000, "2026-03-19", sub = null, link = "claim", linkType = LinkType.REIMBURSEMENT),
            ),
        )
        assertEquals(Summary(incomeCents = 0, expenseCents = 4_000), data.summary())
        assertEquals(4_000, data.expense("dental"))
        assertEquals(4_000, data.expense("health", GroupBy.CATEGORY))
    }

    @Test
    fun `the netting lands in the expense's month even when the money arrives later`() {
        val rows = listOf(
            row(20_000, "2026-02-10", "dental", link = "claim", linkType = LinkType.REIMBURSEMENT),
            income(16_000, "2026-03-03", sub = null, link = "claim", linkType = LinkType.REIMBURSEMENT),
            income(300_000, "2026-03-15"),
        )
        val both = build(rows, q1)
        assertEquals(listOf(0L, 4_000L, 0L), both.totalsByMonth().map { it.amountCents })
        assertEquals(listOf(0L, 0L, 300_000L), both.totalsByMonth(EntryKind.INCOME).map { it.amountCents })
        // Viewing March alone: the claim payment is not income there.
        assertEquals(Summary(incomeCents = 300_000, expenseCents = 0), build(rows, march).summary())
        // Viewing February alone (rows loaded with padding): dental is already net.
        assertEquals(4_000, build(rows, DateRange.ofMonth(YearMonth.of(2026, 2))).summary().expenseCents)
    }

    @Test
    fun `a repayment whose expense is not among the rows is income, but not when the expense was excluded`() {
        val claim = income(16_000, "2026-03-03", sub = null, link = "claim", linkType = LinkType.REIMBURSEMENT)
        // The expense is further back than the rows that were loaded (or was deleted): the money
        // came in and nothing was netted against it anywhere, so it counts as income.
        assertEquals(Summary(incomeCents = 16_000, expenseCents = 0), build(listOf(claim)).summary())

        // The household excluded the expense: its repayment stays out as well.
        val excludedBill = row(20_000, "2026-02-10", "dental", excluded = true, link = "claim", linkType = LinkType.REIMBURSEMENT)
        assertEquals(Summary(0, 0), build(listOf(excludedBill, claim)).summary())
        // ... and with excluded rows switched on they net as usual.
        val all = build(listOf(excludedBill, claim), q1, ReportOptions(includeExcluded = true))
        assertEquals(Summary(incomeCents = 0, expenseCents = 4_000), all.summary())
    }

    @Test
    fun `group totals count distinct transactions as well as amounts`() {
        val data = build(
            listOf(
                row(6_000, "2026-03-05", "grocery", id = "mixed", split = "s1", total = 10_000),
                row(4_000, "2026-03-05", "restaurant", id = "mixed", split = "s2", total = 10_000),
                row(1_000, "2026-03-06", "grocery"),
            ),
        )
        val food = data.totalsByCategory().single()
        assertEquals(3, food.count)
        assertEquals(2, food.transactionCount)
    }

    @Test
    fun `a reimbursement of a split expense is spread over the splits`() {
        // A 300 clinic bill split 200 dental + 100 vision, reimbursed 150.
        val data = build(
            listOf(
                row(20_000, "2026-03-05", "dental", id = "bill", split = "s1", total = 30_000, link = "c", linkType = LinkType.REIMBURSEMENT),
                row(10_000, "2026-03-05", "vision", id = "bill", split = "s2", total = 30_000, link = "c", linkType = LinkType.REIMBURSEMENT),
                income(15_000, "2026-03-20", sub = null, link = "c", linkType = LinkType.REIMBURSEMENT),
            ),
        )
        assertEquals(10_000, data.expense("dental"))
        assertEquals(5_000, data.expense("vision"))
        assertEquals(Summary(0, 15_000), data.summary())
    }

    @Test
    fun `one deposit can repay several expenses and odd cents are not lost`() {
        val data = build(
            listOf(
                row(3_333, "2026-03-02", "dental", link = "c", linkType = LinkType.REIMBURSEMENT),
                row(3_333, "2026-03-03", "vision", link = "c", linkType = LinkType.REIMBURSEMENT),
                row(3_334, "2026-03-04", "dental", link = "c", linkType = LinkType.REIMBURSEMENT),
                income(5_001, "2026-03-20", sub = null, link = "c", linkType = LinkType.REIMBURSEMENT),
            ),
        )
        assertEquals(Summary(0, 10_000 - 5_001), data.summary())
        assertEquals(listOf(1_667L, 1_667L, 1_667L).sum(), ReportEngine.spread(5_001, listOf(3_333, 3_333, 3_334)).sum())
        assertTrue(ReportEngine.spread(5_001, listOf(3_333, 3_333, 3_334)).zip(listOf(3_333L, 3_333L, 3_334L)).all { (r, w) -> r in 0..w })
    }

    @Test
    fun `a full refund zeroes the purchase and over-repayment is income`() {
        val refund = build(
            listOf(
                row(8_999, "2026-03-01", "clothing", link = "r", linkType = LinkType.REIMBURSEMENT),
                income(8_999, "2026-03-09", sub = null, link = "r", linkType = LinkType.REIMBURSEMENT),
            ),
        )
        assertEquals(Summary(0, 0), refund.summary())
        assertTrue(refund.entries.isEmpty())

        val over = build(
            listOf(
                row(5_000, "2026-03-01", "dental", link = "r", linkType = LinkType.REIMBURSEMENT),
                income(6_000, "2026-03-09", sub = null, link = "r", linkType = LinkType.REIMBURSEMENT),
            ),
        )
        assertEquals(Summary(incomeCents = 1_000, expenseCents = 0), over.summary())
    }

    @Test
    fun `exclusion interacts with reimbursement links`() {
        // The expense leg is excluded: neither it nor its repayment counts.
        val expenseOut = build(
            listOf(
                row(20_000, "2026-03-05", "dental", excluded = true, link = "c", linkType = LinkType.REIMBURSEMENT),
                income(16_000, "2026-03-19", sub = null, link = "c", linkType = LinkType.REIMBURSEMENT),
            ),
        )
        assertEquals(Summary(0, 0), expenseOut.summary())
        // The repayment leg is excluded: the expense counts in full.
        val repaymentOut = build(
            listOf(
                row(20_000, "2026-03-05", "dental", link = "c", linkType = LinkType.REIMBURSEMENT),
                income(16_000, "2026-03-19", sub = null, link = "c", linkType = LinkType.REIMBURSEMENT).copy(excluded = true),
            ),
        )
        assertEquals(Summary(0, 20_000), repaymentOut.summary())
    }

    @Test
    fun `splits, a reimbursement, an exclusion and a transfer together`() {
        val rows = listOf(
            // Superstore run split into grocery and clothing.
            row(7_000, "2026-03-02", "grocery", id = "store", split = "a", total = 9_000),
            row(2_000, "2026-03-02", "clothing", id = "store", split = "b", total = 9_000),
            // Dental visit, 80% reimbursed.
            row(20_000, "2026-03-05", "dental", link = "c", linkType = LinkType.REIMBURSEMENT),
            income(16_000, "2026-03-19", sub = null, link = "c", linkType = LinkType.REIMBURSEMENT),
            // Monthly fee excluded by a rule.
            row(1_695, "2026-03-31", null, excluded = true, account = "td"),
            // Card payment, both legs.
            row(60_000, "2026-03-20", account = "td", link = "p", linkType = LinkType.CARD_PAYMENT),
            income(60_000, "2026-03-21", sub = null, link = "p", linkType = LinkType.CARD_PAYMENT),
            income(300_000, "2026-03-15"),
        )
        val data = build(rows)
        assertEquals(Summary(incomeCents = 300_000, expenseCents = 13_000), data.summary())
        assertEquals(
            mapOf("food" to 7_000L, "health" to 4_000L, "goods" to 2_000L),
            data.totalsByCategory().associate { it.key to it.amountCents },
        )
        assertEquals(listOf("Food", "Health", "Goods"), data.totalsByCategory().map { it.label })
    }

    @Test
    fun `an unlinked refund under an expense category reduces that category`() {
        val data = build(
            listOf(
                row(8_000, "2026-03-01", "clothing"),
                row(3_000, "2026-03-09", "clothing", direction = Direction.INCOME),
                // An uncategorised inflow is income.
                row(500, "2026-03-10", null, direction = Direction.INCOME),
            ),
        )
        assertEquals(5_000, data.expense("clothing"))
        assertEquals(Summary(incomeCents = 500, expenseCents = 5_000), data.summary())
    }

    // ---- aggregations ------------------------------------------------------------------------

    private val quarter = listOf(
        row(40_000, "2026-01-10", "grocery", merchant = "Example Grocer"),
        row(42_000, "2026-02-11", "grocery", merchant = "Example Grocer"),
        row(6_000, "2026-02-14", "restaurant", merchant = "Bistro Example", account = "mc"),
        row(45_000, "2026-03-12", "grocery", merchant = "EXAMPLE GROCER"),
        row(9_000, "2026-03-20", "dental", merchant = "Westside Dental"),
        row(1_200, "2026-03-22", null, merchant = "Mystery"),
        income(300_000, "2026-01-15"),
        income(300_000, "2026-02-15"),
        income(310_000, "2026-03-15"),
    )

    @Test
    fun `totals by category, subcategory, merchant and account`() {
        val data = build(quarter, q1)
        assertEquals(
            listOf("food" to 133_000L, "health" to 9_000L, null to 1_200L),
            data.totalsByCategory().map { it.key to it.amountCents },
        )
        assertEquals(ReportData.UNCATEGORIZED, data.totalsByCategory().last().label)
        assertEquals(listOf("grocery" to 127_000L, "restaurant" to 6_000L), data.totalsBySubcategory(categoryId = "food").map { it.key to it.amountCents })
        // Merchants group by normalised name, whatever the capitalisation.
        val top = data.topMerchants(2)
        assertEquals(listOf(127_000L, 9_000L), top.map { it.amountCents })
        assertEquals("Example Grocer", top.first().label)
        assertEquals(3, top.first().count)
        assertEquals(mapOf("visa" to 137_200L, "mc" to 6_000L), data.totalsByAccount().associate { it.key to it.amountCents })
        assertEquals(listOf("income" to 910_000L), data.totalsByCategory(EntryKind.INCOME).map { it.key to it.amountCents })
    }

    @Test
    fun `monthly series are zero-filled`() {
        val data = build(quarter, q1)
        assertEquals(listOf(YearMonth.of(2026, 1), YearMonth.of(2026, 2), YearMonth.of(2026, 3)), data.months)
        assertEquals(listOf(40_000L, 48_000L, 55_200L), data.totalsByMonth().map { it.amountCents })
        val health = data.categorySeries().first { it.key == "health" }
        assertEquals(listOf(0L, 0L, 9_000L), health.points.map { it.amountCents })
        val restaurant = data.subcategorySeries().first { it.key == "restaurant" }
        assertEquals(listOf(0L, 6_000L, 0L), restaurant.points.map { it.amountCents })
        // Asking for a line that has no data still returns it, flat.
        val vision = data.subcategorySeries(subcategoryIds = listOf("vision")).single()
        assertEquals("Vision", vision.label)
        assertEquals(listOf(0L, 0L, 0L), vision.points.map { it.amountCents })
        assertEquals(
            listOf(260_000L, 252_000L, 254_800L),
            data.incomeVsExpenseByMonth().map { it.netCents },
        )
    }

    @Test
    fun `account filter and custom filters`() {
        val data = build(quarter, q1, ReportOptions(accountIds = setOf("mc")))
        assertEquals(Summary(0, 6_000), data.summary())
        assertEquals(127_000, build(quarter, q1).filtered { it.subcategoryId == "grocery" }.summary().expenseCents)
    }

    @Test
    fun `period over period comparison`() {
        val now = build(quarter, march)
        val before = build(quarter, march.previous())
        assertEquals(DateRange.ofMonth(YearMonth.of(2026, 2)), march.previous())
        val byKey = now.compareTo(before).associateBy { it.key }
        assertEquals(-3_000, byKey.getValue("food").deltaCents)
        assertEquals(45_000, byKey.getValue("food").currentCents)
        assertEquals(48_000, byKey.getValue("food").previousCents)
        assertEquals(-0.0625, byKey.getValue("food").changeRatio!!, 1e-9)
        assertEquals(9_000, byKey.getValue("health").deltaCents)
        assertNull(byKey.getValue("health").changeRatio)
        // Biggest change first.
        assertEquals("health", now.compareTo(before).first().key)
        val subs = now.compareTo(before, GroupBy.SUBCATEGORY).associateBy { it.key }
        assertEquals(-6_000, subs.getValue("restaurant").deltaCents)
    }

    @Test
    fun `date range helpers`() {
        assertEquals(DateRange(LocalDate.parse("2025-10-01"), LocalDate.parse("2025-12-31")), q1.previous())
        val partial = DateRange(LocalDate.parse("2026-03-10"), LocalDate.parse("2026-03-19"))
        assertEquals(DateRange(LocalDate.parse("2026-02-28"), LocalDate.parse("2026-03-09")), partial.previous())
        assertEquals(DateRange(LocalDate.parse("2025-03-10"), LocalDate.parse("2025-03-19")), partial.previousYear())
        assertEquals(q1, DateRange.trailingMonths(YearMonth.of(2026, 3), 3))
        assertEquals(12, DateRange.ofYear(2026).months().size)
        assertThrows(IllegalArgumentException::class.java) { DateRange(LocalDate.parse("2026-03-02"), LocalDate.parse("2026-03-01")) }
    }

    @Test
    fun `budget against actual per subcategory per month`() {
        val lines = build(quarter, q1).budgetVsActual()
        // Budgeted subcategories plus any with spending; Vision (no budget, no spending) is absent.
        assertEquals(setOf("grocery", "restaurant", "dental", "clothing"), lines.map { it.subcategoryId }.toSet())
        assertEquals(4 * 3, lines.size)
        val grocery = lines.filter { it.subcategoryId == "grocery" }
        assertEquals(listOf(90_000L, 90_000L, 90_000L), grocery.map { it.budgetCents })
        assertEquals(listOf(40_000L, 42_000L, 45_000L), grocery.map { it.actualCents })
        assertEquals(50_000L, grocery.first().remainingCents)
        val dental = lines.first { it.subcategoryId == "dental" && it.month == YearMonth.of(2026, 3) }
        assertEquals(-1_500L, dental.remainingCents)

        val totals = build(quarter, q1).budgetVsActualTotals().associateBy { it.subcategoryId }
        assertEquals(270_000L, totals.getValue("grocery").budgetCents)
        assertEquals(127_000L, totals.getValue("grocery").actualCents)
        assertEquals(30_000L, totals.getValue("clothing").remainingCents)
    }

    @Test
    fun `budgets are prorated for partial months and netted spending is what counts`() {
        // 10 of March's 31 days.
        val partial = DateRange(LocalDate.parse("2026-03-01"), LocalDate.parse("2026-03-10"))
        val rows = listOf(
            row(20_000, "2026-03-05", "dental", link = "c", linkType = LinkType.REIMBURSEMENT),
            income(16_000, "2026-03-19", sub = null, link = "c", linkType = LinkType.REIMBURSEMENT),
        )
        val dental = build(rows, partial).budgetVsActual().single { it.subcategoryId == "dental" }
        assertEquals(2_419L, dental.budgetCents) // 7500 * 10 / 31 = 2419.35
        assertEquals(4_000L, dental.actualCents)
        // A range from mid-January to mid-March: whole February, parts of the other two.
        val spanning = build(emptyList(), DateRange(LocalDate.parse("2026-01-17"), LocalDate.parse("2026-03-15")))
        val grocery = spanning.budgetVsActual().filter { it.subcategoryId == "grocery" }
        assertEquals(listOf(43_548L, 90_000L, 43_548L), grocery.map { it.budgetCents }) // 15/31 of 900.00
    }

    @Test
    fun `trailing averages over three, six and twelve months`() {
        val rows = (1..12).map { m -> row(m * 1_000L, "2025-%02d-15".format(m), "grocery") } +
            row(12_000, "2025-12-20", "dental")
        val year = build(rows, DateRange.ofYear(2025))
        val grocery = year.trailingAverages(GroupBy.SUBCATEGORY).first { it.key == "grocery" }
        assertEquals(mapOf(3 to 11_000L, 6 to 9_500L, 12 to 6_500L), grocery.averages)
        val dental = year.trailingAverages(GroupBy.SUBCATEGORY).first { it.key == "dental" }
        assertEquals(mapOf(3 to 4_000L, 6 to 2_000L, 12 to 1_000L), dental.averages)
        assertEquals(mapOf(3 to 15_000L, 6 to 11_500L, 12 to 7_500L), year.trailingAverageTotal())
        // Windows longer than the loaded range are left out rather than guessed.
        val half = build(rows, DateRange.ofMonths(YearMonth.of(2025, 7), YearMonth.of(2025, 12)))
        assertEquals(setOf(3, 6), half.trailingAverages(GroupBy.CATEGORY).first().averages.keys)
    }
}
