package com.publabs.bigspender.ui

import java.text.NumberFormat
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

private const val MINUS = "−"

/** 123456 -> "$1,234.56" (CAD). Negative amounts use a real minus sign: "−$12.00". */
fun formatCents(cents: Long): String {
    val text = NumberFormat.getCurrencyInstance(Locale.CANADA).format(abs(cents) / 100.0)
    return if (cents < 0) MINUS + text else text
}

/** Whole dollars: 123456 -> "$1,235". For totals where cents are noise. */
fun formatDollars(cents: Long): String {
    val format = NumberFormat.getCurrencyInstance(Locale.CANADA).apply { maximumFractionDigits = 0 }
    val text = format.format((abs(cents) / 100.0).roundToLong())
    return if (cents < 0) MINUS + text else text
}

/** Short form for chart axes and tight spots: "$0", "$950", "$1.2K", "$12K", "$1.3M". */
fun formatCentsCompact(cents: Long): String {
    val dollars = abs(cents) / 100.0
    val body = when {
        dollars >= 999_950 -> trimZero(dollars / 1_000_000.0) + "M"
        dollars >= 9_995 -> (dollars / 1000.0).roundToLong().toString() + "K"
        dollars >= 1000 -> trimZero(dollars / 1000.0) + "K"
        else -> dollars.roundToLong().toString()
    }
    return (if (cents < 0) MINUS else "") + "$" + body
}

private fun trimZero(value: Double): String {
    val text = String.format(Locale.CANADA, "%.1f", value)
    return if (text.endsWith(".0")) text.dropLast(2) else text
}

/** A change: "+$12.00", "−$12.00", "$0.00". */
fun formatSignedCents(cents: Long): String = when {
    cents > 0 -> "+" + formatCents(cents)
    else -> formatCents(cents)
}

/** A ratio as a signed percentage: 0.254 -> "+25%", -0.5 -> "−50%"; null (no baseline) -> "". */
fun formatChangeRatio(ratio: Double?): String {
    if (ratio == null || ratio.isNaN() || ratio.isInfinite()) return ""
    val percent = (ratio * 100).roundToLong()
    return when {
        percent > 0 -> "+$percent%"
        percent < 0 -> "$MINUS${abs(percent)}%"
        else -> "0%"
    }
}

private val MONTH_SHORT = DateTimeFormatter.ofPattern("MMM", Locale.CANADA)
private val MONTH_YEAR = DateTimeFormatter.ofPattern("MMM yyyy", Locale.CANADA)
private val MONTH_LONG_YEAR = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.CANADA)
private val DAY_HEADER = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.CANADA)
private val DAY_HEADER_YEAR = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy", Locale.CANADA)
private val DATE_MEDIUM = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.CANADA)
private val DATE_SHORT = DateTimeFormatter.ofPattern("MMM d", Locale.CANADA)

private fun String.noDot() = replace(".", "")

/** "Mar". */
fun monthShort(month: YearMonth): String = month.format(MONTH_SHORT).noDot()

/** "Mar 2026". */
fun monthYear(month: YearMonth): String = month.format(MONTH_YEAR).noDot()

/** "March 2026". */
fun monthLongYear(month: YearMonth): String = month.format(MONTH_LONG_YEAR)

/** Axis label: "Mar", and "Jan ’26" for January (or the first label) so the year is visible. */
fun monthAxisLabel(month: YearMonth, withYear: Boolean = month.monthValue == 1): String =
    if (withYear) "${monthShort(month)} ’${(month.year % 100).toString().padStart(2, '0')}" else monthShort(month)

/** "Sat, Mar 14" (with the year when it is not [today]'s year). */
fun formatDayHeader(date: LocalDate, today: LocalDate = LocalDate.now()): String =
    date.format(if (date.year == today.year) DAY_HEADER else DAY_HEADER_YEAR).noDot()

/** "Mar 14, 2026". */
fun formatDate(date: LocalDate): String = date.format(DATE_MEDIUM).noDot()

/** "Mar 14". */
fun formatDateShort(date: LocalDate): String = date.format(DATE_SHORT).noDot()

/**
 * Parses what a person types into an amount field ("12", "12.5", "$1,234.56") into cents.
 * Null when it is not a non-negative amount with at most two decimals.
 */
fun parseCents(text: String): Long? {
    val cleaned = text.trim().replace("$", "").replace(",", "").replace(" ", "")
    if (cleaned.isEmpty() || !Regex("""\d{0,9}(\.\d{0,2})?""").matches(cleaned) || cleaned == ".") return null
    val parts = cleaned.split(".")
    val dollars = parts[0].ifEmpty { "0" }.toLong()
    val cents = parts.getOrNull(1).orEmpty().padEnd(2, '0').ifEmpty { "0" }.toLong()
    return dollars * 100 + cents
}

/** Cents as plain editable text: 123456 -> "1234.56". */
fun centsToInput(cents: Long): String = String.format(Locale.CANADA, "%d.%02d", cents / 100, cents % 100)
