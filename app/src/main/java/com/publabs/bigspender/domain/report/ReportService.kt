package com.publabs.bigspender.domain.report

import com.publabs.bigspender.data.repo.CategoryRepository
import com.publabs.bigspender.data.repo.CategoryWithSubcategories
import com.publabs.bigspender.data.repo.TransactionRepository
import java.time.YearMonth
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/** Two periods side by side; `current.compareTo(previous, ...)` gives the per-group changes. */
data class PeriodComparison(val current: ReportData, val previous: ReportData)

/**
 * Loads report rows (padded so linked reimbursements net correctly) and the category tree and
 * hands back a [ReportData], whose functions are the aggregations.
 */
class ReportService(
    private val transactions: TransactionRepository,
    private val categories: CategoryRepository,
) {
    suspend fun catalog(): ReportCatalog = catalogOf(categories.getTree(includeArchived = true))

    suspend fun load(range: DateRange, options: ReportOptions = ReportOptions()): ReportData {
        val rows = transactions.reportRows(
            range.from.minusDays(ReportEngine.LINK_LOOKAROUND_DAYS),
            range.to.plusDays(ReportEngine.LINK_LOOKAROUND_DAYS),
        )
        return ReportEngine.build(rows, range, options, catalog())
    }

    /** Re-emits whenever transactions, splits, links or categories change. */
    fun observe(range: DateRange, options: ReportOptions = ReportOptions()): Flow<ReportData> = combine(
        transactions.observeReportRows(
            range.from.minusDays(ReportEngine.LINK_LOOKAROUND_DAYS),
            range.to.plusDays(ReportEngine.LINK_LOOKAROUND_DAYS),
        ),
        categories.observeTree(includeArchived = true),
    ) { rows, tree -> ReportEngine.build(rows, range, options, catalogOf(tree)) }

    /** [range] and the period before it (by default the same-length period immediately before). */
    suspend fun compare(
        range: DateRange,
        previous: DateRange = range.previous(),
        options: ReportOptions = ReportOptions(),
    ): PeriodComparison = PeriodComparison(load(range, options), load(previous, options))

    /** The [months] calendar months ending with [last], ready for `trailingAverages()` and month charts. */
    suspend fun loadTrailingMonths(last: YearMonth, months: Int = 12, options: ReportOptions = ReportOptions()): ReportData =
        load(DateRange.trailingMonths(last, months), options)

    private fun catalogOf(tree: List<CategoryWithSubcategories>): ReportCatalog = ReportCatalog(
        tree.flatMap { node ->
            node.subcategories.map { sub ->
                SubcategoryInfo(
                    id = sub.id,
                    name = sub.name,
                    categoryId = node.category.id,
                    categoryName = node.category.name,
                    kind = node.category.kind,
                    monthlyBudgetCents = sub.monthlyBudgetCents,
                )
            }
        },
    )
}
