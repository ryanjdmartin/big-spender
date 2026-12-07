package com.publabs.bigspender.ui.overview

import com.publabs.bigspender.domain.report.DateRange
import com.publabs.bigspender.ui.formatDate
import com.publabs.bigspender.ui.formatDateShort
import com.publabs.bigspender.ui.monthLongYear
import com.publabs.bigspender.ui.monthYear
import java.time.LocalDate
import java.time.YearMonth

enum class PeriodKind(val label: String) {
    MONTH("Month"), QUARTER("Quarter"), YEAR("Year"), TRAILING_12("Last 12 months"), CUSTOM("Custom")
}

/** The period the overview shows: a kind (which decides how stepping works) and its dates. */
data class Period(val kind: PeriodKind, val range: DateRange) {

    val label: String
        get() = when (kind) {
            PeriodKind.MONTH -> monthLongYear(YearMonth.from(range.from))
            PeriodKind.QUARTER -> "Q${(range.from.monthValue - 1) / 3 + 1} ${range.from.year}"
            PeriodKind.YEAR -> range.from.year.toString()
            PeriodKind.TRAILING_12 -> "${monthYear(YearMonth.from(range.from))} – ${monthYear(YearMonth.from(range.to))}"
            PeriodKind.CUSTOM ->
                if (range.from.year == range.to.year) "${formatDateShort(range.from)} – ${formatDate(range.to)}"
                else "${formatDate(range.from)} – ${formatDate(range.to)}"
        }

    /** The period it is compared with: the same length immediately before. */
    val previous: Period get() = Period(kind, range.previous())

    /** Short name of [previous] for "vs ..." captions. */
    val previousLabel: String
        get() = when (kind) {
            PeriodKind.MONTH -> monthYear(YearMonth.from(previous.range.from))
            PeriodKind.TRAILING_12 -> "the 12 months before"
            PeriodKind.CUSTOM -> "the ${range.days} days before"
            else -> previous.label
        }

    /** The next ([direction] = 1) or previous (-1) period of the same kind. */
    fun step(direction: Int): Period {
        val d = direction.toLong()
        return when (kind) {
            PeriodKind.MONTH -> month(YearMonth.from(range.from).plusMonths(d))
            PeriodKind.QUARTER -> quarter(range.from.plusMonths(3 * d))
            PeriodKind.YEAR -> year(range.from.year + direction)
            // Slides one month at a time so any 12-month window can be reached.
            PeriodKind.TRAILING_12 -> trailing12(YearMonth.from(range.to).plusMonths(d))
            PeriodKind.CUSTOM ->
                if (range.isWholeMonths) {
                    val count = range.months().size.toLong()
                    Period(kind, DateRange.ofMonths(YearMonth.from(range.from).plusMonths(count * d), YearMonth.from(range.to).plusMonths(count * d)))
                } else {
                    Period(kind, DateRange(range.from.plusDays(range.days * d), range.to.plusDays(range.days * d)))
                }
        }
    }

    /**
     * The same moment seen as another [kind]: the new period contains [today] when the current one
     * does, otherwise the current period's last day. Switching to CUSTOM keeps the dates.
     */
    fun withKind(kind: PeriodKind, today: LocalDate): Period {
        val anchor = if (today in range) today else range.to
        return when (kind) {
            PeriodKind.MONTH -> month(YearMonth.from(anchor))
            PeriodKind.QUARTER -> quarter(anchor)
            PeriodKind.YEAR -> year(anchor.year)
            PeriodKind.TRAILING_12 -> trailing12(YearMonth.from(anchor))
            PeriodKind.CUSTOM -> Period(kind, range)
        }
    }

    companion object {
        fun month(month: YearMonth) = Period(PeriodKind.MONTH, DateRange.ofMonth(month))

        fun quarter(containing: LocalDate): Period {
            val first = YearMonth.of(containing.year, (containing.monthValue - 1) / 3 * 3 + 1)
            return Period(PeriodKind.QUARTER, DateRange.ofMonths(first, first.plusMonths(2)))
        }

        fun year(year: Int) = Period(PeriodKind.YEAR, DateRange.ofYear(year))

        fun trailing12(last: YearMonth) = Period(PeriodKind.TRAILING_12, DateRange.trailingMonths(last, 12))

        /** A custom range; the dates are swapped if given backwards. */
        fun custom(from: LocalDate, to: LocalDate) =
            Period(PeriodKind.CUSTOM, if (to.isBefore(from)) DateRange(to, from) else DateRange(from, to))
    }
}
