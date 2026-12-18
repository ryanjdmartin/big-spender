package com.publabs.bigspender.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.ai.ActionKind
import com.publabs.bigspender.ai.ChatAnswer
import com.publabs.bigspender.ai.ProposedAction
import com.publabs.bigspender.ai.ActionStatus
import com.publabs.bigspender.data.AppDatabase
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.ChatRole
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.data.seed.SeedData
import com.publabs.bigspender.domain.categorize.MerchantNormalizer
import com.publabs.bigspender.ui.chat.AssistantActions
import com.publabs.bigspender.ui.chat.ChatContentCodec
import com.publabs.bigspender.ui.chat.ChatSession
import java.time.LocalDate
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Confirmed assistant proposals go through the real services (in-memory database). Invented data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AssistantActionsTest {
    private lateinit var db: AppDatabase
    private lateinit var app: AppContainer

    private val gifts = SeedData.subcategoryId(CategoryKind.EXPENSE, "Food", "Restaurant")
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

    private suspend fun tx(description: String, cents: Long, account: String = visa, direction: Direction = Direction.EXPENSE): Transaction {
        val merchant = MerchantNormalizer.normalize(description)
        return app.transactions.upsert(
            Transaction(
                accountId = account, date = LocalDate.parse("2026-03-02"), amountCents = cents, direction = direction,
                rawDescription = description, merchant = merchant.display, normalizedMerchant = merchant.key,
            ),
        )
    }

    @Test
    fun `a one-off filing changes that transaction only and teaches nothing`() = runBlocking {
        val one = tx("ZQX GAMES STORE", 6_000)
        val other = tx("ZQX GAMES STORE", 2_500)
        val action = ProposedAction("a1", ActionKind.CATEGORIZE, "File 1", transactionIds = listOf(one.id), subcategoryId = gifts)

        assertEquals("Filed 1.", AssistantActions.apply(app, action))
        assertEquals(gifts, app.transactions.get(one.id)!!.subcategoryId)
        assertEquals(CategorySource.MANUAL, app.transactions.get(one.id)!!.categorySource)
        assertNull(app.transactions.get(other.id)!!.subcategoryId)
        assertNull(app.merchantMappings.lookup(one.normalizedMerchant))

        AssistantActions.apply(app, action.copy(teach = true))
        assertEquals(gifts, app.transactions.get(other.id)!!.subcategoryId)
        assertNotNull(app.merchantMappings.lookup(one.normalizedMerchant))
    }

    @Test
    fun `re-filing as just this one takes back a lesson for the same category only`() = runBlocking {
        val one = tx("ZQX GAMES STORE", 6_000)
        val other = tx("ZQX GAMES STORE", 2_500)
        val usual = SeedData.subcategoryId(CategoryKind.EXPENSE, "Food", "Grocery")

        app.categorization.setManualCategory(one.id, gifts)
        assertEquals(gifts, app.transactions.get(other.id)!!.subcategoryId)
        assertTrue(!com.publabs.bigspender.ui.transactions.isOneOff(app.transactions.get(one.id)!!, gifts))

        // The same category again, as a one-off: the merchant is forgotten and the spread undone.
        app.categorization.setManualCategory(one.id, gifts, teach = false)
        assertNull(app.merchantMappings.lookup(one.normalizedMerchant))
        assertNull(app.transactions.get(other.id)!!.subcategoryId)
        assertEquals(gifts, app.transactions.get(one.id)!!.subcategoryId)
        assertTrue(com.publabs.bigspender.ui.transactions.isOneOff(app.transactions.get(one.id)!!, null))

        // A different category as a one-off leaves what the merchant usually means alone.
        app.categorization.setManualCategory(other.id, usual)
        app.categorization.setManualCategory(one.id, gifts, teach = false)
        assertEquals(usual, app.merchantMappings.lookup(one.normalizedMerchant)!!.subcategoryId)
        assertEquals(usual, app.transactions.get(other.id)!!.subcategoryId)
    }

    @Test
    fun `rows an earlier build named after the processor or the code get the full name`() = runBlocking {
        suspend fun stored(merchant: String, key: String) = app.transactions.upsert(
            Transaction(
                accountId = visa, date = LocalDate.parse("2026-03-02"), amountCents = 3_512, direction = Direction.EXPENSE,
                rawDescription = "PAYPAL * ABCD1234", merchant = merchant, normalizedMerchant = key,
            ),
        )
        val asProcessor = stored("PayPal", "paypal")
        val asCode = stored("Abcd1234", "abcd1234")
        val renamedByHand = stored("Online course", "online course")
        val shop = tx("PAYPAL *EXAMPLESHOP", 1_000)

        assertEquals(2, app.categorization.renameProcessorCodeMerchants())
        assertEquals(0, app.categorization.renameProcessorCodeMerchants())
        listOf(asProcessor, asCode).forEach {
            assertEquals("PayPal ABCD1234", app.transactions.get(it.id)!!.merchant)
            assertEquals("paypal abcd1234", app.transactions.get(it.id)!!.normalizedMerchant)
        }
        assertEquals("Online course", app.transactions.get(renamedByHand.id)!!.merchant)
        assertEquals("Exampleshop", app.transactions.get(shop.id)!!.merchant)
    }

    @Test
    fun `exclusions, links and rules are applied through the services`() = runBlocking {
        val fee = tx("ZQX MONTHLY FEE", 1_695, account = chequing)
        AssistantActions.apply(app, ProposedAction("a1", ActionKind.EXCLUDE, "Leave out", transactionIds = listOf(fee.id)))
        assertTrue(app.transactions.get(fee.id)!!.excluded)
        AssistantActions.apply(app, ProposedAction("a2", ActionKind.INCLUDE, "Count again", transactionIds = listOf(fee.id)))
        assertTrue(!app.transactions.get(fee.id)!!.excluded)

        val out = tx("ZQX TFR-TO 123", 50_000, account = chequing)
        val into = tx("ZQX TFR-FR 456", 50_000, account = visa, direction = Direction.INCOME)
        AssistantActions.apply(
            app,
            ProposedAction("a3", ActionKind.LINK, "Link", transactionIds = listOf(out.id, into.id), linkType = LinkType.INTERNAL_TRANSFER),
        )
        assertNotNull(app.transactions.get(out.id)!!.linkGroupId)
        assertEquals(app.transactions.get(out.id)!!.linkGroupId, app.transactions.get(into.id)!!.linkGroupId)

        val shop = tx("ZQX BISTRO 44", 3_300)
        val outcome = AssistantActions.apply(app, ProposedAction("a4", ActionKind.ADD_RULE, "Rule", subcategoryId = gifts, pattern = "zqx bistro"))
        assertEquals("Rule added; it filed 1 transactions.", outcome)
        assertEquals(gifts, app.transactions.get(shop.id)!!.subcategoryId)
    }

    @Test
    fun `deciding a proposal records the outcome on the stored answer`() = runBlocking {
        val one = tx("ZQX GAMES STORE", 6_000)
        val answer = ChatAnswer(
            "Suggestion.",
            actions = listOf(
                ProposedAction("a1", ActionKind.CATEGORIZE, "File 1", transactionIds = listOf(one.id), subcategoryId = gifts),
                ProposedAction("a2", ActionKind.EXCLUDE, "Leave out", transactionIds = listOf(one.id)),
            ),
        )
        val message = app.chat.append(ChatRole.ASSISTANT, ChatContentCodec.encode(answer))
        val session = ChatSession.of(app)
        session.decide(message.id, "a1", confirm = true)
        session.decide(message.id, "a2", confirm = false)

        var stored = emptyList<ProposedAction>()
        repeat(100) {
            stored = ChatContentCodec.decode(app.chat.getRecent().single().content).actions
            if (stored.none { it.status == ActionStatus.PENDING }) return@repeat
            delay(50)
        }
        assertEquals(listOf(ActionStatus.DONE, ActionStatus.DISMISSED), stored.map { it.status })
        assertEquals("Filed 1.", stored.first().outcome)
        assertEquals(gifts, app.transactions.get(one.id)!!.subcategoryId)
        assertTrue(!app.transactions.get(one.id)!!.excluded)
    }
}
