package com.publabs.bigspender.ui.settings

import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.entity.TransactionSplit
import com.publabs.bigspender.data.model.Direction
import java.util.Locale

/** A (sub)category name pair for the export. */
data class CsvCategory(val category: String, val subcategory: String)

/**
 * All transactions as CSV (RFC 4180: CRLF line ends, fields quoted when they hold a comma, quote
 * or line break, quotes doubled), one row per transaction, oldest first. A split transaction has
 * empty category columns and its parts in `splits`. Pure.
 */
object CsvExport {
    val HEADER = listOf(
        "date", "posted_date", "account", "direction", "amount", "signed_amount", "merchant", "description",
        "category", "subcategory", "splits", "note", "excluded", "provisional", "linked", "secret", "source", "id",
    )

    /** UTF-8 byte-order mark, so Excel reads accented merchant names correctly. */
    const val BOM = "﻿"

    fun build(
        transactions: List<Transaction>,
        accountNames: Map<String, String>,
        categories: Map<String, CsvCategory>,
        splits: Map<String, List<TransactionSplit>> = emptyMap(),
    ): String {
        val out = StringBuilder(BOM)
        out.append(row(HEADER))
        for (t in transactions.sortedWith(compareBy<Transaction> { it.date }.thenBy { it.id })) {
            val parts = splits[t.id].orEmpty().filter { !it.deleted }.sortedBy { it.sortOrder }
            val category = if (parts.isEmpty()) t.subcategoryId?.let(categories::get) else null
            val income = t.direction == Direction.INCOME
            out.append(
                row(
                    listOf(
                        t.date.toString(),
                        t.postedDate?.toString().orEmpty(),
                        text(accountNames[t.accountId].orEmpty()),
                        if (income) "income" else "expense",
                        amount(t.amountCents),
                        amount(if (income) t.amountCents else -t.amountCents),
                        text(t.merchant),
                        text(t.rawDescription),
                        text(category?.category.orEmpty()),
                        text(category?.subcategory.orEmpty()),
                        text(
                            parts.joinToString("; ") { part ->
                                val name = part.subcategoryId?.let(categories::get)?.let { "${it.category} > ${it.subcategory}" }
                                    ?: part.label ?: "Uncategorised"
                                "$name: ${amount(part.amountCents)}"
                            },
                        ),
                        text(t.note.orEmpty()),
                        yesNo(t.excluded),
                        yesNo(t.provisional),
                        yesNo(t.linkGroupId != null),
                        yesNo(t.secretOwnerUid != null),
                        t.sourceType.name.lowercase(),
                        t.id,
                    ),
                ),
            )
        }
        return out.toString()
    }

    /** One CSV line, CRLF-terminated. */
    fun row(fields: List<String>): String = fields.joinToString(",", postfix = "\r\n") { escape(it) }

    /** Quotes a field when it needs it. */
    fun escape(field: String): String {
        val needsQuotes = field.any { it == ',' || it == '"' || it == '\n' || it == '\r' } ||
            field.startsWith(' ') || field.endsWith(' ')
        return if (needsQuotes) "\"" + field.replace("\"", "\"\"") + "\"" else field
    }

    /**
     * Free text from a bank or the user. A leading = + - @ would be run as a formula by spreadsheet
     * apps, so such a value gets an apostrophe in front (the usual CSV-injection guard).
     */
    fun text(value: String): String =
        if (value.isNotEmpty() && value[0] in FORMULA_STARTS) "'$value" else value

    /** Cents as a plain decimal a spreadsheet reads as a number: -1234 -> "-12.34". */
    fun amount(cents: Long): String {
        val absolute = kotlin.math.abs(cents)
        return (if (cents < 0) "-" else "") + String.format(Locale.ROOT, "%d.%02d", absolute / 100, absolute % 100)
    }

    private fun yesNo(value: Boolean) = if (value) "yes" else "no"

    private const val FORMULA_STARTS = "=+-@\t\r"
}
