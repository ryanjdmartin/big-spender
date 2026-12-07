package com.publabs.bigspender.ai

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.ai.FakeClaudeApi.Companion.json
import com.publabs.bigspender.ai.FakeClaudeApi.Companion.passThroughPreparer
import com.publabs.bigspender.ai.FakeClaudeApi.Companion.text
import com.publabs.bigspender.ai.FakeClaudeApi.Companion.toolUse
import com.publabs.bigspender.data.AppDatabase
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.DetectedBy
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkStatus
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.data.repo.SplitPart
import com.publabs.bigspender.data.seed.SeedData
import com.publabs.bigspender.domain.categorize.MerchantNormalizer
import com.publabs.bigspender.domain.categorize.UncategorizedItem
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The services as wired into [AppContainer], over the real (in-memory) database. Invented data only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AiWiringTest {
    private lateinit var db: AppDatabase
    private lateinit var app: AppContainer
    private val api = FakeClaudeApi()

    private val grocery = SeedData.subcategoryId(CategoryKind.EXPENSE, "Food", "Grocery")
    private val restaurant = SeedData.subcategoryId(CategoryKind.EXPENSE, "Food", "Restaurant")
    private val dental = SeedData.subcategoryId(CategoryKind.EXPENSE, "Health", "Dental")
    private val visa = SeedData.accountId("cibc-visa")
    private val chequing = SeedData.accountId("td-chequing")

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = AppDatabase.inMemory(context)
        app = AppContainer(context, db)
        runBlocking { assertTrue(app.seeder.seedIfEmpty()) }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun add(description: String, cents: Long, date: String, sub: String?, account: String = visa, direction: Direction = Direction.EXPENSE): Transaction {
        val merchant = MerchantNormalizer.normalize(description)
        val created = app.transactions.upsert(
            Transaction(
                accountId = account, date = LocalDate.parse(date), amountCents = cents, direction = direction,
                rawDescription = description, merchant = merchant.display, normalizedMerchant = merchant.key,
            ),
        )
        if (sub != null) app.transactions.setCategory(created.id, sub, CategorySource.MANUAL)
        return created
    }

    @Test
    fun `the container's default services work without a key and report not configured`() = runBlocking {
        val item = UncategorizedItem("t1", "SOME SHOP", "Some Shop", "some shop", 1_000, Direction.EXPENSE)
        try {
            app.ai.categorizer.categorize(listOf(item), app.categories.getTree().flatMap { node ->
                node.subcategories.map { com.publabs.bigspender.domain.categorize.CategoryOption(it.id, node.category.name, it.name, node.category.kind) }
            })
            fail("Expected AiNotConfiguredException")
        } catch (e: AiNotConfiguredException) {
            // expected: no key has been saved
        }
        try {
            app.ai.spendingChat.ask("How much did we spend?", emptyList())
            fail("Expected AiNotConfiguredException")
        } catch (e: AiNotConfiguredException) {
            // expected
        }
        assertTrue(app.ai.testConnection().exceptionOrNull() is AiNotConfiguredException)
        assertTrue(app.ai.usage.snapshot.value.byFeature.isEmpty())
    }

    @Test
    fun `a key saved in settings is picked up, and chat tools read the real repositories`() = runBlocking {
        val usage = AiUsageTracker(UsageStore.InMemory())
        val ai = ClaudeAiServices.create(app, api.http, usage, passThroughPreparer) { LocalDate.parse("2026-03-20") }
        assertTrue(ai.testConnection().exceptionOrNull() is AiNotConfiguredException)
        assertTrue(api.requests.isEmpty())

        app.settings.setClaudeApiKey(FakeClaudeApi.TEST_KEY)

        add("RIVERSIDE GROCER #12 GUELPH ON", 8_000, "2026-03-05", grocery)
        add("MAPLE LEAF SUBS", 4_500, "2026-03-06", restaurant)
        val fee = add("MONTHLY ACCOUNT FEE", 1_695, "2026-03-01", null, chequing)
        app.transactions.setExcluded(fee.id, true)
        // Card payment: both legs drop out of the totals.
        val out = add("CIBC VISA PAYMENT", 50_000, "2026-03-10", null, chequing)
        val into = add("PAYMENT THANK YOU", 50_000, "2026-03-11", null, visa, Direction.INCOME)
        app.reconciliation.link(LinkType.CARD_PAYMENT, listOf(out.id, into.id), LinkStatus.AUTO_APPLIED, 0.99f, "test", DetectedBy.RULE)
        // Dental bill, 80% repaid by the insurer.
        val bill = add("BRIGHT SMILE DENTAL", 24_000, "2026-03-03", dental)
        val claim = add("MANULIFE CLAIM PMT", 19_200, "2026-03-12", null, chequing, Direction.INCOME)
        app.reconciliation.link(LinkType.REIMBURSEMENT, listOf(bill.id, claim.id), LinkStatus.CONFIRMED, 0.9f, "test", DetectedBy.RULE)
        // A suggestion that nobody confirmed changes nothing.
        val maybe = add("E-TRANSFER RECEIVED", 2_000, "2026-03-13", null, chequing, Direction.INCOME)
        app.reconciliation.link(LinkType.REIMBURSEMENT, listOf(bill.id, maybe.id), LinkStatus.SUGGESTED, 0.4f, "test", DetectedBy.RULE)
        // One shop, split across two subcategories.
        val mixed = add("MEGAMART #1182", 10_000, "2026-03-14", null)
        app.transactions.setSplits(mixed.id, listOf(SplitPart(grocery, 7_000), SplitPart(restaurant, 3_000)))

        api.enqueueMessage(
            toolUse("toolu_01", "spending_summary", json("""{"from":"2026-03-01","to":"2026-03-20","group_by":"subcategory"}""")),
            toolUse("toolu_02", "spending_summary", json("""{"from":"2026-03-01","to":"2026-03-20","group_by":"account","direction":"income"}""")),
            toolUse("toolu_03", "search_transactions", json("""{"text":"megamart"}""")),
            stopReason = "tool_use",
        )
        api.enqueueMessage(text("You spent $273.00 so far this month."))

        val answer = ai.spendingChat.ask("How much have we spent this month?", emptyList())

        assertEquals("You spent $273.00 so far this month.", answer.text)
        assertEquals(FakeClaudeApi.TEST_KEY, api.requests.first().headers["x-api-key"])
        assertEquals("claude-opus-5-5", api.requests.first().body!!.str("model"))
        assertTrue(api.requests.first().systemBlocks[1].str("text")!!.contains("CIBC Visa"))

        val results = api.requests[1].messages.last().objects("content").map { json(it.str("content")!!) }
        val spending = results[0]
        // 80 + 45 + (240 - 192) + 70 + 30; the fee, the card payment and the repaid part are not in it.
        assertEquals("$273.00", spending.str("total"))
        val groups = spending.objects("groups").associate { it.str("label") to it.str("amount") }
        assertEquals(mapOf("Food > Grocery" to "$150.00", "Food > Restaurant" to "$75.00", "Health > Dental" to "$48.00"), groups)
        // Income: only the unconfirmed e-transfer; the claim payment and the card payment leg are not income.
        assertEquals("$20.00", results[1].str("total"))
        assertEquals("TD Chequing", results[1].objects("groups").single().str("label"))
        assertEquals("$100.00", results[2].objects("transactions").single().str("amount"))

        assertEquals(2L, usage.snapshot.value.byFeature.getValue(AiFeature.CHAT).requests)
        assertEquals(usage.snapshot.value, ai.usage.snapshot.value)
    }
}
