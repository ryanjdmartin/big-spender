package com.publabs.bigspender.ui.overview

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.domain.report.DateRange
import com.publabs.bigspender.domain.report.EntryKind
import com.publabs.bigspender.domain.report.GroupTotal
import com.publabs.bigspender.domain.report.MonthTotal
import com.publabs.bigspender.domain.report.ReportData
import com.publabs.bigspender.domain.report.ReportService
import com.publabs.bigspender.ui.components.AppScreen
import com.publabs.bigspender.ui.components.EmptyState
import com.publabs.bigspender.ui.components.LoadingBox
import com.publabs.bigspender.ui.components.charts.BarChart
import com.publabs.bigspender.ui.components.charts.BarListItem
import com.publabs.bigspender.ui.components.charts.ChartCard
import com.publabs.bigspender.ui.components.charts.ChartTable
import com.publabs.bigspender.ui.components.charts.HorizontalBarList
import com.publabs.bigspender.ui.components.charts.PlotSeries
import com.publabs.bigspender.ui.containerViewModel
import com.publabs.bigspender.ui.formatCents
import com.publabs.bigspender.ui.monthAxisLabel
import java.time.YearMonth
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn

data class CategoryDrillState(
    val loading: Boolean = true,
    val categoryName: String = "",
    val totalCents: Long = 0,
    val subcategories: List<GroupTotal> = emptyList(),
    /** The category's total for each of the twelve months ending with the range's last month. */
    val monthly: List<MonthTotal> = emptyList(),
    val error: String? = null,
)

class CategoryDrillViewModel(
    reports: ReportService,
    private val categoryId: String,
    val range: DateRange,
    private val kind: EntryKind,
) : ViewModel() {
    val state: StateFlow<CategoryDrillState> = combine(
        reports.observe(range),
        reports.observe(DateRange.trailingMonths(YearMonth.from(range.to), 12)),
    ) { current, trend -> build(current, trend) }
        .flowOn(Dispatchers.Default)
        .catch { emit(CategoryDrillState(loading = false, error = it.message ?: "Could not load")) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), CategoryDrillState())

    private fun build(current: ReportData, trend: ReportData): CategoryDrillState {
        val subcategories = current.totalsBySubcategory(kind, categoryId)
        return CategoryDrillState(
            loading = false,
            categoryName = current.catalog.categoryName(categoryId) ?: "Category",
            totalCents = current.totalsByCategory(kind).firstOrNull { it.key == categoryId }?.amountCents ?: 0L,
            subcategories = subcategories,
            monthly = trend.categorySeries(kind, listOf(categoryId)).firstOrNull()?.points.orEmpty(),
        )
    }
}

/** One category for a period: its subcategories ranked, and its last twelve months. */
@Composable
fun CategoryDrillScreen(
    categoryId: String,
    range: DateRange,
    income: Boolean,
    periodLabel: String,
    onBack: () -> Unit,
    onOpenSubcategory: (subcategoryId: String?) -> Unit,
    onOpenAll: () -> Unit,
) {
    val viewModel = containerViewModel {
        CategoryDrillViewModel(it.reports, categoryId, range, if (income) EntryKind.INCOME else EntryKind.EXPENSE)
    }
    val state by viewModel.state.collectAsStateWithLifecycle()
    AppScreen(title = state.categoryName.ifEmpty { "Category" }, onBack = onBack) { padding ->
        when {
            state.loading -> LoadingBox(Modifier.padding(padding))
            state.error != null -> EmptyState("Could not load this category", Modifier.padding(padding), body = state.error)
            else -> LazyColumn(
                Modifier.padding(padding).fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item(key = "subs") {
                    ChartCard(
                        "${formatCents(state.totalCents)} ${if (income) "received" else "spent"}",
                        subtitle = "$periodLabel · tap a subcategory for its transactions",
                    ) {
                        HorizontalBarList(
                            state.subcategories.map {
                                BarListItem(it.key, it.label, it.amountCents, if (it.count == 1) "1 transaction" else "${it.count} transactions")
                            },
                            slot = if (income) 2 else 0,
                            onClick = { onOpenSubcategory(it.key) },
                        )
                    }
                }
                item(key = "all") {
                    OutlinedButton(onClick = onOpenAll) { Text("All transactions in this category") }
                }
                if (state.monthly.isNotEmpty()) {
                    item(key = "monthly") {
                        val labels = state.monthly.mapIndexed { i, m -> monthAxisLabel(m.month, withYear = i == 0 || m.month.monthValue == 1) }
                        val series = listOf(PlotSeries(state.categoryName, state.monthly.map { it.amountCents }, slot = if (income) 2 else 0))
                        ChartCard("${state.categoryName} by month", subtitle = "12 months", table = ChartTable(labels, series)) {
                            BarChart(labels, series)
                        }
                    }
                }
            }
        }
    }
}
