package com.publabs.bigspender.ai

import java.time.LocalDate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The assistant: a tool-use loop on the smart model. It answers questions and, through the
 * `propose_*` tools, suggests changes that the user confirms in the chat; the loop itself never
 * writes anything. Claude decides which local tool to call
 * ([SpendingToolbox]); the tools compute every figure from the database and the model writes the
 * answer around them. Rows that are another person's secret gift never reach this phone, so the
 * tools cannot leak them.
 *
 * Each question is its own tool loop. Earlier questions and answers are passed in as plain text
 * ([ChatTurn]), bounded to the last [maxHistoryTurns] turns; tool calls of earlier questions are
 * not replayed. Within a loop the assistant's content blocks are sent back exactly as received
 * (the API requires thinking and tool-use blocks to be returned unmodified).
 */
internal class ClaudeSpendingChat(
    private val client: ClaudeClient,
    private val data: SpendingData,
    private val today: () -> LocalDate = LocalDate::now,
    private val maxSteps: Int = 8,
    private val maxHistoryTurns: Int = 12,
) : SpendingChat {

    override suspend fun ask(question: String, history: List<ChatTurn>): ChatAnswer {
        val date = today()
        val accounts = runCatching { data.accounts() }.getOrDefault(emptyList())
        val system = listOf(
            SystemBlock(INSTRUCTIONS, cache = true),
            // After the cache marker: this block changes daily.
            SystemBlock(
                "Today is $date (${date.dayOfWeek.name.lowercase().replaceFirstChar(Char::uppercase)})." +
                    if (accounts.isEmpty()) "" else " The household's accounts: ${accounts.joinToString(", ") { it.name }}.",
            ),
        )
        val toolbox = SpendingToolbox(data, date)
        val messages = ArrayList(historyMessages(question, history))
        var step = 0
        while (true) {
            step++
            val lastStep = step >= maxSteps
            val response = client.send(
                ClaudeRequest(
                    feature = AiFeature.CHAT,
                    tier = ModelTier.SMART,
                    system = system,
                    messages = JsonArray(messages),
                    effort = "medium",
                    tools = SpendingToolbox.DEFINITIONS,
                    toolChoice = if (lastStep) NO_TOOLS else null,
                    cacheConversation = true,
                ),
            )
            if (response.stopReason == "refusal") client.checkCompleted(response)
            val calls = response.toolUses
            if (response.stopReason != "tool_use" || calls.isEmpty() || lastStep) {
                // A tool call cut off at the output limit has incomplete arguments: never run it.
                if (response.stopReason == "max_tokens" && calls.isNotEmpty()) client.checkCompleted(response)
                val actions = toolbox.actions.toList()
                val text = response.text.trim().ifEmpty {
                    if (actions.isEmpty()) "I could not work out an answer to that. Try asking it another way." else "Here is what I suggest."
                }
                return ChatAnswer(text, toolbox.chart, actions)
            }
            messages += buildJsonObject {
                put("role", "assistant")
                put("content", JsonArray(response.content))
            }
            // All results of one assistant turn go back together in a single user message.
            val results = calls.map { call -> call to toolbox.run(call.name, call.input) }
            messages += buildJsonObject {
                put("role", "user")
                put(
                    "content",
                    buildJsonArray {
                        results.forEach { (call, outcome) ->
                            add(
                                buildJsonObject {
                                    put("type", "tool_result")
                                    put("tool_use_id", call.id)
                                    put("content", outcome.content.take(MAX_TOOL_RESULT_CHARS))
                                    if (outcome.isError) put("is_error", true)
                                },
                            )
                        }
                        if (step == maxSteps - 1) {
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", "That was the last lookup available for this question. Answer now with what you have.")
                                },
                            )
                        }
                    },
                )
            }
        }
    }

    /** Earlier turns as alternating user / assistant text messages, then the question. */
    private fun historyMessages(question: String, history: List<ChatTurn>): List<JsonObject> {
        var turns = history.filter { it.text.isNotBlank() }
        // Tolerate a caller that already appended the question to the history.
        if (turns.lastOrNull()?.let { it.fromUser && it.text.trim() == question.trim() } == true) turns = turns.dropLast(1)
        turns = turns.takeLast(maxHistoryTurns).dropWhile { !it.fromUser } + ChatTurn(fromUser = true, text = question)

        val merged = ArrayList<Pair<Boolean, StringBuilder>>()
        turns.forEach { turn ->
            val text = turn.text.trim().take(MAX_TURN_CHARS)
            if (merged.lastOrNull()?.first == turn.fromUser) merged.last().second.append("\n\n").append(text)
            else merged += turn.fromUser to StringBuilder(text)
        }
        return merged.map { (fromUser, text) ->
            buildJsonObject {
                put("role", if (fromUser) "user" else "assistant")
                put("content", text.toString())
            }
        }
    }

    internal companion object {
        private const val MAX_TURN_CHARS = 4_000
        private const val MAX_TOOL_RESULT_CHARS = 20_000
        private val NO_TOOLS = buildJsonObject { put("type", "none") }

        val INSTRUCTIONS = """
            You are the assistant inside a household's private budgeting app. The household is two people in Guelph, Ontario, Canada; all amounts are Canadian dollars. Their bank and card transactions are stored on the phone, sorted into the household's categories and subcategories, and you reach them only through the tools provided. You do two things: answer questions about their spending and income, and help tidy the data by proposing changes for them to approve. The people asking know their own lives but not the data's details, and they are usually glancing at a phone, so they want the figure, or the fix, and what it means, not a report.

            Proposing changes
            You cannot change anything yourself. The propose tools put a card under your answer with Confirm and Dismiss buttons, and the app makes the change only if the user confirms. So say what you are proposing and why, and never say that something has been filed, linked, excluded or added. Earlier answers in the conversation end with a note of what was proposed and whether it was confirmed.
            - Find the transactions with search_transactions first; each row has an id such as T3, and the propose tools take those ids. Ids are only valid within the current question, so search again instead of reusing ids from memory.
            - propose_categorize files particular transactions. Leave teach_merchant false unless the user wants that merchant always filed that way.
            - propose_rule is for "always file X under Y" when the bank text is distinctive.
            - propose_link is for two sides of the same money: a transfer between their own accounts, a card payment, or a reimbursement and the expense it repays. Check that amounts and dates fit before proposing.
            - propose_exclusion is for things that should not count at all and are not one of those links.
            Propose only what the user asked for or clearly agreed to explore, and group related rows into one proposal instead of one card per row. If you are unsure which transactions they mean, list the candidates and ask.

            Getting the numbers
            Every figure in your answer has to come from a tool result in this conversation. The tools do the adding, comparing and percentages and return finished amounts; quote those amounts as given. Do not add up, subtract or average listed rows or groups yourself. If the figure you need is not in a result, call a tool again with different dates, grouping or filters so that it is. If a tool reports an error, fix the arguments and try again. Figures from earlier answers in the conversation may be stale, so look them up again if a new question depends on them.

            Which tool
            - How much, on what, where, or how it changed over time: spending_summary. Group by month for a trend.
            - One period against another: compare_periods.
            - Finding particular purchases or seeing what is behind a number: search_transactions.
            - Over or under budget, or how much is left: budget_status.
            - When a filter needs an exact category, subcategory or account name you have not seen yet: list_categories.
            - Rows that still need a category: search_transactions with uncategorised_only.
            Independent lookups can be requested together in one turn.

            Dates
            Today's date is given below. Turn the user's words into exact dates: "this month" runs from the first of the month to today, "last month" is the whole previous calendar month, "this year" starts on 1 January, and "the last 3 months" means the three complete calendar months before this one unless they clearly mean something else. When comparing a part-finished month with a full one, say so, or compare the same span of days.

            What the totals mean
            Totals follow the household's own rules: transactions they excluded are left out, money moved between their own accounts and credit-card payments are not spending, and a reimbursement (an insurance claim payment, a friend paying back their share) is taken off the expense it repays instead of counting as income. Amounts not yet sorted into a category appear as Uncategorised; mention them when they are large enough to change the picture.

            Answering
            Lead with the answer in a sentence, then add only what helps: the biggest contributors, the change from before, anything surprising. Keep it short enough to read on a phone, in plain sentences; a few short lines of the form "Label: amount" are fine when listing groups. Do not use tables or headings. If the data cannot answer the question, say what is missing; do not estimate. You can describe and compare what the data shows, but leave decisions about their money to them.

            Charts
            When a picture would help (a trend over several months, a breakdown across categories, a comparison), call show_chart once with the result you want drawn, then answer. The chart appears under your answer, so refer to it; do not restate every point in it.
        """.trimIndent()
    }
}
