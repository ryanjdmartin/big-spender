package com.publabs.bigspender.ui.components.charts

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.publabs.bigspender.ui.formatCents
import com.publabs.bigspender.ui.formatCentsCompact
import kotlin.math.ceil

/**
 * One series of a chart: a value (cents) for every x label, in label order. [slot] picks the
 * categorical colour (see [ChartColors.series]); leave it null to use the series' position. Give a
 * series the same slot everywhere it appears so its colour follows it.
 */
data class PlotSeries(val name: String, val values: List<Long>, val slot: Int? = null)

enum class PlotKind { LINE, GROUPED_BAR, STACKED_BAR }

/**
 * Lines over time: 2dp lines, a dot per point when there are few points, a zero-based value axis
 * with round ticks, thinned x labels. Tap or drag across the plot to read the values at one x
 * position (shown in the readout above the plot); tap the same spot again to clear.
 *
 * A legend is drawn for two or more series. With no data at all an empty state is shown.
 */
@Composable
fun LineChart(
    labels: List<String>,
    series: List<PlotSeries>,
    modifier: Modifier = Modifier,
    height: Dp = 220.dp,
    emptyText: String = "No data for this period yet",
    formatAxis: (Long) -> String = ::formatCentsCompact,
    formatValue: (Long) -> String = ::formatCents,
) = Plot(PlotKind.LINE, labels, series, modifier, height, emptyText, formatAxis, formatValue)

/**
 * Columns per x label: side by side ([stacked] = false) or stacked. Columns are capped at 24dp
 * wide with a rounded data end and a 2dp gap between neighbours. Same tap-to-inspect readout,
 * legend and empty state as [LineChart]. Stacked bars expect non-negative values.
 */
@Composable
fun BarChart(
    labels: List<String>,
    series: List<PlotSeries>,
    modifier: Modifier = Modifier,
    stacked: Boolean = false,
    height: Dp = 220.dp,
    emptyText: String = "No data for this period yet",
    formatAxis: (Long) -> String = ::formatCentsCompact,
    formatValue: (Long) -> String = ::formatCents,
) = Plot(
    if (stacked) PlotKind.STACKED_BAR else PlotKind.GROUPED_BAR,
    labels, series, modifier, height, emptyText, formatAxis, formatValue,
)

private class PlotGeometry {
    var left = 0f
    var band = 1f
    var count = 0
    fun indexAt(x: Float): Int? =
        if (count == 0 || band <= 0f) null else ((x - left) / band).toInt().coerceIn(0, count - 1)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Plot(
    kind: PlotKind,
    labels: List<String>,
    rawSeries: List<PlotSeries>,
    modifier: Modifier,
    height: Dp,
    emptyText: String,
    formatAxis: (Long) -> String,
    formatValue: (Long) -> String,
) {
    val colors = LocalChartColors.current
    val count = labels.size
    // Every series is padded / cut to the label count so a ragged input cannot crash the drawing.
    val series = remember(rawSeries, count) {
        rawSeries.map { s -> s.copy(values = List(count) { s.values.getOrElse(it) { 0L } }) }
    }
    val hasData = count > 0 && series.any { s -> s.values.any { it != 0L } }
    if (!hasData) {
        ChartEmptyState(emptyText, modifier.fillMaxWidth().height(height))
        return
    }
    val seriesColors = series.mapIndexed { i, s -> colors.seriesColor(s.slot ?: i) }
    var selected by remember(labels) { mutableStateOf<Int?>(null) }
    val geometry = remember { PlotGeometry() }
    val measurer = rememberTextMeasurer()
    val axisStyle = MaterialTheme.typography.labelSmall.copy(color = colors.textSecondary)

    val scale = remember(series, kind) {
        when (kind) {
            PlotKind.STACKED_BAR -> {
                val totals = List(count) { i -> series.sumOf { it.values[i].coerceAtLeast(0) } }
                niceScale(0, totals.maxOrNull() ?: 0)
            }
            else -> niceScale(series.minOf { it.values.min() }, series.maxOf { it.values.max() })
        }
    }
    val description = remember(series, labels, kind) {
        val what = if (kind == PlotKind.LINE) "Line chart" else "Bar chart"
        "$what of ${series.joinToString { it.name }} from ${labels.first()} to ${labels.last()}. " +
            "Tap to read values."
    }

    Column(modifier.fillMaxWidth()) {
        // Readout: fixed minimum height so selecting a point does not make the card jump.
        Box(Modifier.fillMaxWidth().heightIn(min = 44.dp), contentAlignment = Alignment.CenterStart) {
            val index = selected
            if (index == null || index >= count) {
                if (series.size >= 2) ChartLegend(series.map { it.name }, seriesColors)
                else Text(
                    "Tap the chart to read a value",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.textSecondary,
                )
            } else {
                Column {
                    Text(labels[index], style = MaterialTheme.typography.labelLarge, color = colors.textPrimary)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        series.forEachIndexed { i, s ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Swatch(seriesColors[i])
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    if (series.size == 1) formatValue(s.values[index])
                                    else "${s.name} ${formatValue(s.values[index])}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.textPrimary,
                                )
                            }
                        }
                    }
                }
            }
        }
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(height)
                .semantics { contentDescription = description }
                .pointerInput(count) {
                    detectTapGestures { offset ->
                        val hit = geometry.indexAt(offset.x)
                        selected = if (hit == selected) null else hit
                    }
                }
                .pointerInput(count) {
                    detectHorizontalDragGestures { change, _ ->
                        selected = geometry.indexAt(change.position.x)
                    }
                },
        ) {
            val tickLayouts = scale.ticks.map { measurer.measure(formatAxis(it), axisStyle) }
            val labelLayouts = labels.map { measurer.measure(it, axisStyle, maxLines = 1) }
            val left = (tickLayouts.maxOfOrNull { it.size.width } ?: 0) + 8.dp.toPx()
            val right = 8.dp.toPx()
            val top = 8.dp.toPx()
            val bottom = (labelLayouts.maxOfOrNull { it.size.height } ?: 0) + 8.dp.toPx()
            val plotWidth = (size.width - left - right).coerceAtLeast(1f)
            val plotHeight = (size.height - top - bottom).coerceAtLeast(1f)
            val band = plotWidth / count
            geometry.left = left
            geometry.band = band
            geometry.count = count

            fun yOf(value: Long): Float = top + plotHeight * (1f - scale.fraction(value))
            fun xCenter(index: Int): Float = left + band * (index + 0.5f)
            val zeroY = yOf(0)

            // Grid and value axis labels (recessive hairlines).
            scale.ticks.forEachIndexed { i, tick ->
                val y = yOf(tick)
                drawLine(
                    color = if (tick == 0L) colors.axis else colors.grid,
                    start = Offset(left, y),
                    end = Offset(size.width - right, y),
                    strokeWidth = 1.dp.toPx(),
                )
                val layout = tickLayouts[i]
                drawText(layout, topLeft = Offset(left - 8.dp.toPx() - layout.size.width, y - layout.size.height / 2f))
            }

            // X labels, thinned so they never overlap; the newest is always labelled.
            val widest = labelLayouts.maxOfOrNull { it.size.width } ?: 0
            val stride = ceil((widest + 8.dp.toPx()) / band).toInt().coerceAtLeast(1)
            for (i in labelIndices(count, stride)) {
                val layout = labelLayouts[i]
                val x = (xCenter(i) - layout.size.width / 2f)
                    .coerceIn(0f, (size.width - layout.size.width).coerceAtLeast(0f))
                drawText(layout, topLeft = Offset(x, size.height - layout.size.height))
            }

            // Selection marker behind the marks.
            selected?.takeIf { it < count }?.let { index ->
                if (kind == PlotKind.LINE) {
                    drawLine(colors.axis, Offset(xCenter(index), top), Offset(xCenter(index), top + plotHeight), 1.dp.toPx())
                } else {
                    drawRect(
                        color = colors.textPrimary.copy(alpha = 0.07f),
                        topLeft = Offset(left + band * index, top),
                        size = Size(band, plotHeight),
                    )
                }
            }

            when (kind) {
                PlotKind.LINE -> drawLines(series, seriesColors, colors.surface, ::xCenter, ::yOf, selected, band)
                PlotKind.GROUPED_BAR -> {
                    val gap = 2.dp.toPx()
                    val barWidth = ((band * 0.72f - gap * (series.size - 1)) / series.size)
                        .coerceIn(1f, 24.dp.toPx())
                    val groupWidth = barWidth * series.size + gap * (series.size - 1)
                    for (i in 0 until count) {
                        var x = xCenter(i) - groupWidth / 2f
                        series.forEachIndexed { s, plot ->
                            drawBar(seriesColors[s], x, barWidth, zeroY, yOf(plot.values[i]), roundEnd = true)
                            x += barWidth + gap
                        }
                    }
                }
                PlotKind.STACKED_BAR -> {
                    val gap = 2.dp.toPx()
                    val barWidth = (band * 0.6f).coerceIn(1f, 24.dp.toPx())
                    for (i in 0 until count) {
                        var running = 0L
                        val lastVisible = series.indexOfLast { it.values[i] > 0 }
                        series.forEachIndexed { s, plot ->
                            val value = plot.values[i].coerceAtLeast(0)
                            if (value == 0L) return@forEachIndexed
                            val from = yOf(running)
                            running += value
                            val to = yOf(running)
                            // The gap is taken from the top of each segment below the last one.
                            val inset = if (s == lastVisible) 0f else gap.coerceAtMost((from - to) / 2f)
                            drawBar(
                                seriesColors[s], xCenter(i) - barWidth / 2f, barWidth, from, to + inset,
                                roundEnd = s == lastVisible,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun DrawScope.drawLines(
    series: List<PlotSeries>,
    seriesColors: List<Color>,
    surface: Color,
    xCenter: (Int) -> Float,
    yOf: (Long) -> Float,
    selected: Int?,
    band: Float,
) {
    val showDots = band >= 14.dp.toPx()
    series.forEachIndexed { s, plot ->
        val path = Path()
        plot.values.forEachIndexed { i, value ->
            if (i == 0) path.moveTo(xCenter(i), yOf(value)) else path.lineTo(xCenter(i), yOf(value))
        }
        drawPath(
            path, seriesColors[s],
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
        if (plot.values.size == 1 || showDots) {
            plot.values.forEachIndexed { i, value ->
                drawCircle(surface, 4.5.dp.toPx(), Offset(xCenter(i), yOf(value)))
                drawCircle(seriesColors[s], 3.dp.toPx(), Offset(xCenter(i), yOf(value)))
            }
        }
    }
    // Selected points on top, with a surface ring so they stay legible where lines cross.
    selected?.let { index ->
        series.forEachIndexed { s, plot ->
            val value = plot.values.getOrNull(index) ?: return@forEachIndexed
            drawCircle(surface, 7.dp.toPx(), Offset(xCenter(index), yOf(value)))
            drawCircle(seriesColors[s], 5.dp.toPx(), Offset(xCenter(index), yOf(value)))
        }
    }
}

/** A column from the baseline [fromY] to [toY], rounded at the data end only. */
private fun DrawScope.drawBar(color: Color, x: Float, width: Float, fromY: Float, toY: Float, roundEnd: Boolean) {
    val topY = minOf(fromY, toY)
    val bottomY = maxOf(fromY, toY)
    if (bottomY - topY < 0.5f) return
    val radius = if (roundEnd) minOf(4.dp.toPx(), width / 2f, bottomY - topY) else 0f
    val corner = CornerRadius(radius, radius)
    val upward = toY <= fromY
    val path = Path().apply {
        addRoundRect(
            RoundRect(
                rect = Rect(x, topY, x + width, bottomY),
                topLeft = if (upward) corner else CornerRadius.Zero,
                topRight = if (upward) corner else CornerRadius.Zero,
                bottomLeft = if (upward) CornerRadius.Zero else corner,
                bottomRight = if (upward) CornerRadius.Zero else corner,
            ),
        )
    }
    drawPath(path, color)
}

@Composable
internal fun Swatch(color: Color, modifier: Modifier = Modifier) {
    Box(modifier.size(10.dp).clip(CircleShape).background(color))
}

/** Series names with their colour swatches; wraps onto more lines as needed. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChartLegend(names: List<String>, colors: List<Color>, modifier: Modifier = Modifier) {
    val chart = LocalChartColors.current
    FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        names.forEachIndexed { i, name ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Swatch(colors.getOrElse(i) { chart.deemphasis })
                Spacer(Modifier.width(4.dp))
                Text(
                    name,
                    style = MaterialTheme.typography.labelMedium,
                    color = chart.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
fun ChartEmptyState(text: String, modifier: Modifier = Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = LocalChartColors.current.textSecondary,
            modifier = Modifier.padding(16.dp),
        )
    }
}

/**
 * A ratio against a limit as a thin rounded bar: the fill is the accent while within the limit
 * and the critical colour past it. Colour is never the only cue: callers print the figures and
 * an "over by" label next to it.
 */
@Composable
fun Meter(fraction: Float, over: Boolean, modifier: Modifier = Modifier, description: String? = null) {
    val colors = LocalChartColors.current
    val shown = if (fraction.isNaN()) 0f else fraction.coerceIn(0f, 1f)
    Box(
        modifier
            .fillMaxWidth()
            .height(8.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(colors.meterTrack)
            .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier),
    ) {
        Box(
            Modifier
                .fillMaxWidth(shown)
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(if (over) colors.critical else colors.seriesColor(0)),
        )
    }
}

/** Text style helper for chart cards: primary ink of the chart palette. */
@Composable
internal fun chartTitleStyle(): TextStyle =
    MaterialTheme.typography.titleSmall.copy(color = LocalChartColors.current.textPrimary)
