package com.publabs.bigspender.domain.csv

import java.math.BigDecimal
import java.time.LocalDate

/** The ways banks write a date in an export. [example] is what the column picker shows. */
enum class CsvDateFormat(val example: String) {
    YMD("2026-01-31"),
    COMPACT("20260131"),
    MDY("01/31/2026 (month first)"),
    DMY("31/01/2026 (day first)"),
    DMONY("31-Jan-26"),
    MONDY("Jan 31, 2026");

    /** The date [text] holds in this format, or null. A time of day after the date is ignored. */
    fun parse(text: String): LocalDate? {
        val s = text.trim().replace(TIME_SUFFIX, "")
        if (s.length < 6 || s.length > 24) return null
        return when (this) {
            YMD -> YMD_PATTERN.matchEntire(s)?.destructured?.let { (y, m, d) -> date(y.toInt(), m.toInt(), d.toInt()) }
            COMPACT -> COMPACT_PATTERN.matchEntire(s)?.destructured?.let { (y, m, d) -> date(y.toInt(), m.toInt(), d.toInt()) }
            MDY -> NUMERIC_PATTERN.matchEntire(s)?.destructured?.let { (m, d, y) -> date(year(y), m.toInt(), d.toInt()) }
            DMY -> NUMERIC_PATTERN.matchEntire(s)?.destructured?.let { (d, m, y) -> date(year(y), m.toInt(), d.toInt()) }
            DMONY -> DMONY_PATTERN.matchEntire(s)?.destructured?.let { (d, m, y) -> month(m)?.let { date(year(y), it, d.toInt()) } }
            MONDY -> MONDY_PATTERN.matchEntire(s)?.destructured?.let { (m, d, y) -> month(m)?.let { date(year(y), it, d.toInt()) } }
        }
    }

    companion object {
        private val TIME_SUFFIX = Regex("[ T]\\d{1,2}:\\d{2}(:\\d{2})?(\\.\\d+)?\\s*([AaPp][Mm])?\\s*(Z|[+-]\\d{2}:?\\d{2})?$")
        private val YMD_PATTERN = Regex("(\\d{4})[-/.](\\d{1,2})[-/.](\\d{1,2})")
        private val COMPACT_PATTERN = Regex("(\\d{4})(\\d{2})(\\d{2})")
        private val NUMERIC_PATTERN = Regex("(\\d{1,2})[-/.](\\d{1,2})[-/.](\\d{4}|\\d{2})")
        private val DMONY_PATTERN = Regex("(\\d{1,2})[-/ .]\\s*(\\p{L}{3,9})\\.?[-/ .,]\\s*(\\d{4}|\\d{2})")
        private val MONDY_PATTERN = Regex("(\\p{L}{3,9})\\.?\\s+(\\d{1,2})(?:st|nd|rd|th)?,?\\s+(\\d{4})")

        /** English and French month names and their usual abbreviations. */
        private val MONTHS: Map<String, Int> = buildMap {
            listOf(
                "january jan janvier janv", "february feb février fevrier févr fevr fév fev", "march mar mars",
                "april apr avril avr", "may mai", "june jun juin", "july jul juillet juil", "august aug août aout",
                "september sep sept septembre", "october oct octobre", "november nov novembre",
                "december dec décembre decembre déc",
            ).forEachIndexed { i, names -> names.split(' ').forEach { put(it, i + 1) } }
        }

        private fun month(name: String): Int? = MONTHS[name.lowercase()]

        private fun year(text: String): Int = text.toInt().let { if (text.length == 2) 2000 + it else it }

        private fun date(year: Int, month: Int, day: Int): LocalDate? {
            if (year !in 1990..2100 || month !in 1..12 || day !in 1..31) return null
            return runCatching { LocalDate.of(year, month, day) }.getOrNull()
        }

        /** Every format [text] is a valid date in ("03/04/2026" is both MDY and DMY). */
        fun matching(text: String): List<CsvDateFormat> {
            val s = text.trim()
            if (s.isEmpty() || !s[0].isLetterOrDigit() || s.none { it.isDigit() }) return emptyList()
            return entries.filter { it.parse(s) != null }
        }
    }
}

/** An amount as printed in a cell. */
class CsvAmount(
    /** Cents, negative when the cell shows a minus sign or parentheses. */
    val cents: Long,
    /** A CR / DR suffix, when the bank writes direction that way. */
    val marker: Marker? = null,
    /** False for a bare whole number, which may just as well be a reference or item number. */
    val hasDecimals: Boolean = true,
) {
    enum class Marker { CREDIT, DEBIT }
}

/**
 * Reads printed amounts exactly: "$1,234.56", "-45.00", "45.00-", "(45.00)", "45.00 CR", "1 234,56".
 * No floating point is involved. Null for anything that is not a plain amount of at most two decimals.
 */
object CsvMoney {
    private val MARKER = Regex("(?i)\\s*(CR|DR)\\.?$")
    private val CURRENCY = Regex("(?i)CAD|CA\\$|C\\$|US\\$|\\$")
    private val PLAIN = Regex("\\d{1,3}(,\\d{3})+(\\.\\d{1,2})?|\\d+(\\.\\d{1,2})?|\\.\\d{1,2}")
    private val DECIMAL_COMMA = Regex("\\d{1,3}(\\.\\d{3})+,\\d{1,2}|\\d+,\\d{1,2}")
    private const val MAX_LENGTH = 24

    fun parse(text: String): CsvAmount? {
        var s = text.trim()
        if (s.isEmpty() || s.length > MAX_LENGTH || s.none { it.isDigit() }) return null
        val marker = MARKER.find(s)?.let { match ->
            s = s.removeRange(match.range).trim()
            if (match.groupValues[1].equals("CR", ignoreCase = true)) CsvAmount.Marker.CREDIT else CsvAmount.Marker.DEBIT
        }
        var negative = false
        if (s.startsWith("(") && s.endsWith(")")) {
            negative = true
            s = s.substring(1, s.length - 1)
        }
        s = CURRENCY.replace(s, "").filterNot { it.isWhitespace() || it == ' ' || it == ' ' }
        while (s.isNotEmpty() && s[0] in SIGNS) {
            if (s[0] != '+') negative = !negative
            s = s.substring(1)
        }
        if (s.isNotEmpty() && s.last() in MINUS) {
            negative = !negative
            s = s.dropLast(1)
        }
        val number = when {
            PLAIN.matches(s) -> s.replace(",", "")
            DECIMAL_COMMA.matches(s) -> s.replace(".", "").replace(',', '.')
            else -> return null
        }
        if (number.count { it.isDigit() } > 13) return null
        val cents = runCatching { BigDecimal(number).movePointRight(2).longValueExact() }.getOrNull() ?: return null
        return CsvAmount(if (negative) -cents else cents, marker, hasDecimals = '.' in number)
    }

    private const val MINUS = "-−–"
    private const val SIGNS = "+$MINUS"
}
