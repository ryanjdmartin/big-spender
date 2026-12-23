package com.publabs.bigspender.ui.overview

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.data.repo.TransactionRepository
import com.publabs.bigspender.domain.report.BudgetTotal
import com.publabs.bigspender.domain.report.Comparison
import com.publabs.bigspender.domain.report.DateRange
import com.publabs.bigspender.domain.report.EntryKind
import com.publabs.bigspender.domain.report.GroupBy
import com.publabs.bigspender.domain.report.GroupTotal
import com.publabs.bigspender.domain.report.MonthSummary
import com.publabs.bigspender.domain.report.ReportData
import com.publabs.bigspender.domain.report.ReportService
import com.publabs.bigspender.domain.report.Summary
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

/** A category's total for the period beside the previous period's. [key] is null for uncategorised. */
data class CategoryLine(
    val key: String?,
    val label: String,
    val amountCents: Long,
    val count: Int,
    val previousCents: Long,
)

/** Everything the Summary and Budget tabs draw for one period. All figures come from `ReportData`. */
data class OverviewReport(
    val period: Period,
    val summary: Summary,
    val previous: Summary,
    /** The twelve months ending with the period's last month. */
    val monthly: List<MonthSummary>,
    val expenseCategories: List<CategoryLine>,
    val incomeCategories: List<CategoryLine>,
    val topMerchants: List<GroupTotal>,
    val budget: List<BudgetTotal>,
) {
    val isEmpty: Boolean
        get() = expenseCategories.isEmpty() && incomeCategories.isEmpty() && monthly.all { it.incomeCents == 0L && it.expenseCents == 0L }
}

data class OverviewState(
    val period: Period,
    /** Null while the first load of this period is running. */
    val report: OverviewReport? = null,
    val uncategorizedCount: Int = 0,
    val provisionalCount: Int = 0,
    val error: String? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class OverviewViewModel(
    private val reports: ReportService,
    transactions: TransactionRepository,
    private val today: () -> LocalDate = LocalDate::now,
) : ViewModel() {

    private val period = MutableStateFlow(Period.month(YearMonth.from(today())))

    private val report: StateFlow<Result<OverviewReport>?> = period
        .flatMapLatest { p ->
            combine(
                reports.observe(p.range),
                reports.observe(p.range.previous()),
                reports.observe(DateRange.trailingMonths(YearMonth.from(p.range.to), CHART_MONTHS)),
            ) { current, previous, trend -> Result.success(buildReport(p, current, previous, trend)) }
                .catch { emit(Result.failure(it)) }
                .flowOn(Dispatchers.Default)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val provisionalCount = transactions.observe(TransactionFilter(provisional = true)).map { rows -> rows.count { !it.isSecret } }

    val state: StateFlow<OverviewState> = combine(
        period, report, transactions.observeUncategorizedCount(), provisionalCount,
    ) { p, result, uncategorized, provisional ->
        // A report for another period is stale while the new one loads: show the loading state instead.
        val loaded = result?.getOrNull()?.takeIf { it.period == p }
        OverviewState(p, loaded, uncategorized, provisional, result?.exceptionOrNull()?.let { it.message ?: "Could not load the report" })
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), OverviewState(period.value))

    fun step(direction: Int) = period.update { it.step(direction) }
    fun setKind(kind: PeriodKind) = period.update { it.withKind(kind, today()) }
    fun setCustom(from: LocalDate, to: LocalDate) {
        period.value = Period.custom(from, to)
    }
    /** Jumps back to the period containing today (a custom range becomes this month). */
    fun goToToday() = period.update {
        val kind = if (it.kind == PeriodKind.CUSTOM) PeriodKind.MONTH else it.kind
        Period.month(YearMonth.from(today())).withKind(kind, today())
    }

    companion object {
        const val CHART_MONTHS = 12
        const val TOP_MERCHANTS = 8

        fun buildReport(period: Period, current: ReportData, previous: ReportData, trend: ReportData): OverviewReport =
            OverviewReport(
                period = period,
                summary = current.summary(),
                previous = previous.summary(),
                monthly = trend.incomeVsExpenseByMonth(),
                expenseCategories = categoryLines(current, previous, EntryKind.EXPENSE),
                incomeCategories = categoryLines(current, previous, EntryKind.INCOME),
                topMerchants = current.topMerchants(TOP_MERCHANTS),
                budget = current.budgetVsActualTotals(),
            )

        /** This period's category totals (largest first), each with the previous period's figure. */
        private fun categoryLines(current: ReportData, previous: ReportData, kind: EntryKind): List<CategoryLine> {
            val before: Map<String?, Comparison> = current.compareTo(previous, GroupBy.CATEGORY, kind).associateBy { it.key }
            return current.totalsByCategory(kind).map { total ->
                CategoryLine(total.key, total.label, total.amountCents, total.count, before[total.key]?.previousCents ?: 0L)
            }
        }
    }
}
