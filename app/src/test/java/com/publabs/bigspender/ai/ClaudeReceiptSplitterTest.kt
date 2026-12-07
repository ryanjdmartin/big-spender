package com.publabs.bigspender.ai

import com.publabs.bigspender.ai.ClaudeReceiptSplitter.Companion.buildGroups
import com.publabs.bigspender.ai.FakeClaudeApi.Companion.client
import com.publabs.bigspender.ai.FakeClaudeApi.Companion.passThroughPreparer
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.domain.categorize.CategoryOption
import java.time.LocalDate
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeReceiptSplitterTest {
    private val api = FakeClaudeApi()
    private val categories = listOf(
        CategoryOption("sub-grocery", "Food", "Grocery", CategoryKind.EXPENSE),
        CategoryOption("sub-clothes", "Shopping", "Clothing", CategoryKind.EXPENSE),
        CategoryOption("sub-pay", "Income", "Paycheque", CategoryKind.INCOME),
        CategoryOption("sub-toys", "Kids", "Toys", CategoryKind.EXPENSE),
    )

    private fun item(cents: Long, sub: String?, taxable: Boolean? = null, confidence: Float = 0.9f, name: String = "item") =
        ReceiptItem(name, cents, sub, confidence, taxable)

    @Test
    fun `reads a receipt and returns groups that add up to the printed total`() = runBlocking {
        api.enqueueJson(
            """{"is_receipt":true,"merchant":"MEGAMART #1182","date":"2026-03-14",
              "items":[
                {"description":"BANANAS","amount":"2.37","is_discount":false,"taxable":false,"subcategory":"S1","confidence":0.97},
                {"description":"KIDS TEE 2PK","amount":"14.00","is_discount":false,"taxable":true,"subcategory":"S2","confidence":0.9},
                {"description":"MILK 4L","amount":"6.49","is_discount":false,"taxable":false,"subcategory":"S1","confidence":0.99},
                {"description":"BLOCK SET","amount":"24.97","is_discount":false,"taxable":true,"subcategory":"S3","confidence":0.8},
                {"description":"COUPON","amount":"5.00","is_discount":true,"taxable":true,"subcategory":"S3","confidence":0.8},
                {"description":"??? 0047","amount":"3.00","is_discount":false,"taxable":true,"subcategory":null,"confidence":0.1}
              ],
              "tax_total":"4.81","total":"50.64","warnings":["The bottom edge is slightly folded."]}""",
        )

        val result = ClaudeReceiptSplitter(client(api), passThroughPreparer).split(DocumentInput(byteArrayOf(1, 2), "image/jpeg"), categories)

        val sent = api.requests.single()
        assertEquals("claude-opus-5-5", sent.body!!.str("model"))
        assertEquals(listOf("text", "image", "text"), sent.messages.single().objects("content").map { it.str("type") })
        // Only expense subcategories are offered, under codes; the list carries the cache marker.
        val offered = sent.systemBlocks[1].str("text")!!
        assertTrue(offered.contains("S1 | Food > Grocery") && offered.contains("S3 | Kids > Toys"))
        assertFalse(offered.contains("Paycheque"))
        assertEquals("ephemeral", sent.systemBlocks[1].obj("cache_control")!!.str("type"))

        assertEquals("MEGAMART #1182", result.merchant)
        assertEquals(LocalDate.parse("2026-03-14"), result.date)
        assertEquals(5_064L, result.totalCents)
        assertEquals(481L, result.taxCents)
        assertEquals(listOf("sub-grocery", "sub-clothes", "sub-toys", null), result.groups.map { it.suggestedSubcategoryId })
        assertEquals(listOf("Food > Grocery", "Shopping > Clothing", "Kids > Toys", "Uncategorised"), result.groups.map { it.label })
        // Tax of 4.81 over taxable lines 14.00 / 19.97 / 3.00: groceries carry none.
        assertEquals(listOf(886L, 1_582L, 2_257L, 339L), result.groups.map { it.amountCents })
        assertEquals(5_064L, result.groups.sumOf { it.amountCents })
        assertEquals(listOf("BANANAS", "MILK 4L"), result.groups[0].items)
        assertEquals(listOf("BLOCK SET", "COUPON"), result.groups[2].items)
        assertNull(result.groups[3].confidence)
        assertTrue(result.groups[0].confidence!! > 0.97f && result.groups[0].confidence!! < 0.99f)
        assertEquals(listOf("The bottom edge is slightly folded."), result.warnings)
    }

    @Test
    fun `tax is shared by pre-tax amount when the receipt does not mark taxable lines`() {
        val built = buildGroups(listOf(item(1_000, "a"), item(2_000, "b"), item(3_000, "c")), taxCents = 780, totalCents = 6_780)
        assertEquals(listOf(1_130L, 2_260L, 3_390L), built.groups.map { it.amountCents })
        assertTrue(built.warnings.isEmpty())
    }

    @Test
    fun `rounding is settled by largest remainder, earlier group first on ties`() {
        // 1 cent of tax over three equal groups: someone has to take it.
        val tie = buildGroups(listOf(item(100, "a"), item(100, "b"), item(100, "c")), taxCents = 1, totalCents = 301)
        assertEquals(listOf(101L, 100L, 100L), tie.groups.map { it.amountCents })

        // 13% of 3.33 / 3.33 / 3.34 is 0.4329 / 0.4329 / 0.4342: 1.30 in total.
        val hst = buildGroups(listOf(item(333, "a"), item(333, "b"), item(334, "c")), taxCents = 130, totalCents = 1_130)
        assertEquals(listOf(376L, 376L, 378L), hst.groups.map { it.amountCents })

        assertEquals(listOf(34L, 33L, 33L), allocateProportionally(100, listOf(1, 1, 1)))
        assertEquals(listOf(-34L, -33L, -33L), allocateProportionally(-100, listOf(1, 1, 1)))
        assertEquals(listOf(0L, 7L), allocateProportionally(7, listOf(0, 5)))
        assertEquals(listOf(7L, 0L), allocateProportionally(7, listOf(0, 0)))
        assertEquals(emptyList<Long>(), allocateProportionally(7, emptyList()))
    }

    @Test
    fun `groups always add up to the total exactly`() {
        val random = Random(20260314)
        repeat(2_000) {
            val items = List(random.nextInt(1, 12)) {
                item(random.nextLong(1, 20_000), listOf("a", "b", "c", "d", null)[random.nextInt(5)], taxable = listOf(true, false, null)[random.nextInt(3)])
            }
            val itemSum = items.sumOf { it.cents }
            val tax = random.nextLong(0, itemSum / 5 + 2)
            // Sometimes a tip or a bottom-of-receipt coupon separates the total from items plus tax.
            val drift = if (random.nextInt(4) == 0) random.nextLong(-itemSum / 10, itemSum / 5 + 1) else 0
            val total = itemSum + tax + drift
            val built = buildGroups(items, tax, total)
            assertEquals(total, built.totalCents)
            assertEquals("items=$items tax=$tax total=$total", total, built.groups.sumOf { it.amountCents })
            assertTrue(built.groups.all { it.amountCents > 0 })
            // Same input, same split.
            assertEquals(built.groups, buildGroups(items, tax, total).groups)
        }
    }

    @Test
    fun `a tip or missing line is shared out with a warning, and a missing total falls back to items plus tax`() {
        val tipped = buildGroups(listOf(item(4_000, "a"), item(1_000, "b")), taxCents = 650, totalCents = 6_650)
        assertEquals(6_650L, tipped.groups.sumOf { it.amountCents })
        assertEquals(listOf(5_320L, 1_330L), tipped.groups.map { it.amountCents })
        assertTrue(tipped.warnings.single().contains("$10.00 more"))

        val noTotal = buildGroups(listOf(item(4_000, "a"), item(1_000, "b")), taxCents = 650, totalCents = null)
        assertEquals(5_650L, noTotal.totalCents)
        assertEquals(listOf(4_520L, 1_130L), noTotal.groups.map { it.amountCents })

        val noTax = buildGroups(listOf(item(4_000, "a"), item(1_000, "b")), taxCents = null, totalCents = null)
        assertEquals(listOf(4_000L, 1_000L), noTax.groups.map { it.amountCents })
    }

    @Test
    fun `receipts that cannot be split safely come back whole or empty with a reason`() {
        val nothing = buildGroups(emptyList(), taxCents = 100, totalCents = 1_100)
        assertEquals(listOf(1_100L), nothing.groups.map { it.amountCents })
        assertNull(nothing.groups.single().suggestedSubcategoryId)

        assertTrue(buildGroups(emptyList(), null, null).groups.isEmpty())

        // A discount filed under a subcategory with nothing else in it.
        val stray = buildGroups(listOf(item(2_000, "a"), item(-500, "b")), taxCents = 0, totalCents = 1_500)
        assertEquals(listOf(1_500L), stray.groups.map { it.amountCents })
        assertTrue(stray.warnings.single().contains("not split"))
    }

    @Test
    fun `something that is not a receipt yields no groups`() = runBlocking {
        api.enqueueJson("""{"is_receipt":false,"merchant":null,"date":null,"items":[],"tax_total":null,"total":null,"warnings":[]}""")
        val result = ClaudeReceiptSplitter(client(api), passThroughPreparer).split(DocumentInput(byteArrayOf(1), "image/png"), categories)
        assertTrue(result.groups.isEmpty())
        assertNull(result.totalCents)
        assertEquals(listOf("That does not look like a receipt."), result.warnings)
    }
}
