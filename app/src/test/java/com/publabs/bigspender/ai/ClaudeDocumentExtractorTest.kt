package com.publabs.bigspender.ai

import com.publabs.bigspender.ai.FakeClaudeApi.Companion.client
import com.publabs.bigspender.ai.FakeClaudeApi.Companion.passThroughPreparer
import com.publabs.bigspender.data.model.Direction
import java.time.LocalDate
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeDocumentExtractorTest {
    private val api = FakeClaudeApi()
    private val today = LocalDate.parse("2026-01-06")
    private val accounts = listOf(
        AccountContext("acc-visa", "CIBC Visa", "CIBC", "CREDIT_CARD", "4321"),
        AccountContext("acc-td", "TD chequing", "TD", "CHEQUING", null),
    )
    private val extractor = ClaudeDocumentExtractor(client(api), passThroughPreparer) { today }

    @Test
    fun `sends images and PDFs as content blocks before the task and streams the answer`() = runBlocking {
        api.enqueueStream("""{"account_id":null,"account_description":null,"label":null,"transactions":[],"warnings":["This is not a list of transactions."]}""")
        val png = byteArrayOf(1, 2, 3, 4, 5)
        val pdf = "%PDF-1.7 fake".toByteArray()

        val result = extractor.extractAll(
            listOf(DocumentInput(png, "image/png"), DocumentInput(png.reversedArray(), "image/jpeg"), DocumentInput(pdf, "application/pdf")),
            accounts,
            today,
        )

        val sent = api.requests.single()
        val body = sent.body!!
        assertEquals("claude-opus-5-5", body.str("model"))
        assertEquals(true, body.bool("stream"))
        assertEquals(64_000L, body.long("max_tokens"))
        assertEquals("high", body.obj("output_config")!!.str("effort"))
        assertEquals("json_schema", body.obj("output_config")!!.obj("format")!!.str("type"))
        assertEquals("ephemeral", sent.systemBlocks.single().obj("cache_control")!!.str("type"))

        val content = sent.messages.single().objects("content")
        assertEquals(listOf("text", "image", "text", "image", "text", "document", "text"), content.map { it.str("type") })
        val image = content[1].obj("source")!!
        assertEquals("base64", image.str("type"))
        assertEquals("image/png", image.str("media_type"))
        assertEquals(Base64.getEncoder().encodeToString(png), image.str("data"))
        assertEquals("image/jpeg", content[3].obj("source")!!.str("media_type"))
        val document = content[5].obj("source")!!
        assertEquals("application/pdf", document.str("media_type"))
        assertEquals(Base64.getEncoder().encodeToString(pdf), document.str("data"))
        assertEquals("Document 2 of 3:", content[2].str("text"))

        val task = content.last().str("text")!!
        assertTrue(task.contains("Today is 2026-01-06 (Tuesday)."))
        assertTrue(task.contains("The 3 images or files above belong together"))
        assertTrue(task.contains("acc-visa | CIBC Visa | CIBC | CREDIT_CARD | 4321"))
        assertTrue(task.contains("acc-td | TD chequing | TD | CHEQUING | unknown"))
        // The date is in the task, not in the cached instructions.
        assertFalse(sent.systemBlocks.single().str("text")!!.contains("2026-01-06"))

        assertTrue(result.candidates.isEmpty())
        assertEquals(listOf("This is not a list of transactions."), result.warnings)
    }

    @Test
    fun `turns the model's reading into exact candidates and warnings`() = runBlocking {
        api.enqueueStream(
            """{"account_id":"acc-visa","account_description":"CIBC Visa ending 4321","label":"CIBC Visa screenshot",
              "transactions":[
                {"date":"2026-01-05","posted_date":null,"description":"NORTHSIDE COFFEE #12 GUELPH ON","amount":"4.75","direction":"out","pending":true,"year_inferred":true,"uncertain":false},
                {"date":"2026-01-03","posted_date":"2026-01-05","description":"HILLTOP FURNITURE","amount":"1,234.56","direction":"out","pending":false,"year_inferred":true,"uncertain":false},
                {"date":"2026-12-28","posted_date":"2026-12-29","description":"PAYMENT THANK YOU","amount":"$500.00","direction":"in","pending":false,"year_inferred":true,"uncertain":false},
                {"date":"2026-12-27","posted_date":null,"description":"LAKESIDE BOOKS REFUND","amount":"(19.99)","direction":"in","pending":false,"year_inferred":true,"uncertain":true},
                {"date":"2026-01-02","posted_date":null,"description":"SMUDGED ROW","amount":"12.3?","direction":"out","pending":false,"year_inferred":false,"uncertain":true},
                {"date":"Jan 2","posted_date":null,"description":"BAD DATE","amount":"10.00","direction":"out","pending":false,"year_inferred":false,"uncertain":false},
                {"date":"2026-01-02","posted_date":null,"description":"ZERO","amount":"0.00","direction":"out","pending":false,"year_inferred":false,"uncertain":false}
              ],
              "warnings":["The last row of image 2 is cut off."]}""",
        )

        val result = extractor.extract(DocumentInput(byteArrayOf(9), "image/png"), accounts)

        assertEquals("acc-visa", result.accountId)
        assertEquals("CIBC Visa ending 4321", result.accountHint)
        assertEquals("CIBC Visa screenshot", result.label)
        assertEquals(4, result.candidates.size)
        val (coffee, furniture, payment, refund) = result.candidates

        assertEquals(475L, coffee.amountCents)
        assertEquals(Direction.EXPENSE, coffee.direction)
        assertTrue(coffee.provisional)
        assertEquals("NORTHSIDE COFFEE #12 GUELPH ON", coffee.rawDescription)
        assertEquals("acc-visa", coffee.accountId)

        assertEquals(123_456L, furniture.amountCents)
        assertEquals(LocalDate.parse("2026-01-03"), furniture.date)
        assertEquals(LocalDate.parse("2026-01-05"), furniture.postedDate)
        assertFalse(furniture.provisional)

        // "Dec 28" read in early January belongs to last year, whatever year the model wrote.
        assertEquals(50_000L, payment.amountCents)
        assertEquals(Direction.INCOME, payment.direction)
        assertEquals(LocalDate.parse("2025-12-28"), payment.date)
        assertEquals(LocalDate.parse("2025-12-29"), payment.postedDate)
        assertEquals(1_999L, refund.amountCents)
        assertEquals(LocalDate.parse("2025-12-27"), refund.date)

        val warnings = result.warnings.joinToString("\n")
        assertTrue(warnings.contains("The last row of image 2 is cut off."))
        assertTrue(warnings.contains("3 row(s) could not be read reliably"))
        assertTrue(warnings.contains("1 row(s) were hard to read"))
        assertTrue(warnings.contains("2 row(s) had no year and were placed in 2025"))
        assertTrue(warnings.contains("1 row(s) are still pending"))
    }

    @Test
    fun `an account id that is not one of ours is dropped with a warning`() = runBlocking {
        api.enqueueStream(
            """{"account_id":"acc-somebody-else","account_description":"Scotiabank chequing","label":null,
              "transactions":[{"date":"2025-11-03","posted_date":null,"description":"HYDRO BILL PAYMENT","amount":"88.10","direction":"out","pending":false,"year_inferred":false,"uncertain":false}],
              "warnings":[]}""",
        )
        val result = extractor.extract(DocumentInput(byteArrayOf(9), "application/pdf"), accounts)
        assertNull(result.accountId)
        assertNull(result.candidates.single().accountId)
        assertEquals("Scotiabank chequing", result.candidates.single().accountHint)
        assertEquals(8_810L, result.candidates.single().amountCents)
        assertTrue(result.warnings.single().contains("could not be matched"))
    }

    @Test
    fun `a statement too long for the output limit is reported, not half imported`() {
        api.enqueueStream("""{"account_id":null,"transactions":[{"date":"2025-11-0""", stopReason = "max_tokens")
        val e = runCatching { runBlocking { extractor.extract(DocumentInput(byteArrayOf(9), "application/pdf"), accounts) } }.exceptionOrNull()
        assertEquals(AiErrorKind.TRUNCATED, (e as AiException).kind)
    }

    @Test
    fun `amounts are parsed exactly or not at all`() {
        assertEquals(123_456L, Money.parseCents("1,234.56"))
        assertEquals(4_500L, Money.parseCents("$45"))
        assertEquals(1_250L, Money.parseCents("12.5"))
        assertEquals(300L, Money.parseCents("(3.00)"))
        assertEquals(4_567L, Money.parseCents("45.67 CR"))
        assertEquals(810L, Money.parseCents("-8.10"))
        assertEquals(99L, Money.parseCents(".99"))
        assertEquals(1_999_999_999_99L, Money.parseCents("1,999,999,999.99"))
        listOf(null, "", "abc", "12.345", "1.2.3", "12,3?", "1e3").forEach { assertNull("$it", Money.parseCents(it)) }
        assertEquals("$1,234.56", Money.format(123_456))
        assertEquals("$0.05", Money.format(5))
    }

    @Test
    fun `tall screenshots are sliced with overlap instead of shrunk until unreadable`() {
        // An ordinary phone screenshot and a statement page scan go through untouched.
        assertTrue(ImagePlan.of(1080, 2400).isUnchanged)
        assertTrue(ImagePlan.of(1700, 2200).isUnchanged)

        // A big camera photo is scaled so its long edge fits.
        val photo = ImagePlan.of(3024, 4032)
        assertEquals(2576, photo.height)
        assertEquals(1932, photo.width)
        assertEquals(1, photo.slices.size)

        // A long scrolling screenshot keeps its resolution and is cut into overlapping slices.
        val scroll = ImagePlan.of(1080, 10_000)
        assertEquals(1.0, scroll.scale, 0.0)
        assertEquals(5, scroll.slices.size)
        assertEquals(0, scroll.slices.first().first)
        assertEquals(9_999, scroll.slices.last().last)
        assertTrue(scroll.slices.all { it.last - it.first + 1 == ApiLimits.MAX_IMAGE_EDGE })
        scroll.slices.zipWithNext { a, b -> assertTrue("slices overlap", b.first <= a.last - 150 && b.first > a.first) }

        // A very wide tall image is first narrowed to the widest useful slice width.
        val wide = ImagePlan.of(2880, 20_000)
        assertEquals(1440, wide.width)
        assertEquals(10_000, wide.height)
        assertTrue(wide.slices.size <= ApiLimits.MAX_IMAGES)
        // Just over the limit but not tall: scaled, not sliced.
        assertEquals(1, ImagePlan.of(2000, 3000).slices.size)
    }
}
