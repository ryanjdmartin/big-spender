package com.publabs.bigspender.ui

import com.publabs.bigspender.ai.ChartPoint
import com.publabs.bigspender.ai.ChartSeries
import com.publabs.bigspender.ai.ChartSpec
import com.publabs.bigspender.ai.ChartType
import com.publabs.bigspender.ai.ActionKind
import com.publabs.bigspender.ai.ActionStatus
import com.publabs.bigspender.ai.ChatAnswer
import com.publabs.bigspender.ai.ProposedAction
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.entity.TransactionSplit
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.ui.chat.ChatContentCodec
import com.publabs.bigspender.ui.chat.MarkdownLite
import com.publabs.bigspender.ui.chat.MdKind
import com.publabs.bigspender.ui.chat.MdSpan
import com.publabs.bigspender.ui.inbox.InboxText
import com.publabs.bigspender.ui.settings.CsvCategory
import com.publabs.bigspender.ui.settings.CsvExport
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** CSV export escaping, chat storage / markdown, inbox wording. All data is invented. */
class SettingsChatLogicTest {

    @Test
    fun `csv fields are quoted only when needed and quotes are doubled`() {
        assertEquals("plain", CsvExport.escape("plain"))
        assertEquals("\"a,b\"", CsvExport.escape("a,b"))
        assertEquals("\"say \"\"hi\"\"\"", CsvExport.escape("say \"hi\""))
        assertEquals("\"two\nlines\"", CsvExport.escape("two\nlines"))
        assertEquals("\" padded\"", CsvExport.escape(" padded"))
        assertEquals("", CsvExport.escape(""))
        assertEquals("a,\"b,c\",\r\n", CsvExport.row(listOf("a", "b,c", "")))
    }

    @Test
    fun `csv text that looks like a formula is neutralised and amounts stay numeric`() {
        assertEquals("'=SUM(A1)", CsvExport.text("=SUM(A1)"))
        assertEquals("'-REFUND", CsvExport.text("-REFUND"))
        assertEquals("Costco", CsvExport.text("Costco"))
        assertEquals("-12.34", CsvExport.amount(-1234))
        assertEquals("0.05", CsvExport.amount(5))
        assertEquals("1234.50", CsvExport.amount(123450))
    }

    @Test
    fun `csv export has one row per transaction oldest first with splits listed`() {
        val grocery = Transaction(
            id = "t2", accountId = "visa", date = LocalDate.parse("2026-03-12"), amountCents = 8423,
            rawDescription = "WALMART, \"SUPERCENTRE\" #12", merchant = "Walmart", subcategoryId = "grocery", note = "weekly\nshop",
        )
        val pay = Transaction(
            id = "t1", accountId = "td", date = LocalDate.parse("2026-03-01"), amountCents = 250000,
            direction = Direction.INCOME, rawDescription = "PAYROLL", merchant = "Payroll", subcategoryId = "work",
        )
        val split = Transaction(
            id = "t3", accountId = "gone", date = LocalDate.parse("2026-03-15"), amountCents = 3000,
            rawDescription = "COSTCO", merchant = "Costco", subcategoryId = "grocery", excluded = true,
        )
        val csv = CsvExport.build(
            transactions = listOf(grocery, pay, split),
            accountNames = mapOf("visa" to "CIBC Visa", "td" to "TD chequing"),
            categories = mapOf("grocery" to CsvCategory("Food", "Grocery"), "work" to CsvCategory("Income", "Work")),
            splits = mapOf(
                "t3" to listOf(
                    TransactionSplit(transactionId = "t3", subcategoryId = null, amountCents = 1000, label = "Socks", sortOrder = 1),
                    TransactionSplit(transactionId = "t3", subcategoryId = "grocery", amountCents = 2000, sortOrder = 0),
                    TransactionSplit(transactionId = "t3", subcategoryId = "grocery", amountCents = 9, deleted = true),
                ),
            ),
        )
        assertTrue(csv.startsWith(CsvExport.BOM + "date,posted_date,account,"))
        val lines = csv.removePrefix(CsvExport.BOM).split("\r\n")
        assertEquals("", lines.last())
        // The note's line break sits inside quotes, so it does not end the row.
        assertEquals(1 + 3 + 1, lines.size)
        assertEquals(
            "2026-03-01,,TD chequing,income,2500.00,2500.00,Payroll,PAYROLL,Income,Work,,,no,no,no,no,manual,t1",
            lines[1],
        )
        assertEquals(
            "2026-03-12,,CIBC Visa,expense,84.23,-84.23,Walmart,\"WALMART, \"\"SUPERCENTRE\"\" #12\",Food,Grocery,,\"weekly\nshop\",no,no,no,no,manual,t2",
            lines[2],
        )
        assertEquals(
            "2026-03-15,,,expense,30.00,-30.00,Costco,COSTCO,,,Food > Grocery: 20.00; Socks: 10.00,,yes,no,no,no,manual,t3",
            lines[3],
        )
    }

    @Test
    fun `chat answers keep their chart through storage`() {
        val chart = ChartSpec(
            ChartType.LINE, "Groceries, \"last\" 3 months",
            listOf(ChartSeries("Grocery", listOf(ChartPoint("Jan", 41200), ChartPoint("Feb", 39850), ChartPoint("Mar", -500)))),
        )
        val answer = ChatAnswer("You spent **\$412** in January.\nLess since.", chart)
        assertEquals(answer, ChatContentCodec.decode(ChatContentCodec.encode(answer)))

        val plain = ChatAnswer("No chart here.")
        assertEquals("No chart here.", ChatContentCodec.encode(plain))
        assertEquals(plain, ChatContentCodec.decode("No chart here."))

        val damaged = ChatContentCodec.encode(answer).dropLast(10)
        assertEquals(answer.text, ChatContentCodec.decode(damaged).text)
        assertNull(ChatContentCodec.decode(damaged).chart)
    }

    @Test
    fun `proposed changes and their decisions survive storage and are retold to the model`() {
        val chart = ChartSpec(ChartType.BAR, "By category", listOf(ChartSeries("Spending", listOf(ChartPoint("Food", 1200)))))
        val pending = ProposedAction(
            id = "a1", kind = ActionKind.LINK, title = "Link as a transfer", details = listOf("2026-03-12 · Transfer · \$300.00 out"),
            transactionIds = listOf("i1", "i2"), linkType = LinkType.INTERNAL_TRANSFER,
        )
        val done = ProposedAction(
            id = "a2", kind = ActionKind.CATEGORIZE, title = "File 1 transaction under Food > Grocery", transactionIds = listOf("u1"),
            subcategoryId = "grocery", teach = true, status = ActionStatus.DONE, outcome = "Filed 1.",
        )
        val answer = ChatAnswer("Two things to tidy.", chart, listOf(pending, done))
        assertEquals(answer, ChatContentCodec.decode(ChatContentCodec.encode(answer)))
        assertEquals(ChatAnswer("No chart.", null, listOf(pending)), ChatContentCodec.decode(ChatContentCodec.encode(ChatAnswer("No chart.", null, listOf(pending)))))

        val retold = ChatContentCodec.historyText(answer)
        assertTrue(retold.startsWith("Two things to tidy."))
        assertTrue(retold.contains("[Proposed: Link as a transfer - not decided yet]"))
        assertTrue(retold.contains("[Proposed: File 1 transaction under Food > Grocery - confirmed and applied]"))
        assertEquals("Plain.", ChatContentCodec.historyText(ChatAnswer("Plain.")))

        // Damaged proposals are dropped; the text and chart stay.
        val damaged = ChatContentCodec.decode(ChatContentCodec.encode(answer).dropLast(5))
        assertEquals("Two things to tidy.", damaged.text)
        assertEquals(chart, damaged.chart)
        assertTrue(damaged.actions.isEmpty())
    }

    @Test
    fun `markdown lite reads headings lists bold and code`() {
        val blocks = MarkdownLite.parse("## Summary\n\nYou spent **\$120.50** at `COSTCO`.\n- Food: **\$80**\n* Fuel\n2) Second\nplain * star")
        assertEquals(
            listOf(MdKind.HEADING, MdKind.PARAGRAPH, MdKind.BULLET, MdKind.BULLET, MdKind.NUMBERED, MdKind.PARAGRAPH),
            blocks.map { it.kind },
        )
        assertEquals("Summary", blocks[0].plainText)
        assertEquals(
            listOf(MdSpan("You spent "), MdSpan("\$120.50", bold = true), MdSpan(" at "), MdSpan("COSTCO", code = true), MdSpan(".")),
            blocks[1].spans,
        )
        assertEquals("•", blocks[2].marker)
        assertEquals("Food: \$80", blocks[2].plainText)
        assertEquals("2.", blocks[4].marker)
        assertEquals("plain * star", blocks[5].plainText)
        assertTrue(MarkdownLite.parse("  \n\n").isEmpty())
    }

    @Test
    fun `inbox phrases a reimbursement and a single-leg card payment as questions`() {
        val deposit = Transaction(
            id = "a", accountId = "td", date = LocalDate.parse("2026-03-03"), amountCents = 16000,
            direction = Direction.INCOME, rawDescription = "MANULIFE CLAIM", merchant = "Manulife",
        )
        val dentist = Transaction(
            id = "b", accountId = "visa", date = LocalDate.parse("2026-02-20"), amountCents = 20000,
            rawDescription = "WESTWOOD DENTAL", merchant = "Westwood Dental",
        )
        assertEquals(
            "Looks like a reimbursement: Manulife deposit \$160.00 on Mar 3 for Westwood Dental \$200.00 on Feb 20. Link them?",
            InboxText.question(LinkType.REIMBURSEMENT, listOf(dentist, deposit), 2, emptyMap()),
        )
        val payment = dentist.copy(rawDescription = "PAYMENT THANK YOU", merchant = "Payment Thank You", direction = Direction.INCOME)
        val single = InboxText.question(LinkType.CARD_PAYMENT, listOf(payment), 1, mapOf("visa" to "CIBC Visa"))
        assertTrue(single, single.startsWith("Looks like a credit-card payment: Payment Thank You \$200.00 on Feb 20 (CIBC Visa)."))
        assertTrue(single.endsWith("?"))
        assertTrue(InboxText.question(LinkType.INTERNAL_TRANSFER, emptyList(), 2, emptyMap()).contains("not on this phone"))
    }
}
