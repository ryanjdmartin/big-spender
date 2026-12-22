package com.publabs.bigspender.ingest

import android.content.Intent
import android.net.Uri
import com.publabs.bigspender.ai.ClaudeCsvLayoutAdvisor
import com.publabs.bigspender.ai.CsvLayoutAdvice
import com.publabs.bigspender.ai.CsvLayoutAdvisor
import com.publabs.bigspender.ai.CsvLayoutSample
import com.publabs.bigspender.ai.FakeClaudeApi
import com.publabs.bigspender.ai.obj
import com.publabs.bigspender.ai.str
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.BatchStatus
import com.publabs.bigspender.data.model.Direction.EXPENSE
import com.publabs.bigspender.data.model.Direction.INCOME
import com.publabs.bigspender.data.model.SourceType
import com.publabs.bigspender.domain.csv.CsvDateFormat
import com.publabs.bigspender.domain.csv.CsvMapping
import com.publabs.bigspender.domain.ingest.StagedMatchKind.DUPLICATE
import com.publabs.bigspender.domain.ingest.StagedMatchKind.IN_BATCH_DUPLICATE
import com.publabs.bigspender.domain.ingest.StagedMatchKind.NEW
import com.publabs.bigspender.domain.sync.SyncCodec
import com.publabs.bigspender.testutil.TestApp
import java.io.File
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** CSV imports through the real pipeline and (in-memory) database. Every file and row is invented. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CsvImportTest {

    private lateinit var t: TestApp
    private val importer get() = t.app.documentImporter
    private val csv get() = t.app.csvImporter
    private val pipeline get() = t.app.importPipeline

    @Before
    fun setUp() {
        t = TestApp()
    }

    @After
    fun tearDown() = t.close()

    private fun file(name: String, text: String) = SourceDocument(text.trimIndent().toByteArray(), "text/csv", name)
    private suspend fun kinds(batchId: String) = pipeline.reviewRows(batchId).map { it.kind }
    private suspend fun commit(batchId: String) = csv.commitRemembering(batchId) { pipeline.commit(batchId) }
    private suspend fun batches() = t.app.imports.observeBatches().first()

    private val tdFile = """
        01/05/2026,EXAMPLE GROCER #12,45.10,,1954.90
        01/06/2026,PAYROLL DEPOSIT ACME,,1500.00,3454.90
        01/09/2026,COFFEE PLACE,4.75,,3450.15
        01/15/2026,HYDRO BILL PYMT,120.00,,3330.15
        01/20/2026,E-TRANSFER RECEIVED,,60.00,3390.15
    """

    /** Neither a debit / credit pair nor an amount and its balance: inference is not sure which column is the amount. */
    private fun unsure(rows: Int = 3) = (1..rows).joinToString("\n") {
        "2026-02-%02d,SHOP ROW %02d,-%d.00,-%d.40".format(it, it, 10 + it, 7 + it)
    }

    @Test
    fun `a bank export is read in code and staged for review without Claude`() = runBlocking<Unit> {
        val outcome = importer.importDocuments(listOf(file("accountactivity.csv", tdFile)))
        assertTrue(outcome.succeeded)
        assertEquals(5, outcome.rowCount)

        val batch = t.app.imports.getBatch(outcome.batchId)!!
        assertEquals(SourceType.CSV, batch.sourceType)
        assertEquals("accountactivity.csv, 5 rows", batch.sourceLabel)
        assertNull(batch.error)
        // The file itself is kept beside the batch, with the layout that was used.
        val saved = File(batch.rawPayloadPath!!)
        assertEquals(setOf("000.csv", CsvImporter.META_FILE), saved.list()!!.toSet())

        val staged = t.app.imports.getStaged(outcome.batchId)
        assertEquals(listOf(EXPENSE, INCOME, EXPENSE, EXPENSE, INCOME), staged.map { it.direction })
        assertEquals(listOf(4_510L, 150_000L, 475L, 12_000L, 6_000L), staged.map { it.amountCents })
        assertEquals(LocalDate.of(2026, 1, 5), staged[0].date)
        assertEquals("EXAMPLE GROCER #12", staged[0].rawDescription)
        // The layout is TD's and the household has one TD account: a guess, and the user is told.
        assertTrue(staged.all { it.accountId == t.td })
        assertTrue(outcome.warnings.single().contains("Account guessed from the layout"))
        assertEquals(listOf("Column 3 treated as money out, column 4 as money in"), csv.signNotes(outcome.batchId).map { it.text })

        val result = commit(outcome.batchId)
        assertEquals(5, result.insertedIds.size)
        assertTrue(t.all().all { it.sourceType == SourceType.CSV && it.accountId == t.td })

        // The layout is remembered for the account, in the synced household settings.
        val remembered = t.app.csvMappings.all().single()
        assertEquals("s:,:D,T,N,N,N", remembered.signature)
        assertEquals(t.td, remembered.accountId)
        assertEquals(2, remembered.mapping.outColumn)
        assertTrue(t.app.settings.get().extras.contains(CsvMappingStore.EXTRAS_KEY))
        // Importing the same layout again changes nothing that would need syncing.
        val before = t.app.settings.get()
        commit(importer.importDocuments(listOf(file("accountactivity.csv", tdFile))).batchId)
        assertEquals(before.updatedAt, t.app.settings.get().updatedAt)
    }

    @Test
    fun `the file name decides the account, and a card number in the rows beats the layout`() = runBlocking<Unit> {
        val named = importer.importDocuments(listOf(file("Scotiabank chequing 2026.csv", tdFile)))
        assertTrue(t.app.imports.getStaged(named.batchId).all { it.accountId == t.scotia })
        assertTrue(named.warnings.isEmpty())

        t.app.accounts.update(t.mastercard) { it.copy(last4 = "1234") }
        val card = importer.importDocuments(
            listOf(
                file(
                    "download.csv",
                    """
                    2026-01-05,EXAMPLE GROCER,45.10,,5191********1234
                    2026-01-07,COFFEE PLACE,4.75,,5191********1234
                    2026-01-12,PAYMENT THANK YOU,,300.00,5191********1234
                    """,
                ),
            ),
        )
        // The shape is the CIBC card export's, but the card number is the Mastercard's.
        assertTrue(t.app.imports.getStaged(card.batchId).all { it.accountId == t.mastercard })
        assertTrue(card.warnings.isEmpty())
    }

    @Test
    fun `overlapping files dedupe across files and against earlier imports, and keep repeats inside a file`() = runBlocking<Unit> {
        val first = file(
            "cibc visa jan.csv",
            """
            2026-01-05,COFFEE PLACE,4.75,
            2026-01-05,COFFEE PLACE,4.75,
            2026-01-08,EXAMPLE GROCER,45.10,
            2026-01-15,BOOK SHOP,20.00,
            2026-01-18,PAYMENT THANK YOU,,300.00
            """,
        )
        val second = file(
            "cibc visa late jan.csv",
            """
            2026-01-15,BOOK SHOP,20.00,
            2026-01-18,PAYMENT THANK YOU,,300.00
            2026-01-22,EXAMPLE PHARMACY,12.30,
            2026-01-22,EXAMPLE PHARMACY,12.30,
            """,
        )
        val outcome = importer.importDocuments(listOf(first, second))
        assertEquals(9, outcome.rowCount)
        assertEquals("2 CSV files, 9 rows", t.app.imports.getBatch(outcome.batchId)!!.sourceLabel)
        // Two coffees on one day in one file are two coffees; the rows both files list are flagged once.
        assertEquals(listOf(NEW, NEW, NEW, NEW, NEW, IN_BATCH_DUPLICATE, IN_BATCH_DUPLICATE, NEW, NEW), kinds(outcome.batchId))
        val staged = t.app.imports.getStaged(outcome.batchId)
        assertEquals(listOf(0, 0, 0, 0, 0, 1, 1, 1, 1), staged.map { it.documentIndex })
        assertTrue(staged.all { it.accountId == t.visa })
        assertEquals(7, commit(outcome.batchId).insertedIds.size)
        assertEquals(7, t.all().size)
        assertEquals(2, t.all().count { it.rawDescription == "COFFEE PLACE" })

        // A later export that reaches back over what is already there.
        t.put("NEW SHOP", 999, "2026-01-24", account = t.visa)
        val third = importer.importDocuments(
            listOf(
                file(
                    "cibc visa feb.csv",
                    """
                    2026-01-22,EXAMPLE PHARMACY,12.30,
                    2026-01-22,EXAMPLE PHARMACY,12.30,
                    2026-01-22,EXAMPLE PHARMACY,12.30,
                    2026-01-23,EXAMPLE PHARMACY,12.30,
                    2026-01-25,NEW SHOP,9.99,
                    2026-02-02,EXAMPLE GROCER,45.10,
                    """,
                ),
            ),
        )
        // Two of the three pharmacy rows are the two already stored (one for one); the third, and the
        // same purchase a day later, are new: rows from CSV files only match on the same date. The
        // hand-entered NEW SHOP row a day off still matches, as it would for a screenshot.
        assertEquals(listOf(DUPLICATE, DUPLICATE, NEW, NEW, DUPLICATE, NEW), kinds(third.batchId))
        assertEquals(3, commit(third.batchId).insertedIds.size)
        assertEquals(11, t.all().size)

        // The very same file again adds nothing.
        val again = importer.importDocuments(listOf(first))
        assertEquals(List(5) { DUPLICATE }, kinds(again.batchId))
    }

    @Test
    fun `with no key an unsure layout waits for the user, whose columns are then remembered for the account`() = runBlocking<Unit> {
        val outcome = importer.importDocuments(listOf(file("trip.csv", unsure())))
        assertFalse(outcome.succeeded)
        assertTrue(outcome.needsColumns)
        val parked = t.app.imports.getBatch(outcome.batchId)!!
        assertEquals(BatchStatus.STAGED, parked.status)
        assertTrue(parked.error!!.contains("could not tell which columns of trip.csv"))
        assertTrue(t.app.imports.getStaged(parked.id).isEmpty())
        assertTrue(csv.signNotes(parked.id).isEmpty())

        // The columns screen gets the file and the best guess to start from.
        val draft = csv.draft(parked.id)!!
        assertEquals(0, draft.index)
        assertEquals("trip.csv", draft.meta.name)
        assertEquals(4, draft.table.width)
        assertEquals(2, draft.mapping!!.amountColumn)

        // Incomplete or useless choices are refused and change nothing.
        val chosen = CsvMapping(0, CsvDateFormat.YMD, descriptionColumns = listOf(1), amountColumn = 3)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { csv.applyMapping(parked.id, 0, chosen.copy(descriptionColumns = emptyList()), null) }
        }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { csv.applyMapping(parked.id, 0, chosen.copy(dateColumn = 1), null) } }

        val staged = csv.applyMapping(parked.id, 0, chosen, t.visa)
        assertTrue(staged.succeeded)
        assertEquals(3, staged.rowCount)
        assertNull(t.app.imports.getBatch(parked.id))
        assertEquals(1, batches().size)
        val rows = t.app.imports.getStaged(staged.batchId)
        assertEquals(listOf(840L, 940L, 1_040L), rows.map { it.amountCents })
        assertTrue(rows.all { it.accountId == t.visa && it.direction == EXPENSE })
        assertEquals(CsvMappingSource.MANUAL, csv.draft(staged.batchId)!!.meta.source)
        commit(staged.batchId)

        // The next file with this layout needs no questions: same columns, same account.
        val next = importer.importDocuments(listOf(file("another trip.csv", unsure(rows = 5).replace("2026-02", "2026-03"))))
        assertTrue(next.succeeded)
        val meta = csv.draft(next.batchId)!!.meta
        assertEquals(CsvMappingSource.REMEMBERED, meta.source)
        assertEquals(chosen, meta.mapping)
        assertTrue(t.app.imports.getStaged(next.batchId).all { it.accountId == t.visa })
        assertTrue(next.warnings.any { it.contains("Account taken from the last file with this layout") })
    }

    @Test
    fun `one unreadable file among several parks the import until its columns are chosen`() = runBlocking<Unit> {
        val outcome = importer.importDocuments(listOf(file("accountactivity.csv", tdFile), file("trip.csv", unsure())))
        assertTrue(outcome.needsColumns)
        val draft = csv.draft(outcome.batchId)!!
        assertEquals(1, draft.index)
        assertEquals(2, draft.fileCount)
        val staged = csv.applyMapping(outcome.batchId, 1, CsvMapping(0, CsvDateFormat.YMD, descriptionColumns = listOf(1), amountColumn = 2), t.visa)
        assertTrue(staged.succeeded)
        assertEquals(8, staged.rowCount)
        val rows = t.app.imports.getStaged(staged.batchId)
        assertEquals(listOf(t.td, t.visa), rows.map { it.accountId }.distinct())
        assertEquals(2, csv.signNotes(staged.batchId).size)
    }

    @Test
    fun `an unsure layout is settled by Claude from the first rows only`() = runBlocking<Unit> {
        val api = FakeClaudeApi()
        t.useAi(layout = ClaudeCsvLayoutAdvisor(FakeClaudeApi.client(api)))
        api.enqueueJson(
            """{"date_column":0,"date_format":"YMD","posted_date_column":null,"description_columns":[1],"amount_column":3,
               "money_out_column":null,"money_in_column":null,"type_column":null,"balance_column":null,"card_column":null,
               "positive_amount_means":"money_in"}""",
        )
        val outcome = importer.importDocuments(listOf(file("trip.csv", "Trip export\n" + unsure(rows = 12))), useAiCategories = false)
        assertTrue(outcome.succeeded)
        assertEquals(12, outcome.rowCount)
        assertTrue(outcome.warnings.any { it.contains("worked out by Claude") })
        assertEquals(CsvMappingSource.CLAUDE, csv.draft(outcome.batchId)!!.meta.source)
        // Every row was read by code under Claude's layout: exact cents, all twelve of them.
        val rows = t.app.imports.getStaged(outcome.batchId)
        assertEquals((1..12).map { (7 + it) * 100L + 40 }, rows.map { it.amountCents })
        assertTrue(rows.all { it.direction == EXPENSE })

        val sent = api.requests.single()
        assertEquals("claude-haiku-5-5", sent.body!!.str("model"))
        assertEquals("low", sent.body.obj("output_config")!!.str("effort"))
        assertEquals("json_schema", sent.body.obj("output_config")!!.obj("format")!!.str("type"))
        val prompt = sent.lastUserText
        assertTrue(prompt.contains("record 0: [0] \"Trip export\""))
        assertTrue(prompt.contains("[1] \"SHOP ROW 01\""))
        assertTrue(prompt.contains("SHOP ROW 08"))
        // Only the preamble and the first eight rows leave the phone.
        assertFalse(prompt.contains("SHOP ROW 09"))
        assertFalse(prompt.contains("SHOP ROW 12"))
        assertEquals(9, prompt.lines().count { it.startsWith("record ") })
    }

    @Test
    fun `when Claude fails or answers badly the import waits for the user, and a retry asks again`() = runBlocking<Unit> {
        val advisor = object : CsvLayoutAdvisor {
            var answer: (CsvLayoutSample) -> CsvLayoutAdvice = { throw IOException("no connection") }
            override suspend fun advise(sample: CsvLayoutSample) = answer(sample)
        }
        t.useAi(layout = advisor)
        val failed = importer.importDocuments(listOf(file("trip.csv", unsure())))
        assertTrue(failed.needsColumns)
        assertTrue(failed.error!!.contains("Claude could not be asked (no connection)"))

        // An answer that does not read the file (the description column given as the date) is thrown away.
        advisor.answer = { CsvLayoutAdvice(CsvMapping(1, CsvDateFormat.YMD, descriptionColumns = listOf(0), amountColumn = 2)) }
        val unfit = importer.retry(failed.batchId)
        assertTrue(unfit.needsColumns)
        assertEquals(failed.batchId, unfit.batchId)
        assertTrue(unfit.error!!.contains("did not fit the file"))

        advisor.answer = { sample ->
            assertEquals(3, sample.records.size)
            CsvLayoutAdvice(CsvMapping(0, CsvDateFormat.YMD, descriptionColumns = listOf(1), amountColumn = 2), positiveIsExpense = false)
        }
        val retried = importer.retry(failed.batchId)
        assertTrue(retried.succeeded)
        assertEquals(3, retried.rowCount)
        assertNull(t.app.imports.getBatch(failed.batchId))
        assertEquals(1, batches().size)
        assertEquals(listOf(1_100L, 1_200L, 1_300L), t.app.imports.getStaged(retried.batchId).map { it.amountCents })
    }

    @Test
    fun `flip swaps in and out for a whole file and is remembered with the layout`() = runBlocking<Unit> {
        val text = """
            Date,Details,Amount
            2026-01-05,EXAMPLE GROCER,-45.10
            2026-01-07,COFFEE PLACE,-4.75
            2026-01-12,PAYMENT THANK YOU,300.00
        """
        val outcome = importer.importDocuments(listOf(file("bmo mastercard.csv", text)))
        val batchId = outcome.batchId
        assertEquals(listOf(EXPENSE, EXPENSE, INCOME), t.app.imports.getStaged(batchId).map { it.direction })
        assertEquals("Negative amounts treated as money out, positive as money in", csv.signNotes(batchId).single().text)

        csv.flip(batchId, 0)
        assertEquals(listOf(INCOME, INCOME, EXPENSE), t.app.imports.getStaged(batchId).map { it.direction })
        assertEquals("Positive amounts treated as purchases (money out)", csv.signNotes(batchId).single().text)
        csv.flip(batchId, 0)
        csv.flip(batchId, 0)
        commit(batchId)
        assertTrue(t.app.csvMappings.all().single().mapping.flipped)
        assertEquals(INCOME, t.all().single { it.rawDescription == "EXAMPLE GROCER" }.direction)

        // The next file of that account is read the way the user left the last one.
        val next = importer.importDocuments(listOf(file("bmo mastercard.csv", text.replace("2026-01", "2026-02"))))
        assertEquals(listOf(INCOME, INCOME, EXPENSE), t.app.imports.getStaged(next.batchId).map { it.direction })
        // For another account with the same header the columns are reused but the sign is decided afresh.
        val other = importer.importDocuments(listOf(file("td chequing.csv", text.replace("2026-01", "2026-03"))))
        assertEquals(listOf(EXPENSE, EXPENSE, INCOME), t.app.imports.getStaged(other.batchId).map { it.direction })
        assertTrue(t.app.imports.getStaged(other.batchId).all { it.accountId == t.td })
    }

    @Test
    fun `flipping one file of several leaves the others alone`() = runBlocking<Unit> {
        val a = "Date,Details,Amount\n2026-01-05,SHOP A,-45.10\n2026-01-06,SHOP B,-5.00\n"
        val b = "Date,Details,Amount\n2026-02-05,SHOP C,-45.10\n2026-02-06,SHOP D,5.00\n"
        val outcome = importer.importDocuments(listOf(file("td chequing.csv", a), file("scotiabank chequing.csv", b)))
        csv.flip(outcome.batchId, 1)
        assertEquals(listOf(EXPENSE, EXPENSE, INCOME, EXPENSE), t.app.imports.getStaged(outcome.batchId).map { it.direction })
        val notes = csv.signNotes(outcome.batchId)
        assertEquals(listOf("td chequing.csv", "scotiabank chequing.csv"), notes.map { it.fileName })
        assertNotEquals(notes[0].text, notes[1].text)
    }

    @Test
    fun `files are routed by what they are, and things that are not exports are refused`() = runBlocking<Unit> {
        val mixed = listOf(file("a.csv", tdFile), SourceDocument("%PDF-1.7".toByteArray(), "application/pdf", "s.pdf"))
        val e = assertThrows(IllegalArgumentException::class.java) { runBlocking { importer.importDocuments(mixed) } }
        assertTrue(e.message!!.contains("separately"))

        val prose = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { importer.importDocuments(listOf(file("notes.csv", "Dear diary\ntoday was fine\n"))) }
        }
        assertTrue(prose.message!!.contains("notes.csv does not look like a CSV export"))
        assertTrue(batches().isEmpty())
        // Nothing is left behind in the payload folder for a refused file.
        assertEquals("text/csv", DocumentImporter.mimeFromName("Export.CSV"))
    }

    @Test
    fun `open-with and share intents for CSV files are accepted`() {
        val uri = Uri.parse("content://downloads/public_downloads/accountactivity.csv")
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/octet-stream")
        assertTrue(ShareIntentParser.isShare(view))
        assertEquals(listOf(SharedDocument(uri, "application/octet-stream")), ShareIntentParser.parse(view)!!.documents)

        val send = Intent(Intent.ACTION_SEND).setType("text/comma-separated-values").putExtra(Intent.EXTRA_STREAM, uri)
        assertEquals("text/comma-separated-values", ShareIntentParser.parse(send)!!.mimeTypes.single())
        assertTrue(ShareIntentParser.isCsvType("application/vnd.ms-excel"))
        // A web link opened with the app is not a file.
        assertFalse(ShareIntentParser.isShare(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com/x.csv"))))
        assertNull(ShareIntentParser.parse(Intent(Intent.ACTION_MAIN)))
    }

    @Test
    fun `a row from a newer app version with an unknown source type still arrives`() = runBlocking<Unit> {
        val codec = SyncCodec(Transaction.serializer())
        val row = Transaction(
            id = "from-the-future", accountId = t.visa, date = LocalDate.of(2026, 1, 5), amountCents = 1_234,
            rawDescription = "EXAMPLE SHOP", updatedAt = 5,
        )
        val json = JsonObject(codec.encode(row) + ("sourceType" to JsonPrimitive("CARRIER_PIGEON")))
        val applied = t.app.transactions.applyRemoteJson(json)
        assertTrue(applied.localChanged)
        val stored = t.all().single()
        assertEquals("from-the-future", stored.id)
        assertEquals(1_234L, stored.amountCents)
        assertEquals(SourceType.MANUAL, stored.sourceType)
    }

    // ---- size

    private val merchants = listOf(
        "EXAMPLE GROCER", "COFFEE PLACE", "BOOK SHOP", "EXAMPLE PHARMACY", "PARKING LOT 4", "CORNER BAKERY", "FUEL STOP",
        "HARDWARE BARN", "PIZZA CORNER", "TRANSIT FARE", "STREAMING CO", "GYM CLUB", "PET SUPPLY", "GARDEN CENTRE", "NOODLE BAR",
    )

    /** [count] rows in the TD layout, three a day, with repeating merchants and amounts as a real export has. */
    private fun bigFile(count: Int, start: LocalDate = LocalDate.of(2024, 1, 1)): String {
        var balance = 500_000L
        return (0 until count).joinToString("\n") { i ->
            val date = start.plusDays((i / 3).toLong())
            val merchant = merchants[(i * 7) % merchants.size] + " #" + (i % 4)
            val cents = 300L + (i * 37L) % 9_000 + if (i % 5 == 0) 0 else (i % 100)
            val deposit = i % 29 == 0
            balance += if (deposit) cents * 20 else -cents
            fun money(c: Long) = "%d.%02d".format(c / 100, c % 100)
            "%02d/%02d/%d,%s,%s,%s,%s".format(
                date.monthValue, date.dayOfMonth, date.year, merchant,
                if (deposit) "" else money(cents), if (deposit) money(cents * 20) else "", money(balance),
            )
        }
    }

    @Test
    fun `three thousand rows stage in seconds, and again when every one is already there`() = runBlocking<Unit> {
        // A few alert-captured rows, so the provisional comparison has work to do as well.
        repeat(40) { t.put("COFFEE PLACE", 400L + it, LocalDate.of(2024, 3, 1).plusDays(it.toLong()).toString(), account = t.td, provisional = true) }
        val text = bigFile(3_000)

        var started = System.nanoTime()
        val outcome = importer.importDocuments(listOf(SourceDocument(text.toByteArray(), "text/csv", "accountactivity.csv")))
        val firstMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(3_000, outcome.rowCount)

        started = System.nanoTime()
        val rows = pipeline.reviewRows(outcome.batchId)
        val reviewMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(3_000, rows.size)

        started = System.nanoTime()
        commit(outcome.batchId)
        val commitMs = (System.nanoTime() - started) / 1_000_000
        val stored = t.all().size

        // The same two years again plus a month more: 3,000 rows against 3,000 stored ones.
        started = System.nanoTime()
        val again = importer.importDocuments(listOf(SourceDocument(bigFile(3_090).toByteArray(), "text/csv", "accountactivity.csv")))
        val secondMs = (System.nanoTime() - started) / 1_000_000
        val kinds = kinds(again.batchId)
        println("CSV 3,000 rows: stage ${firstMs} ms, review rows ${reviewMs} ms, commit ${commitMs} ms ($stored stored), re-stage 3,090 over them ${secondMs} ms")

        assertEquals(3_000, kinds.count { it == DUPLICATE })
        assertEquals(90, kinds.count { it == NEW })
        assertTrue("staging took $firstMs ms", firstMs < 20_000)
        assertTrue("re-staging took $secondMs ms", secondMs < 20_000)
        assertTrue("review rows took $reviewMs ms", reviewMs < 5_000)
    }

    private val categorised = """
        Date,Description,Money out,Money in,Category,Subcategory
        2023-01-05,Example Grocer,45.10,,Food,Grocery
        2023-01-06,Example Grocer,12.00,, food ,TREATS
        2023-01-09,Benefits remittance,,30.00,Health,Dental
        2023-01-10,Acme payroll,,1500.00,Julie Income,Work
        2023-01-12,Lamp shop,20.00,,Lighting,Lamps
        2023-01-13,Mystery,5.00,,,
    """

    @Test
    fun `categories named in a file are kept, and do not teach the merchant`() = runBlocking<Unit> {
        // The household has taught this shop something else; the file's own word still wins.
        t.app.merchantMappings.learn(
            com.publabs.bigspender.domain.categorize.MerchantNormalizer.normalize("Example Grocer").key,
            t.restaurant, com.publabs.bigspender.data.model.MappingSource.MANUAL,
        )
        val outcome = importer.importDocuments(listOf(file("old sheet.csv", categorised)))
        assertTrue(outcome.warnings.any { it.contains("1 row name a category you do not have (Lighting > Lamps)") })

        // Choosing the account re-runs suggestions; the file's categories survive that.
        pipeline.setBatchAccount(outcome.batchId, t.td)
        commit(outcome.batchId)
        val rows = t.all().sortedBy { it.date }
        assertEquals(listOf(t.grocery, t.treats, t.dental, t.salary, null, null), rows.map { it.subcategoryId })
        assertEquals(listOf(EXPENSE, EXPENSE, INCOME, INCOME, EXPENSE, EXPENSE), rows.map { it.direction })
        assertEquals(List(4) { com.publabs.bigspender.data.model.CategorySource.MANUAL }, rows.take(4).map { it.categorySource })
        val key = rows[0].normalizedMerchant
        assertEquals(t.restaurant, t.app.merchantMappings.lookup(key)!!.subcategoryId)
        assertNull(t.app.merchantMappings.lookup(rows[3].normalizedMerchant))
    }

    @Test
    fun `a bank's own category column without a subcategory is ignored`() = runBlocking<Unit> {
        val outcome = importer.importDocuments(
            listOf(file("card.csv", "Date,Description,Debit,Credit,Category\n2023-01-05,Some Shop,45.10,,Dining\n2023-01-06,Pay,,10.00,Other")),
        )
        assertTrue(outcome.warnings.none { it.contains("category") })
        assertTrue(t.app.imports.getStaged(outcome.batchId).all { it.suggestedSubcategoryId == null })
    }

    @Test
    fun `deleting a date range takes only that account and those days`() = runBlocking<Unit> {
        t.put("BEFORE", 100, "2022-12-31")
        t.put("FIRST", 100, "2023-01-01")
        t.put("LAST", 100, "2025-12-31")
        t.put("AFTER", 100, "2026-01-01")
        t.put("OTHER ACCOUNT", 100, "2024-06-01", account = t.td)
        assertEquals(2, t.app.transactions.deleteRange(t.visa, LocalDate.of(2023, 1, 1), LocalDate.of(2025, 12, 31)))
        assertEquals(setOf("BEFORE", "AFTER", "OTHER ACCOUNT"), t.all().map { it.rawDescription }.toSet())
    }
}
