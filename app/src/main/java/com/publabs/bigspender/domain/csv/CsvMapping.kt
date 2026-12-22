package com.publabs.bigspender.domain.csv

import com.publabs.bigspender.data.model.Direction
import java.time.LocalDate
import kotlinx.serialization.Serializable

/**
 * Which column of a bank export holds what. Columns are 0-based. The amount is either one signed
 * column ([amountColumn]) or a money-out / money-in pair ([outColumn], [inColumn]).
 *
 * Direction rule, in this order: a CR / DR suffix on the amount; the [typeColumn] saying debit or
 * credit; the column of a pair the amount sits in; the sign (negative is money out). [flipped]
 * then inverts the result for every row: it is how "purchases are positive" (credit card exports)
 * and a wrong guess are both expressed.
 */
@Serializable
data class CsvMapping(
    val dateColumn: Int,
    val dateFormat: CsvDateFormat,
    val postedDateColumn: Int? = null,
    /** Joined with a space, in this order; empty and repeated cells are left out. */
    val descriptionColumns: List<Int>,
    val amountColumn: Int? = null,
    val outColumn: Int? = null,
    val inColumn: Int? = null,
    val typeColumn: Int? = null,
    val balanceColumn: Int? = null,
    val cardColumn: Int? = null,
    /** A column saying "Pending" / "Posted"; pending rows are staged as provisional. */
    val statusColumn: Int? = null,
    /** Columns naming a category and its subcategory (a household spreadsheet, or this app's own export); both or neither. */
    val categoryColumn: Int? = null,
    val subcategoryColumn: Int? = null,
    val flipped: Boolean = false,
) {
    val isPair: Boolean get() = outColumn != null && inColumn != null
    val isComplete: Boolean get() = descriptionColumns.isNotEmpty() && (amountColumn != null || isPair)

    /** One line for the review screen saying how money in and out were told apart. */
    fun signNote(header: List<String>? = null): String {
        fun name(column: Int?): String {
            val title = header?.getOrNull(column ?: -1)?.trim().orEmpty()
            return if (title.isNotEmpty()) "\"$title\" column" else "Column ${(column ?: 0) + 1}"
        }
        return when {
            isPair -> {
                val (out, into) = if (flipped) inColumn to outColumn else outColumn to inColumn
                "${name(out)} treated as money out, ${name(into).replaceFirstChar { it.lowercase() }} as money in"
            }
            typeColumn != null ->
                if (flipped) "Rows marked credit treated as money out, debit as money in"
                else "Rows marked debit treated as money out, credit as money in"
            flipped -> "Positive amounts treated as purchases (money out)"
            else -> "Negative amounts treated as money out, positive as money in"
        }
    }
}

/** One transaction read from a file. */
class CsvRow(
    val line: Int,
    val date: LocalDate,
    val postedDate: LocalDate?,
    /** Positive cents. */
    val amountCents: Long,
    val direction: Direction,
    val description: String,
    val pending: Boolean,
    /** Last four digits of the card number on the row, when the file has that column. */
    val cardLast4: String?,
    /** Running balance printed on the row (signed cents), when the file has that column. */
    val balanceCents: Long?,
    /** True when the direction came from the amount's sign alone (the part a flip is usually about). */
    val fromSign: Boolean,
    /** Category and subcategory as written on the row, when the file has both columns and both are filled. */
    val category: CsvCategoryName? = null,
)

data class CsvCategoryName(val category: String, val subcategory: String)

class CsvParseResult(
    val rows: List<CsvRow>,
    /** Lines after the first transaction that were not read as one (totals, notes, damaged rows). */
    val skippedLines: List<Int>,
    /** Lines before the first transaction: preamble and header. */
    val leadingLines: Int,
)

/** Turns the records of a [CsvTable] into transactions under a [CsvMapping]. */
object CsvRows {
    private val DEBIT_WORDS = Regex("(?i)^(debits?|dr|d|withdrawals?|retraits?|d[ée]bits?)$")
    private val CREDIT_WORDS = Regex("(?i)^(credits?|cr|c|deposits?|d[ée]p[oô]ts?|cr[ée]dits?)$")
    private val LAST4 = Regex("(\\d{4})\\D*$")
    private val SPACES = Regex("\\s+")

    /** EXPENSE / INCOME for a cell of a type column, or null when it says neither. */
    fun typeDirection(cell: String): Direction? = when {
        DEBIT_WORDS.matches(cell.trim()) -> Direction.EXPENSE
        CREDIT_WORDS.matches(cell.trim()) -> Direction.INCOME
        else -> null
    }

    fun parse(table: CsvTable, mapping: CsvMapping): CsvParseResult {
        val rows = ArrayList<CsvRow>()
        val skipped = ArrayList<Int>()
        var leading = 0
        for (record in table.records) {
            val row = parse(record, mapping)
            when {
                row != null -> rows += row
                rows.isEmpty() -> leading++
                else -> skipped += record.line
            }
        }
        return CsvParseResult(rows, skipped, leading)
    }

    /** The transaction in [record], or null when it is not one (no date, no amount, or a zero amount). */
    fun parse(record: CsvRecord, mapping: CsvMapping): CsvRow? {
        val date = mapping.dateFormat.parse(record.cell(mapping.dateColumn)) ?: return null
        var direction: Direction
        var fromSign = false
        val cents: Long
        if (mapping.isPair) {
            val out = CsvMoney.parse(record.cell(mapping.outColumn))?.cents ?: 0L
            val into = CsvMoney.parse(record.cell(mapping.inColumn))?.cents ?: 0L
            when {
                out != 0L && into != 0L -> return null
                out != 0L -> {
                    cents = out
                    direction = Direction.EXPENSE
                }
                into != 0L -> {
                    cents = into
                    direction = Direction.INCOME
                }
                else -> return null
            }
            // A negative entry in a column is a reversal of what the column normally holds.
            if (cents < 0) direction = direction.opposite()
        } else {
            val amount = CsvMoney.parse(record.cell(mapping.amountColumn)) ?: return null
            if (amount.cents == 0L) return null
            cents = amount.cents
            val typed = mapping.typeColumn?.let { typeDirection(record.cell(it)) }
            direction = when {
                amount.marker == CsvAmount.Marker.CREDIT -> Direction.INCOME
                amount.marker == CsvAmount.Marker.DEBIT -> Direction.EXPENSE
                typed != null -> typed
                else -> {
                    fromSign = true
                    if (cents < 0) Direction.EXPENSE else Direction.INCOME
                }
            }
        }
        if (mapping.flipped) direction = direction.opposite()
        val description = mapping.descriptionColumns
            .map { SPACES.replace(record.cell(it), " ") }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(" ")
        return CsvRow(
            line = record.line,
            date = date,
            postedDate = mapping.postedDateColumn?.let { mapping.dateFormat.parse(record.cell(it)) }?.takeIf { it != date },
            amountCents = kotlin.math.abs(cents),
            direction = direction,
            description = description.ifEmpty { "(no description)" },
            pending = mapping.statusColumn?.let { record.cell(it).contains("pending", ignoreCase = true) } ?: false,
            cardLast4 = mapping.cardColumn?.let { LAST4.find(record.cell(it))?.groupValues?.get(1) },
            balanceCents = mapping.balanceColumn?.let { CsvMoney.parse(record.cell(it))?.cents },
            fromSign = fromSign,
            category = categoryName(record, mapping),
        )
    }

    private fun categoryName(record: CsvRecord, mapping: CsvMapping): CsvCategoryName? {
        val category = record.cell(mapping.categoryColumn)
        val subcategory = record.cell(mapping.subcategoryColumn)
        return if (category.isEmpty() || subcategory.isEmpty()) null else CsvCategoryName(category, subcategory)
    }

    private fun Direction.opposite() = if (this == Direction.EXPENSE) Direction.INCOME else Direction.EXPENSE
}
