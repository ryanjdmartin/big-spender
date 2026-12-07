package com.publabs.bigspender.ui.components.charts

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.TableRows
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.publabs.bigspender.ai.ChartSpec
import com.publabs.bigspender.ai.ChartType
import com.publabs.bigspender.ui.formatCents

/**
 * The card every chart sits in: the chart palette's own surface (so colours keep their validated
 * contrast in light and dark), a hairline border, a title and optional subtitle. When [table] is
 * given, a toggle in the corner swaps the chart for the same numbers as a table.
 */
@Composable
fun ChartCard(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    table: ChartTable? = null,
    content: @Composable () -> Unit,
) {
    val colors = LocalChartColors.current
    var showTable by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surface)
            .border(1.dp, colors.grid, RoundedCornerShape(16.dp))
            .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 48.dp)) {
            Column(Modifier.weight(1f)) {
                Text(title, style = chartTitleStyle())
                if (subtitle != null) {
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary)
                }
            }
            if (table != null) {
                IconButton(onClick = { showTable = !showTable }) {
                    Icon(
                        if (showTable) Icons.Outlined.BarChart else Icons.Outlined.TableRows,
                        contentDescription = if (showTable) "Show chart" else "Show as table",
                        tint = colors.textSecondary,
                    )
                }
            }
        }
        Box(Modifier.padding(end = 8.dp)) {
            if (showTable && table != null) ChartTableView(table) else content()
        }
    }
}

/** The numbers behind a chart: one row per x label, one column per series. */
data class ChartTable(val labels: List<String>, val series: List<PlotSeries>)

@Composable
fun ChartTableView(table: ChartTable, modifier: Modifier = Modifier) {
    val colors = LocalChartColors.current
    val scroll = rememberScrollState()
    Column(modifier.fillMaxWidth().horizontalScroll(scroll)) {
        Row(Modifier.padding(vertical = 4.dp)) {
            Text("", Modifier.width(72.dp))
            table.series.forEach { s ->
                Text(
                    s.name,
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.textSecondary,
                    textAlign = TextAlign.End,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.width(104.dp).padding(start = 8.dp),
                )
            }
        }
        table.labels.forEachIndexed { i, label ->
            Row(Modifier.padding(vertical = 4.dp)) {
                Text(label, style = MaterialTheme.typography.bodySmall, color = colors.textSecondary, modifier = Modifier.width(72.dp))
                table.series.forEach { s ->
                    Text(
                        formatCents(s.values.getOrElse(i) { 0L }),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.textPrimary,
                        textAlign = TextAlign.End,
                        modifier = Modifier.width(104.dp).padding(start = 8.dp),
                    )
                }
            }
        }
    }
}

/** One row of a [HorizontalBarList]. [key] is handed back on click (null = "uncategorised"). */
data class BarListItem(
    val key: String?,
    val label: String,
    val valueCents: Long,
    /** Small grey text under the label ("12 transactions", "+$40 vs Feb"). */
    val detail: String? = null,
)

/**
 * Ranked horizontal bars, one hue: a label, the value at the right, and a thin bar whose length is
 * the value relative to the largest. Rows are at least 48dp tall and call [onClick] when given.
 */
@Composable
fun HorizontalBarList(
    items: List<BarListItem>,
    modifier: Modifier = Modifier,
    emptyText: String = "Nothing in this period",
    slot: Int = 0,
    onClick: ((BarListItem) -> Unit)? = null,
) {
    val colors = LocalChartColors.current
    if (items.isEmpty()) {
        ChartEmptyState(emptyText, modifier.fillMaxWidth().height(96.dp))
        return
    }
    val max = items.maxOf { it.valueCents }.coerceAtLeast(1)
    Column(modifier.fillMaxWidth()) {
        items.forEach { item ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .then(
                        if (onClick != null) Modifier.clickable(role = Role.Button, onClickLabel = "Open ${item.label}") { onClick(item) }
                        else Modifier,
                    )
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.Bottom) {
                        Text(
                            item.label,
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            formatCents(item.valueCents),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = colors.textPrimary,
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    val fraction = (item.valueCents.toFloat() / max).coerceIn(0f, 1f)
                    Box(Modifier.fillMaxWidth().height(8.dp)) {
                        if (fraction > 0f) {
                            Box(
                                Modifier
                                    .fillMaxWidth(fraction)
                                    .widthIn(min = 2.dp)
                                    .height(8.dp)
                                    .clip(RoundedCornerShape(topEnd = 4.dp, bottomEnd = 4.dp))
                                    .background(colors.seriesColor(slot)),
                            )
                        }
                    }
                    if (item.detail != null) {
                        Spacer(Modifier.height(2.dp))
                        Text(item.detail, style = MaterialTheme.typography.labelSmall, color = colors.textSecondary)
                    }
                }
                if (onClick != null) {
                    Icon(
                        Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                        contentDescription = null,
                        tint = colors.textSecondary,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                }
            }
        }
    }
}

enum class SimpleChartType { LINE, BAR, STACKED_BAR }

/**
 * A complete chart card from plain data, for callers that just have numbers (e.g. a chat answer).
 * [series] is a list of `name to points`, each point `label to cents`; the x labels are taken from
 * the first series and the others are matched to them by label. Includes the title, legend,
 * tap-to-inspect readout, table toggle and an empty state.
 */
@Composable
fun SimpleChart(
    type: SimpleChartType,
    title: String,
    series: List<Pair<String, List<Pair<String, Long>>>>,
    modifier: Modifier = Modifier,
) {
    val labels = series.firstOrNull()?.second?.map { it.first }.orEmpty()
    // More series than the palette can keep apart: keep the first ones and fold the rest into "Other".
    val plotted = series.map { (name, points) ->
        val byLabel = points.toMap()
        PlotSeries(name, labels.map { byLabel[it] ?: 0L })
    }.let { all ->
        if (all.size <= MAX_CHART_SERIES) all
        else all.take(MAX_CHART_SERIES - 1) + PlotSeries(
            "Other",
            labels.indices.map { i -> all.drop(MAX_CHART_SERIES - 1).sumOf { it.values[i] } },
            slot = Int.MAX_VALUE,
        )
    }
    ChartCard(title, modifier, table = if (labels.isEmpty()) null else ChartTable(labels, plotted)) {
        when (type) {
            SimpleChartType.LINE -> LineChart(labels, plotted)
            SimpleChartType.BAR -> BarChart(labels, plotted)
            SimpleChartType.STACKED_BAR -> BarChart(labels, plotted, stacked = true)
        }
    }
}

/** [SimpleChart] for the chart a chat answer asks for. */
@Composable
fun SimpleChart(spec: ChartSpec, modifier: Modifier = Modifier) {
    SimpleChart(
        type = if (spec.type == ChartType.LINE) SimpleChartType.LINE else SimpleChartType.BAR,
        title = spec.title,
        series = spec.series.map { s -> s.name to s.points.map { it.label to it.valueCents } },
        modifier = modifier,
    )
}

/** Unused-colour guard for previews and tests: the colour a slot resolves to in this theme. */
@Composable
fun seriesColor(slot: Int): Color = LocalChartColors.current.seriesColor(slot)
