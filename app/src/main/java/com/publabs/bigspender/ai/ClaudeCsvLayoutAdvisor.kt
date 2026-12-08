package com.publabs.bigspender.ai

import com.publabs.bigspender.domain.csv.CsvDateFormat
import com.publabs.bigspender.domain.csv.CsvMapping
import kotlinx.serialization.json.JsonObject

/**
 * Fallback for a CSV export whose layout code could not work out: shows the fast model the first
 * few records and asks which column is which. It only names columns; every row is then read by
 * `domain/csv` in code, and an answer that does not fit the file is thrown away by the caller.
 */
internal class ClaudeCsvLayoutAdvisor(private val client: ClaudeClient) : CsvLayoutAdvisor {

    override suspend fun advise(sample: CsvLayoutSample): CsvLayoutAdvice {
        val width = sample.records.maxOfOrNull { it.size } ?: 0
        if (width == 0) throw AiException(AiErrorKind.BAD_RESPONSE, "There was nothing to show Claude.")
        val answer = client.structured(
            ClaudeRequest(
                feature = AiFeature.CSV_LAYOUT,
                tier = ModelTier.FAST,
                system = listOf(SystemBlock(INSTRUCTIONS)),
                messages = userMessage(prompt(sample)),
                effort = "low",
                maxTokens = 2_000,
                outputSchema = SCHEMA,
            ),
        )
        fun column(key: String): Int? = answer.long(key)?.toInt()?.takeIf { it in 0 until width }
        val format = CsvDateFormat.entries.firstOrNull { it.name == answer.str("date_format") }
        val date = column("date_column")
        if (date == null || format == null) {
            throw AiException(AiErrorKind.BAD_RESPONSE, "Claude could not tell which column holds the date.")
        }
        val out = column("money_out_column")
        val into = column("money_in_column")
        val pair = out != null && into != null && out != into
        val mapping = CsvMapping(
            dateColumn = date,
            dateFormat = format,
            postedDateColumn = column("posted_date_column")?.takeIf { it != date },
            descriptionColumns = answer.arr("description_columns")
                .mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() }
                .filter { it in 0 until width }.distinct(),
            amountColumn = if (pair) null else column("amount_column"),
            outColumn = out.takeIf { pair },
            inColumn = into.takeIf { pair },
            typeColumn = if (pair) null else column("type_column"),
            balanceColumn = column("balance_column"),
            cardColumn = column("card_column"),
        )
        if (!mapping.isComplete) {
            throw AiException(AiErrorKind.BAD_RESPONSE, "Claude could not tell which columns hold the description and the amount.")
        }
        return CsvLayoutAdvice(
            mapping = mapping,
            positiveIsExpense = when (answer.str("positive_amount_means")) {
                "money_out" -> true
                "money_in" -> false
                else -> null
            },
        )
    }

    private fun prompt(sample: CsvLayoutSample): String = buildString {
        appendLine("Kind of account, if known: ${sample.accountKind ?: "unknown"}")
        appendLine("The first records of the file, one per line, cells numbered from 0:")
        sample.records.forEachIndexed { i, cells ->
            append("record ").append(i).append(": ")
            appendLine(cells.mapIndexed { c, cell -> "[$c] \"${cell.trim().take(MAX_CELL_CHARS)}\"" }.joinToString(" | "))
        }
    }

    internal companion object {
        const val MAX_CELL_CHARS = 80

        val INSTRUCTIONS = """
            You are shown the first few records of a CSV file a person downloaded from a Canadian bank's website: an export of the transactions of one chequing, savings or credit card account. An app will read every row of the file in code; it only needs you to say which column holds what, because its own layout detection was not sure. The records may start with a few lines that are not transactions (a title, a "data valid as of" line, a row of column names), and there may be no row of column names at all.

            Answer with column numbers as shown in square brackets, or null where the file has no such column.

            - date_column: the date of the transaction. When there are two dates, this is the transaction date and posted_date_column is the posting date; when there is only a posting date, use it as the date.
            - date_format: how the dates are written. YMD is 2026-01-31, COMPACT is 20260131, MDY is 01/31/2026, DMY is 31/01/2026, DMONY is 31-Jan-26, MONDY is Jan 31, 2026. Canadian banks usually write month first; choose DMY only if a value shows it (a first number above 12).
            - description_columns: the column with the merchant or payee text first, then any further column that adds to it (a sub-description, a memo). Leave out columns that only hold a transaction type, a status or a currency.
            - Amounts come in one of two styles. Either one column holds every amount (amount_column), or withdrawals and deposits sit in two columns of which each row fills one (money_out_column for money leaving the account or purchases on a card, money_in_column for deposits, payments to the card and refunds). Fill either amount_column or both of the pair, never all three.
            - type_column: a column whose values say debit or credit, if there is one.
            - balance_column: the running balance, if shown. card_column: a card or account number, if shown.
            - positive_amount_means: only for the single-column style and only when the sample lets you tell (from merchant names against payments, or a type column): whether a positive number is money_out (a purchase or withdrawal) or money_in. Otherwise not_applicable.

            Judge from the values, not only from column names: a column named for something it does not contain should not be used.
        """.trimIndent()

        private fun columnOrNull(description: String): JsonObject = Schema.nullable(Schema.integer(description))

        val SCHEMA = Schema.obj(
            "date_column" to Schema.integer("Column number of the transaction date"),
            "date_format" to Schema.enumOf("How dates are written", *CsvDateFormat.entries.map { it.name }.toTypedArray()),
            "posted_date_column" to columnOrNull("Posting date, when it is a second date column"),
            "description_columns" to Schema.array(Schema.integer(), "Description column first, then any that add to it"),
            "amount_column" to columnOrNull("The single amount column"),
            "money_out_column" to columnOrNull("Withdrawals / debits / purchases, when amounts are a pair of columns"),
            "money_in_column" to columnOrNull("Deposits / credits / payments, when amounts are a pair of columns"),
            "type_column" to columnOrNull("Debit / credit words"),
            "balance_column" to columnOrNull("Running balance"),
            "card_column" to columnOrNull("Card or account number"),
            "positive_amount_means" to Schema.enumOf(null, "money_out", "money_in", "not_applicable"),
        )
    }
}
