package com.publabs.bigspender.ai

import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.domain.etransfer.EtransferEntry
import java.time.LocalDate
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Reads screenshots of a bank's Interac e-Transfer history with the smart model: one entry per
 * transfer with the other person's name. The model only reads; matching entries to bank rows is
 * done in code (`EtransferMatcher`).
 */
internal class ClaudeEtransferReader(
    private val client: ClaudeClient,
    private val preparer: DocumentPreparer,
    private val today: () -> LocalDate = LocalDate::now,
) : EtransferReader {

    override suspend fun read(documents: List<DocumentInput>): EtransferReadResult {
        val prepared = preparer.prepare(documents)
        val date = today()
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
                                    put("text", "Read the e-Transfer history in these images. Today is $date.")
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
                effort = "medium",
                outputSchema = SCHEMA,
            ),
        )
        return toResult(answer, prepared.warnings, date)
    }

    internal companion object {
        fun toResult(answer: JsonObject, preparationWarnings: List<String>, today: LocalDate): EtransferReadResult {
            val warnings = ArrayList(preparationWarnings)
            warnings += answer.strings("warnings")
            if (answer.bool("is_history") == false) {
                return EtransferReadResult(emptyList(), (warnings + "That does not look like an e-Transfer history.").distinct())
            }
            var unreadable = 0
            var notSent = 0
            val entries = answer.objects("transfers").mapNotNull { row ->
                when (row.str("status")?.lowercase()) {
                    "cancelled", "declined", "expired", "failed" -> {
                        notSent++
                        return@mapNotNull null
                    }
                }
                val direction = when (row.str("direction")?.lowercase()) {
                    "sent" -> Direction.EXPENSE
                    "received" -> Direction.INCOME
                    else -> null
                }
                val cents = Money.parseCents(row.str("amount"))
                val date = parseIsoDate(row.str("date"))
                val person = row.str("person")?.trim().orEmpty()
                // A date in the future is a misread year on a list that prints none.
                if (direction == null || cents == null || cents <= 0 || date == null || person.isEmpty() || date.isAfter(today.plusDays(1))) {
                    unreadable++
                    return@mapNotNull null
                }
                EtransferEntry(date, cents, direction, person, row.str("memo")?.trim()?.takeIf(String::isNotEmpty))
            }
            if (unreadable > 0) warnings += "$unreadable transfer(s) could not be read fully and were left out."
            if (notSent > 0) warnings += "$notSent cancelled or declined transfer(s) were left out."
            // The same transfer can show on two overlapping screenshots.
            return EtransferReadResult(entries.distinct(), warnings.distinct())
        }

        val INSTRUCTIONS = """
            You read screenshots of a Canadian bank's Interac e-Transfer history for a household budgeting app (amounts in Canadian dollars). The household's bank statement shows each e-transfer only as a coded line with no name, so the app needs, for every transfer in the history, who it went to or came from. The app matches your entries to statement lines by direction, exact amount and date, so those three must be exactly as shown; do not tidy or estimate them.

            For each transfer listed, give:
            - direction: "sent" when the household sent the money (wording such as Sent, To, Money sent, or a negative amount), "received" when it came in (Received, From, Deposited, Money received). Use "unknown" only when the screen truly does not say.
            - person: the other person or business exactly as shown (a contact name or nickname; if only an email address or phone number is shown, use that).
            - amount: as printed, digits and decimal point only, no sign or currency symbol.
            - date: the date shown for the transfer, as YYYY-MM-DD. Lists often omit the year or say Today or Yesterday: work it out from today's date, which is given with the images, taking the most recent date that is not in the future.
            - memo: the message sent with the transfer, when one is shown; otherwise null.
            - status: "completed" when deposited or accepted, "pending" when sent and not yet accepted, "cancelled", "declined", "expired" or "failed" when it says so, otherwise "unknown".

            List each transfer once, even if it appears on two overlapping screenshots. Leave out anything that is not an individual transfer: headers, limits, contact lists, requests for money that have not been paid.

            Use the warnings list, one plain sentence each, for things the reviewer should know: a row cut off at the edge of the screen, a figure too blurred to read. If the images are not an e-Transfer history at all, set "is_history" to false and return no transfers.
        """.trimIndent()

        val SCHEMA = Schema.obj(
            "is_history" to Schema.boolean(),
            "transfers" to Schema.array(
                Schema.obj(
                    "direction" to Schema.enumOf(null, "sent", "received", "unknown"),
                    "person" to Schema.string("The other party as shown"),
                    "amount" to Schema.string("As printed, digits and decimal point only"),
                    "date" to Schema.string("YYYY-MM-DD"),
                    "memo" to Schema.nullable(Schema.string("The message sent with the transfer")),
                    "status" to Schema.enumOf(null, "completed", "pending", "cancelled", "declined", "expired", "failed", "unknown"),
                ),
            ),
            "warnings" to Schema.array(Schema.string()),
        )
    }
}
