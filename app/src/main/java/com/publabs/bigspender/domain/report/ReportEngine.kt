package com.publabs.bigspender.domain.report

import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.data.model.ReportRow
import com.publabs.bigspender.domain.categorize.MerchantNormalizer
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit

/** An inclusive date range. */
data class DateRange(val from: LocalDate, val to: LocalDate) {
    init {
        require(!to.isBefore(from)) { "Range ends ($to) before it starts ($from)" }
    }

    val days: Long get() = ChronoUnit.DAYS.between(from, to) + 1

    operator fun contains(date: LocalDate): Boolean = !date.isBefore(from) && !date.isAfter(to)

    /** Every calendar month the range touches, in order. */
    fun months(): List<YearMonth> {
        val out = ArrayList<YearMonth>()
        var m = YearMonth.from(from)
        val last = YearMonth.from(to)
        while (!m.isAfter(last)) {
            out += m
            m = m.plusMonths(1)
        }
        return out
    }

    /** True when the range is made of complete calendar months. */
    val isWholeMonths: Boolean get() = from.dayOfMonth == 1 && to == YearMonth.from(to).atEndOfMonth()

    /**
     * The period of the same length immediately before this one: the same number of calendar
     * months for a whole-month range (March -> February), otherwise the same number of days.
     */
    fun previous(): DateRange = if (isWholeMonths) {
        val count = months().size.toLong()
        val start = YearMonth.from(from).minusMonths(count)
        DateRange(start.atDay(1), YearMonth.from(from).minusMonths(1).atEndOfMonth())
    } else {
        DateRange(from.minusDays(days), from.minusDays(1))
    }

    /** The same dates one year earlier. */
    fun previousYear(): DateRange = DateRange(from.minusYears(1), to.minusYears(1))

    companion object {
        fun ofMonth(month: YearMonth): DateRange = DateRange(month.atDay(1), month.atEndOfMonth())
        fun ofMonths(first: YearMonth, last: YearMonth): DateRange = DateRange(first.atDay(1), last.atEndOfMonth())
        fun ofYear(year: Int): DateRange = DateRange(LocalDate.of(year, 1, 1), LocalDate.of(year, 12, 31))

        /** The [count] calendar months ending with [last] (inclusive). */
        fun trailingMonths(last: YearMonth, count: Int): DateRange = ofMonths(last.minusMonths(count - 1L), last)
    }
}

data class ReportOptions(
    /** Count notification captures / pending rows that no statement has confirmed yet. */
    val includeProvisional: Boolean = true,
    /** Count rows the household excluded from totals (off by default: excluded means out). */
    val includeExcluded: Boolean = false,
    /** Count this user's hidden (secret) rows. Off by default, so both phones show the same totals until the reveal. */
    val includeSecret: Boolean = false,
    /** Restrict to these accounts; null = all. */
    val accountIds: Set<String>? = null,
)

/** Which side of the ledger an amount belongs to. */
enum class EntryKind { EXPENSE, INCOME }

/**
 * One amount as reports count it, after exclusions, link handling and reimbursement netting.
 * [amountCents] is positive for money in the bucket's normal direction and negative for the
 * opposite (an unlinked refund filed under an expense category reduces that category).
 */
data class ReportEntry(
    val transactionId: String,
    val date: LocalDate,
    val accountId: String,
    val kind: EntryKind,
    val subcategoryId: String?,
    val categoryId: String?,
    val merchant: String,
    val amountCents: Long,
) {
    val month: YearMonth get() = YearMonth.from(date)
}

data class SubcategoryInfo(
    val id: String,
    val name: String,
    val categoryId: String,
    val categoryName: String,
    val kind: CategoryKind,
    val monthlyBudgetCents: Long? = null,
)

/** Names, kinds and budgets of the category tree, so reports can label and classify amounts. */
class ReportCatalog(subcategories: Collection<SubcategoryInfo>) {
    val subcategories: Map<String, SubcategoryInfo> = subcategories.associateBy { it.id }
    private val categoryKinds: Map<String, CategoryKind> = subcategories.associate { it.categoryId to it.kind }
    private val categoryNames: Map<String, String> = subcategories.associate { it.categoryId to it.categoryName }

    fun kindOfCategory(categoryId: String?): CategoryKind? = categoryId?.let(categoryKinds::get)
    fun categoryName(categoryId: String?): String? = categoryId?.let(categoryNames::get)
    fun subcategoryName(subcategoryId: String?): String? = subcategoryId?.let { subcategories[it]?.name }

    companion object {
        val EMPTY = ReportCatalog(emptyList())
    }
}

/**
 * THE definition of what counts in totals. Everything that shows a number (charts, budget
 * screen, chat tools) should go through [build] and the functions on [ReportData].
 *
 * Rules, applied in this order:
 *  1. Rows with `excluded` are out (unless [ReportOptions.includeExcluded]), and so are hidden
 *     (secret) rows (unless [ReportOptions.includeSecret]); provisional rows are in (unless
 *     [ReportOptions.includeProvisional] is false).
 *  2. Rows of an active INTERNAL_TRANSFER or CARD_PAYMENT link are out: neither spending nor income.
 *  3. Active REIMBURSEMENT links are netted per link: the INCOME legs' total is subtracted from the
 *     EXPENSE legs (spread over them, and over their splits, in proportion to their amounts) and is
 *     not income. The reduction is booked on the expense's own date and category, so a claim paid
 *     in March for a February dentist visit lowers February's dental spending. Money repaid beyond
 *     the expenses' total is income on the inflow's date. An inflow whose expense leg was left out
 *     by rule 1 (the household excluded the expense) is dropped with it rather than shown as income.
 *     An inflow whose expense leg is not among the rows at all (further away than the loaded
 *     dates, deleted, or never synced to this phone) counts as income on its own date: the expense
 *     was counted in full in its own month, so dropping the repayment would lose the money.
 *  4. Everything else counts once. A row filed under an EXPENSE category is spending and one under
 *     an INCOME category is income, whatever its direction: money flowing the other way (an
 *     unlinked refund under "Clothing") is a negative amount in that bucket. Uncategorised rows
 *     are classified by direction.
 *  5. Only then is the result cut down to the requested dates and accounts.
 *
 * Because of rule 3, callers should pass rows from [LINK_LOOKAROUND_DAYS] either side of the range
 * (`ReportService` does); with only the range's own rows, cross-range reimbursements are not netted.
 */
object ReportEngine {
    /** Padding to load around a range so both legs of a reimbursement are present. */
    const val LINK_LOOKAROUND_DAYS = 100L

    fun build(
        rows: List<ReportRow>,
        range: DateRange,
        options: ReportOptions = ReportOptions(),
        catalog: ReportCatalog = ReportCatalog.EMPTY,
    ): ReportData = ReportData(range, entries(rows, range, options, catalog), catalog)

    fun entries(
        rows: List<ReportRow>,
        range: DateRange,
        options: ReportOptions = ReportOptions(),
        catalog: ReportCatalog = ReportCatalog.EMPTY,
    ): List<ReportEntry> {
        val out = ArrayList<ReportEntry>()
        val reimbursements = LinkedHashMap<String, MutableList<ReportRow>>()
        // Reimbursement groups with an expense leg that rule 1 left out.
        val hiddenExpenseGroups = HashSet<String>()
        for (row in rows) {
            if ((row.excluded && !options.includeExcluded) || (row.provisional && !options.includeProvisional) ||
                (row.secretOwnerUid != null && !options.includeSecret)
            ) {
                if (row.linkType == LinkType.REIMBURSEMENT && row.direction == Direction.EXPENSE) {
                    row.linkGroupId?.let(hiddenExpenseGroups::add)
                }
                continue
            }
            when (row.linkType) {
                LinkType.INTERNAL_TRANSFER, LinkType.CARD_PAYMENT -> continue
                LinkType.REIMBURSEMENT -> {
                    val group = row.linkGroupId
                    if (group == null) entry(row, row.amountCents, catalog)?.let(out::add)
                    else reimbursements.getOrPut(group) { ArrayList() } += row
                }
                null -> entry(row, row.amountCents, catalog)?.let(out::add)
            }
        }
        for ((id, group) in reimbursements) net(group, expenseHidden = id in hiddenExpenseGroups, catalog, out)
        return out
            .filter { it.date in range && (options.accountIds == null || it.accountId in options.accountIds) }
            .sortedWith(compareBy<ReportEntry> { it.date }.thenBy { it.transactionId })
    }

    private fun net(group: List<ReportRow>, expenseHidden: Boolean, catalog: ReportCatalog, out: MutableList<ReportEntry>) {
        val expenses = group.filter { it.direction == Direction.EXPENSE }
        val inflows = group.filter { it.direction == Direction.INCOME }
        if (expenses.isEmpty()) {
            // Repayment of an excluded expense: out with it. Repayment of an expense that is not
            // among the rows: nothing to net against, so it is money in.
            if (!expenseHidden) inflows.forEach { entry(it, it.amountCents, catalog)?.let(out::add) }
            return
        }
        val repaid = inflows.sumOf { it.amountCents }
        val spent = expenses.sumOf { it.amountCents }
        val reductions = spread(minOf(repaid, spent), expenses.map { it.amountCents })
        expenses.forEachIndexed { i, row -> entry(row, row.amountCents - reductions[i], catalog)?.let(out::add) }
        val excess = repaid - spent
        if (excess > 0) entry(inflows.first(), excess, catalog)?.let(out::add)
    }

    /** Splits [amount] over [weights] in proportion, to the cent, never exceeding a weight. */
    internal fun spread(amount: Long, weights: List<Long>): List<Long> {
        val total = weights.sum()
        if (amount <= 0 || total <= 0) return weights.map { 0L }
        if (amount >= total) return weights
        val shares = weights.map { it * amount / total }.toMutableList()
        var left = amount - shares.sum()
        // Hand the rounding remainder to the rows with the largest fractional part.
        val order = weights.indices.sortedByDescending { (weights[it] * amount) % total }
        for (i in order) {
            if (left <= 0) break
            if (shares[i] < weights[i]) {
                shares[i] += 1
                left--
            }
        }
        return shares
    }

    private fun entry(row: ReportRow, amountCents: Long, catalog: ReportCatalog): ReportEntry? {
        if (amountCents == 0L) return null
        val categoryId = row.categoryId ?: catalog.subcategories[row.subcategoryId]?.categoryId
        val byDirection = if (row.direction == Direction.EXPENSE) EntryKind.EXPENSE else EntryKind.INCOME
        val kind = when (catalog.kindOfCategory(categoryId)) {
            CategoryKind.EXPENSE -> EntryKind.EXPENSE
            CategoryKind.INCOME -> EntryKind.INCOME
            null -> byDirection
        }
        return ReportEntry(
            transactionId = row.transactionId,
            date = row.date,
            accountId = row.accountId,
            kind = kind,
            subcategoryId = row.subcategoryId,
            categoryId = categoryId,
            merchant = row.merchant,
            amountCents = if (kind == byDirection) amountCents else -amountCents,
        )
    }
}

data class Summary(val incomeCents: Long, val expenseCents: Long) {
    val netCents: Long get() = incomeCents - expenseCents
}

/** A total for one category / subcategory / merchant / account. [key] is null for "uncategorised". */
data class GroupTotal(
    val key: String?,
    val label: String,
    val amountCents: Long,
    /** Counted amounts in the group; a split transaction contributes one per split. */
    val count: Int,
    /** Distinct transactions behind [count]. */
    val transactionCount: Int = count,
)

data class MonthTotal(val month: YearMonth, val amountCents: Long)

data class MonthSummary(val month: YearMonth, val incomeCents: Long, val expenseCents: Long) {
    val netCents: Long get() = incomeCents - expenseCents
}

/** One line of a chart: a value for every month of the range (zero where nothing happened). */
data class Series(val key: String?, val label: String, val points: List<MonthTotal>) {
    val totalCents: Long get() = points.sumOf { it.amountCents }
}

data class BudgetLine(
    val subcategoryId: String,
    val subcategoryName: String,
    val categoryId: String,
    val categoryName: String,
    val month: YearMonth,
    /** The monthly budget, prorated when the range covers only part of [month]. Null = no budget. */
    val budgetCents: Long?,
    val actualCents: Long,
) {
    /** Positive when under budget; null without a budget. */
    val remainingCents: Long? get() = budgetCents?.let { it - actualCents }
}

data class BudgetTotal(
    val subcategoryId: String,
    val subcategoryName: String,
    val categoryId: String,
    val categoryName: String,
    val budgetCents: Long?,
    val actualCents: Long,
) {
    val remainingCents: Long? get() = budgetCents?.let { it - actualCents }
}

data class Comparison(
    val key: String?,
    val label: String,
    val currentCents: Long,
    val previousCents: Long,
) {
    val deltaCents: Long get() = currentCents - previousCents

    /** Change relative to the previous period (0.25 = up 25%); null when there was nothing before. */
    val changeRatio: Double? get() = if (previousCents == 0L) null else deltaCents.toDouble() / previousCents
}

/** Average monthly amount over trailing windows, e.g. `averages[3]` = mean of the last three months. */
data class TrailingAverage(val key: String?, val label: String, val averages: Map<Int, Long>)

enum class GroupBy { CATEGORY, SUBCATEGORY, MERCHANT, ACCOUNT }

/**
 * The counted amounts for a date range plus every aggregation the app shows. Pure and immutable:
 * build it with [ReportEngine.build] (or `ReportService.load` / `observe`).
 */
class ReportData(
    val range: DateRange,
    val entries: List<ReportEntry>,
    val catalog: ReportCatalog = ReportCatalog.EMPTY,
) {
    val months: List<YearMonth> = range.months()

    fun summary(): Summary = Summary(
        incomeCents = entries.filter { it.kind == EntryKind.INCOME }.sumOf { it.amountCents },
        expenseCents = entries.filter { it.kind == EntryKind.EXPENSE }.sumOf { it.amountCents },
    )

    /** The same data restricted to some entries (one category, one account...). */
    fun filtered(predicate: (ReportEntry) -> Boolean): ReportData = ReportData(range, entries.filter(predicate), catalog)

    // ---- totals --------------------------------------------------------------------------------

    /** Totals of [kind] grouped by [by], largest first. Account labels are the account ids. */
    fun totalsBy(by: GroupBy, kind: EntryKind = EntryKind.EXPENSE): List<GroupTotal> {
        val relevant = entries.filter { it.kind == kind }
        val groups = relevant.groupBy { keyOf(it, by) }
        return groups.map { (key, members) ->
            GroupTotal(
                key, labelOf(key, by, members), members.sumOf { it.amountCents }, members.size,
                members.distinctBy { it.transactionId }.size,
            )
        }.sortedWith(compareByDescending<GroupTotal> { it.amountCents }.thenBy { it.label })
    }

    fun totalsByCategory(kind: EntryKind = EntryKind.EXPENSE): List<GroupTotal> = totalsBy(GroupBy.CATEGORY, kind)

    /** Subcategory totals, optionally only those of [categoryId]. */
    fun totalsBySubcategory(kind: EntryKind = EntryKind.EXPENSE, categoryId: String? = null): List<GroupTotal> =
        (if (categoryId == null) this else filtered { it.categoryId == categoryId }).totalsBy(GroupBy.SUBCATEGORY, kind)

    fun totalsByMerchant(kind: EntryKind = EntryKind.EXPENSE): List<GroupTotal> = totalsBy(GroupBy.MERCHANT, kind)

    fun totalsByAccount(kind: EntryKind = EntryKind.EXPENSE): List<GroupTotal> = totalsBy(GroupBy.ACCOUNT, kind)

    fun topMerchants(limit: Int = 10, kind: EntryKind = EntryKind.EXPENSE): List<GroupTotal> =
        totalsByMerchant(kind).take(limit)

    /** One total per month of the range, zero-filled. */
    fun totalsByMonth(kind: EntryKind = EntryKind.EXPENSE): List<MonthTotal> = monthly(entries.filter { it.kind == kind })

    fun incomeVsExpenseByMonth(): List<MonthSummary> {
        val income = totalsByMonth(EntryKind.INCOME)
        val expense = totalsByMonth(EntryKind.EXPENSE)
        return months.indices.map { MonthSummary(months[it], income[it].amountCents, expense[it].amountCents) }
    }

    // ---- time series ---------------------------------------------------------------------------

    /**
     * Monthly series per category or subcategory (or merchant / account), zero-filled, largest
     * total first. [keys] restricts the result to those group keys and returns a (possibly all-zero)
     * series for each of them, so a chart keeps its lines when a month range has no data.
     */
    fun series(by: GroupBy, kind: EntryKind = EntryKind.EXPENSE, keys: Collection<String?>? = null): List<Series> {
        val relevant = entries.filter { it.kind == kind }
        val groups = relevant.groupBy { keyOf(it, by) }
        val wanted = keys?.distinct() ?: groups.keys.toList()
        return wanted.map { key ->
            val members = groups[key].orEmpty()
            Series(key, labelOf(key, by, members), monthly(members))
        }.sortedWith(compareByDescending<Series> { it.totalCents }.thenBy { it.label })
    }

    fun categorySeries(kind: EntryKind = EntryKind.EXPENSE, categoryIds: Collection<String?>? = null): List<Series> =
        series(GroupBy.CATEGORY, kind, categoryIds)

    fun subcategorySeries(
        kind: EntryKind = EntryKind.EXPENSE,
        categoryId: String? = null,
        subcategoryIds: Collection<String?>? = null,
    ): List<Series> =
        (if (categoryId == null) this else filtered { it.categoryId == categoryId })
            .series(GroupBy.SUBCATEGORY, kind, subcategoryIds)

    // ---- budget --------------------------------------------------------------------------------

    /**
     * Budget against actual spending for every expense subcategory that has a budget or any
     * spending, one line per month of the range. Budgets are monthly; a month only partly inside
     * the range gets the matching share (days in range / days in month).
     */
    fun budgetVsActual(): List<BudgetLine> {
        val actual = entries.filter { it.kind == EntryKind.EXPENSE && it.subcategoryId != null }
            .groupBy { it.subcategoryId!! to it.month }
            .mapValues { (_, members) -> members.sumOf { it.amountCents } }
        val spentIn = actual.keys.mapTo(HashSet()) { it.first }
        return catalog.subcategories.values
            .filter { it.kind == CategoryKind.EXPENSE && (it.monthlyBudgetCents != null || it.id in spentIn) }
            .sortedWith(compareBy<SubcategoryInfo> { it.categoryName }.thenBy { it.name })
            .flatMap { sub ->
                months.map { month ->
                    BudgetLine(
                        subcategoryId = sub.id,
                        subcategoryName = sub.name,
                        categoryId = sub.categoryId,
                        categoryName = sub.categoryName,
                        month = month,
                        budgetCents = sub.monthlyBudgetCents?.let { prorate(it, month) },
                        actualCents = actual[sub.id to month] ?: 0L,
                    )
                }
            }
    }

    /** [budgetVsActual] summed over the whole range, one line per subcategory. */
    fun budgetVsActualTotals(): List<BudgetTotal> = budgetVsActual().groupBy { it.subcategoryId }.values.map { lines ->
        val first = lines.first()
        BudgetTotal(
            subcategoryId = first.subcategoryId,
            subcategoryName = first.subcategoryName,
            categoryId = first.categoryId,
            categoryName = first.categoryName,
            budgetCents = if (first.budgetCents == null) null else lines.sumOf { it.budgetCents ?: 0L },
            actualCents = lines.sumOf { it.actualCents },
        )
    }

    /** The monthly [budgetCents] scaled to the part of [month] inside the range (half-up to the cent). */
    fun prorate(budgetCents: Long, month: YearMonth): Long {
        val start = maxOf(range.from, month.atDay(1))
        val end = minOf(range.to, month.atEndOfMonth())
        if (end.isBefore(start)) return 0
        val days = ChronoUnit.DAYS.between(start, end) + 1
        val length = month.lengthOfMonth()
        return if (days >= length) budgetCents else (budgetCents * days * 2 + length) / (2L * length)
    }

    // ---- comparisons and averages --------------------------------------------------------------

    /**
     * Period over period: this data against [previous] (e.g. `ReportService.load(range.previous())`),
     * for every group present in either. Sorted by the size of the change, biggest first.
     */
    fun compareTo(previous: ReportData, by: GroupBy = GroupBy.CATEGORY, kind: EntryKind = EntryKind.EXPENSE): List<Comparison> {
        val now = totalsBy(by, kind).associateBy { it.key }
        val before = previous.totalsBy(by, kind).associateBy { it.key }
        return (now.keys + before.keys).map { key ->
            Comparison(
                key = key,
                label = now[key]?.label ?: before.getValue(key).label,
                currentCents = now[key]?.amountCents ?: 0L,
                previousCents = before[key]?.amountCents ?: 0L,
            )
        }.sortedWith(compareByDescending<Comparison> { kotlin.math.abs(it.deltaCents) }.thenBy { it.label })
    }

    /**
     * Average monthly amount per group over the trailing [windows] (in months) that end with the
     * last month of the range. A window longer than the range is left out of the result, so load
     * at least as many months as the longest window (`DateRange.trailingMonths(month, 12)`).
     */
    fun trailingAverages(
        by: GroupBy = GroupBy.CATEGORY,
        kind: EntryKind = EntryKind.EXPENSE,
        windows: List<Int> = DEFAULT_WINDOWS,
    ): List<TrailingAverage> = series(by, kind).map { s ->
        TrailingAverage(
            key = s.key,
            label = s.label,
            averages = windows.filter { it in 1..s.points.size }.associateWith { n ->
                Math.round(s.points.takeLast(n).sumOf { it.amountCents }.toDouble() / n)
            },
        )
    }

    /** [trailingAverages] for the grand total of [kind]. */
    fun trailingAverageTotal(kind: EntryKind = EntryKind.EXPENSE, windows: List<Int> = DEFAULT_WINDOWS): Map<Int, Long> {
        val points = totalsByMonth(kind)
        return windows.filter { it in 1..points.size }.associateWith { n ->
            Math.round(points.takeLast(n).sumOf { it.amountCents }.toDouble() / n)
        }
    }

    // ---- internals -----------------------------------------------------------------------------

    private fun monthly(members: List<ReportEntry>): List<MonthTotal> {
        val byMonth = members.groupBy { it.month }.mapValues { (_, m) -> m.sumOf { it.amountCents } }
        return months.map { MonthTotal(it, byMonth[it] ?: 0L) }
    }

    private fun keyOf(entry: ReportEntry, by: GroupBy): String? = when (by) {
        GroupBy.CATEGORY -> entry.categoryId
        GroupBy.SUBCATEGORY -> entry.subcategoryId
        GroupBy.MERCHANT -> MerchantNormalizer.keyOf(entry.merchant)
        GroupBy.ACCOUNT -> entry.accountId
    }

    private fun labelOf(key: String?, by: GroupBy, members: List<ReportEntry>): String = when (by) {
        GroupBy.CATEGORY -> if (key == null) UNCATEGORIZED else catalog.categoryName(key) ?: key
        GroupBy.SUBCATEGORY -> if (key == null) UNCATEGORIZED else catalog.subcategoryName(key) ?: key
        GroupBy.MERCHANT ->
            members.groupingBy { it.merchant }.eachCount().maxByOrNull { it.value }?.key?.ifBlank { null } ?: UNKNOWN_MERCHANT
        GroupBy.ACCOUNT -> key.orEmpty()
    }

    companion object {
        const val UNCATEGORIZED = "Uncategorised"
        const val UNKNOWN_MERCHANT = "Unknown"
        val DEFAULT_WINDOWS = listOf(3, 6, 12)
    }
}
