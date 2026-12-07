package com.publabs.bigspender.ui.components.charts

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Colours for charts. The values are the dataviz reference palette, unchanged: eight categorical
 * hues in a fixed order that keeps neighbouring series distinguishable for colour-blind readers,
 * with separate steps selected for the dark surface. Charts draw on [surface] (not the Material
 * surface) because the palette's contrast was validated against exactly these two backgrounds.
 *
 * Rules the chart composables follow: series take [series] slots in order and keep their slot;
 * text uses [textPrimary] / [textSecondary], never a series colour; [good] / [critical] / [warning]
 * are reserved for status and always come with an icon or wording.
 */
@Immutable
data class ChartColors(
    val isDark: Boolean,
    val surface: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val grid: Color,
    val axis: Color,
    val series: List<Color>,
    /** Context series / unfilled meter track. */
    val deemphasis: Color,
    val meterTrack: Color,
    val good: Color,
    /** Text-safe green for a favourable change. */
    val goodText: Color,
    val warning: Color,
    val critical: Color,
) {
    /** Colour of categorical slot [slot]; past the eighth it folds onto the neutral "other" grey. */
    fun seriesColor(slot: Int): Color = series.getOrElse(slot) { deemphasis }
}

val LightChartColors = ChartColors(
    isDark = false,
    surface = Color(0xFFFFFFFF),
    textPrimary = Color(0xFF191919),
    textSecondary = Color(0xFF666666),
    grid = Color(0xFFE7E7E7),
    axis = Color(0xFFC2C2C2),
    series = listOf(
        Color(0xFF257DE0), Color(0xFFF47230), Color(0xFF00B894), Color(0xFFF2A600),
        Color(0xFFEE7FAC), Color(0xFF008A17), Color(0xFF6A4CE2), Color(0xFFEC4647),
    ),
    deemphasis = Color(0xFFC2C2C2),
    meterTrack = Color(0xFFCCE3FD),
    good = Color(0xFF0AAC23),
    goodText = Color(0xFF006C10),
    warning = Color(0xFFFBB315),
    critical = Color(0xFFDC3C3D),
)

val DarkChartColors = ChartColors(
    isDark = true,
    surface = Color(0xFF191919),
    textPrimary = Color(0xFFEFEFEF),
    textSecondary = Color(0xFF9C9C9C),
    grid = Color(0xFF303030),
    axis = Color(0xFF474747),
    series = listOf(
        Color(0xFF338CED), Color(0xFFE76624), Color(0xFF00A888), Color(0xFFD28E05),
        Color(0xFFE24D8B), Color(0xFF0AAC23), Color(0xFF9887EF), Color(0xFFEB6263),
    ),
    deemphasis = Color(0xFF5C5C5C),
    meterTrack = Color(0xFF0E3D7E),
    good = Color(0xFF0AAC23),
    goodText = Color(0xFF53C556),
    warning = Color(0xFFFBB315),
    critical = Color(0xFFEB6263),
)

/** Provided by BigSpenderTheme. */
val LocalChartColors = staticCompositionLocalOf { LightChartColors }

/** Most series one chart will colour; more than this folds into "Other" (or is not offered). */
const val MAX_CHART_SERIES = 6
