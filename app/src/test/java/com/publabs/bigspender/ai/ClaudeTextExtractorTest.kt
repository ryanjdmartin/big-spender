package com.publabs.bigspender.ai

import com.publabs.bigspender.ai.FakeClaudeApi.Companion.client
import com.publabs.bigspender.data.model.Direction
import java.time.LocalDate
import java.util.Collections
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pasted-text extraction: the deterministic text handling, the request, and the merge of a long
 * paste read in parts. The "model" in the multi-part tests is a script that reads the numbered
 * lines out of each request, so parts can run in parallel. All rows are invented.
 */
class ClaudeTextExtractorTest {
    private val api = FakeClaudeApi()
    private val today = LocalDate.parse("2026-12-08")
    private val accounts = listOf(
        AccountContext("acc-visa", "CIBC Visa", "CIBC", "CREDIT_CARD", "4321"),
        AccountContext("acc-td", "TD chequing", "TD", "CHEQUING", null),
    )
    private val usage = AiUsageTracker(UsageStore.InMemory())
    private val extractor = ClaudeTextExtractor(client(api, usage))

    // ---- scripted model ----------------------------------------------------------------------

    private class Seen(val number: Int, val text: String)

    /** The numbered lines of the pasted part of a request (not the "for context only" line above it). */
    private fun pastedLines(request: FakeClaudeApi.Recorded): List<Seen> =
        request.lastUserText.substringAfter("<pasted_text>").substringBefore("</pasted_text>").lines()
            .mapNotNull { line -> Regex("""^L(\d+)\| (.*)$""").find(line)?.let { Seen(it.groupValues[1].toInt(), it.groupValues[2]) } }

    private fun partNumber(request: FakeClaudeApi.Recorded): Int =
        Regex("""This is part (\d+) of""").find(request.lastUserText)?.groupValues?.get(1)?.toInt() ?: 1

    private class Tx(val line: Int, val date: String, val description: String, val amount: String, val out: Boolean = true, val yearInferred: Boolean = false)

    private fun answer(rows: List<Tx>, warnings: List<String> = emptyList(), accountId: String? = null): String = buildJsonObject {
        put("account_id", accountId)
        put("account_description", null as String?)
        put("label", "Invented list")
        put(
            "transactions",
            buildJsonArray {
                rows.forEach { row ->
                    add(
                        buildJsonObject {
                            put("line", row.line)
                            put("date", row.date)
                            put("posted_date", null as String?)
                            put("description", row.description)
                            put("amount", row.amount)
                            put("direction", if (row.out) "out" else "in")
                            put("pending", false)
                            put("year_inferred", row.yearInferred)
                            put("uncertain", false)
                        },
                    )
                }
            },
        )
        put("warnings", buildJsonArray { warnings.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
    }.toString()

    /** Reads rows of the shape "2026-03-01 ⇥ EXAMPLE STORE ⇥ -$4.75", one per line. */
    private fun oneLineRows(seen: List<Seen>): List<Tx> = seen.mapNotNull { line ->
        val cells = line.text.split(PastedText.TAB_MARK)
        if (cells.size != 3) null else Tx(line.number, cells[0], cells[1], cells[2].trim('-', '$'))
    }

    private fun day(i: Int): String = LocalDate.parse("2026-11-30").minusDays((i / 4).toLong()).toString()

    /** [count] distinct one-line rows, newest first, four to a day. */
    private fun distinctRows(count: Int): MutableList<String> =
        MutableList(count) { i -> "${day(i)}\tINVENTED SHOP ${1000 + i}\t-$${10 + i}.${"%02d".format(i % 100)}" }

    // ---- lines, chunks, literals ---------------------------------------------------------------

    @Test
    fun `text is cleaned into lines and over-long lines are wrapped`() {
        val lines = PastedText.lines("  Date\tDescription \r\n\r\n\n\nJan 3, 2025\tEXAMPLE BULK FOODS #12\t-$15.85   \rlast\n\n")
        assertEquals(listOf("  Date\tDescription", "", "Jan 3, 2025\tEXAMPLE BULK FOODS #12\t-$15.85", "last"), lines)
        assertEquals("L3| Jan 3, 2025 ⇥ EXAMPLE BULK FOODS #12 ⇥ -$15.85", PastedText.render(2, lines[2]))

        val unbroken = (1..400).joinToString(" ") { "2026-03-01 SHOP$it $it.00" }
        val wrapped = PastedText.lines(unbroken)
        assertTrue(wrapped.size > 1)
        assertTrue(wrapped.all { it.length <= PastedText.MAX_LINE_CHARS })
        assertEquals(unbroken, wrapped.joinToString(" "))
        assertTrue(PastedText.lines(" \n\t\n").isEmpty())
    }

    @Test
    fun `chunks overlap and their owned lines partition the text exactly`() {
        assertEquals(listOf(TextChunk(0, 0, 160, 0, 160)), PastedText.chunks(160))
        assertTrue(PastedText.chunks(0).isEmpty())
        for (count in listOf(1, 159, 161, 170, 280, 281, 400, 1000, 5999)) {
            val chunks = PastedText.chunks(count)
            assertEquals(0, chunks.first().start)
            assertEquals(count, chunks.last().end)
            // Owned ranges are back to back: every line has exactly one owner.
            assertEquals(0, chunks.first().ownFrom)
            assertEquals(count, chunks.last().ownUntil)
            chunks.zipWithNext().forEach { (a, b) ->
                assertEquals(a.ownUntil, b.ownFrom)
                assertEquals("neighbours share the overlap", PastedText.OVERLAP_LINES, a.end - b.start)
                // The boundary has half the overlap of both parts' text on each side.
                assertEquals(PastedText.OVERLAP_LINES / 2, a.end - a.ownUntil)
                assertEquals(PastedText.OVERLAP_LINES / 2, b.ownFrom - b.start)
            }
            chunks.forEach { c ->
                assertTrue(c.end - c.start <= PastedText.WINDOW_LINES)
                assertTrue(c.ownFrom < c.ownUntil && c.ownFrom >= c.start && c.ownUntil <= c.end)
            }
        }
        assertEquals(3, PastedText.chunks(400).size)
    }

    @Test
    fun `amount literals need a decimal part or a dollar sign`() {
        assertEquals(setOf(1_195L, 6_200_332L), PastedText.amountsIn("Dec 31, 2025\tACCT FEE REBATE\t\t$11.95\t$62,003.32"))
        assertEquals(setOf(1_585L), PastedText.amountsIn("Jan 3, 2025 EXAMPLE BULK FOODS #497 CITY ON -$15.85"))
        assertEquals(setOf(1_999L, 4_567L, 4_500L), PastedText.amountsIn("(19.99) 45.67- $45 CR"))
        assertEquals(setOf(123_456L), PastedText.amountsIn("1,234.56"))
        // Years, store numbers, card digits, phone numbers and three-decimal numbers are not amounts.
        assertTrue(PastedText.amountsIn("2025 #497 ****4321 519-555-0100 12.345 1.2.3").isEmpty())
    }

    @Test
    fun `date mentions are read in the forms banks print`() {
        fun has(text: String, date: String) = DateMentions.find(text).any { DateMentions.matches(it, LocalDate.parse(date)) }
        assertTrue(has("Wednesday December 2, 2026", "2026-12-02"))
        assertTrue(has("Sep 17, 2025\t\tmiscellaneous payment", "2025-09-17"))
        assertTrue(has("Mar 3", "2026-03-03"))
        assertTrue(has("3 Mar 2026", "2026-03-03"))
        assertTrue(has("2026-03-01\tSHOP", "2026-03-01"))
        assertTrue(has("03/04/2026", "2026-03-04"))
        assertTrue(has("03/04/2026", "2026-04-03"))
        assertFalse(has("Sep 17, 2025", "2026-09-17"))
        // Words that merely start like a month are not dates.
        assertTrue(DateMentions.find("12 MARKET ST DECOR 4 MAYFAIR").isEmpty())
        assertTrue(DateMentions.mentionsRelativeDay("Yesterday"))
    }

    // ---- one part ------------------------------------------------------------------------------

    @Test
    fun `sends numbered lines after the cached instructions and streams a structured answer`() = runBlocking {
        api.enqueueStream(answer(emptyList(), listOf("This is not a list of transactions.")))
        val result = extractor.extract("Date\tDescription\tAmount\nJan 3, 2025\tEXAMPLE BULK FOODS #12\t-$15.85\n", accounts, today)

        val sent = api.requests.single()
        val body = sent.body!!
        assertEquals("/v1/messages", sent.path)
        assertEquals("claude-opus-5-5", body.str("model"))
        assertEquals(true, body.bool("stream"))
        assertEquals(64_000L, body.long("max_tokens"))
        assertEquals("high", body.obj("output_config")!!.str("effort"))
        val format = body.obj("output_config")!!.obj("format")!!
        assertEquals("json_schema", format.str("type"))
        val rowSchema = format.obj("schema")!!.obj("properties")!!.obj("transactions")!!.obj("items")!!
        assertEquals("integer", rowSchema.obj("properties")!!.obj("line")!!.str("type"))
        assertEquals("ephemeral", sent.systemBlocks.single().obj("cache_control")!!.str("type"))
        listOf("temperature", "top_p", "thinking", "tool_choice").forEach { assertNull(it, body[it]) }

        val task = sent.lastUserText
        assertTrue(task.contains("Today is 2026-12-08 (Tuesday)."))
        assertTrue(task.contains("acc-visa | CIBC Visa | CIBC | CREDIT_CARD | 4321"))
        assertTrue(task.contains("This is the whole pasted text (lines 1 to 2)."))
        assertTrue(task.contains("L1| Date ⇥ Description ⇥ Amount\nL2| Jan 3, 2025 ⇥ EXAMPLE BULK FOODS #12 ⇥ -$15.85\n</pasted_text>"))
        // Per-request data stays out of the cached prefix.
        val system = sent.systemBlocks.single().str("text")!!
        assertFalse(system.contains("2026-12-08"))
        assertFalse(system.contains("EXAMPLE BULK"))

        assertTrue(result.candidates.isEmpty())
        assertEquals(listOf("This is not a list of transactions."), result.warnings)
        assertEquals(1L, usage.snapshot.value.byFeature.getValue(AiFeature.EXTRACT).requests)
    }

    @Test
    fun `rows become exact candidates and anything not in the text becomes a warning`() = runBlocking {
        val text = listOf(
            "Date\tDescription\tWithdrawals\tDeposits\tBalance", // L1
            "Dec 4, 2026\tEXAMPLE HYDRO PAYMENT\t$214.17\t\t$4,388.91", // L2
            "Dec 3, 2026\tEXAMPLE PAYROLL DEP\t\t$1,850.00\t$4,603.08", // L3
            "Dec 2, 2026\t\tmiscellaneous payment", // L4: one row over two lines
            "example water co\t-$61.40\t\t$2,753.08", // L5
            "Dec 1, 2026\tEXAMPLE CAFE\t$4.75\t\t$2,814.48", // L6
            "Dec 1, 2026\tEXAMPLE CAFE\t$4.75\t\t$2,819.23", // L7: a genuine repeat
            "Nov 30, 2026\tEXAMPLE GROCER\t$88.10\t\t$2,823.98", // L8
            "Nov 29, 2026\tEXAMPLE BOOKS\t$19.99\t\t$2,912.08", // L9
        ).joinToString("\n")
        api.enqueueStream(
            answer(
                listOf(
                    Tx(2, "2026-12-04", "EXAMPLE HYDRO PAYMENT", "214.17"),
                    Tx(3, "2026-12-03", "EXAMPLE PAYROLL DEP", "$1,850.00", out = false),
                    Tx(4, "2026-12-02", "miscellaneous payment example water co", "61.40"),
                    Tx(6, "2026-12-01", "EXAMPLE CAFE", "4.75"),
                    Tx(7, "2026-12-01", "EXAMPLE CAFE", "4.75"),
                    // The balance column of another row, far from this line: refused.
                    Tx(8, "2026-11-30", "EXAMPLE GROCER", "4388.91"),
                    // An amount that is printed nowhere: refused.
                    Tx(9, "2026-11-29", "EXAMPLE BOOKS", "19.90"),
                    // A date that is nowhere in the text: refused.
                    Tx(9, "2026-11-12", "EXAMPLE BOOKS", "19.99"),
                    // No usable line: refused.
                    Tx(40, "2026-11-29", "EXAMPLE BOOKS", "19.99"),
                    Tx(9, "Nov 29", "EXAMPLE BOOKS", "19.99"),
                ),
                accountId = "acc-td",
            ),
        )

        val result = extractor.extract(text, accounts, today)

        assertEquals("acc-td", result.accountId)
        assertEquals("Invented list", result.label)
        assertEquals(listOf(21_417L, 185_000L, 6_140L, 475L, 475L), result.candidates.map { it.amountCents })
        assertEquals(Direction.INCOME, result.candidates[1].direction)
        assertEquals(LocalDate.parse("2026-12-02"), result.candidates[2].date)
        assertEquals("miscellaneous payment example water co", result.candidates[2].rawDescription)
        assertTrue(result.candidates.all { it.accountId == "acc-td" && !it.provisional })

        val warnings = result.warnings.joinToString("\n")
        assertTrue(warnings, warnings.contains("2 row(s) were left out because their amount is not printed where they were read"))
        assertTrue(warnings, warnings.contains("2026-11-30 EXAMPLE GROCER $4,388.91"))
        assertTrue(warnings, warnings.contains("2026-11-29 EXAMPLE BOOKS $19.90"))
        assertTrue(warnings, warnings.contains("1 row(s) were left out because their date is not in the text: 2026-11-12 EXAMPLE BOOKS $19.99"))
        assertTrue(warnings, warnings.contains("1 row(s) could not be traced to a line"))
        assertTrue(warnings, warnings.contains("1 row(s) could not be read reliably"))
    }

    @Test
    fun `dates are not checked when code cannot read the text's date format`() = runBlocking {
        // French month abbreviations: none of the rows' dates can be found, so none is refused.
        api.enqueueStream(answer(listOf(Tx(1, "2026-12-02", "EXEMPLE CAFE", "4,75".replace(',', '.')), Tx(2, "2026-12-01", "EXEMPLE LIVRES", "19.99"))))
        val result = extractor.extract("2 déc.\tEXEMPLE CAFE\t4.75 $\n1 déc.\tEXEMPLE LIVRES\t19.99 $", accounts, today)
        assertEquals(2, result.candidates.size)
        assertTrue(result.warnings.none { it.contains("date is not in the text") })
    }

    @Test
    fun `a paste beyond the limit is refused before anything is sent`() {
        val huge = (1..TextImportLimits.MAX_LINES + 1).joinToString("\n") { "2026-03-01\tSHOP $it\t-$1.00" }
        val e = runCatching { runBlocking { extractor.extract(huge, accounts, today) } }.exceptionOrNull()
        assertEquals(AiErrorKind.TOO_LARGE, (e as AiException).kind)
        assertTrue(e.message.contains("too much text"))
        assertTrue(api.requests.isEmpty())
        val blank = runBlocking { extractor.extract(" \n \n", accounts, today) }
        assertTrue(blank.candidates.isEmpty() && blank.warnings.isNotEmpty())
        assertTrue(api.requests.isEmpty())
    }

    // ---- several parts -------------------------------------------------------------------------

    @Test
    fun `a long paste is read in overlapping parts and every row comes back exactly once`() = runBlocking {
        val rows = distinctRows(400)
        // Three genuinely identical rows on one day, straddling the boundary between parts 1 and 2
        // (part 1 owns lines up to 140, part 2 from 141).
        val boundary = PastedText.chunks(400)[0].ownUntil
        assertEquals(140, boundary)
        for (i in boundary - 2..boundary) rows[i] = "${day(boundary)}\tEXAMPLE TRANSIT FARE\t-$3.50"
        api.responder = { request -> answer(oneLineRows(pastedLines(request))) }
        val progress = Collections.synchronizedList(ArrayList<Pair<Int, Int>>())

        val result = extractor.extract(rows.joinToString("\n"), accounts, today) { done, total -> progress += done to total }

        assertEquals(3, api.requests.size)
        // The parts overlap: every part after the first starts with lines the previous one also saw.
        val ranges = api.requests.sortedBy(::partNumber).map { r -> pastedLines(r).let { it.first().number..it.last().number } }
        assertEquals(listOf(1..160, 121..280, 241..400), ranges)
        val second = api.requests.first { partNumber(it) == 2 }.lastUserText
        assertTrue(second.contains("This is part 2 of 3 of one pasted text: lines 121 to 280 of 400. The paste continues above it. The paste continues below it."))
        // A part that may begin inside a day group is told the nearest date line above it.
        assertTrue(second.contains("the nearest line above this part that mentions a date:\nL120| ${day(119)}"))

        // 400 rows in, 400 rows out, in the order of the text, nothing doubled in the overlaps.
        assertEquals(400, result.candidates.size)
        assertEquals(rows.map { it.split('\t')[1] }, result.candidates.map { it.rawDescription })
        val fares = result.candidates.filter { it.rawDescription == "EXAMPLE TRANSIT FARE" }
        assertEquals(3, fares.size)
        assertTrue(fares.all { it.amountCents == 350L && it.date == LocalDate.parse(day(boundary)) })
        assertTrue(result.warnings.toString(), result.warnings.isEmpty())
        assertEquals("Pasted text, ${"23 Aug 2026"} to 30 Nov 2026", result.label)

        assertEquals(0 to 3, progress.first())
        assertEquals(listOf(1, 2, 3), progress.drop(1).map { it.first }.sorted())
        assertEquals(3L, usage.snapshot.value.byFeature.getValue(AiFeature.EXTRACT).requests)
    }

    /** Two-line rows ("date" then "description ⇥ amount"); [dateLine] picks which line the model calls the row's. */
    private fun twoLineRows(seen: List<Seen>, dateLine: Boolean): List<Tx> {
        val isDate = Regex("""\d{4}-\d{2}-\d{2}""")
        return seen.zipWithNext().mapNotNull { (first, second) ->
            if (!isDate.matches(first.text) || second.number != first.number + 1) return@mapNotNull null
            val cells = second.text.split(PastedText.TAB_MARK)
            if (cells.size != 2) null else Tx(if (dateLine) first.number else second.number, first.text, cells[0], cells[1].trim('-', '$'))
        }
    }

    private fun twoLineText(count: Int): String =
        (0 until count).joinToString("\n") { i -> "${day(i)}\nINVENTED SHOP ${1000 + i}\t$${10 + i}.25" }

    @Test
    fun `a row the two parts place on different lines across the boundary is not doubled`() = runBlocking {
        // 150 rows of two lines; the boundary (line 140 / 141) falls inside row 70: its date is
        // line 141... so shift by one blank-free heading line to split a row across it.
        val text = "Invented account activity\n" + twoLineText(150)
        // Part 1 says a row starts on its date line (140, its own), part 2 says on its
        // description line (141, also its own): without reconciliation the row is taken twice.
        api.responder = { request -> answer(twoLineRows(pastedLines(request), dateLine = partNumber(request) == 1)) }
        val result = extractor.extract(text, accounts, today)
        assertEquals(150, result.candidates.size)
        assertEquals((0 until 150).map { "INVENTED SHOP ${1000 + it}" }, result.candidates.map { it.rawDescription })
    }

    @Test
    fun `a row each part leaves to the other across the boundary is not lost`() = runBlocking {
        val text = "Invented account activity\n" + twoLineText(150)
        // The other way round: part 1 puts the straddling row on line 141 (not its own), part 2 on
        // line 140 (not its own either).
        api.responder = { request -> answer(twoLineRows(pastedLines(request), dateLine = partNumber(request) != 1)) }
        val result = extractor.extract(text, accounts, today)
        assertEquals(150, result.candidates.size)
        assertEquals((0 until 150).map { "INVENTED SHOP ${1000 + it}" }, result.candidates.map { it.rawDescription })
    }

    @Test
    fun `rows cut off by a part's edge are taken from the part that has them whole`() = runBlocking {
        val text = "Invented account activity\n" + twoLineText(150)
        // A sloppy model: besides the whole rows, it reports the half row at the top edge of a
        // part (a description line with no date above it) using the date from the context line.
        api.responder = { request ->
            val seen = pastedLines(request)
            val whole = twoLineRows(seen, dateLine = true)
            val orphan = seen.first().takeIf { it.text.contains(PastedText.TAB_MARK) }?.let { line ->
                val cells = line.text.split(PastedText.TAB_MARK)
                Tx(line.number, day(0), cells[0], cells[1].trim('$'))
            }
            answer(whole + listOfNotNull(orphan))
        }
        val result = extractor.extract(text, accounts, today)
        assertEquals(150, result.candidates.size)
        assertEquals((0 until 150).map { LocalDate.parse(day(it)) }, result.candidates.map { it.date })
    }

    @Test
    fun `reconciling repairs rows at a boundary and leaves everything else alone`() {
        val chunks = PastedText.chunks(400)
        val boundary = chunks[0].ownUntil
        fun row(chunk: Int, index: Int, cents: Long = 350) = ClaudeTextExtractor.Row(
            chunk, index, LocalDate.parse("2026-11-02"), null, cents, Direction.EXPENSE, "EXAMPLE TRANSIT FARE",
            pending = false, yearInferred = false, uncertain = false,
        )
        fun merged(first: List<ClaudeTextExtractor.Row>, second: List<ClaudeTextExtractor.Row>) =
            ClaudeTextExtractor.reconcile(chunks, listOf(first, second, emptyList())).map { it.chunk to it.index }

        // Three identical fares around the boundary, read on the same lines by both parts.
        val three = listOf(boundary - 2, boundary - 1, boundary)
        assertEquals(
            listOf(0 to 10, 0 to boundary - 2, 0 to boundary - 1, 1 to boundary, 1 to 200),
            merged(listOf(row(0, 10, 999)) + three.map { row(0, it) }, three.map { row(1, it) } + row(1, 200, 4242)),
        )
        // The later part puts each of them one line lower: four would be owned, three are kept.
        assertEquals(
            listOf(0 to boundary - 2, 0 to boundary - 1, 1 to boundary + 1),
            merged(three.map { row(0, it) }, three.map { row(1, it + 1) }),
        )
        // A single row each part places on the other's side comes back once.
        assertEquals(listOf(0 to boundary), merged(listOf(row(0, boundary)), listOf(row(1, boundary - 1))))
        // One part missing a repeat the other saw: the owned rows stand, nothing is invented.
        assertEquals(
            listOf(0 to boundary - 2, 0 to boundary - 1, 1 to boundary),
            merged(three.map { row(0, it) }, listOf(row(1, boundary - 1), row(1, boundary))),
        )
        // A part's reading of lines it does not own is ignored, near a boundary or far from it.
        assertEquals(listOf(1 to 155), merged(listOf(row(0, 155)), listOf(row(1, 155), row(1, 125))))
        assertEquals(listOf(0 to 100), merged(listOf(row(0, 100)), emptyList()))
    }

    @Test
    fun `years the text did not print follow the order of the list`() {
        fun row(index: Int, date: String, inferred: Boolean = true) = ClaudeTextExtractor.Row(
            0, index, LocalDate.parse(date), null, 100, Direction.EXPENSE, "ROW $index", pending = false, yearInferred = inferred, uncertain = false,
        )
        // Newest first, running back over two year ends; every part guessed "the most recent".
        val newestFirst = listOf(
            row(0, "2026-12-05"), row(1, "2026-11-20"), row(2, "2026-01-03"), row(3, "2026-12-28"), row(4, "2026-12-27"),
            row(5, "2026-06-01"), row(6, "2026-01-02"), row(7, "2026-12-30"), row(8, "2026-12-31"),
        )
        assertEquals(
            listOf("2026-12-05", "2026-11-20", "2026-01-03", "2025-12-28", "2025-12-27", "2025-06-01", "2025-01-02", "2024-12-30", "2024-12-31"),
            ClaudeTextExtractor.unwrapYears(newestFirst).map { it.date.toString() },
        )
        // Oldest first is walked from its newest end.
        val oldestFirst = listOf(row(0, "2026-11-28"), row(1, "2026-12-30"), row(2, "2026-01-02"), row(3, "2026-02-01"), row(4, "2026-03-05"))
        assertEquals(
            listOf("2025-11-28", "2025-12-30", "2026-01-02", "2026-02-01", "2026-03-05"),
            ClaudeTextExtractor.unwrapYears(oldestFirst).map { it.date.toString() },
        )
        // Printed years are never touched, and a list with no inferred year is returned as it is.
        val printed = listOf(row(0, "2026-12-05", false), row(1, "2027-01-03", false))
        assertEquals(printed, ClaudeTextExtractor.unwrapYears(printed))
    }

    @Test
    fun `a failed part fails the whole import instead of leaving a hole`() {
        api.responder = { request -> if (partNumber(request) == 2) null else answer(oneLineRows(pastedLines(request))) }
        api.enqueueError(400, "invalid_request_error", "simulated")
        api.enqueueError(400, "invalid_request_error", "simulated")
        val e = runCatching { runBlocking { ClaudeTextExtractor(client(api), parallelism = 1).extract(distinctRows(400).joinToString("\n"), accounts, today) } }
            .exceptionOrNull()
        assertEquals(AiErrorKind.INVALID_REQUEST, (e as AiException).kind)
    }
}
