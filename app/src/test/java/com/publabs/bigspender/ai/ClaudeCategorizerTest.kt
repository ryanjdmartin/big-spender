package com.publabs.bigspender.ai

import com.publabs.bigspender.ai.FakeClaudeApi.Companion.client
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.domain.categorize.CategoryOption
import com.publabs.bigspender.domain.categorize.UncategorizedItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeCategorizerTest {
    private val api = FakeClaudeApi()
    private val categories = listOf(
        CategoryOption("sub-grocery", "Food", "Grocery", CategoryKind.EXPENSE),
        CategoryOption("sub-restaurant", "Food", "Restaurant", CategoryKind.EXPENSE),
        CategoryOption("sub-pets", "Household", "Pets", CategoryKind.EXPENSE),
        CategoryOption("sub-pay", "Income", "Paycheque", CategoryKind.INCOME),
    )

    private fun item(id: String, raw: String, key: String, cents: Long = 1_250, direction: Direction = Direction.EXPENSE) =
        UncategorizedItem(id, raw, key.replaceFirstChar(Char::uppercase), key, cents, direction, accountName = "CIBC Visa")

    @Test
    fun `asks once per distinct merchant and fans the answer out to every item`() = runBlocking {
        api.enqueueJson(
            """{"results":[
              {"merchant":"M1","subcategory":"S2","confidence":0.93,"reason":"sandwich shop"},
              {"merchant":"M2","subcategory":null,"confidence":0.8,"reason":"unknown name"},
              {"merchant":"M3","subcategory":"S99","confidence":0.7,"reason":"not a real code"},
              {"merchant":"M9","subcategory":"S1","confidence":0.9,"reason":"not asked about"},
              {"merchant":"M4","subcategory":"S4","confidence":1.7,"reason":"employer deposit"}
            ]}""",
        )
        val items = listOf(
            item("t1", "MAPLE LEAF SUBS #4 GUELPH ON", "maple leaf subs", 1_150),
            item("t2", "MAPLE LEAF SUBS #4 GUELPH ON", "maple leaf subs", 2_300),
            item("t3", "MAPLE LEAF SUBS #9 KITCHENER", "maple leaf subs", 980),
            item("t4", "ZQX HOLDINGS 4471", "zqx holdings"),
            item("t5", "NORTHFIELD GENERAL", "northfield general"),
            item("t6", "PAYROLL DEP ACME WIDGETS", "acme widgets", 250_000, Direction.INCOME),
        )
        val examples = listOf(MerchantExample("riverside grocer", "sub-grocery"), MerchantExample("gone", "sub-deleted"))

        val results = ClaudeCategorizer(client(api), examples = { examples }).categorize(items, categories)

        assertEquals(1, api.requests.size)
        val sent = api.requests.single()
        assertEquals("claude-haiku-5-5", sent.body!!.str("model"))
        assertEquals("low", sent.body!!.obj("output_config")!!.str("effort"))
        assertEquals("json_schema", sent.body!!.obj("output_config")!!.obj("format")!!.str("type"))
        // Stable prefix: instructions, then the category list carrying the cache marker.
        val system = sent.systemBlocks
        assertEquals(2, system.size)
        assertTrue(system[0].str("text")!!.contains("Guelph, Ontario"))
        assertNull(system[0].obj("cache_control"))
        assertTrue(system[1].str("text")!!.contains("S1 | Food > Grocery | expense"))
        assertTrue(system[1].str("text")!!.contains("S4 | Income > Paycheque | income"))
        assertEquals("ephemeral", system[1].obj("cache_control")!!.str("type"))
        // Subcategory ids never go to the model, only codes.
        assertFalse(sent.body.toString().contains("sub-grocery"))

        val prompt = sent.lastUserText
        assertEquals(4, Regex("(?m)^M\\d+ \\|").findAll(prompt).count())
        assertTrue(prompt.contains("M1 | Maple leaf subs"))
        assertTrue(prompt.contains("\"MAPLE LEAF SUBS #4 GUELPH ON\" / \"MAPLE LEAF SUBS #9 KITCHENER\""))
        assertTrue(prompt.contains("$9.80 to $23.00"))
        assertTrue(prompt.contains("3 transactions"))
        assertTrue(prompt.contains("account: CIBC Visa"))
        assertTrue(prompt.contains("money in | $2,500.00"))
        // Few-shot examples from the household's own mappings; ones for unknown subcategories are dropped.
        assertTrue(prompt.contains("riverside grocer -> S1"))
        assertFalse(prompt.contains("gone ->"))

        val byId = results.associateBy { it.itemId }
        assertEquals(setOf("t1", "t2", "t3", "t4", "t5", "t6"), byId.keys)
        listOf("t1", "t2", "t3").forEach {
            assertEquals("sub-restaurant", byId.getValue(it).subcategoryId)
            assertEquals(0.93f, byId.getValue(it).confidence)
            assertEquals("sandwich shop", byId.getValue(it).reason)
        }
        assertNull(byId.getValue("t4").subcategoryId)
        assertEquals(0f, byId.getValue("t4").confidence)
        // A code that was never offered is treated as "no answer", not passed on.
        assertNull(byId.getValue("t5").subcategoryId)
        assertEquals("sub-pay", byId.getValue("t6").subcategoryId)
        assertEquals(1f, byId.getValue("t6").confidence)
    }

    @Test
    fun `batches distinct merchants and keeps the cached prefix identical across batches`() = runBlocking {
        val items = (1..120).map { item("t$it", "SHOP NUMBER $it", "shop number $it") }
        repeat(3) { batch ->
            val count = if (batch < 2) 50 else 20
            api.enqueueJson(
                (1..count).joinToString(",", """{"results":[""", "]}") { """{"merchant":"M${batch * 50 + it}","subcategory":"S1","confidence":0.6,"reason":"x"}""" },
            )
        }

        val results = ClaudeCategorizer(client(api)).categorize(items, categories)

        assertEquals(3, api.requests.size)
        assertEquals(listOf(50, 50, 20), api.requests.map { Regex("(?m)^M\\d+ \\|").findAll(it.lastUserText).count() })
        assertEquals(1, api.requests.map { it.body!!["system"].toString() }.distinct().size)
        assertEquals(120, results.size)
        assertTrue(results.all { it.subcategoryId == "sub-grocery" })
        assertEquals(items.map { it.id }.toSet(), results.map { it.itemId }.toSet())
    }

    @Test
    fun `same merchant with money in and money out is asked about separately`() = runBlocking {
        api.enqueueJson("""{"results":[]}""")
        ClaudeCategorizer(client(api)).categorize(
            listOf(item("a", "CORNER HARDWARE", "corner hardware"), item("b", "CORNER HARDWARE", "corner hardware", direction = Direction.INCOME)),
            categories,
        )
        val prompt = api.requests.single().lastUserText
        assertTrue(prompt.contains("M1 |") && prompt.contains("M2 |"))
    }

    @Test
    fun `nothing to do sends nothing, and a later batch failing keeps earlier answers`() = runBlocking {
        val categorizer = ClaudeCategorizer(client(api), batchSize = 1)
        assertTrue(categorizer.categorize(emptyList(), categories).isEmpty())
        assertTrue(categorizer.categorize(listOf(item("a", "X", "x")), emptyList()).isEmpty())
        assertTrue(api.requests.isEmpty())

        api.enqueueJson("""{"results":[{"merchant":"M1","subcategory":"S3","confidence":0.9,"reason":"pet shop"}]}""")
        api.enqueueError(401, "authentication_error", "invalid x-api-key")
        val results = categorizer.categorize(listOf(item("a", "PAWS AND CLAWS", "paws and claws"), item("b", "OTHER", "other")), categories)
        assertEquals(listOf("a" to "sub-pets"), results.map { it.itemId to it.subcategoryId })

        api.enqueueError(401, "authentication_error", "invalid x-api-key")
        try {
            categorizer.categorize(listOf(item("a", "PAWS AND CLAWS", "paws and claws")), categories)
            org.junit.Assert.fail("Expected the first batch's failure to be thrown")
        } catch (e: AiException) {
            assertEquals(AiErrorKind.AUTH, e.kind)
        }
    }
}
