package com.publabs.bigspender.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.data.AppDatabase
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.seed.SeedData
import com.publabs.bigspender.domain.categorize.MerchantNormalizer
import com.publabs.bigspender.domain.etransfer.EtransferEntry
import com.publabs.bigspender.domain.etransfer.EtransferMatcher
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Naming e-transfer rows through the real repositories (in-memory database). Invented data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class EtransferLabelerTest {
    private lateinit var db: AppDatabase
    private lateinit var app: AppContainer
    private val chequing = SeedData.accountId("td-chequing")
    private val food = SeedData.subcategoryId(CategoryKind.EXPENSE, "Food", "Restaurant")

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = AppDatabase.inMemory(context)
        app = AppContainer(context, db)
        runBlocking { assertTrue(app.seeder.seedIfEmpty()) }
    }

    @After
    fun tearDown() = db.close()

    private suspend fun row(description: String, cents: Long, date: String): Transaction {
        val merchant = MerchantNormalizer.normalize(description)
        return app.transactions.upsert(
            Transaction(
                accountId = chequing, date = LocalDate.parse(date), amountCents = cents, direction = Direction.EXPENSE,
                rawDescription = description, merchant = merchant.display, normalizedMerchant = merchant.key,
            ),
        )
    }

    @Test
    fun `named rows carry the person and the memo, and teaching one files the next`() = runBlocking {
        val first = row("SEND E-TFR ***AbC", 4_500, "2026-03-02")
        val second = row("SEND E-TFR ***DeF", 4_500, "2026-04-02")
        val other = row("SEND E-TFR ***GhI", 9_900, "2026-03-02")
        val entries = listOf(
            EtransferEntry(LocalDate.parse("2026-03-02"), 4_500, Direction.EXPENSE, "Sam Example", "Hockey"),
            EtransferEntry(LocalDate.parse("2026-04-01"), 4_500, Direction.EXPENSE, "Sam Example"),
        )
        val rows = app.transactions.getByIds(listOf(first.id, second.id, other.id))
        assertEquals(1, app.etransfers.apply(EtransferMatcher.match(entries.take(1), rows)))

        val named = app.transactions.get(first.id)!!
        assertEquals("E-transfer to Sam Example", named.merchant)
        assertEquals("Hockey", named.note)
        assertEquals("SEND E-TFR ***AbC", named.rawDescription)
        assertEquals(other.merchant, app.transactions.get(other.id)!!.merchant)

        // Categorising the first teaches the person; the next transfer to them is filed when named.
        app.categorization.setManualCategory(first.id, food, applyToSameMerchant = true)
        assertNull(app.transactions.get(second.id)!!.subcategoryId)
        val again = EtransferMatcher.match(entries, app.transactions.getByIds(listOf(first.id, second.id, other.id)))
        assertEquals(listOf(true, false), again.map { it.alreadyLabelled })
        app.etransfers.apply(again.filter { !it.alreadyLabelled })
        assertEquals(food, app.transactions.get(second.id)!!.subcategoryId)
    }
}
