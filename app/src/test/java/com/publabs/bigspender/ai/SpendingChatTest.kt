package com.publabs.bigspender.ai

import com.publabs.bigspender.ai.FakeClaudeApi.Companion.client
import com.publabs.bigspender.ai.FakeClaudeApi.Companion.json
import com.publabs.bigspender.ai.FakeClaudeApi.Companion.text
import com.publabs.bigspender.ai.FakeClaudeApi.Companion.thinking
import com.publabs.bigspender.ai.FakeClaudeApi.Companion.toolUse
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkStatus
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.data.model.ReportRow
import com.publabs.bigspender.domain.report.DateRange
import com.publabs.bigspender.domain.report.EntryKind
import com.publabs.bigspender.domain.report.ReportCatalog
import com.publabs.bigspender.domain.report.ReportEngine
import com.publabs.bigspender.domain.report.SubcategoryInfo
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpendingChatTest {
    private val api = FakeClaudeApi()
    private val today = LocalDate.parse("2026-03-20")

    private fun row(
        id: String,
        date: String,
        cents: Long,
        sub: String? = "grocery",
        direction: Direction = Direction.EXPENSE,
        merchant: String = "Riverside Grocer",
        account: String = "visa",
        excluded: Boolean = false,
        link: Pair<String, LinkType>? = null,
        splitId: String? = null,
        provisional: Boolean = false,
    ) = ReportRow(
        transactionId = id, splitId = splitId, date = LocalDate.parse(date), accountId = account, direction = direction,
        amountCents = cents, transactionAmountCents = cents, subcategoryId = sub,
        categoryId = when (sub) { "grocery", "restaurant" -> "food"; "dental" -> "health"; "pay" -> "income"; else -> null },
        merchant = merchant, excluded = excluded, provisional = provisional, secretOwnerUid = null,
        linkGroupId = link?.first, linkType = link?.second, linkStatus = link?.let { LinkStatus.CONFIRMED },
    )

    private val rows = listOf(
        row("g1", "2026-01-10", 10_000),
        row("g2", "2026-02-10", 12_000),
        row("g3", "2026-03-05", 8_000),
        row("r1", "2026-03-06", 4_500, sub = "restaurant", merchant = "Maple Leaf Subs"),
        row("p1", "2026-03-07", 2_000, sub = "restaurant", merchant = "Maple Leaf Subs", provisional = true),
        row("u1", "2026-03-08", 1_500, sub = null, merchant = "Zqx Holdings"),
        // Left out of totals by hand.
        row("x1", "2026-03-09", 99_900, merchant = "Bank Fee", excluded = true),
        // Card payment: chequing out, card in. Neither is spending or income.
        row("c1", "2026-03-10", 50_000, sub = null, merchant = "Visa Payment", account = "chequing", link = "L1" to LinkType.CARD_PAYMENT),
        row("c2", "2026-03-11", 50_000, sub = null, direction = Direction.INCOME, merchant = "Payment Thank You", link = "L1" to LinkType.CARD_PAYMENT),
        // Transfer between own accounts.
        row("i1", "2026-03-12", 30_000, sub = null, merchant = "Transfer", account = "chequing", link = "L2" to LinkType.INTERNAL_TRANSFER),
        row("i2", "2026-03-12", 30_000, sub = null, direction = Direction.INCOME, merchant = "Transfer", account = "savings", link = "L2" to LinkType.INTERNAL_TRANSFER),
        // Dental bill in February, 80% repaid by the insurer in March.
        row("d1", "2026-02-20", 24_000, sub = "dental", merchant = "Bright Smile Dental", link = "L3" to LinkType.REIMBURSEMENT),
        row("d2", "2026-03-02", 19_200, sub = null, direction = Direction.INCOME, merchant = "Manulife", account = "chequing", link = "L3" to LinkType.REIMBURSEMENT),
        // A split dinner: 60.00 restaurant + 40.00 grocery, half repaid by a friend.
        row("s1", "2026-03-14", 6_000, sub = "restaurant", merchant = "Harbour Grill", link = "L4" to LinkType.REIMBURSEMENT, splitId = "sp1"),
        row("s1", "2026-03-14", 4_000, sub = "grocery", merchant = "Harbour Grill", link = "L4" to LinkType.REIMBURSEMENT, splitId = "sp2"),
        row("s2", "2026-03-16", 5_000, sub = null, direction = Direction.INCOME, merchant = "E-Transfer", account = "chequing", link = "L4" to LinkType.REIMBURSEMENT),
        row("pay", "2026-03-15", 250_000, sub = "pay", direction = Direction.INCOME, merchant = "Acme Widgets", account = "chequing"),
    )

    private val data = object : SpendingData {
        val catalog = ReportCatalog(
            listOf(
                SubcategoryInfo("grocery", "Grocery", "food", "Food", CategoryKind.EXPENSE, 30_000),
                SubcategoryInfo("restaurant", "Restaurant", "food", "Food", CategoryKind.EXPENSE, 5_000),
                SubcategoryInfo("dental", "Dental", "health", "Health", CategoryKind.EXPENSE, null),
                SubcategoryInfo("pay", "Paycheque", "income", "Income", CategoryKind.INCOME, null),
            ),
        )
        var searches = ArrayList<String?>()

        // What ReportService.load does, over the fixture rows instead of Room.
        override suspend fun report(range: DateRange) = ReportEngine.build(
            rows.filter { it.date in DateRange(range.from.minusDays(ReportEngine.LINK_LOOKAROUND_DAYS), range.to.plusDays(ReportEngine.LINK_LOOKAROUND_DAYS)) },
            range,
            catalog = catalog,
        )
        override suspend fun categories() = listOf(
            CategoryInfo("grocery", "Grocery", "food", "Food", CategoryKind.EXPENSE, 30_000),
            CategoryInfo("restaurant", "Restaurant", "food", "Food", CategoryKind.EXPENSE, 5_000),
            CategoryInfo("dental", "Dental", "health", "Health", CategoryKind.EXPENSE, null),
            CategoryInfo("pay", "Paycheque", "income", "Income", CategoryKind.INCOME, null),
        )
        override suspend fun accounts() = listOf(AccountInfo("visa", "CIBC Visa"), AccountInfo("chequing", "TD chequing"))
        override suspend fun search(text: String?, from: LocalDate?, to: LocalDate?, limit: Int): List<TransactionHit> {
            searches += text
            return rows.filter { text == null || it.merchant.contains(text, ignoreCase = true) }.sortedByDescending { it.date }.take(limit).map {
                TransactionHit(it.date, it.merchant, it.merchant.uppercase(), it.amountCents, it.direction, it.accountId, it.subcategoryId, it.excluded, it.linkGroupId != null, it.provisional, id = it.transactionId)
            }
        }
    }

    private fun chat(maxSteps: Int = 8, maxHistoryTurns: Int = 12) = ClaudeSpendingChat(client(api), data, { today }, maxSteps, maxHistoryTurns)
    private fun tool(name: String, input: String) = runBlocking { SpendingToolbox(data, today).run(name, json(input)) }
    private fun toolJson(name: String, input: String): JsonObject = tool(name, input).also { assertFalse(it.content, it.isError) }.let { json(it.content) }
    private fun JsonObject.group(label: String): JsonObject = objects("groups").first { it.str("label") == label }

    // ---- aggregation rules -------------------------------------------------------------------

    @Test
    fun `the tools read the report engine's entries`() = runBlocking {
        val march = data.report(DateRange(LocalDate.parse("2026-03-01"), LocalDate.parse("2026-03-31")))
        val spent = march.entries.filter { it.kind == EntryKind.EXPENSE }
        // Excluded, card-payment and transfer rows are gone.
        assertTrue(spent.none { it.transactionId in setOf("x1", "c1", "i1") })
        // 80 + 45 + 20 (provisional counts) + 15 + split dinner net of the friend's 50 (30 + 20).
        assertEquals(8_000L + 4_500 + 2_000 + 1_500 + 3_000 + 2_000, spent.sumOf { it.amountCents })
        assertEquals(listOf(3_000L, 2_000L), spent.filter { it.transactionId == "s1" }.map { it.amountCents })
        // Income: only the paycheque. Reimbursements and the card/transfer legs are not income.
        assertEquals(listOf("pay"), march.entries.filter { it.kind == EntryKind.INCOME }.map { it.transactionId })

        // The dental bill is netted in its own month even though the repayment came in March.
        val february = data.report(DateRange(LocalDate.parse("2026-02-01"), LocalDate.parse("2026-02-28")))
        assertEquals(4_800L, february.entries.single { it.transactionId == "d1" }.amountCents)

        // The tool's figures are the report's figures.
        val summary = toolJson("spending_summary", """{"from":"2026-03-01","to":"2026-03-31","group_by":"category"}""")
        assertEquals(Money.format(march.summary().expenseCents), summary.str("total"))
        assertEquals(Money.format(march.totalsByCategory().first().amountCents), summary.objects("groups").first().str("amount"))
        // Five transactions, although the split dinner is two amounts.
        assertEquals(5L, summary.long("transactions"))
        assertEquals(4L, summary.group("Food").long("transactions"))
    }

    @Test
    fun `a refund filed under an expense category lowers that category instead of being income`() = runBlocking {
        val extra = rows + row("ref", "2026-03-18", 3_000, sub = "grocery", direction = Direction.INCOME)
        val withRefund = object : SpendingData by data {
            override suspend fun report(range: DateRange) = ReportEngine.build(extra, range, catalog = data.catalog)
        }
        val box = SpendingToolbox(withRefund, today)
        val spending = json(box.run("spending_summary", json("""{"from":"2026-03-01","to":"2026-03-31","group_by":"subcategory"}""")).content)
        assertEquals("$70.00", spending.group("Food > Grocery").str("amount"))
        assertEquals("$180.00", spending.str("total"))
        val income = json(box.run("spending_summary", json("""{"from":"2026-03-01","to":"2026-03-31","group_by":"category","direction":"income"}""")).content)
        assertEquals("$2,500.00", income.str("total"))
    }

    // ---- tools -------------------------------------------------------------------------------

    @Test
    fun `spending summary groups, totals and formats in code`() {
        val byCategory = toolJson("spending_summary", """{"from":"2026-03-01","to":"2026-03-31","group_by":"category"}""")
        assertEquals("$210.00", byCategory.str("total"))
        assertEquals("$195.00", byCategory.group("Food").str("amount"))
        assertEquals("93%", byCategory.group("Food").str("share_of_total"))
        assertEquals("$15.00", byCategory.group("Uncategorised").str("amount"))
        assertEquals(listOf("Food", "Uncategorised"), byCategory.objects("groups").map { it.str("label") })

        val bySub = toolJson("spending_summary", """{"from":"2026-03-01","to":"2026-03-31","group_by":"subcategory","filters":{"category":"food"}}""")
        assertEquals("$100.00", bySub.group("Food > Grocery").str("amount"))
        assertEquals("$95.00", bySub.group("Food > Restaurant").str("amount"))
        assertEquals("category food", bySub.str("filters"))

        val byMonth = toolJson("spending_summary", """{"from":"2025-12-01","to":"2026-03-31","group_by":"month","filters":{"subcategory":"Food > Grocery"}}""")
        assertEquals(listOf("2025-12" to "$0.00", "2026-01" to "$100.00", "2026-02" to "$120.00", "2026-03" to "$100.00"), byMonth.objects("groups").map { it.str("label") to it.str("amount") })

        val merchants = toolJson("spending_summary", """{"from":"2026-03-01","to":"2026-03-31","group_by":"merchant","top_n":2}""")
        assertEquals(listOf("Riverside Grocer", "Maple Leaf Subs", "Other (2 more)"), merchants.objects("groups").map { it.str("label") })
        assertEquals("$65.00", merchants.group("Other (2 more)").str("amount"))

        val income = toolJson("spending_summary", """{"from":"2026-03-01","to":"2026-03-31","group_by":"account","direction":"income"}""")
        assertEquals("$2,500.00", income.str("total"))
        assertEquals("TD chequing", income.objects("groups").single().str("label"))
    }

    @Test
    fun `compare periods and budget status report finished figures`() {
        val compare = toolJson("compare_periods", """{"a_from":"2026-02-01","a_to":"2026-02-28","b_from":"2026-03-01","b_to":"2026-03-31","group_by":"subcategory"}""")
        assertEquals("$168.00", compare.str("total_a"))
        assertEquals("$210.00", compare.str("total_b"))
        assertEquals("+$42.00", compare.str("change"))
        assertEquals("+25%", compare.str("change_percent"))
        val grocery = compare.group("Food > Grocery")
        assertEquals(listOf("$120.00", "$100.00", "-$20.00", "-17%"), listOf("a", "b", "change", "change_percent").map { grocery.str(it) })
        assertEquals("not applicable (nothing in period A)", compare.group("Food > Restaurant").str("change_percent"))

        val budget = toolJson("budget_status", """{"month":"2026-03"}""")
        assertEquals("$350.00", budget.str("total_budget"))
        assertEquals("$195.00", budget.str("total_spent_in_budgeted_subcategories"))
        assertEquals("+$155.00", budget.str("total_remaining"))
        assertEquals("$15.00", budget.str("spent_in_subcategories_without_a_budget"))
        assertTrue(budget.str("month_progress")!!.startsWith("day 20 of 31 (65%"))
        val rows = budget.objects("subcategories")
        assertEquals(listOf("Food > Restaurant", "Food > Grocery"), rows.map { it.str("label") })
        assertEquals(listOf("$50.00", "$95.00", "-$45.00", "190%", "over budget"), listOf("budget", "spent", "remaining", "used", "status").map { rows[0].str(it) })
        assertNull(rows[1].str("status"))
    }

    @Test
    fun `search lists raw rows with flags, and bad input comes back as a tool error`() {
        val found = toolJson("search_transactions", """{"text":"payment","limit":1}""")
        assertEquals(1L, found.long("listed"))
        assertEquals(true, found.bool("more_exist"))
        val hit = found.objects("transactions").single()
        assertEquals("Payment Thank You", hit.str("merchant"))
        assertEquals("in", hit.str("direction"))
        assertEquals("CIBC Visa", hit.str("account"))
        assertEquals("linked transfer, card payment or reimbursement", hit.str("flags"))
        assertEquals("excluded from totals", toolJson("search_transactions", """{"text":"bank fee"}""").objects("transactions").single().str("flags"))

        val categories = toolJson("list_categories", "{}")
        assertEquals(listOf("Food", "Health", "Income"), categories.objects("categories").map { it.str("category") })
        assertEquals("$300.00", categories.objects("categories").first().objects("subcategories").first().str("monthly_budget"))
        assertEquals(listOf("CIBC Visa", "TD chequing"), categories.strings("accounts"))

        listOf(
            "spending_summary" to """{"from":"2026-03-31","to":"2026-03-01","group_by":"category"}""",
            "spending_summary" to """{"from":"March","to":"2026-03-01","group_by":"category"}""",
            "spending_summary" to """{"from":"2026-03-01","to":"2026-03-31","group_by":"weekday"}""",
            "spending_summary" to """{"from":"2026-03-01","to":"2026-03-31","group_by":"category","filters":{"category":"Travel"}}""",
            "budget_status" to """{"month":"March 2026"}""",
            "show_chart" to """{"result_id":"r9"}""",
            "delete_everything" to "{}",
        ).forEach { (name, input) -> assertTrue("$name $input", tool(name, input).isError) }
        assertTrue(tool("spending_summary", """{"from":"2026-03-01","to":"2026-03-31","group_by":"category","filters":{"category":"Travel"}}""").content.contains("Food, Health, Income"))
    }

    @Test
    fun `propose tools record a change for the user to confirm and never take real ids from the model`() = runBlocking {
        val box = SpendingToolbox(data, today)
        fun run(name: String, input: String) = runBlocking { box.run(name, json(input)) }

        // Ids only exist after a search has returned them.
        assertTrue(run("propose_categorize", """{"transaction_ids":["T1"],"subcategory":"Grocery"}""").isError)
        assertTrue(run("propose_categorize", """{"transaction_ids":["u1"],"subcategory":"Grocery"}""").isError)

        val found = json(run("search_transactions", """{"uncategorised_only":true,"text":"zqx"}""").content)
        val code = found.objects("transactions").single().str("id")
        assertEquals("T1", code)

        assertTrue(run("propose_categorize", """{"transaction_ids":["T1"],"subcategory":"Travel"}""").isError)
        val proposed = run("propose_categorize", """{"transaction_ids":["t1"],"subcategory":"Food > Grocery"}""")
        assertFalse(proposed.content, proposed.isError)
        assertTrue(proposed.content.contains("not applied"))
        val categorize = box.actions.single()
        assertEquals(ActionKind.CATEGORIZE, categorize.kind)
        assertEquals(listOf("u1"), categorize.transactionIds)
        assertEquals("grocery", categorize.subcategoryId)
        assertFalse(categorize.teach)
        assertEquals(ActionStatus.PENDING, categorize.status)
        assertEquals("File 1 transaction under Food > Grocery", categorize.title)
        assertEquals(listOf("2026-03-08 · Zqx Holdings · $15.00 out"), categorize.details)

        // A transfer needs both sides, and an already linked row cannot be linked again.
        assertTrue(run("propose_link", """{"transaction_ids":["T1"],"type":"transfer"}""").isError)
        run("search_transactions", """{"text":"transfer"}""")
        assertTrue(run("propose_link", """{"transaction_ids":["T2","T3"],"type":"transfer"}""").isError)
        assertFalse(run("propose_link", """{"transaction_ids":["T1"],"type":"card_payment"}""").isError)
        assertEquals(LinkType.CARD_PAYMENT, box.actions.last().linkType)

        assertFalse(run("propose_exclusion", """{"transaction_ids":["T1"]}""").isError)
        assertEquals(ActionKind.EXCLUDE, box.actions.last().kind)
        assertFalse(run("propose_exclusion", """{"transaction_ids":["T1"],"exclude":false}""").isError)
        assertEquals(ActionKind.INCLUDE, box.actions.last().kind)

        assertTrue(run("propose_rule", """{"text":"zq","subcategory":"Grocery"}""").isError)
        assertFalse(run("propose_rule", """{"text":"zqx hold","subcategory":"Grocery"}""").isError)
        assertEquals("zqx hold", box.actions.last().pattern)
        assertEquals(5, box.actions.size)
        assertEquals(listOf("a1", "a2", "a3", "a4", "a5"), box.actions.map { it.id })
    }

    // ---- the loop ----------------------------------------------------------------------------

    @Test
    fun `runs the tool loop, echoes assistant blocks untouched and attaches a chart built from the data`() = runBlocking {
        val thinkingBlock = thinking("sig-turn-1")
        val summaryCall = toolUse("toolu_01A", "spending_summary", json("""{"from":"2025-12-01","to":"2026-03-31","group_by":"month","filters":{"subcategory":"Grocery"}}"""))
        val budgetCall = toolUse("toolu_01B", "budget_status", json("""{"month":"2026-13"}"""))
        api.enqueueMessage(thinkingBlock, text("Let me look that up."), summaryCall, budgetCall, stopReason = "tool_use")
        api.enqueueMessage(toolUse("toolu_02", "show_chart", json("""{"result_id":"r1","title":"Groceries by month"}""")), stopReason = "tool_use")
        api.enqueueMessage(thinking("sig-turn-3"), text("Groceries were $100.00 in January, $120.00 in February and $100.00 so far in March. The chart below shows the trend. "))

        val history = listOf(
            ChatTurn(fromUser = false, text = "Hi! Ask me about your spending."),
            ChatTurn(fromUser = true, text = "How much did we spend on restaurants last month?"),
            ChatTurn(fromUser = false, text = "Nothing in February."),
        )
        val answer = chat().ask("And groceries over the winter?", history)

        assertEquals("Groceries were $100.00 in January, $120.00 in February and $100.00 so far in March. The chart below shows the trend.", answer.text)
        // The chart's numbers come from the stored tool result, not from the model.
        val chart = answer.chart!!
        assertEquals(ChartType.LINE, chart.type)
        assertEquals("Groceries by month", chart.title)
        assertEquals(
            listOf(ChartPoint("2025-12", 0), ChartPoint("2026-01", 10_000), ChartPoint("2026-02", 12_000), ChartPoint("2026-03", 10_000)),
            chart.series.single().points,
        )

        assertEquals(3, api.requests.size)
        val first = api.requests[0].body!!
        assertEquals("claude-opus-5-5", first.str("model"))
        assertEquals("medium", first.obj("output_config")!!.str("effort"))
        assertNull(first.obj("output_config")!!["format"])
        assertNull(first["tool_choice"])
        assertEquals("ephemeral", first.obj("cache_control")!!.str("type"))
        assertEquals(
            listOf("list_categories", "spending_summary", "compare_periods", "search_transactions", "budget_status", "show_chart", "propose_categorize", "propose_exclusion", "propose_link", "propose_rule"),
            first.objects("tools").map { it.str("name") },
        )
        assertTrue(first.objects("tools").all { it.obj("input_schema")!!.str("type") == "object" && it.str("description")!!.length > 40 })
        // Stable instructions are cached; today's date sits after the marker.
        val system = api.requests[0].systemBlocks
        assertEquals("ephemeral", system[0].obj("cache_control")!!.str("type"))
        assertFalse(system[0].str("text")!!.contains("2026"))
        assertNull(system[1].obj("cache_control"))
        assertEquals("Today is 2026-03-20 (Friday). The household's accounts: CIBC Visa, TD chequing.", system[1].str("text"))
        // History starts with a user turn and ends with the new question.
        assertEquals(listOf("user", "assistant", "user"), api.requests[0].messages.map { it.str("role") })
        assertEquals("And groceries over the winter?", api.requests[0].lastUserText)

        // Second request: the assistant turn exactly as received, then ONE user message with both results.
        val second = api.requests[1].messages
        assertEquals(5, second.size)
        assertEquals("assistant", second[3].str("role"))
        assertEquals(listOf(thinkingBlock, text("Let me look that up."), summaryCall, budgetCall), second[3].objects("content"))
        val results = second[4].objects("content")
        assertEquals("user", second[4].str("role"))
        assertEquals(listOf("tool_result", "tool_result"), results.map { it.str("type") })
        assertEquals(listOf("toolu_01A", "toolu_01B"), results.map { it.str("tool_use_id") })
        assertNull(results[0]["is_error"])
        assertEquals("r1", json(results[0].str("content")!!).str("result_id"))
        assertEquals("$320.00", json(results[0].str("content")!!).str("total"))
        // A bad argument goes back as an error result the model can correct, not as an exception.
        assertEquals(true, results[1].bool("is_error"))
        assertTrue(results[1].str("content")!!.contains("2026-03"))
        // Everything sent earlier is unchanged in the next request (append-only history).
        assertEquals(second, api.requests[2].messages.take(5))
        assertEquals(api.requests[1].body!!["system"], api.requests[2].body!!["system"])
        assertEquals(api.requests[1].body!!["tools"], api.requests[2].body!!["tools"])
        assertEquals(7, api.requests[2].messages.size)
    }

    @Test
    fun `history is bounded and tolerates odd shapes`() = runBlocking {
        api.enqueueMessage(text("Sure."))
        val long = (1..30).flatMap { listOf(ChatTurn(true, "question $it " + "x".repeat(6_000)), ChatTurn(false, "answer $it")) }
        chat(maxHistoryTurns = 5).ask("latest question", long + ChatTurn(true, "latest question"))

        val messages = api.requests.single().messages
        // The last five turns, minus the leading assistant turn, plus the question (not doubled).
        assertEquals(listOf("user", "assistant", "user", "assistant", "user"), messages.map { it.str("role") })
        assertTrue(messages[0].str("content")!!.startsWith("question 29"))
        assertEquals(4_000, messages[0].str("content")!!.length)
        assertEquals("latest question", messages.last().str("content"))

        // Two user turns in a row are merged so roles alternate.
        api.enqueueMessage(text("Ok."))
        chat().ask("second", listOf(ChatTurn(true, "first"), ChatTurn(true, "also first")))
        assertEquals(listOf("first\n\nalso first\n\nsecond"), api.requests.last().messages.map { it.str("content") })
    }

    @Test
    fun `stops after the step limit by asking for an answer without tools`() = runBlocking {
        fun search(id: String) = toolUse(id, "search_transactions", json("""{"text":"subs"}"""))
        api.enqueueMessage(search("toolu_1"), stopReason = "tool_use")
        api.enqueueMessage(search("toolu_2"), stopReason = "tool_use")
        api.enqueueMessage(text("Here is what I found so far."))

        val answer = chat(maxSteps = 3).ask("Keep digging", emptyList())

        assertEquals("Here is what I found so far.", answer.text)
        assertNull(answer.chart)
        assertEquals(3, api.requests.size)
        assertEquals(listOf("subs", "subs"), data.searches)
        assertNull(api.requests[1].body!!["tool_choice"])
        assertEquals("none", api.requests[2].body!!.obj("tool_choice")!!.str("type"))
        val lastUser = api.requests[2].messages.last().objects("content")
        assertEquals(listOf("tool_result", "text"), lastUser.map { it.str("type") })
        assertTrue(lastUser.last().str("text")!!.contains("Answer now"))
    }

    @Test
    fun `refusals and empty answers are handled`() = runBlocking {
        api.enqueue("""{"id":"m","type":"message","role":"assistant","model":"claude-opus-5-5","content":[],"stop_reason":"refusal","stop_details":{"type":"refusal","category":"cyber"},"usage":{"input_tokens":5,"output_tokens":0}}""")
        val refused = runCatching { chat().ask("?", emptyList()) }.exceptionOrNull() as AiException
        assertEquals(AiErrorKind.REFUSED, refused.kind)

        api.enqueueMessage(thinking())
        assertTrue(chat().ask("?", emptyList()).text.startsWith("I could not work out an answer"))

        // A tool call cut off by the output limit has incomplete arguments and is never run.
        api.enqueueMessage(toolUse("toolu_x", "search_transactions", json("""{"text":"su"}""")), stopReason = "max_tokens")
        val cut = runCatching { chat().ask("?", emptyList()) }.exceptionOrNull() as AiException
        assertEquals(AiErrorKind.TRUNCATED, cut.kind)
        assertTrue(data.searches.isEmpty())
    }
}
