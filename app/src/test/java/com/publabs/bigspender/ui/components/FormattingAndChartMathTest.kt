package com.publabs.bigspender.ui.components

import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.ui.centsToInput
import com.publabs.bigspender.ui.components.charts.labelIndices
import com.publabs.bigspender.ui.components.charts.niceScale
import com.publabs.bigspender.ui.components.charts.rollingMean
import com.publabs.bigspender.ui.formatCents
import com.publabs.bigspender.ui.formatCentsCompact
import com.publabs.bigspender.ui.formatChangeRatio
import com.publabs.bigspender.ui.formatSignedCents
import com.publabs.bigspender.ui.monthAxisLabel
import com.publabs.bigspender.ui.parseCents
import java.time.YearMonth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FormattingAndChartMathTest {
    @Test
    fun moneyFormats() {
        assertEquals("$1,234.56", formatCents(123_456))
        assertEquals("−$12.00", formatCents(-1_200))
        assertEquals("+$12.00", formatSignedCents(1_200))
        assertEquals("$0.00", formatSignedCents(0))
        assertEquals("$0", formatCentsCompact(0))
        assertEquals("$950", formatCentsCompact(95_000))
        assertEquals("$1.2K", formatCentsCompact(123_400))
        assertEquals("$2K", formatCentsCompact(200_000))
        assertEquals("$12K", formatCentsCompact(1_234_500))
        assertEquals("$1.3M", formatCentsCompact(125_000_000))
        assertEquals("−$500", formatCentsCompact(-50_000))
        assertEquals("+25%", formatChangeRatio(0.254))
        assertEquals("−50%", formatChangeRatio(-0.5))
        assertEquals("", formatChangeRatio(null))
    }

    @Test
    fun amountsParseAndRoundTrip() {
        assertEquals(1_200L, parseCents("12"))
        assertEquals(1_250L, parseCents("12.5"))
        assertEquals(123_456L, parseCents("$1,234.56"))
        assertEquals(5L, parseCents(".05"))
        assertNull(parseCents(""))
        assertNull(parseCents("."))
        assertNull(parseCents("1.234"))
        assertNull(parseCents("-5"))
        assertNull(parseCents("abc"))
        assertEquals("1234.56", centsToInput(123_456))
        assertEquals("0.05", centsToInput(5))
    }

    @Test
    fun monthAxisLabelsShowTheYearInJanuary() {
        assertEquals("Mar", monthAxisLabel(YearMonth.of(2026, 3)))
        assertEquals("Jan ’26", monthAxisLabel(YearMonth.of(2026, 1)))
    }

    @Test
    fun axisIsRoundIncludesZeroAndCoversTheData() {
        val scale = niceScale(12_000, 187_300)
        assertEquals(0L, scale.min)
        assertTrue(scale.max >= 187_300)
        assertEquals(listOf(0L, 50_000L, 100_000L, 150_000L, 200_000L), scale.ticks)
        // Refunds can push a series below zero: the axis extends down in the same steps.
        val negative = niceScale(-30_000, 90_000)
        assertTrue(negative.min <= -30_000 && 0L in negative.ticks)
        // No data: a harmless default rather than a zero-height axis.
        assertEquals(10_000L, niceScale(0, 0).max)
        assertEquals(0.5f, scale.fraction(100_000), 0.0001f)
    }

    @Test
    fun rollingMeanUsesWhatHistoryThereIs() {
        assertEquals(listOf(300L, 300L, 600L, 900L), rollingMean(listOf(300, 300, 1_200, 1_200), 3))
        assertEquals(listOf(5L, 7L), rollingMean(listOf(5, 7), 1))
    }

    @Test
    fun xLabelsThinFromTheNewestEnd() {
        assertEquals(listOf(1, 3, 5), labelIndices(6, 2))
        assertEquals(listOf(0, 1, 2), labelIndices(3, 1))
        assertEquals(listOf(2, 5, 8, 11), labelIndices(12, 3))
    }

    @Test
    fun recentCategoriesAreTheLatestManualPicks() {
        val rows = listOf<Triple<String?, CategorySource, Long>>(
            Triple("grocery", CategorySource.MANUAL, 10),
            Triple("fuel", CategorySource.RULE, 50),
            Triple("treats", CategorySource.MANUAL, 30),
            Triple("grocery", CategorySource.MANUAL, 40),
            Triple(null, CategorySource.NONE, 60),
        )
        assertEquals(listOf("grocery", "treats"), CategoryPickerViewModel.recentSubcategories(rows))
    }
}
