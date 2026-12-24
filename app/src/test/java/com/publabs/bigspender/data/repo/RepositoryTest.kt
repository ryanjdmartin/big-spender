package com.publabs.bigspender.data.repo

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.data.AppDatabase
import com.publabs.bigspender.data.entity.HouseholdSettings
import com.publabs.bigspender.data.entity.ReconciliationLink
import com.publabs.bigspender.data.entity.Subcategory
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.DetectedBy
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkStatus
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.data.model.MappingSource
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.data.seed.SeedData
import com.publabs.bigspender.domain.categorize.MerchantNormalizer
import com.publabs.bigspender.domain.sync.FieldClocks
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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

/**
 * Exercises the real Room database (in memory, via Robolectric) through the repositories:
 * seeding, the write discipline, queries, and the sync hooks. All transactions are invented.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RepositoryTest {

    private lateinit var db: AppDatabase
    private lateinit var app: AppContainer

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

    private fun tx(
        description: String,
        cents: Long,
        date: String,
        account: String = visa,
        direction: Direction = Direction.EXPENSE,
    ): Transaction {
        val merchant = MerchantNormalizer.normalize(description)
        return Transaction(
            accountId = account,
            date = LocalDate.parse(date),
            amountCents = cents,
            direction = direction,
            rawDescription = description,
            merchant = merchant.display,
            normalizedMerchant = merchant.key,
        )
    }

    @Test
    fun `seed creates accounts and categories exactly once`() = runBlocking {
        assertEquals(4, app.accounts.getAll().size)
        val tree = app.categories.getTree()
        assertEquals(17, tree.size)
        assertEquals(46, tree.sumOf { it.subcategories.size })
        assertEquals("Restaurant", tree.first { it.category.name == "Food" }.subcategories.first().name)
        // Keyword rules are the household's own; none are seeded.
        assertTrue(app.categoryRules.getEnabled().isEmpty())

        assertFalse(app.seeder.seedIfEmpty())
        assertEquals(4, app.accounts.getAll().size)
        // Seed rows are dirty (they still need a first push) but carry no clocks.
        assertTrue(app.accounts.getDirty().all { it.fieldClocks == "{}" })
    }

    @Test
    fun `writes stamp only changed fields and mark the row dirty`() = runBlocking {
        val created = app.transactions.upsert(tx("EXAMPLE GROCER #12 GUELPH ON", 4_210, "2026-03-02"))
        assertTrue(created.dirty)
        assertTrue(created.updatedAt > 0)
        val createdClocks = FieldClocks.parse(created.fieldClocks)
        assertTrue("amountCents" in createdClocks && "deleted" in createdClocks)
        assertFalse("id" in createdClocks || "dirty" in createdClocks || "updatedAt" in createdClocks)

        app.transactions.markClean(listOf(created))
        assertTrue(app.transactions.getDirty().isEmpty())

        // No-op write stays clean.
        app.transactions.upsert(created)
        assertTrue(app.transactions.getDirty().isEmpty())

        val noted = app.transactions.setNote(created.id, "birthday cake")!!
        val notedClocks = FieldClocks.parse(noted.fieldClocks)
        assertTrue(noted.dirty)
        assertTrue(notedClocks.getValue("note") > createdClocks.getValue("note"))
        assertEquals(createdClocks.getValue("amountCents"), notedClocks.getValue("amountCents"))
        assertEquals(listOf(noted), app.transactions.getDirty())
    }

    @Test
    fun `markClean leaves a row dirty if it changed after it was read`() = runBlocking {
        val created = app.transactions.upsert(tx("EXAMPLE CAFE", 500, "2026-03-02"))
        app.transactions.setNote(created.id, "edited while pushing")
        app.transactions.markClean(listOf(created))
        assertEquals(1, app.transactions.getDirty().size)
    }

    @Test
    fun `delete is a tombstone hidden from reads but visible to sync`() = runBlocking {
        val created = app.transactions.upsert(tx("EXAMPLE CAFE", 500, "2026-03-02"))
        app.transactions.setSplits(created.id, listOf(SplitPart(grocery, 200), SplitPart(restaurant, 300)))
        app.transactions.markClean(app.transactions.getDirty())

        assertTrue(app.transactions.delete(created.id))
        assertFalse(app.transactions.delete(created.id))
        assertNull(app.transactions.get(created.id))
        assertTrue(app.transactions.query().isEmpty())
        assertTrue(app.transactions.getSplits(created.id).isEmpty())
        val tombstone = app.transactions.getDirty().single()
        assertTrue(tombstone.deleted)
        assertEquals(created.id, tombstone.id)
        assertNull(app.transactions.update(created.id) { it.copy(note = "x") })
    }

    @Test
    fun `filters cover date, account, category, text, flags and splits`() = runBlocking {
        val a = app.transactions.upsert(tx("EXAMPLE GROCER #12 GUELPH ON", 4_210, "2026-03-02"))
        val b = app.transactions.upsert(tx("EXAMPLE DINER", 2_500, "2026-03-10"))
        val c = app.transactions.upsert(tx("PAYROLL 100% CO", 100_000, "2026-03-15", chequing, Direction.INCOME))
        val d = app.transactions.upsert(tx("EXAMPLE SUPERSTORE", 9_000, "2026-04-01").copy(provisional = true))
        app.transactions.setCategory(a.id, grocery, CategorySource.RULE, 0.8f)
        app.transactions.setCategory(b.id, restaurant, CategorySource.MANUAL)
        app.transactions.setSplits(d.id, listOf(SplitPart(grocery, 6_000, "food"), SplitPart(dental, 3_000)))
        app.transactions.setExcluded(b.id, true, ruleId = null)

        suspend fun ids(filter: TransactionFilter) = app.transactions.query(filter).map { it.id }

        assertEquals(listOf(d.id, c.id, b.id, a.id), ids(TransactionFilter()))
        assertEquals(listOf(b.id, a.id), ids(TransactionFilter(to = LocalDate.parse("2026-03-10"))))
        assertEquals(listOf(d.id, c.id), ids(TransactionFilter(from = LocalDate.parse("2026-03-11"))))
        assertEquals(listOf(c.id), ids(TransactionFilter(accountId = chequing)))
        assertEquals(listOf(c.id), ids(TransactionFilter(direction = Direction.INCOME)))
        assertEquals(listOf(d.id, a.id), ids(TransactionFilter(subcategoryId = grocery)))
        assertEquals(listOf(d.id), ids(TransactionFilter(subcategoryId = dental)))
        val food = SeedData.categoryId(CategoryKind.EXPENSE, "Food")
        assertEquals(listOf(d.id, b.id, a.id), ids(TransactionFilter(categoryId = food)))
        assertEquals(listOf(c.id), ids(TransactionFilter(uncategorizedOnly = true)))
        assertEquals(listOf(b.id), ids(TransactionFilter(excluded = true)))
        assertEquals(listOf(d.id), ids(TransactionFilter(provisional = true)))
        assertEquals(listOf(d.id), ids(TransactionFilter(text = "example s")))
        assertEquals(listOf(a.id), ids(TransactionFilter(text = " Example G ")))
        // LIKE wildcards in user text are literal.
        assertEquals(listOf(c.id), ids(TransactionFilter(text = "100%")))
        assertTrue(ids(TransactionFilter(text = "_")).isEmpty())
        assertEquals(listOf(d.id, c.id), ids(TransactionFilter(limit = 2)))

        assertEquals(listOf(d.id, c.id, b.id, a.id), app.transactions.observe().first().map { it.id })
        assertEquals(1, app.transactions.observeUncategorizedCount().first())
    }

    @Test
    fun `manual categorisation teaches the merchant index and AI cannot overwrite it`() = runBlocking {
        val a = app.transactions.upsert(tx("EXAMPLE GROCER #12 GUELPH ON", 4_210, "2026-03-02"))
        val b = app.transactions.upsert(tx("EXAMPLE GROCER #40 KITCHENER ON", 1_000, "2026-03-05"))
        assertEquals("example grocer", a.normalizedMerchant)

        app.transactions.setCategory(a.id, grocery, CategorySource.RULE)
        assertNull(app.merchantMappings.lookup("example grocer"))

        val updated = app.transactions.setCategory(a.id, grocery, CategorySource.MANUAL)!!
        assertEquals(CategorySource.MANUAL, updated.categorySource)
        val mapping = app.merchantMappings.lookup("example grocer")!!
        assertEquals(grocery, mapping.subcategoryId)
        assertEquals(MappingSource.MANUAL, mapping.source)

        assertEquals(mapping, app.merchantMappings.learn("example grocer", restaurant, MappingSource.AI, 0.9f))
        assertEquals(listOf(b.id), app.transactions.getByMerchant("example grocer", uncategorizedOnly = true).map { it.id })

        app.merchantMappings.learn("other shop", dental, MappingSource.AI, 0.6f)
        val relearned = app.merchantMappings.learn("other shop", grocery, MappingSource.MANUAL)!!
        assertEquals(MappingSource.MANUAL, relearned.source)
        assertEquals(1, app.merchantMappings.recordHit("other shop")!!.hitCount)
        assertEquals(setOf("example grocer", "other shop"), app.merchantMappings.lookupAll(listOf("example grocer", "other shop", "x")).keys)

        val cleared = app.transactions.setCategory(a.id, null, CategorySource.MANUAL)!!
        assertEquals(CategorySource.NONE, cleared.categorySource)
    }

    @Test
    fun `splits must add up and replace the parent category in report rows`() = runBlocking {
        val a = app.transactions.upsert(tx("EXAMPLE SUPERSTORE", 9_000, "2026-04-01"))
        app.transactions.setCategory(a.id, grocery, CategorySource.MANUAL)
        val b = app.transactions.upsert(tx("EXAMPLE DINER", 2_500, "2026-04-02"))

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { app.transactions.setSplits(a.id, listOf(SplitPart(grocery, 1), SplitPart(dental, 2))) }
        }
        app.transactions.setSplits(a.id, listOf(SplitPart(grocery, 1_000), SplitPart(dental, 8_000)))
        app.transactions.setSplits(a.id, listOf(SplitPart(grocery, 6_000, "food"), SplitPart(dental, 3_000)))
        assertEquals(listOf(6_000L, 3_000L), app.transactions.getSplits(a.id).map { it.amountCents })

        val rows = app.transactions.reportRows(LocalDate.parse("2026-04-01"), LocalDate.parse("2026-04-30"))
        assertEquals(3, rows.size)
        val splitRows = rows.filter { it.transactionId == a.id }
        assertEquals(listOf(6_000L, 3_000L), splitRows.map { it.amountCents })
        assertEquals(listOf(grocery, dental), splitRows.map { it.subcategoryId })
        assertEquals(SeedData.categoryId(CategoryKind.EXPENSE, "Health"), splitRows[1].categoryId)
        assertTrue(splitRows.all { it.splitId != null && it.transactionAmountCents == 9_000L })
        val plain = rows.single { it.transactionId == b.id }
        assertNull(plain.splitId)
        assertNull(plain.subcategoryId)
        assertNull(plain.categoryId)

        app.transactions.clearSplits(a.id)
        val after = app.transactions.reportRows(LocalDate.parse("2026-04-01"), LocalDate.parse("2026-04-01"))
        assertEquals(grocery, after.single().subcategoryId)
    }

    @Test
    fun `links attach transactions only while active and can be undone`() = runBlocking {
        val payment = app.transactions.upsert(tx("PAYMENT TO CARD", 50_000, "2026-03-20", chequing))
        val received = app.transactions.upsert(tx("PAYMENT THANK YOU", 50_000, "2026-03-21", visa, Direction.INCOME))
        val ids = listOf(payment.id, received.id)

        val suggestion = app.reconciliation.link(
            LinkType.CARD_PAYMENT, ids, LinkStatus.SUGGESTED, 0.6f, "same amount a day apart", DetectedBy.RULE,
        )
        assertNull(app.transactions.get(payment.id)!!.linkGroupId)
        assertEquals(1, app.reconciliation.observeSuggestedCount().first())
        assertEquals(ids, suggestion.transactionIdList)

        val confirmed = app.reconciliation.confirm(suggestion.id, byUid = "user-1")!!
        assertEquals(LinkStatus.CONFIRMED, confirmed.status)
        assertNotNull(confirmed.resolvedAt)
        assertEquals(suggestion.id, app.transactions.get(received.id)!!.linkGroupId)
        val rows = app.transactions.reportRows(LocalDate.parse("2026-03-01"), LocalDate.parse("2026-03-31"))
        assertTrue(rows.all { it.linkType == LinkType.CARD_PAYMENT && it.linkStatus == LinkStatus.CONFIRMED })

        val undone = app.reconciliation.unlink(suggestion.id)!!
        assertEquals(LinkStatus.UNDONE, undone.status)
        assertNull(app.transactions.get(payment.id)!!.linkGroupId)
        assertTrue(app.transactions.reportRows(LocalDate.parse("2026-03-01"), LocalDate.parse("2026-03-31")).all { it.linkType == null })
        assertEquals(1, app.reconciliation.observeAll().first().size)

        val auto = app.reconciliation.link(LinkType.CARD_PAYMENT, ids, LinkStatus.AUTO_APPLIED, 0.97f, "exact match", DetectedBy.RULE)
        assertEquals(auto.id, app.transactions.get(payment.id)!!.linkGroupId)
        assertEquals(ids.toSet(), app.reconciliation.transactionIdsIn(setOf(LinkStatus.AUTO_APPLIED)))
    }

    @Test
    fun `a link found by code has the same id each time, except next to one that is on record`() = runBlocking {
        val payment = app.transactions.upsert(tx("BILL PAYMENT CARD", 50_000, "2026-03-20", chequing)).id
        val received = app.transactions.upsert(tx("PAYMENT THANK YOU", 50_000, "2026-03-21", visa, Direction.INCOME)).id
        suspend fun found(vararg ids: String) = app.reconciliation.link(
            LinkType.CARD_PAYMENT, ids.toList(), LinkStatus.AUTO_APPLIED, 0.9f, "test", DetectedBy.RULE, detected = true,
        )

        val first = found(received, payment)
        assertEquals(ReconciliationLink.idFor(LinkType.CARD_PAYMENT, listOf(payment, received)), first.id)
        // Deleted along with an import, then found again: the same link is back.
        app.reconciliation.unlink(first.id)
        app.reconciliation.delete(first.id)
        assertEquals(first.id, found(payment, received).id)
        assertEquals(first.id, app.transactions.get(payment)!!.linkGroupId)
        app.reconciliation.unlink(first.id)

        // A payment seen from one side, joined by the other, undone, and seen from one side once more.
        val single = found(payment)
        app.reconciliation.setMembers(single.id, listOf(payment, received), 0.95f, "both sides")
        app.reconciliation.unlink(single.id)
        val again = found(payment)
        assertNotEquals(single.id, again.id)
        assertEquals(LinkStatus.UNDONE, app.reconciliation.get(single.id)!!.status)
        assertEquals(again.id, app.transactions.get(payment)!!.linkGroupId)
    }

    @Test
    fun `secret, exclusion and duplicate lookups`() = runBlocking {
        val gift = app.transactions.upsert(tx("EXAMPLE JEWELLER", 20_000, "2026-03-01"))
        val secret = app.transactions.markSecret(gift.id, "user-1", LocalDate.parse("2026-03-10"))!!
        assertTrue(secret.isSecret)
        assertTrue(app.transactions.secretsDue(LocalDate.parse("2026-03-09")).isEmpty())
        assertEquals(listOf(gift.id), app.transactions.secretsDue(LocalDate.parse("2026-03-10")).map { it.id })
        assertFalse(app.transactions.reveal(gift.id)!!.isSecret)

        val excluded = app.transactions.setExcluded(gift.id, true, ruleId = "rule-1")!!
        assertEquals("rule-1", excluded.excludedByRuleId)
        assertNull(app.transactions.setExcluded(gift.id, false)!!.excludedByRuleId)

        val provisional = app.transactions.upsert(tx("EXAMPLE JEWELLER", 20_000, "2026-03-03").copy(provisional = true))
        val window = LocalDate.parse("2026-02-27") to LocalDate.parse("2026-03-05")
        assertEquals(2, app.transactions.findDuplicateCandidates(visa, 20_000, window.first, window.second).size)
        assertEquals(
            listOf(provisional.id),
            app.transactions.findDuplicateCandidates(visa, 20_000, window.first, window.second, provisional = true).map { it.id },
        )
        assertTrue(app.transactions.findDuplicateCandidates(chequing, 20_000, window.first, window.second).isEmpty())
    }

    @Test
    fun `applyRemote merges per field and reports what is left to push`() = runBlocking {
        // A row that only exists remotely is inserted clean.
        val remoteOnly = tx("REMOTE ONLY SHOP", 700, "2026-03-04").copy(id = "remote-1", updatedAt = 5, fieldClocks = "{}")
        val inserted = app.transactions.applyRemote(remoteOnly)
        assertTrue(inserted.localChanged)
        assertFalse(inserted.merged.dirty)
        assertNotNull(app.transactions.get("remote-1"))

        // Local edit to `note`; the other phone edited `merchant` later and `amountCents` earlier.
        val local = app.transactions.upsert(tx("EXAMPLE DINER", 2_500, "2026-03-10"))
        app.transactions.markClean(listOf(local))
        val edited = app.transactions.setNote(local.id, "lunch")!!
        val localClocks = FieldClocks.parse(edited.fieldClocks)

        val other = com.publabs.bigspender.domain.sync.HlcClock("other-phone", { edited.updatedAt + 60_000 })
        val remoteClocks = FieldClocks.parse(local.fieldClocks) + mapOf("merchant" to other.now())
        val remote = local.copy(
            merchant = "Example Diner & Bar",
            amountCents = 2_500,
            fieldClocks = FieldClocks.toJson(remoteClocks),
            updatedAt = edited.updatedAt + 60_000,
        )
        val result = app.transactions.applyRemote(remote)
        assertTrue(result.localChanged)
        assertTrue(result.remoteNeedsUpdate)
        assertEquals("Example Diner & Bar", result.merged.merchant)
        assertEquals("lunch", result.merged.note)
        assertTrue(result.merged.dirty)
        assertEquals(localClocks.getValue("note"), FieldClocks.parse(result.merged.fieldClocks).getValue("note"))
        assertEquals(result.merged, app.transactions.getRaw(local.id))

        // The local clock has moved past the remote timestamp it saw.
        assertTrue(app.hlcClock.now() > remoteClocks.getValue("merchant"))

        // Applying the fully merged row back (as the other phone would echo it) settles everything.
        val echoed = app.transactions.applyRemoteJson(app.transactions.encode(result.merged))
        assertFalse(echoed.localChanged)
        assertFalse(echoed.remoteNeedsUpdate)
        assertTrue(app.transactions.getDirty().none { it.id == local.id })

        // A remote tombstone removes the row from reads.
        val deleteClock = other.now()
        val tombstone = result.merged.copy(
            deleted = true,
            fieldClocks = FieldClocks.toJson(FieldClocks.parse(result.merged.fieldClocks) + ("deleted" to deleteClock)),
        )
        app.transactions.applyRemote(listOf(tombstone))
        assertNull(app.transactions.get(local.id))
    }

    @Test
    fun `independently seeded phones merge without churn`() = runBlocking {
        // The "other phone" seeded the same deterministic rows; one budget was then edited there.
        val seeded = app.subcategories.getRaw(grocery)!!
        val untouched = app.subcategories.applyRemote(seeded.copy(dirty = false))
        assertFalse(untouched.localChanged)
        assertFalse(untouched.remoteNeedsUpdate)
        assertFalse(app.subcategories.getRaw(grocery)!!.dirty)

        val other = com.publabs.bigspender.domain.sync.HlcClock("other-phone", { 1_800_000_000_000 })
        val remote: Subcategory = seeded.copy(
            monthlyBudgetCents = 95_000,
            fieldClocks = FieldClocks.toJson(mapOf("monthlyBudgetCents" to other.now())),
        )
        val merged = app.subcategories.applyRemote(remote)
        assertTrue(merged.localChanged)
        assertFalse(merged.remoteNeedsUpdate)
        assertEquals(95_000L, app.subcategories.get(grocery)!!.monthlyBudgetCents)
        assertEquals(46, app.subcategories.getAll().size)
    }

    @Test
    fun `settings default until saved, then persist`() = runBlocking {
        assertNull(app.settings.get().claudeApiKey)
        assertTrue(app.settings.getDirty().isEmpty())
        app.settings.setClaudeApiKey("  test-key  ")
        assertEquals("test-key", app.settings.observe().first().claudeApiKey)
        val saved = app.settings.save { it.copy(claudeModelFast = "model-x") }
        assertEquals("test-key", saved.claudeApiKey)
        assertEquals("model-x", app.settings.get().claudeModelFast)
        assertEquals(1, app.settings.getDirty().size)
    }

    @Test
    fun `the first save of the settings claims only what it sets`() = runBlocking {
        // A phone that has not joined the household yet must not claim that there is no Claude key.
        app.settings.save { it }
        assertNull(app.settings.getRaw(HouseholdSettings.ID))
        app.settings.save { it.copy(extras = "{\"some\":\"setting\"}") }
        assertEquals(setOf("extras", "extras.some"), FieldClocks.parse(app.settings.getRaw(HouseholdSettings.ID)!!.fieldClocks).keys)
    }

    @Test
    fun `local-only tables store import batches, notifications and chat`() = runBlocking {
        val staged = com.publabs.bigspender.data.entity.StagedTransaction(
            batchId = "",
            date = LocalDate.parse("2026-03-02"),
            amountCents = 1_234,
            direction = Direction.EXPENSE,
            rawDescription = "EXAMPLE SHOP",
        )
        val batch = app.imports.createBatch(
            com.publabs.bigspender.data.model.SourceType.SCREENSHOT, "test batch", listOf(staged, staged.copy(id = "s2")),
        )
        assertEquals(2, app.imports.getStaged(batch.id).size)
        assertEquals(com.publabs.bigspender.data.model.BatchStatus.STAGED, app.imports.getBatch(batch.id)!!.status)
        app.imports.setBatchStatus(batch.id, com.publabs.bigspender.data.model.BatchStatus.COMMITTED)
        assertEquals(1, app.imports.observeBatches(com.publabs.bigspender.data.model.BatchStatus.COMMITTED).first().size)
        app.imports.deleteBatch(batch.id)
        assertTrue(app.imports.getStaged(batch.id).isEmpty())

        app.chat.append(com.publabs.bigspender.data.model.ChatRole.USER, "How much on groceries?")
        app.chat.append(com.publabs.bigspender.data.model.ChatRole.ASSISTANT, "Not much yet.")
        assertEquals(2, app.chat.getRecent().size)

        app.notifications.save(
            com.publabs.bigspender.data.entity.CapturedNotification(
                packageName = "com.example.bank", title = "Purchase", text = "You spent 1.00", postedAt = 1,
            ),
        )
        assertEquals(1, app.notifications.getUnparsed().size)
    }
}
