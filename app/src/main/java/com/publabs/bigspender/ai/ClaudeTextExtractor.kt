package com.publabs.bigspender.ai

import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.ingest.CandidateTransaction
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Reads transactions out of text copied from a bank's website (the back-fill path: banks keep
 * years of history on the web but only months of statements).
 *
 * A paste can be thousands of lines, so it is cut into overlapping parts ([PastedText.chunks])
 * that are read separately and merged here. The merge is exact rather than fuzzy:
 *  - every line is numbered and the model says on which line each transaction starts;
 *  - a part keeps only the rows that start in the lines it owns. The rest of what it sees is
 *    context that a neighbour owns, so a row or a day heading cut by one part's edge is read from
 *    the part where it is whole, and three identical coffees on one day stay three;
 *  - around each ownership boundary the two parts' readings are counted against each other
 *    ([reconcile]), which repairs a row both parts claimed or both left to the other;
 *  - a part that starts inside a day group is given the nearest date-bearing line above it.
 *
 * As for documents, the model copies and code checks: an amount must be printed near the line the
 * row came from and (where the date format is one code can read) the date must be in the text,
 * otherwise the row becomes a warning instead of a transaction.
 *
 * Model: the smart tier, like the document extractor. Which column an amount sits in (withdrawal
 * or deposit), which lines belong to one row and what is a balance are judgement calls on messy
 * text, and a wrong or missing row costs more than the tokens: a year of one account is roughly
 * 100-150k tokens in and out.
 */
internal class ClaudeTextExtractor(
    private val client: ClaudeClient,
    /** Parts read at the same time after the first (which runs alone so the others hit its prompt cache). */
    private val parallelism: Int = 3,
    private val window: Int = PastedText.WINDOW_LINES,
    private val overlap: Int = PastedText.OVERLAP_LINES,
) {
    /** A row as one part reported it, already parsed. [index] is the 0-based line it starts on. */
    internal data class Row(
        val chunk: Int,
        val index: Int,
        val date: LocalDate,
        val posted: LocalDate?,
        val cents: Long,
        val direction: Direction,
        val description: String,
        val pending: Boolean,
        val yearInferred: Boolean,
        val uncertain: Boolean,
        /** The model's year was in the future and was moved back one year. */
        val redated: Boolean = false,
    )

    private class ChunkReading(
        val rows: List<Row>,
        val accountId: String?,
        val accountHint: String?,
        val label: String?,
        val warnings: List<String>,
        val rejected: List<Rejected>,
    )

    private enum class Reason { UNREADABLE, UNTRACEABLE, AMOUNT_NOT_IN_TEXT, DATE_NOT_IN_TEXT }

    /** A row the model returned that code refused. [index] is its line when it had a usable one. */
    private class Rejected(val reason: Reason, val index: Int?, val text: String = "")

    suspend fun extract(
        text: String,
        accounts: List<AccountContext>,
        today: LocalDate,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): ExtractionResult {
        val lines = PastedText.lines(text)
        if (lines.isEmpty()) return ExtractionResult(emptyList(), warnings = listOf("There was no text to read."))
        TextImportLimits.problem(lines.sumOf { it.length + 1 }, lines.size)?.let { throw AiException(AiErrorKind.TOO_LARGE, it) }

        val chunks = PastedText.chunks(lines.size, window, overlap)
        val amounts = lines.map(PastedText::amountsIn)
        val mentions = lines.map(DateMentions::find)
        val done = AtomicInteger(0)
        onProgress(0, chunks.size)
        suspend fun read(chunk: TextChunk): ChunkReading =
            readChunk(chunk, chunks.size, lines, amounts, mentions, accounts, today).also { onProgress(done.incrementAndGet(), chunks.size) }

        // One failed part fails the import: staging the rest would silently leave a hole in the history.
        val first = read(chunks.first())
        val readings = listOf(first) + coroutineScope {
            val gate = Semaphore(parallelism.coerceAtLeast(1))
            chunks.drop(1).map { chunk -> async { gate.withPermit { read(chunk) } } }.awaitAll()
        }
        return merge(chunks, readings, accounts, today)
    }

    // ---- one part ------------------------------------------------------------------------------

    private suspend fun readChunk(
        chunk: TextChunk,
        chunkCount: Int,
        lines: List<String>,
        amounts: List<Set<Long>>,
        mentions: List<List<DateMentions.Mention>>,
        accounts: List<AccountContext>,
        today: LocalDate,
    ): ChunkReading {
        val contextLine = PastedText.dateContextLine(lines, chunk)
        val messages = buildJsonArray {
            add(
                buildJsonObject {
                    put("role", "user")
                    put("content", task(chunk, chunkCount, lines, contextLine, accounts, today))
                },
            )
        }
        val answer = client.structured(
            ClaudeRequest(
                feature = AiFeature.EXTRACT,
                tier = ModelTier.SMART,
                system = listOf(SystemBlock(INSTRUCTIONS, cache = true)),
                messages = messages,
                effort = "high",
                maxTokens = ClaudeRequest.STREAMING_MAX_TOKENS,
                outputSchema = SCHEMA,
                stream = true,
            ),
        )
        return check(answer, chunk, lines, amounts, mentions, contextLine, accounts, today)
    }

    private fun task(
        chunk: TextChunk,
        chunkCount: Int,
        lines: List<String>,
        contextLine: Int?,
        accounts: List<AccountContext>,
        today: LocalDate,
    ): String = buildString {
        appendLine("Today is $today (${today.dayOfWeek.name.lowercase().replaceFirstChar(Char::uppercase)}).")
        if (accounts.isEmpty()) {
            appendLine("No account list is available, so return null for account_id.")
        } else {
            appendLine("The household's accounts (account_id | name | institution | type | last 4 digits):")
            accounts.forEach { a ->
                appendLine("${a.accountId} | ${a.name} | ${a.institution} | ${a.type} | ${a.last4 ?: "unknown"}")
            }
        }
        if (chunkCount == 1) {
            appendLine("This is the whole pasted text (lines 1 to ${lines.size}).")
        } else {
            appendLine(
                "This is part ${chunk.index + 1} of $chunkCount of one pasted text: lines ${chunk.start + 1} to ${chunk.end} of ${lines.size}. " +
                    (if (chunk.start == 0) "It starts at the beginning of the paste. " else "The paste continues above it. ") +
                    (if (chunk.end == lines.size) "It ends at the end of the paste." else "The paste continues below it."),
            )
            if (contextLine != null) {
                appendLine("For context only (never extract from it), the nearest line above this part that mentions a date:")
                appendLine(PastedText.render(contextLine, lines[contextLine].take(200)))
            }
        }
        appendLine("<pasted_text>")
        for (i in chunk.start until chunk.end) appendLine(PastedText.render(i, lines[i]))
        appendLine("</pasted_text>")
        append("Extract the transactions.")
    }

    /** Parses one part's answer and turns every row that does not stand up to the text into a warning. */
    private fun check(
        answer: JsonObject,
        chunk: TextChunk,
        lines: List<String>,
        amounts: List<Set<Long>>,
        mentions: List<List<DateMentions.Mention>>,
        contextLine: Int?,
        accounts: List<AccountContext>,
        today: LocalDate,
    ): ChunkReading {
        val rejected = ArrayList<Rejected>()
        val parsed = ArrayList<Row>()
        answer.objects("transactions").forEach { row ->
            val description = row.str("description")?.trim().orEmpty()
            var date = parseIsoDate(row.str("date"))
            val cents = Money.parseCents(row.str("amount"))
            val direction = when (row.str("direction")) {
                "in" -> Direction.INCOME
                "out" -> Direction.EXPENSE
                else -> null
            }
            val index = ((row.long("line") ?: 0L) - 1).takeIf { it >= chunk.start && it < chunk.end }?.toInt()
            if (date == null || cents == null || cents <= 0 || direction == null || description.isEmpty()) {
                rejected += Rejected(Reason.UNREADABLE, index)
                return@forEach
            }
            if (index == null) {
                rejected += Rejected(Reason.UNTRACEABLE, null)
                return@forEach
            }
            if (!PastedText.amountPrintedNear(amounts, index, cents)) {
                rejected += Rejected(Reason.AMOUNT_NOT_IN_TEXT, index, describe(date, description, cents))
                return@forEach
            }
            var posted = parseIsoDate(row.str("posted_date"))
            val yearInferred = row.bool("year_inferred") == true
            val limit = today.plusDays(ClaudeDocumentExtractor.FUTURE_TOLERANCE_DAYS)
            val redated = yearInferred && date.isAfter(limit)
            if (redated) {
                date = date.minusYears(1)
                if (posted != null && posted.isAfter(limit)) posted = posted.minusYears(1)
            }
            val pending = row.bool("pending") == true
            parsed += Row(
                chunk = chunk.index,
                index = index,
                date = date,
                posted = posted?.takeIf { !pending },
                cents = cents,
                direction = direction,
                description = description,
                pending = pending,
                yearInferred = yearInferred,
                uncertain = row.bool("uncertain") == true,
                redated = redated,
            )
        }

        // Dates: checked only when code can read this text's date format, judged by most rows passing.
        val relative = (chunk.start until chunk.end).any { DateMentions.mentionsRelativeDay(lines[it]) }
        fun dateInText(row: Row): Boolean {
            if (relative && !row.date.isBefore(today.minusDays(1)) && !row.date.isAfter(today)) return true
            val until = minOf(chunk.end - 1, row.index + PastedText.AMOUNT_LINES_AFTER)
            val visible = (chunk.start..until).asSequence().flatMap { mentions[it] } + contextLine?.let { mentions[it] }.orEmpty()
            // A missing year was already pulled into the past, so compare month and day only then.
            return visible.any { m -> DateMentions.matches(if (row.yearInferred) m.copy(year = null) else m, row.date) }
        }
        val failing = parsed.filterNot(::dateInText)
        val dateNotInText = if (failing.size * 2 < parsed.size) failing else emptyList()
        dateNotInText.forEach { rejected += Rejected(Reason.DATE_NOT_IN_TEXT, it.index, describe(it.date, it.description, it.cents)) }

        val claimedAccount = answer.str("account_id")?.trim()?.takeIf(String::isNotEmpty)
        return ChunkReading(
            rows = parsed - dateNotInText.toSet(),
            accountId = accounts.firstOrNull { it.accountId == claimedAccount }?.accountId,
            accountHint = answer.str("account_description")?.trim()?.takeIf(String::isNotEmpty),
            label = answer.str("label")?.trim()?.takeIf(String::isNotEmpty),
            warnings = answer.strings("warnings"),
            rejected = rejected,
        )
    }

    private fun describe(date: LocalDate, description: String, cents: Long): String =
        "$date ${description.take(40)} ${Money.format(cents)}"

    // ---- merge ---------------------------------------------------------------------------------

    private fun merge(chunks: List<TextChunk>, readings: List<ChunkReading>, accounts: List<AccountContext>, today: LocalDate): ExtractionResult {
        val warnings = ArrayList<String>()
        readings.forEach { warnings += it.warnings }

        var rows = reconcile(chunks, readings.map { it.rows })
        var unwrapped = 0
        if (chunks.size > 1) {
            // Each part worked out missing years on its own; the order of the whole list settles them.
            val fixed = unwrapYears(rows, today.plusDays(ClaudeDocumentExtractor.FUTURE_TOLERANCE_DAYS))
            unwrapped = fixed.indices.count { fixed[it].date != rows[it].date }
            rows = fixed
        }

        val accountIds = readings.mapNotNull { it.accountId }.distinct()
        val accountId = accountIds.singleOrNull()
        if (accountIds.size > 1) warnings += "Parts of the text looked like different accounts; choose the account before importing."
        val accountHint = readings.firstNotNullOfOrNull { it.accountHint }
        if (accountId == null && accountIds.isEmpty() && accountHint != null && accounts.isNotEmpty()) {
            warnings += "The account could not be matched to one of yours; choose it before importing."
        }

        fun leftOut(what: String, items: List<String>) {
            if (items.isEmpty()) return
            val shown = items.take(MAX_LISTED).joinToString("; ")
            warnings += "${items.size} row(s) were left out because $what: $shown" + if (items.size > MAX_LISTED) "; and more." else "."
        }
        // A row a part read outside the lines it owns is its neighbour's to report, so a refused
        // row in the overlap is counted once.
        val rejected = chunks.flatMap { chunk ->
            readings[chunk.index].rejected.filter { it.index == null || (it.index >= chunk.ownFrom && it.index < chunk.ownUntil) }
        }
        leftOut(
            "their amount is not printed where they were read in the text",
            rejected.filter { it.reason == Reason.AMOUNT_NOT_IN_TEXT }.map { it.text },
        )
        leftOut("their date is not in the text", rejected.filter { it.reason == Reason.DATE_NOT_IN_TEXT }.map { it.text })
        val unreadable = rejected.count { it.reason == Reason.UNREADABLE }
        val untraceable = rejected.count { it.reason == Reason.UNTRACEABLE }
        val redated = rows.count { it.redated }
        val pending = rows.count { it.pending }
        val uncertain = rows.count { it.uncertain }
        if (unreadable > 0) warnings += "$unreadable row(s) could not be read reliably and were left out. Check the original."
        if (untraceable > 0) warnings += "$untraceable row(s) could not be traced to a line of the text and were left out. Check the original."
        if (uncertain > 0) warnings += "$uncertain row(s) were hard to read. Check their amounts and dates."
        if (redated > 0) warnings += "$redated row(s) had no year and were placed in ${today.year - 1}."
        if (unwrapped > 0) warnings += "$unwrapped row(s) had no year; their year was worked out from the order of the list. Check the dates."
        if (pending > 0) warnings += "$pending row(s) are still pending; their amounts can change when they post."
        if (rows.any { it.date.isAfter(today.plusDays(ClaudeDocumentExtractor.FUTURE_TOLERANCE_DAYS)) }) {
            warnings += "Some rows are dated in the future. Check the dates."
        }
        if (rows.isEmpty() && warnings.isEmpty()) warnings += "No transactions were found."

        val label = if (chunks.size == 1) {
            readings.single().label
        } else {
            rows.takeIf { it.isNotEmpty() }?.let { "${accountHint ?: "Pasted text"}, ${range(it.minOf(Row::date), it.maxOf(Row::date))}" }
        }
        return ExtractionResult(
            candidates = rows.map { row ->
                CandidateTransaction(
                    accountId = accountId,
                    accountHint = accountHint,
                    date = row.date,
                    amountCents = row.cents,
                    direction = row.direction,
                    rawDescription = row.description,
                    postedDate = row.posted,
                    provisional = row.pending,
                )
            },
            accountHint = accountHint,
            accountId = accountId,
            warnings = warnings.distinct(),
            label = label,
        )
    }

    internal companion object {
        private const val MAX_LISTED = 5
        private val DAY_MONTH_YEAR = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)

        private fun range(from: LocalDate, to: LocalDate): String =
            if (from == to) DAY_MONTH_YEAR.format(from) else "${DAY_MONTH_YEAR.format(from)} to ${DAY_MONTH_YEAR.format(to)}"

        /**
         * Joins the parts' rows into one list in text order.
         *
         * Each part contributes the rows that start in the lines it owns. That alone is exact as
         * long as both neighbours put a row on the same line, which they nearly always do. When
         * they do not (one says the row starts on its date line, the other on its description
         * line) and the two lines straddle the boundary, the row would be taken twice or not at
         * all. So around each boundary, [reconcileLines] lines each way and still inside both
         * parts, the rows each part read there are counted per amount and direction. A joined
         * count above both readings is a row taken twice: the surplus is dropped. One below both
         * is a row each part left to the other: it is put back from the earlier part's reading.
         * A joined count between the two readings is left alone (a row sitting on the edge of
         * the compared lines makes them differ by one without anything being wrong).
         * Amount and direction only, so the parts disagreeing about a date cannot double a row.
         */
        fun reconcile(chunks: List<TextChunk>, readings: List<List<Row>>, reconcileLines: Int = PastedText.RECONCILE_LINES): List<Row> {
            val kept = ArrayList<Row>()
            chunks.forEachIndexed { i, chunk -> kept += readings[i].filter { it.index >= chunk.ownFrom && it.index < chunk.ownUntil } }
            for (i in 0 until chunks.lastIndex) {
                val boundary = chunks[i].ownUntil
                // Never wider than what both parts can see.
                val reach = minOf(reconcileLines, chunks[i].end - boundary, boundary - chunks[i + 1].start).coerceAtLeast(0)
                val zone = (boundary - reach) until (boundary + reach)
                val above = readings[i].filter { it.index in zone }
                val below = readings[i + 1].filter { it.index in zone }
                for (key in (above + below).map { it.cents to it.direction }.distinct()) {
                    fun Row.matches() = index in zone && cents to direction == key
                    val a = above.count { it.matches() }
                    val b = below.count { it.matches() }
                    val joined = kept.filter { (it.chunk == i || it.chunk == i + 1) && it.matches() }
                    if (joined.size > maxOf(a, b)) {
                        // Taken by both: drop the later part's copies, nearest the boundary first.
                        val surplus = joined.filter { it.chunk == i + 1 }.sortedBy { it.index }.take(joined.size - maxOf(a, b))
                        surplus.forEach { row -> kept.remove(row) }
                    } else if (joined.size < minOf(a, b)) {
                        // Left by both: the earlier part read it just past the boundary.
                        kept += above.filter { it.matches() && it.index >= boundary }.sortedBy { it.index }.take(minOf(a, b) - joined.size)
                    }
                }
            }
            return kept.sortedWith(compareBy<Row> { it.index }.thenBy { it.chunk })
        }

        /**
         * Settles years the text did not print, for a list read in several parts. A bank list
         * runs in one direction (newest first, or oldest first); walking it from its newest end,
         * a row whose year was inferred cannot be more than [ORDER_SLACK_DAYS] newer than the row
         * before it (it then belongs to an earlier year), and is moved a year later only when that
         * still puts it at or before that row and not after [latest]. Rows with a printed year are
         * never changed.
         */
        fun unwrapYears(rows: List<Row>, latest: LocalDate = LocalDate.MAX): List<Row> {
            if (rows.none { it.yearInferred } || rows.size < 2) return rows
            var descending = 0
            var ascending = 0
            rows.zipWithNext().forEach { (a, b) ->
                val days = java.time.temporal.ChronoUnit.DAYS.between(a.date, b.date)
                if (days in 1..180) ascending++ else if (days in -180..-1) descending++
            }
            val newestFirst = descending >= ascending
            val ordered = if (newestFirst) rows else rows.reversed()
            val out = ArrayList<Row>(rows.size)
            var previous: LocalDate? = null
            for (row in ordered) {
                var date = row.date
                var posted = row.posted
                val anchor = previous
                if (row.yearInferred && anchor != null) {
                    var shift = 0L
                    while (shift > -MAX_YEAR_SHIFT && date.plusYears(shift).isAfter(anchor.plusDays(ORDER_SLACK_DAYS))) shift--
                    while (shift < MAX_YEAR_SHIFT) {
                        val later = date.plusYears(shift + 1)
                        if (later.isAfter(anchor.plusDays(LATER_SLACK_DAYS)) || later.isAfter(latest)) break
                        shift++
                    }
                    if (shift != 0L) {
                        date = date.plusYears(shift)
                        posted = posted?.plusYears(shift)
                    }
                }
                // Pending rows sit in their own section at the top and say nothing about the order below.
                if (!row.pending) previous = date
                out += if (date == row.date) row else row.copy(date = date, posted = posted)
            }
            return if (newestFirst) out else out.reversed()
        }

        private const val ORDER_SLACK_DAYS = 45L
        private const val LATER_SLACK_DAYS = 7L
        private const val MAX_YEAR_SHIFT = 10L

        val INSTRUCTIONS = """
            You read text that a person copied from a Canadian bank's website (CIBC, BMO, TD or Scotiabank; a credit-card or chequing transaction list) and pasted into a household budgeting app, and you list the transactions it shows. Everything you return is reviewed by a person before it is saved, and it is then used to total their spending, so a missing or doubled row or a wrong amount matters more than anything else. Copy what the text says; never fill a gap with a plausible value. Code checks every amount and date you return against the text and discards rows that are not there.

            How the text looks
            The text is between <pasted_text> tags, one line per line, each starting with its line number: "L12| ". The numbers are not part of the bank's text. Copying a web page flattens its table, and how depends on the site and the browser, so expect any of these, sometimes mixed:
            - One line per transaction, with the columns separated by tabs. A tab is shown as "⇥". Two tabs with nothing between them are an empty column, and which column is empty matters (see Direction).
            - One transaction spread over two to five lines: date, description, amount and balance each on their own line, or a description that wraps onto a second line.
            - Rows grouped under a day heading ("Wednesday December 2, 2026") that applies to every row beneath it until the next heading.
            - Things that are not transactions: column headings, page navigation, "This row is clickable" and other screen-reader text, buttons, account summaries, search and filter controls, footers. Ignore them.
            Work out the layout from the text itself before extracting; the same layout repeats for every row.

            What counts as a transaction
            List every individual purchase, payment, refund, fee, interest charge, withdrawal, deposit and transfer. Do not list things that are not transactions: opening, closing, current, available and running balances, subtotals and totals, credit limits, minimum payment and due-date lines, reward points. A running-balance column beside the amounts is not an amount: in a row with two money values where the second barely relates to the description and changes by the first from row to row, the second is the balance.

            Amounts
            Give each amount exactly as printed, digits and decimal point only, without a sign or currency symbol ("1234.56"). When a foreign-currency purchase shows both the foreign amount and the Canadian amount, use the Canadian amount. Never compute an amount.

            Direction
            Report the direction from the household's point of view: "out" when the transaction costs them money or adds to what they owe, "in" when it gives them money or reduces what they owe.
            - Credit card: purchases, fees and interest are "out". Payments to the card and refunds or credits are "in". Sites show these with a minus sign, "CR" or brackets; on some card sites every purchase is positive and credits are negative, on others it is the reverse. Decide which convention this text uses from rows whose nature is obvious (a store purchase, "PAYMENT THANK YOU") and apply it consistently.
            - Chequing or savings: withdrawals, debit purchases, bill payments, e-transfers sent and transfers out are "out"; deposits, payroll, e-transfers received and transfers in are "in". Some sites have separate withdrawal and deposit columns: the amount's position among the tabs tells you which, so use the column headings if they were copied, and otherwise rows whose nature is obvious, to learn which column is which. Other sites show one signed column, where a minus sign means money out.

            Dates
            Return dates as YYYY-MM-DD. Use the transaction date for "date" and, when a separate posting date is shown, put it in "posted_date". When a date is printed without a year, work the year out from the text (a year heading, neighbouring rows) or, failing that, from today's date given with the task: the most recent such date that is not in the future. Set "year_inferred" to true whenever the year was not printed with that row or in a heading that clearly governs it. Under a day heading, every row takes the heading's date. If a row's date cannot be determined at all, leave the row out and say so in the warnings.

            Pending and posted
            A pending or authorised section often sits above the posted transactions. Include pending rows and mark them "pending": true; mark everything else false. If a pending row and a posted row plainly are the same purchase, keep only the posted one.

            Repeats
            Two rows that look identical (the same coffee shop twice in a day) are two transactions when they are on different lines: list both. Never merge rows and never list one line's transaction twice.

            Line
            For each transaction give "line": the number of the first line that belongs to that transaction alone. That is the line with its date when the row has its own date, otherwise its first line (usually the description). A day heading shared by several rows is never a transaction's line.

            Parts of a longer paste
            A long paste is sent in overlapping parts and you see one. The task says which lines it covers and whether the paste continues above or below. Where it continues, the part can begin or end in the middle of a transaction; leave out a transaction that is not completely inside the part (the neighbouring part has it whole) and do not mention it. Where the part starts at the beginning of the paste or ends at its end, a transaction cut off there is incomplete for good: leave it out and say so in the warnings. If the part begins inside a day group, the task gives the nearest earlier line that mentions a date; use it for the rows before the first heading in the part when it is a day heading, and never extract a transaction from it.

            Descriptions
            Copy the description as the bank prints it, including store numbers and city, on one line (join a description that wraps over two lines with a space). Do not tidy it, translate it or expand abbreviations; other parts of the app match on the raw text.

            Which account
            You are given the household's accounts. Decide which one the text shows from the bank's name, the product or card name and the last four digits of the card or account number, if any of that was copied. Return that account's id only when the evidence is clear. A bare transaction list usually does not say: then return null. Either way, describe in a few words what the text itself shows about its account ("TD chequing ending 1234"), or null if it shows nothing.

            Label
            Give a short label for the import, such as "TD chequing, 3 Jan to 28 Feb 2026" or "BMO Mastercard, pasted text". Null if you cannot tell what it is.

            Warnings
            Use the warnings list for anything the reviewer should know, each as one plain sentence that names the date or description concerned: rows you left out because they were incomplete or ambiguous, text that is not a list of transactions at all, doubt about which column is money in and which is money out, or doubt about the year. Mark an individual row "uncertain": true when you included it but one of its values was ambiguous. If nothing needs saying, return an empty list.
        """.trimIndent()

        val SCHEMA = Schema.obj(
            "account_id" to Schema.nullable(Schema.string("The account_id from the given list, or null")),
            "account_description" to Schema.nullable(Schema.string("What the text shows about its account")),
            "label" to Schema.nullable(Schema.string("Short label for this import")),
            "transactions" to Schema.array(
                Schema.obj(
                    "line" to Schema.integer("Number of the first line that belongs to this transaction alone"),
                    "date" to Schema.string("YYYY-MM-DD"),
                    "posted_date" to Schema.nullable(Schema.string("YYYY-MM-DD")),
                    "description" to Schema.string("As printed"),
                    "amount" to Schema.string("As printed, digits and decimal point only"),
                    "direction" to Schema.enumOf(null, "out", "in"),
                    "pending" to Schema.boolean(),
                    "year_inferred" to Schema.boolean(),
                    "uncertain" to Schema.boolean(),
                ),
            ),
            "warnings" to Schema.array(Schema.string()),
        )
    }
}
