package com.publabs.bigspender.ai

import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.ingest.CandidateTransaction
import java.time.LocalDate
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Reads transactions out of banking-app screenshots and statement PDFs with the smart model
 * (pasted text goes to [ClaudeTextExtractor]).
 *
 * The model copies what is printed (amounts as text, dates as it reads them) and flags what it
 * had to assume; this class does the parts that must be exact or deterministic: amounts to cents,
 * validating the account id, pulling a date whose year was guessed into the past, and turning
 * anything unusable into a warning instead of a transaction.
 *
 * The request is streamed because a long statement produces a long answer.
 */
internal class ClaudeDocumentExtractor(
    private val client: ClaudeClient,
    private val preparer: DocumentPreparer,
    private val today: () -> LocalDate = LocalDate::now,
) : DocumentExtractor {
    private val text = ClaudeTextExtractor(client)

    override suspend fun extractText(
        text: String,
        accounts: List<AccountContext>,
        today: LocalDate,
        onProgress: (done: Int, total: Int) -> Unit,
    ): ExtractionResult = this.text.extract(text, accounts, today, onProgress)

    override suspend fun extract(document: DocumentInput, accounts: List<AccountContext>): ExtractionResult =
        extractAll(listOf(document), accounts, today())

    override suspend fun extractAll(
        documents: List<DocumentInput>,
        accounts: List<AccountContext>,
        today: LocalDate,
    ): ExtractionResult {
        val prepared = preparer.prepare(documents)
        val messages = buildJsonArray {
            add(
                buildJsonObject {
                    put("role", "user")
                    put(
                        "content",
                        buildJsonArray {
                            addDocumentBlocks(prepared.parts)
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", task(prepared.parts.size, accounts, today))
                                },
                            )
                        },
                    )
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
        return toResult(answer, accounts, today, prepared.warnings)
    }

    private fun task(partCount: Int, accounts: List<AccountContext>, today: LocalDate): String = buildString {
        appendLine("Today is $today (${today.dayOfWeek.name.lowercase().replaceFirstChar(Char::uppercase)}).")
        if (partCount > 1) {
            appendLine("The $partCount images or files above belong together and are in order.")
        }
        if (accounts.isEmpty()) {
            appendLine("No account list is available, so return null for account_id.")
        } else {
            appendLine("The household's accounts (account_id | name | institution | type | last 4 digits):")
            accounts.forEach { a ->
                appendLine("${a.accountId} | ${a.name} | ${a.institution} | ${a.type} | ${a.last4 ?: "unknown"}")
            }
        }
        append("Extract the transactions.")
    }

    private fun toResult(
        answer: JsonObject,
        accounts: List<AccountContext>,
        today: LocalDate,
        preparationWarnings: List<String>,
    ): ExtractionResult {
        val warnings = ArrayList(preparationWarnings)
        warnings += answer.strings("warnings")

        val accountHint = answer.str("account_description")?.trim()?.takeIf(String::isNotEmpty)
        val claimedAccount = answer.str("account_id")?.trim()?.takeIf(String::isNotEmpty)
        val accountId = accounts.firstOrNull { it.accountId == claimedAccount }?.accountId
        if (claimedAccount != null && accountId == null) {
            warnings += "The account could not be matched to one of yours; choose it before importing."
        }

        val candidates = ArrayList<CandidateTransaction>()
        var skipped = 0
        var pending = 0
        var redated = 0
        var uncertain = 0
        answer.objects("transactions").forEach { row ->
            val description = row.str("description")?.trim().orEmpty()
            var date = parseIsoDate(row.str("date"))
            val cents = Money.parseCents(row.str("amount"))
            val direction = when (row.str("direction")) {
                "in" -> Direction.INCOME
                "out" -> Direction.EXPENSE
                else -> null
            }
            if (date == null || cents == null || cents <= 0 || direction == null || description.isEmpty()) {
                skipped++
                return@forEach
            }
            var posted = parseIsoDate(row.str("posted_date"))
            // A date printed without a year can only be recent. If the model's guess landed in
            // the future, the row is from the previous year (a December row read in January).
            if (row.bool("year_inferred") == true && date.isAfter(today.plusDays(FUTURE_TOLERANCE_DAYS))) {
                date = date.minusYears(1)
                if (posted != null && posted.isAfter(today.plusDays(FUTURE_TOLERANCE_DAYS))) posted = posted.minusYears(1)
                redated++
            }
            val isPending = row.bool("pending") == true
            if (isPending) pending++
            if (row.bool("uncertain") == true) uncertain++
            candidates += CandidateTransaction(
                accountId = accountId,
                accountHint = accountHint,
                date = date,
                amountCents = cents,
                direction = direction,
                rawDescription = description,
                postedDate = posted?.takeIf { !isPending },
                provisional = isPending,
            )
        }
        if (skipped > 0) warnings += "$skipped row(s) could not be read reliably and were left out. Check the original."
        if (uncertain > 0) warnings += "$uncertain row(s) were hard to read. Check their amounts and dates."
        if (redated > 0) warnings += "$redated row(s) had no year and were placed in ${today.year - 1}."
        if (pending > 0) warnings += "$pending row(s) are still pending; their amounts can change when they post."
        if (candidates.any { it.date.isAfter(today.plusDays(FUTURE_TOLERANCE_DAYS)) }) {
            warnings += "Some rows are dated in the future. Check the dates."
        }
        if (candidates.isEmpty() && warnings.isEmpty()) warnings += "No transactions were found."

        return ExtractionResult(
            candidates = candidates,
            accountHint = accountHint,
            accountId = accountId,
            warnings = warnings.distinct(),
            label = answer.str("label")?.trim()?.takeIf(String::isNotEmpty),
        )
    }

    internal companion object {
        /** Banks show pre-authorised and next-business-day items slightly ahead of today. */
        const val FUTURE_TOLERANCE_DAYS = 5L

        val INSTRUCTIONS = """
            You read Canadian bank and credit-card documents for a household budgeting app and list the transactions they show. The documents are screenshots of banking apps or websites (sometimes one long scroll cut into several overlapping images) and PDF statements, from CIBC, BMO, TD and Scotiabank. Everything you return is reviewed by a person before it is saved, and it is then used to total their spending, so a missing or doubled row or a wrong amount matters more than anything else. Copy what is printed; never fill a gap with a plausible value.

            What counts as a transaction
            List every individual purchase, payment, refund, fee, interest charge, withdrawal, deposit and transfer. Do not list things that are not transactions even though they sit in the same table: opening, closing, previous and running balances, "balance forward" lines, subtotals and totals, credit limits and available credit, minimum payment and due-date lines, reward-point summaries, interest-rate tables, and advertising. A running-balance column beside the amounts is not an amount.

            Amounts
            Give each amount exactly as printed, digits and decimal point only, without a sign or currency symbol ("1234.56"). When a foreign-currency purchase shows both the foreign amount and the Canadian amount, use the Canadian amount. If a digit is unreadable, do not guess: leave the row out and say so in the warnings.

            Direction
            Report the direction from the household's point of view: "out" when the transaction costs them money or adds to what they owe, "in" when it gives them money or reduces what they owe.
            - Credit card: purchases, fees and interest are "out". Payments to the card and refunds or credits are "in". Cards show these with a minus sign, "CR", brackets or a separate credits section, and apps often colour them green; a plain positive amount on a card is a purchase.
            - Chequing or savings: withdrawals, debit purchases, bill payments, e-transfers sent and transfers out are "out"; deposits, payroll, e-transfers received and transfers in are "in". Statements usually have separate withdrawal and deposit columns: decide by the column the amount sits in, not by the description. Some apps show one signed column instead.

            Dates
            Return dates as YYYY-MM-DD. Use the transaction date for "date" and, when a separate posting date is shown, put it in "posted_date". Many screens and statements print dates without a year ("Mar 3"). Work the year out from the document (a statement period, a year heading) or, failing that, from today's date given with the task: the most recent such date that is not in the future. A December row seen in January belongs to the previous year, and a statement that spans a year end has rows in both years. Set "year_inferred" to true whenever the year was not printed with that row or in a heading that clearly governs it. Apps group rows under headings such as "Today", "Yesterday" or a date; apply the heading to the rows beneath it.

            Pending and posted
            Banking apps often show a pending or authorised section above the posted transactions. Include pending rows and mark them "pending": true; mark everything else false. The same purchase can appear in both sections when it has just posted; if a pending row and a posted row plainly are the same purchase, keep only the posted one.

            Several images of one scroll
            When there are several images they are consecutive pieces of the same list, top to bottom, and neighbouring images overlap. A row that appears at the bottom of one image and again at the top of the next is one transaction: list it once. Use the surrounding rows to recognise the overlap. Two identical-looking rows that both appear within a single image (the same coffee shop twice in a day) are two transactions: keep both. A row cut in half at an image edge should be read from the image where it is whole.

            Descriptions
            Copy the description as the bank prints it, including store numbers and city, on one line. Do not tidy it, translate it or expand abbreviations; other parts of the app match on the raw text.

            Which account
            You are given the household's accounts. Decide which one the document shows from the bank's branding, the product or card name and the last four digits of the card or account number. Return that account's id only when the evidence is clear, for example matching last four digits, or the right bank and product type with no other account of that kind at that bank. If it is unclear or the document does not match any of them, return null. Either way, describe in a few words what the document itself shows ("CIBC Visa ending 1234"), or null if it shows nothing.

            Label
            Give a short label for the import, such as "TD chequing, 3 to 28 Feb 2026" or "BMO Mastercard screenshot". Null if you cannot tell what it is.

            Warnings
            Use the warnings list for anything the reviewer should know, each as one plain sentence: rows you left out because they were unreadable or cut off, a page that seems to be missing, an image that does not continue from the previous one, a document that is not a list of transactions at all, or doubt about the year. Mark an individual row "uncertain": true when you included it but one of its values was hard to read. If nothing needs saying, return an empty list.
        """.trimIndent()

        val SCHEMA = Schema.obj(
            "account_id" to Schema.nullable(Schema.string("The account_id from the given list, or null")),
            "account_description" to Schema.nullable(Schema.string("What the document shows about its account")),
            "label" to Schema.nullable(Schema.string("Short label for this import")),
            "transactions" to Schema.array(
                Schema.obj(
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
