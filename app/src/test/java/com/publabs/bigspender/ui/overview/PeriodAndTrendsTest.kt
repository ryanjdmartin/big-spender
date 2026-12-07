package com.publabs.bigspender.ui.overview

import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.ReportRow
import com.publabs.bigspender.domain.report.DateRange
import com.publabs.bigspender.domain.report.GroupBy
import com.publabs.bigspender.domain.report.ReportCatalog
import com.publabs.bigspender.domain.report.ReportEngine
import com.publabs.bigspender.domain.report.SubcategoryInfo
import com.publabs.bigspender.ui.components.charts.MAX_CHART_SERIES
import java.time.LocalDate
import java.time.YearMonth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PeriodAndTrendsTest {
    private fun d(text: String) = LocalDate.parse(text)

    @Test
    fun monthStepsAcrossYearEnd() {
        val january = Period.month(YearMonth.of(2026, 1))
        assertEquals(DateRange(d("2025-12-01"), d("2025-12-31")), january.step(-1).range)
        assertEquals(DateRange(d("2026-02-01"), d("2026-02-28")), january.step(1).range)
        assertEquals("January 2026", january.label)
        assertEquals("Dec 2025", january.previousLabel)
    }

    @Test
    fun quarterAndYearStepByTheirOwnLength() {
        val q1 = Period.quarter(d("2026-02-14"))
        assertEquals(DateRange(d("2026-01-01"), d("2026-03-31")), q1.range)
        assertEquals("Q1 2026", q1.label)
        assertEquals(DateRange(d("2025-10-01"), d("2025-12-31")), q1.step(-1).range)
        assertEquals("Q4 2025", q1.previousLabel)
        assertEquals(DateRange(d("2026-04-01"), d("2026-06-30")), q1.step(1).range)
        assertEquals(DateRange(d("2025-01-01"), d("2025-12-31")), Period.year(2026).step(-1).range)
    }

    @Test
    fun trailingTwelveSlidesByOneMonthAndComparesWithTheYearBefore() {
        val p = Period.trailing12(YearMonth.of(2026, 3))
        assertEquals(DateRange(d("2025-04-01"), d("2026-03-31")), p.range)
        assertEquals(DateRange(d("2025-05-01"), d("2026-04-30")), p.step(1).range)
        assertEquals(DateRange(d("2024-04-01"), d("2025-03-31")), p.previous.range)
    }

    @Test
    fun customStepsByDaysOrByWholeMonths() {
        val tenDays = Period.custom(d("2026-03-11"), d("2026-03-20"))
        assertEquals(DateRange(d("2026-03-01"), d("2026-03-10")), tenDays.step(-1).range)
        assertEquals(DateRange(d("2026-03-21"), d("2026-03-30")), tenDays.step(1).range)
        // Two whole months move as months, so February's length does not shift the window.
        val twoMonths = Period.custom(d("2026-01-01"), d("2026-02-28"))
        assertEquals(DateRange(d("2026-03-01"), d("2026-04-30")), twoMonths.step(1).range)
        // Dates given backwards are put in order.
        assertEquals(tenDays.range, Period.custom(d("2026-03-20"), d("2026-03-11")).range)
    }

    @Test
    fun switchingKindKeepsTodayInViewWhenItWasInView() {
        val today = d("2026-08-20")
        val year = Period.year(2026)
        assertEquals(YearMonth.of(2026, 8), YearMonth.from(year.withKind(PeriodKind.MONTH, today).range.from))
        // Looking at an older year: the new period ends where the old one did.
        assertEquals(DateRange(d("2025-12-01"), d("2025-12-31")), Period.year(2025).withKind(PeriodKind.MONTH, today).range)
        assertEquals(year.range, year.withKind(PeriodKind.CUSTOM, today).range)
    }

    @Test
    fun toggleKeepsColourSlotsStableAndStopsWhenFull() {
        var selection = mapOf<String?, Int>("a" to 0, "b" to 1, "c" to 2)
        selection = TrendsViewModel.toggled(selection, "b")!!
        assertEquals(mapOf<String?, Int>("a" to 0, "c" to 2), selection)
        // The freed slot is reused; "c" keeps its colour.
        selection = TrendsViewModel.toggled(selection, null)!!
        assertEquals(1, selection[null])
        assertEquals(2, selection["c"])
        val full = (0 until MAX_CHART_SERIES).associate<Int, String?, Int> { "k$it" to it }
        assertNull(TrendsViewModel.toggled(full, "one-more"))
    }

    private val catalog = ReportCatalog(
        listOf(
            SubcategoryInfo("grocery", "Grocery", "food", "Food", CategoryKind.EXPENSE),
            SubcategoryInfo("fuel", "Fuel", "car", "Car", CategoryKind.EXPENSE),
        ),
    )

    private fun row(id: String, cents: Long, date: String, sub: String) = ReportRow(
        transactionId = id, splitId = null, date = d(date), accountId = "acct", direction = Direction.EXPENSE,
        amountCents = cents, transactionAmountCents = cents, subcategoryId = sub,
        categoryId = catalog.subcategories.getValue(sub).categoryId, merchant = "Shop", excluded = false,
        provisional = false, secretOwnerUid = null, linkGroupId = null, linkType = null, linkStatus = null,
    )

    @Test
    fun trendsViewShowsTheSpanAndSmoothsWithTheLeadMonths() {
        // 3 months shown, loaded with 11 lead months: Feb 2025 .. Mar 2026.
        val range = DateRange.trailingMonths(YearMonth.of(2026, 3), 3 + TrendsViewModel.LEAD_MONTHS)
        val rows = listOf(
            row("a", 30_000, "2025-12-10", "grocery"),
            row("b", 60_000, "2026-01-10", "grocery"),
            row("c", 90_000, "2026-02-10", "grocery"),
            row("d", 120_000, "2026-03-10", "grocery"),
            row("e", 5_000, "2026-03-11", "fuel"),
        )
        val report = ReportEngine.build(rows, range, catalog = catalog)

        val monthly = TrendsViewModel.buildView(report, TrendsConfig(groupBy = GroupBy.CATEGORY), shown = 3)
        assertEquals(listOf("Jan ’26", "Feb", "Mar"), monthly.labels)
        assertEquals(listOf("Food", "Car"), monthly.rows.map { it.label })
        // Nothing chosen yet: the biggest series are drawn, in slot order.
        assertEquals(listOf(60_000L, 90_000L, 120_000L), monthly.lines.first().values)
        assertEquals(0, monthly.lines.first().slot)
        assertEquals(90_000L, monthly.rows.first().average3)
        assertEquals(25_000L, monthly.rows.first().average12)

        // A 3-month trailing average for January reaches back into the lead months (Nov, Dec, Jan).
        val smoothed = TrendsViewModel.buildView(report, TrendsConfig(smoothing = 3), shown = 3)
        assertEquals(listOf(30_000L, 60_000L, 90_000L), smoothed.lines.first().values)

        // An explicit selection keeps its slot.
        val chosen = TrendsViewModel.buildView(report, TrendsConfig(selection = mapOf("car" to 4)), shown = 3)
        assertEquals(listOf("Car"), chosen.lines.map { it.name })
        assertEquals(4, chosen.lines.single().slot)
        assertEquals(listOf(null, 4), chosen.rows.map { it.slot })
    }
}
