package com.publabs.bigspender.ui.overview

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.Insights
import androidx.compose.material.icons.outlined.Today
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.publabs.bigspender.domain.report.DateRange
import com.publabs.bigspender.ui.components.AppScreen
import com.publabs.bigspender.ui.components.InboxButton
import com.publabs.bigspender.ui.components.DateField
import com.publabs.bigspender.ui.components.EmptyState
import com.publabs.bigspender.ui.components.LoadingBox
import com.publabs.bigspender.ui.components.charts.BarChart
import com.publabs.bigspender.ui.components.charts.BarListItem
import com.publabs.bigspender.ui.components.charts.ChartCard
import com.publabs.bigspender.ui.components.charts.ChartTable
import com.publabs.bigspender.ui.components.charts.HorizontalBarList
import com.publabs.bigspender.ui.components.charts.LocalChartColors
import com.publabs.bigspender.ui.components.charts.PlotSeries
import com.publabs.bigspender.ui.containerViewModel
import com.publabs.bigspender.ui.formatChangeRatio
import com.publabs.bigspender.ui.formatDollars
import com.publabs.bigspender.ui.formatSignedCents
import com.publabs.bigspender.ui.monthAxisLabel
import java.time.LocalDate

/** Where the overview can send the user. */
class OverviewActions(
    /** A category row was tapped ([categoryId] null = uncategorised). */
    val openCategory: (categoryId: String?, range: DateRange, income: Boolean) -> Unit,
    val openUncategorized: () -> Unit,
    val openProvisional: () -> Unit,
    val openSubcategoryTransactions: (subcategoryId: String, range: DateRange) -> Unit,
)

private val TABS = listOf("Summary", "Trends", "Budget")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OverviewScreen(actions: OverviewActions) {
    val viewModel = containerViewModel { OverviewViewModel(it.reports, it.transactions) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val snackbar = remember { SnackbarHostState() }

    AppScreen(
        title = "Overview",
        snackbar = snackbar,
        actions = {
            if (tab != 1) {
                IconButton(onClick = viewModel::goToToday) { Icon(Icons.Outlined.Today, contentDescription = "Jump to today") }
            }
            InboxButton()
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            PrimaryTabRow(selectedTabIndex = tab) {
                TABS.forEachIndexed { index, title ->
                    Tab(selected = tab == index, onClick = { tab = index }, text = { Text(title) })
                }
            }
            when (tab) {
                1 -> TrendsTab(snackbar)
                else -> {
                    PeriodBar(state.period, viewModel::step, viewModel::setKind, viewModel::setCustom)
                    val report = state.report
                    when {
                        state.error != null -> EmptyState("Could not load this period", body = state.error)
                        report == null -> LoadingBox()
                        tab == 0 -> SummaryTab(state, report, actions)
                        else -> BudgetTab(report, actions)
                    }
                }
            }
        }
    }
}

@Composable
private fun PeriodBar(
    period: Period,
    onStep: (Int) -> Unit,
    onKind: (PeriodKind) -> Unit,
    onCustom: (LocalDate, LocalDate) -> Unit,
) {
    var customOpen by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { onStep(-1) }) { Icon(Icons.Outlined.ChevronLeft, contentDescription = "Previous period") }
            Text(
                period.label,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = { onStep(1) }) { Icon(Icons.Outlined.ChevronRight, contentDescription = "Next period") }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PeriodKind.entries.forEach { kind ->
                FilterChip(
                    selected = period.kind == kind,
                    onClick = { if (kind == PeriodKind.CUSTOM) customOpen = true else onKind(kind) },
                    label = { Text(kind.label) },
                )
            }
        }
    }
    if (customOpen) {
        var from by remember { mutableStateOf<LocalDate?>(period.range.from) }
        var to by remember { mutableStateOf<LocalDate?>(period.range.to) }
        AlertDialog(
            onDismissRequest = { customOpen = false },
            title = { Text("Custom period") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    DateField("From", from, { from = it })
                    DateField("To", to, { to = it })
                }
            },
            confirmButton = {
                TextButton(
                    enabled = from != null && to != null,
                    onClick = {
                        onCustom(from!!, to!!)
                        customOpen = false
                    },
                ) { Text("Show") }
            },
            dismissButton = { TextButton(onClick = { customOpen = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SummaryTab(state: OverviewState, report: OverviewReport, actions: OverviewActions) {
    val period = report.period
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "tiles") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatTile(
                        "Spent", report.summary.expenseCents, report.previous.expenseCents,
                        period.previousLabel, upIsGood = false, modifier = Modifier.weight(1f),
                    )
                    StatTile(
                        "Income", report.summary.incomeCents, report.previous.incomeCents,
                        period.previousLabel, upIsGood = true, modifier = Modifier.weight(1f),
                    )
                }
                StatTile(
                    "Net (income minus spending)", report.summary.netCents, report.previous.netCents,
                    period.previousLabel, upIsGood = true, modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        if (state.uncategorizedCount > 0 || state.provisionalCount > 0) {
            item(key = "attention") {
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state.uncategorizedCount > 0) {
                        AssistChip(
                            onClick = actions.openUncategorized,
                            label = { Text("${state.uncategorizedCount} uncategorised") },
                            leadingIcon = { Icon(Icons.AutoMirrored.Outlined.HelpOutline, contentDescription = null, modifier = Modifier.size(18.dp)) },
                        )
                    }
                    if (state.provisionalCount > 0) {
                        AssistChip(
                            onClick = actions.openProvisional,
                            label = { Text("${state.provisionalCount} awaiting statement") },
                            leadingIcon = { Icon(Icons.Outlined.HourglassEmpty, contentDescription = null, modifier = Modifier.size(18.dp)) },
                        )
                    }
                }
            }
        }
        if (report.isEmpty) {
            item(key = "empty") {
                EmptyState(
                    "Nothing to show yet",
                    body = "Import a statement or screenshot, or add a transaction, and this page fills in.",
                    icon = Icons.Outlined.Insights,
                )
            }
            return@LazyColumn
        }
        item(key = "monthly") {
            val labels = report.monthly.mapIndexed { i, m -> monthAxisLabel(m.month, withYear = i == 0 || m.month.monthValue == 1) }
            val series = listOf(
                PlotSeries("Income", report.monthly.map { it.incomeCents }, slot = 0),
                PlotSeries("Spending", report.monthly.map { it.expenseCents }, slot = 1),
            )
            ChartCard(
                "Income and spending by month",
                subtitle = "12 months to ${monthAxisLabel(report.monthly.last().month, withYear = true)}",
                table = ChartTable(labels, series),
            ) { BarChart(labels, series) }
        }
        item(key = "expense-categories") {
            ChartCard("Spending by category", subtitle = "${period.label} · tap a category for its subcategories") {
                HorizontalBarList(
                    report.expenseCategories.map { it.toBarItem(period.previousLabel) },
                    emptyText = "No spending in this period",
                    onClick = { actions.openCategory(it.key, period.range, false) },
                )
            }
        }
        if (report.incomeCategories.isNotEmpty()) {
            item(key = "income-categories") {
                ChartCard("Income by source", subtitle = period.label) {
                    HorizontalBarList(
                        report.incomeCategories.map { it.toBarItem(period.previousLabel) },
                        slot = 2,
                        onClick = { actions.openCategory(it.key, period.range, true) },
                    )
                }
            }
        }
        item(key = "merchants") {
            ChartCard("Top merchants", subtitle = period.label) {
                HorizontalBarList(
                    report.topMerchants.map {
                        BarListItem(it.key, it.label, it.amountCents, if (it.count == 1) "1 transaction" else "${it.count} transactions")
                    },
                    emptyText = "No spending in this period",
                )
            }
        }
    }
}

private fun CategoryLine.toBarItem(previousLabel: String): BarListItem {
    val delta = amountCents - previousCents
    val change = when {
        previousCents == 0L -> "nothing in $previousLabel"
        delta == 0L -> "same as $previousLabel"
        else -> "${formatSignedCents(delta)} vs $previousLabel"
    }
    return BarListItem(key, label, amountCents, "$count ${if (count == 1) "transaction" else "transactions"} · $change")
}

/** A headline figure with its change against the previous period (arrow + signed amount, never colour alone). */
@Composable
private fun StatTile(
    label: String,
    valueCents: Long,
    previousCents: Long,
    previousLabel: String,
    upIsGood: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalChartColors.current
    val delta = valueCents - previousCents
    val ratio = if (previousCents == 0L) null else delta.toDouble() / kotlin.math.abs(previousCents)
    val deltaColor = when {
        delta == 0L -> colors.textSecondary
        (delta > 0) == upIsGood -> colors.goodText
        else -> colors.critical
    }
    val deltaText = buildString {
        append(formatSignedCents(delta).substringBefore('.'))
        formatChangeRatio(ratio).takeIf { it.isNotEmpty() }?.let { append(" (").append(it).append(")") }
    }
    Column(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surface)
            .border(1.dp, colors.grid, RoundedCornerShape(16.dp))
            .padding(12.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = "$label ${formatDollars(valueCents)}, " +
                    (if (delta == 0L) "unchanged" else if (delta > 0) "up $deltaText" else "down $deltaText") + " versus $previousLabel"
            },
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = colors.textSecondary)
        Text(formatDollars(valueCents), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, color = colors.textPrimary)
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 20.dp)) {
            if (delta != 0L) {
                Icon(
                    if (delta > 0) Icons.Outlined.ArrowUpward else Icons.Outlined.ArrowDownward,
                    contentDescription = null,
                    tint = deltaColor,
                    modifier = Modifier.size(14.dp),
                )
                Spacer(Modifier.width(2.dp))
            }
            Text(
                if (delta == 0L) "No change vs $previousLabel" else "$deltaText vs $previousLabel",
                style = MaterialTheme.typography.labelSmall,
                color = deltaColor,
                maxLines = 2,
            )
        }
    }
}

@Composable
internal fun CenteredNote(text: String) {
    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}
