package com.publabs.bigspender.ui.overview

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.TrendingDown
import androidx.compose.material.icons.automirrored.outlined.TrendingFlat
import androidx.compose.material.icons.automirrored.outlined.TrendingUp
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.publabs.bigspender.domain.report.BudgetTotal
import com.publabs.bigspender.domain.report.EntryKind
import com.publabs.bigspender.domain.report.GroupBy
import com.publabs.bigspender.ui.components.EmptyState
import com.publabs.bigspender.ui.components.LoadingBox
import com.publabs.bigspender.ui.components.charts.ChartCard
import com.publabs.bigspender.ui.components.charts.ChartTable
import com.publabs.bigspender.ui.components.charts.LineChart
import com.publabs.bigspender.ui.components.charts.LocalChartColors
import com.publabs.bigspender.ui.components.charts.MAX_CHART_SERIES
import com.publabs.bigspender.ui.components.charts.Meter
import com.publabs.bigspender.ui.components.charts.Swatch
import com.publabs.bigspender.ui.containerViewModel
import com.publabs.bigspender.ui.formatCents
import com.publabs.bigspender.ui.formatChangeRatio
import com.publabs.bigspender.ui.formatDollars
import com.publabs.bigspender.ui.monthYear
import kotlinx.coroutines.launch

/** The heart of the app: how categories or subcategories move month by month, with trailing averages. */
@Composable
internal fun TrendsTab(snackbar: SnackbarHostState) {
    val viewModel = containerViewModel { TrendsViewModel(it.reports, it.transactions) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val config = state.config
    val scope = rememberCoroutineScope()

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "what") {
            ChipRow {
                FilterChip(config.kind == EntryKind.EXPENSE, { viewModel.setKind(EntryKind.EXPENSE) }, { Text("Spending") })
                FilterChip(config.kind == EntryKind.INCOME, { viewModel.setKind(EntryKind.INCOME) }, { Text("Income") })
                Spacer(Modifier.width(8.dp))
                FilterChip(config.groupBy == GroupBy.CATEGORY, { viewModel.setGroupBy(GroupBy.CATEGORY) }, { Text("Categories") })
                FilterChip(config.groupBy == GroupBy.SUBCATEGORY, { viewModel.setGroupBy(GroupBy.SUBCATEGORY) }, { Text("Subcategories") })
            }
        }
        item(key = "span") {
            ChipRow {
                TrendsConfig.SPANS.forEach { span ->
                    FilterChip(
                        config.spanMonths == span, { viewModel.setSpan(span) },
                        { Text(if (span == TrendsConfig.ALL) "All time" else "$span months") },
                    )
                }
                FilterChip(
                    config.includeCurrentMonth, { viewModel.setIncludeCurrentMonth(!config.includeCurrentMonth) },
                    { Text("Include this month so far") },
                )
            }
        }
        item(key = "smoothing") {
            ChipRow {
                TrendsConfig.SMOOTHINGS.forEach { window ->
                    FilterChip(
                        config.smoothing == window, { viewModel.setSmoothing(window) },
                        { Text(if (window == 1) "Each month" else "$window-month average") },
                    )
                }
            }
        }
        val view = state.view
        when {
            state.error != null -> item(key = "error") { EmptyState("Could not load trends", body = state.error) }
            view == null -> item(key = "loading") { Box(Modifier.fillMaxWidth().heightIn(min = 240.dp)) { LoadingBox() } }
            view.rows.isEmpty() -> item(key = "empty") {
                EmptyState(
                    if (config.kind == EntryKind.EXPENSE) "No spending in these months" else "No income in these months",
                    body = "Trends appear once there are categorised transactions over a few months.",
                )
            }
            else -> {
                item(key = "chart") {
                    val what = if (config.kind == EntryKind.EXPENSE) "Spending" else "Income"
                    val how = if (config.smoothing == 1) "per month" else "${config.smoothing}-month trailing average"
                    ChartCard(
                        "$what over time",
                        modifier = Modifier.padding(horizontal = 16.dp),
                        subtitle = "$how · to ${monthYear(view.lastMonth)}",
                        table = ChartTable(view.labels, view.lines),
                    ) {
                        LineChart(view.labels, view.lines, emptyText = "Tick a row below to draw it")
                    }
                }
                item(key = "header") {
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        Text(
                            "Monthly averages to ${monthYear(view.lastMonth)}",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            "Tick up to $MAX_CHART_SERIES rows to chart them. The arrow compares the last 3 months with the last 12.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                            Spacer(Modifier.weight(1f))
                            listOf("3 mo", "6 mo", "12 mo").forEach {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.width(AVERAGE_COLUMN),
                                    textAlign = androidx.compose.ui.text.style.TextAlign.End,
                                )
                            }
                        }
                    }
                }
                items(view.rows, key = { "row-" + (it.key ?: "none") }) { row ->
                    TrendRowItem(row, upIsGood = config.kind == EntryKind.INCOME) {
                        if (!viewModel.toggle(row.key)) {
                            scope.launch { snackbar.showSnackbar("The chart holds $MAX_CHART_SERIES lines. Untick one first.") }
                        }
                    }
                }
            }
        }
    }
}

private val AVERAGE_COLUMN = 64.dp

@Composable
private fun ChipRow(content: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content() }
}

@Composable
private fun TrendRowItem(row: TrendRow, upIsGood: Boolean, onToggle: () -> Unit) {
    val colors = LocalChartColors.current
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Checkbox, onClickLabel = if (row.slot != null) "Remove from chart" else "Add to chart", onClick = onToggle)
            .padding(start = 4.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = row.slot != null, onCheckedChange = null, modifier = Modifier.padding(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (row.slot != null) {
                    Swatch(colors.seriesColor(row.slot))
                    Spacer(Modifier.width(6.dp))
                }
                Text(row.label, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            val drift = row.drift
            if (drift != null) {
                val flat = kotlin.math.abs(drift) < 0.05
                val up = drift > 0
                val tint = when {
                    flat -> MaterialTheme.colorScheme.onSurfaceVariant
                    up == upIsGood -> colors.goodText
                    else -> colors.critical
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        when {
                            flat -> Icons.AutoMirrored.Outlined.TrendingFlat
                            up -> Icons.AutoMirrored.Outlined.TrendingUp
                            else -> Icons.AutoMirrored.Outlined.TrendingDown
                        },
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        if (flat) "Steady" else "${formatChangeRatio(drift)} lately",
                        style = MaterialTheme.typography.labelSmall,
                        color = tint,
                    )
                }
            }
        }
        listOf(row.average3, row.average6, row.average12).forEach { average ->
            Text(
                average?.let(::formatDollars) ?: "–",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.width(AVERAGE_COLUMN),
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                maxLines = 1,
            )
        }
    }
}

/** Budget against actual spending per subcategory for the period (budgets prorated by `ReportData`). */
@Composable
internal fun BudgetTab(report: OverviewReport, actions: OverviewActions) {
    val budgeted = report.budget.filter { it.budgetCents != null }
    val unbudgeted = report.budget.filter { it.budgetCents == null && it.actualCents != 0L }
    if (budgeted.isEmpty() && unbudgeted.isEmpty()) {
        EmptyState(
            "No budgets and no spending here",
            body = "Set monthly budgets per subcategory under More > Categories & budgets.",
        )
        return
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 12.dp)) {
        if (budgeted.isNotEmpty()) {
            item(key = "total") {
                val budget = budgeted.sumOf { it.budgetCents ?: 0L }
                val actual = budgeted.sumOf { it.actualCents }
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Text("Budgeted subcategories, ${report.period.label}", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "${formatDollars(actual)} spent of ${formatDollars(budget)}",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.size(6.dp))
                    Meter(
                        if (budget > 0) actual.toFloat() / budget else 0f,
                        over = actual > budget,
                    )
                    OverUnderLabel(budget - actual)
                }
            }
        }
        budgeted.groupBy { it.categoryName }.forEach { (category, lines) ->
            item(key = "h-$category") { CategoryHeader(category) }
            items(lines, key = { "b-" + it.subcategoryId }) { line ->
                BudgetRow(line) { actions.openSubcategoryTransactions(line.subcategoryId, report.period.range) }
            }
        }
        if (unbudgeted.isNotEmpty()) {
            item(key = "h-unbudgeted") {
                Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp)) {
                    Text("Spending with no budget set", style = MaterialTheme.typography.titleSmall)
                }
            }
            items(unbudgeted.sortedByDescending { it.actualCents }, key = { "u-" + it.subcategoryId }) { line ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable(role = Role.Button) { actions.openSubcategoryTransactions(line.subcategoryId, report.period.range) }
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${line.categoryName} › ${line.subcategoryName}",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(formatCents(line.actualCents), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun CategoryHeader(name: String) {
    Text(
        name,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}

@Composable
private fun BudgetRow(line: BudgetTotal, onClick: () -> Unit) {
    val budget = line.budgetCents ?: 0L
    val over = line.actualCents > budget
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClickLabel = "Show transactions", onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                line.subcategoryName,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${formatDollars(line.actualCents)} of ${formatDollars(budget)}",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        Spacer(Modifier.size(4.dp))
        Meter(
            if (budget > 0) line.actualCents.toFloat() / budget else if (line.actualCents > 0) 1f else 0f,
            over = over,
        )
        OverUnderLabel(budget - line.actualCents)
    }
}

/** "Over by $40" with a warning icon, or "$120 left". */
@Composable
private fun OverUnderLabel(remainingCents: Long) {
    val colors = LocalChartColors.current
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 2.dp)) {
        if (remainingCents < 0) {
            Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = colors.critical, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(4.dp))
            Text(
                "Over by ${formatDollars(-remainingCents)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.Medium,
            )
        } else {
            Text(
                "${formatDollars(remainingCents)} left",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
