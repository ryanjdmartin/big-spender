package com.publabs.bigspender.ui.chat

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.publabs.bigspender.ai.ChartSpec
import com.publabs.bigspender.ui.components.charts.SimpleChart

/** The chart under a chat answer: the shared chart card (title, legend, table toggle). */
@Composable
fun ChatChart(spec: ChartSpec, modifier: Modifier = Modifier) {
    if (spec.series.none { it.points.isNotEmpty() }) return
    SimpleChart(spec, modifier)
}
