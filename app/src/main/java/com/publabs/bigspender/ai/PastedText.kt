package com.publabs.bigspender.ai

import java.time.LocalDate

/**
 * Size limits for a pasted-text import, shared with the paste screen. A year of one account is a
 * few hundred rows; copied from a mobile page that is up to five lines per row.
 */
object TextImportLimits {
    const val MAX_CHARS = 300_000
    const val MAX_LINES = 6_000

    /** Null when [text] can be imported, otherwise the reason, written for the user. */
    fun problem(chars: Int, lines: Int): String? = when {
        chars > MAX_CHARS || lines > MAX_LINES ->
            "That is too much text for one import (%,d lines, %,d characters; the limit is %,d lines or %,d characters). ".format(
                lines, chars, MAX_LINES, MAX_CHARS,
            ) + "Paste it in smaller parts, for example half a year at a time."
        else -> null
    }
}

/** One part of a pasted text sent to the model: lines [start, end) of the normalised text, 0-based. */
internal data class TextChunk(
    val index: Int,
    val start: Int,
    val end: Int,
    /** This part's rows are kept when they start in [ownFrom, ownUntil); the rest is context its neighbours own. */
    val ownFrom: Int,
    val ownUntil: Int,
)

/**
 * The deterministic half of pasted-text import: cleaning the text into numbered lines, cutting it
 * into overlapping parts, and checking the model's rows against what the text literally says.
 * Pure Kotlin; the model never sees a line this object did not number.
 */
internal object PastedText {
    /** Lines per part. Small enough that a part's answer is far below the output limit. */
    const val WINDOW_LINES = 160

    /** Lines shared by neighbouring parts. A row or day group cut by one part is whole in the other. */
    const val OVERLAP_LINES = 40

    /** Around each ownership boundary, the two parts' readings are compared over this many lines each way. */
    const val RECONCILE_LINES = 16

    /** A page copied without line breaks arrives as one enormous line; such lines are wrapped. */
    const val MAX_LINE_CHARS = 500

    /** A row's amount must be printed within this many lines before / after the line the model gave. */
    const val AMOUNT_LINES_BEFORE = 3
    const val AMOUNT_LINES_AFTER = 10

    /** How far above a part to look for the nearest line that mentions a date (a day-group heading). */
    private const val DATE_CONTEXT_LOOKBACK = 400

    /** Shown to the model in place of a tab, so empty table columns stay countable. */
    const val TAB_MARK = " ⇥ "

    // ---- lines ---------------------------------------------------------------------------------

    /**
     * The text as lines: line endings unified, invisible spaces made plain, trailing blanks and
     * runs of empty lines removed, over-long lines wrapped at a tab or space. Tabs are kept.
     */
    fun lines(text: String): List<String> {
        val out = ArrayList<String>()
        var blank = true
        for (raw in text.split("\r\n", "\n", "\r")) {
            val line = raw.map { if (it == ' ' || it == ' ' || it == ' ') ' ' else it }
                .filterNot { it == '​' || it == '﻿' || (it < ' ' && it != '\t') }
                .joinToString("").trimEnd()
            if (line.isBlank()) {
                if (!blank) out += ""
                blank = true
                continue
            }
            blank = false
            var rest = line
            while (rest.length > MAX_LINE_CHARS) {
                val cut = rest.lastIndexOfAny(charArrayOf('\t', ' '), MAX_LINE_CHARS).takeIf { it > MAX_LINE_CHARS / 2 } ?: MAX_LINE_CHARS
                out += rest.substring(0, cut).trimEnd()
                rest = rest.substring(cut).trimStart(' ')
            }
            out += rest
        }
        while (out.isNotEmpty() && out.last().isEmpty()) out.removeAt(out.lastIndex)
        return out
    }

    /** The line as the model sees it: "L12| Jan 3, 2025 ⇥ EXAMPLE STORE ⇥ -$15.85". */
    fun render(index: Int, line: String): String = "L${index + 1}| " + line.replace("\t", TAB_MARK)

    // ---- chunks --------------------------------------------------------------------------------

    /**
     * Overlapping windows over [lineCount] lines. Neighbours share [overlap] lines and the
     * ownership boundary sits in the middle of the shared lines, so every row a part owns has at
     * least `overlap / 2` lines of that part's text on both sides.
     */
    fun chunks(lineCount: Int, window: Int = WINDOW_LINES, overlap: Int = OVERLAP_LINES): List<TextChunk> {
        require(window > overlap && overlap >= 0) { "window must exceed overlap" }
        if (lineCount <= 0) return emptyList()
        val spans = ArrayList<IntRange>()
        var start = 0
        while (true) {
            val end = minOf(start + window, lineCount)
            spans += start until end
            if (end >= lineCount) break
            start = end - overlap
        }
        return spans.mapIndexed { i, span ->
            TextChunk(
                index = i,
                start = span.first,
                end = span.last + 1,
                ownFrom = if (i == 0) 0 else span.first + overlap / 2,
                ownUntil = if (i == spans.lastIndex) lineCount else spans[i + 1].first + overlap / 2,
            )
        }
    }

    /** The nearest line above [chunk] that mentions a date, e.g. the heading of a day group it starts inside. */
    fun dateContextLine(lines: List<String>, chunk: TextChunk): Int? {
        for (i in chunk.start - 1 downTo maxOf(0, chunk.start - DATE_CONTEXT_LOOKBACK)) {
            if (DateMentions.find(lines[i]).isNotEmpty()) return i
        }
        return null
    }

    // ---- amounts -------------------------------------------------------------------------------

    private val AMOUNT = Regex("""(?<![\d.,])(\$\s?)?(\d{1,3}(?:,\d{3})+|\d+)(\.\d{1,2})?(?![\d]|[.,]\d)""")

    /**
     * Amounts printed in [line], in cents. A number counts when it has a decimal part or a dollar
     * sign, so years, store numbers and card digits are not amounts. Signs, brackets and CR are
     * ignored: direction is not checked here.
     */
    fun amountsIn(line: String): Set<Long> = AMOUNT.findAll(line).mapNotNullTo(HashSet()) { match ->
        val (dollar, whole, decimals) = match.destructured
        if (dollar.isEmpty() && decimals.isEmpty()) null else Money.parseCents(whole + decimals)
    }

    /** True when [cents] is printed on a line near [index] (see [AMOUNT_LINES_BEFORE] / [AMOUNT_LINES_AFTER]). */
    fun amountPrintedNear(amounts: List<Set<Long>>, index: Int, cents: Long): Boolean {
        val from = maxOf(0, index - AMOUNT_LINES_BEFORE)
        val to = minOf(amounts.lastIndex, index + AMOUNT_LINES_AFTER)
        return (from..to).any { cents in amounts[it] }
    }
}

/** Dates a piece of text mentions, read leniently: only used to check that a model's date is in the text. */
internal object DateMentions {
    /** [year] is null when the text gives none. A numeric "3/4" yields both readings. */
    data class Mention(val month: Int, val day: Int, val year: Int?)

    private val SHORT_MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")

    /** Whole month names or their usual abbreviations only: "MARKET" and "DECOR" are not months. */
    private const val MONTHS = "jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|" +
        "sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?"
    private val MONTH_FIRST = Regex("""(?i)\b($MONTHS)\b\.?\s+(\d{1,2})(?:st|nd|rd|th)?\b(?:,?\s+(\d{4})\b)?""")
    private val DAY_FIRST = Regex("""(?i)\b(\d{1,2})(?:st|nd|rd|th)?[\s-]+($MONTHS)\b\.?(?:,?[\s-]+(\d{4}|\d{2})\b)?""")
    private val ISO = Regex("""\b(\d{4})[-/.](\d{1,2})[-/.](\d{1,2})\b""")
    private val NUMERIC = Regex("""(?<![\d/.-])(\d{1,2})[/-](\d{1,2})(?:[/-](\d{4}|\d{2}))?(?![\d/-])""")
    private val RELATIVE = Regex("""(?i)\b(today|yesterday)\b""")

    fun find(text: String): List<Mention> {
        val out = ArrayList<Mention>()
        fun add(month: Int, day: Int, year: Int?) {
            if (month in 1..12 && day in 1..31) out += Mention(month, day, year?.let { if (it < 100) 2000 + it else it })
        }
        MONTH_FIRST.findAll(text).forEach { m -> add(monthOf(m.groupValues[1]), m.groupValues[2].toInt(), m.groupValues[3].toIntOrNull()) }
        DAY_FIRST.findAll(text).forEach { m -> add(monthOf(m.groupValues[2]), m.groupValues[1].toInt(), m.groupValues[3].toIntOrNull()) }
        ISO.findAll(text).forEach { m -> add(m.groupValues[2].toInt(), m.groupValues[3].toInt(), m.groupValues[1].toInt()) }
        NUMERIC.findAll(text).forEach { m ->
            val a = m.groupValues[1].toInt()
            val b = m.groupValues[2].toInt()
            val year = m.groupValues[3].toIntOrNull()
            add(a, b, year)
            if (a != b) add(b, a, year)
        }
        return out
    }

    fun mentionsRelativeDay(text: String): Boolean = RELATIVE.containsMatchIn(text)

    fun matches(mention: Mention, date: LocalDate): Boolean =
        mention.month == date.monthValue && mention.day == date.dayOfMonth && (mention.year == null || mention.year == date.year)

    private fun monthOf(name: String): Int = SHORT_MONTHS.indexOf(name.take(3).lowercase()) + 1
}
