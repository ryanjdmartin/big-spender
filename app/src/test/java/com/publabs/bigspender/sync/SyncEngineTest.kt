package com.publabs.bigspender.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.publabs.bigspender.data.entity.MerchantMapping
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.DetectedBy
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkStatus
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.data.model.MappingSource
import com.publabs.bigspender.data.repo.SplitPart
import com.publabs.bigspender.data.seed.SeedData
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Two simulated phones (each with its own in-memory Room database and HLC clock) syncing through
 * [FakeRemoteBackend]. Phone A belongs to user "uid-a", phone B to "uid-b". All data is invented.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SyncEngineTest {

    private val time = AtomicLong(1_765_000_000_000L)
    private var today: LocalDate = LocalDate.of(2026, 3, 1)
    private lateinit var backend: FakeRemoteBackend
    private lateinit var a: TestDevice
    private lateinit var b: TestDevice

    private val grocery = SeedData.subcategoryId(CategoryKind.EXPENSE, "Food", "Grocery")
    private val restaurant = SeedData.subcategoryId(CategoryKind.EXPENSE, "Food", "Restaurant")
    private val visa = SeedData.accountId("cibc-visa")

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        backend = FakeRemoteBackend()
        a = TestDevice(context, backend, "uid-a", "nodeA", time::get) { today }
        b = TestDevice(context, backend, "uid-b", "nodeB", time::get) { today }
    }

    @After
    fun tearDown() {
        a.close()
        b.close()
    }

    /** Moves both phones' wall clocks forward, so the next edit is unambiguously later. */
    private fun tick(ms: Long = 1_000) {
        time.addAndGet(ms)
    }

    private fun purchase(merchant: String = "CORNER MARKET", cents: Long = 4_250) = Transaction(
        accountId = visa,
        date = LocalDate.parse("2026-02-10"),
        amountCents = cents,
        direction = Direction.EXPENSE,
        rawDescription = "$merchant #123",
        merchant = merchant,
        normalizedMerchant = merchant,
    )

    /** A, then B, then A again: enough for every edit made before the call to reach both phones. */
    private suspend fun syncBoth() {
        a.sync()
        b.sync()
        a.sync()
    }

    // ---- first sync ------------------------------------------------------------------------------

    @Test
    fun `identical seeds on two phones merge without duplicates or rewrites`() = runBlocking {
        assertTrue(a.seeder.seedIfEmpty())
        assertTrue(b.seeder.seedIfEmpty())
        val categories = a.categories.getAll().size
        val subcategories = a.subcategories.getAll().size
        assertTrue(a.dirtyCount() > 0)

        a.sync()
        val writesAfterA = backend.writeCount
        assertEquals(4, backend.shared("accounts").size)
        assertEquals(categories, backend.shared("categories").size)
        assertEquals(subcategories, backend.shared("subcategories").size)

        b.sync()
        assertEquals("B's identical rows need no server write", writesAfterA, backend.writeCount)
        a.sync()
        assertEquals(writesAfterA, backend.writeCount)

        for (device in listOf(a, b)) {
            assertEquals(4, device.accounts.getAll().size)
            assertEquals(categories, device.categories.getAll().size)
            assertEquals(subcategories, device.subcategories.getAll().size)
            assertEquals(0, device.dirtyCount())
        }
        assertEquals(4, backend.shared("accounts").size)
        assertEquals(SyncState.Idle::class, a.engine.state.value::class)
    }

    @Test
    fun `a seed row edited on one phone before the first sync wins over the untouched seed`() = runBlocking {
        a.seeder.seedIfEmpty()
        b.seeder.seedIfEmpty()
        b.subcategories.update(grocery) { it.copy(monthlyBudgetCents = 91_100) }

        a.sync()
        b.sync()
        a.sync()

        assertEquals(91_100L, a.subcategories.get(grocery)?.monthlyBudgetCents)
        assertEquals(91_100L, b.subcategories.get(grocery)?.monthlyBudgetCents)
        assertEquals(a.subcategories.getAll().size, backend.shared("subcategories").size)
    }

    // ---- merge -----------------------------------------------------------------------------------

    @Test
    fun `edits to different fields of the same row both survive`() = runBlocking {
        val id = a.transactions.upsert(purchase()).id
        syncBoth()
        assertNotNull(b.transactions.get(id))

        tick()
        a.transactions.setNote(id, "birthday dinner")
        tick()
        b.transactions.setCategory(id, restaurant, CategorySource.MANUAL, learn = false)
        syncBoth()

        for (device in listOf(a, b)) {
            val row = device.transactions.get(id)!!
            assertEquals("birthday dinner", row.note)
            assertEquals(restaurant, row.subcategoryId)
            assertEquals(CategorySource.MANUAL, row.categorySource)
            assertEquals(0, device.dirtyCount())
        }
    }

    @Test
    fun `same field edited on both phones keeps the later edit whichever phone syncs first`() = runBlocking {
        val first = a.transactions.upsert(purchase()).id
        val second = a.transactions.upsert(purchase("BOOK STORE", 1_999)).id
        syncBoth()

        tick()
        a.transactions.setNote(first, "from A (older)")
        b.transactions.setNote(second, "from B (older)")
        tick()
        b.transactions.setNote(first, "from B (newer)")
        a.transactions.setNote(second, "from A (newer)")

        // The phone holding the older value of `first` syncs first, and the one holding the
        // newer value of `second` syncs first too.
        syncBoth()

        for (device in listOf(a, b)) {
            assertEquals("from B (newer)", device.transactions.get(first)?.note)
            assertEquals("from A (newer)", device.transactions.get(second)?.note)
        }
        assertTrue(backend.shared("transactions").getValue(first).toString().contains("from B (newer)"))
    }

    @Test
    fun `a delete propagates as a tombstone`() = runBlocking {
        val id = a.transactions.upsert(purchase()).id
        syncBoth()
        assertNotNull(b.transactions.get(id))

        tick()
        assertTrue(a.transactions.delete(id))
        syncBoth()

        assertNull(b.transactions.get(id))
        assertEquals(true, b.transactions.getRaw(id)?.deleted)
        assertTrue(backend.shared("transactions").getValue(id).toString().contains("\"deleted\":true"))
    }

    // ---- secret gifts ----------------------------------------------------------------------------

    @Test
    fun `a transaction made secret leaves the shared collection and the partner's phone, and returns on reveal`() =
        runBlocking {
            val id = a.transactions.upsert(purchase("SPARKLE JEWELLERS", 98_765)).id
            a.transactions.setSplits(id, listOf(SplitPart(grocery, 90_000, "necklace"), SplitPart(restaurant, 8_765)))
            syncBoth()
            assertNotNull(b.transactions.get(id))
            assertEquals(2, b.transactions.getSplits(id).size)
            assertTrue(backend.sharedDump().contains("SPARKLE"))

            tick()
            a.transactions.markSecret(id, a.uid)
            a.sync()

            // Server: only a bare stub is shared; the details are in A's private collection.
            val stub = backend.shared("transactions").getValue(id)
            assertEquals(setOf("id", "secretStub", "secretOwnerUid", "updatedAt"), stub.keys)
            val dump = backend.sharedDump()
            assertFalse(dump.contains("SPARKLE"))
            assertFalse(dump.contains("\"amountCents\":98765"))
            assertFalse(dump.contains("necklace"))
            assertFalse(dump.contains("\"amountCents\":90000"))
            assertTrue(backend.private(a.uid, "transactions").getValue(id).toString().contains("SPARKLE"))
            assertEquals(2, backend.private(a.uid, "transaction_splits").size)
            assertTrue(backend.private(b.uid, "transactions").isEmpty())

            // Partner: the row and its splits are gone from the database, not just hidden.
            b.sync()
            assertNull(b.transactions.getRaw(id))
            assertTrue(b.splits.getForTransaction(id).isEmpty())
            assertEquals(0, b.dirtyCount())
            // Owner still has everything.
            assertEquals(a.uid, a.transactions.get(id)?.secretOwnerUid)
            assertEquals(2, a.transactions.getSplits(id).size)

            // Edits while secret stay private.
            tick()
            a.transactions.setNote(id, "for the anniversary")
            syncBoth()
            assertFalse(backend.sharedDump().contains("anniversary"))
            assertNull(b.transactions.getRaw(id))

            // Reveal: back in the shared collection, out of the private one, and on B's phone.
            tick()
            a.transactions.reveal(id)
            syncBoth()
            assertTrue(backend.private(a.uid, "transactions").isEmpty())
            assertTrue(backend.private(a.uid, "transaction_splits").isEmpty())
            val revealed = b.transactions.get(id)!!
            assertNull(revealed.secretOwnerUid)
            assertEquals("for the anniversary", revealed.note)
            assertEquals(98_765L, revealed.amountCents)
            assertEquals(2, b.transactions.getSplits(id).size)
            assertEquals(0, a.dirtyCount())
            assertEquals(0, b.dirtyCount())
        }

    @Test
    fun `a transaction that is secret from the start never touches the shared collection`() = runBlocking {
        a.seeder.seedIfEmpty()
        b.seeder.seedIfEmpty()
        val id = a.transactions.upsert(purchase("SPARKLE JEWELLERS", 98_765).copy(secretOwnerUid = a.uid)).id
        val other = a.transactions.upsert(purchase("CORNER MARKET", 1_200)).id
        // Categorising by hand teaches the merchant index, and a link's reason quotes the amount:
        // both would give the gift away.
        a.transactions.setCategory(id, grocery, CategorySource.MANUAL)
        a.reconciliation.link(
            LinkType.REIMBURSEMENT, listOf(id, other), LinkStatus.SUGGESTED, 0.5f,
            "Refund of 987.65 from SPARKLE JEWELLERS", DetectedBy.RULE,
        )
        syncBoth()

        assertFalse(backend.shared("transactions").containsKey(id))
        assertTrue(backend.shared("transactions").containsKey(other))
        assertFalse(backend.sharedDump().contains("SPARKLE"))
        assertTrue(backend.shared("merchant_mappings").isEmpty())
        assertTrue(backend.shared("reconciliation_links").isEmpty())
        assertNull(b.transactions.getRaw(id))
        assertNull(b.merchantMappings.lookup("SPARKLE JEWELLERS"))
        assertTrue(backend.private(a.uid, "transactions").containsKey(id))

        tick()
        a.transactions.reveal(id)
        syncBoth()

        assertNotNull(b.transactions.get(id))
        assertEquals(grocery, b.merchantMappings.lookup("SPARKLE JEWELLERS")?.subcategoryId)
        assertEquals(1, b.reconciliation.getAll().size)
        assertEquals(0, a.dirtyCount())
    }

    private val stubKeys = setOf("id", "secretStub", "secretOwnerUid", "updatedAt")
    private val sparkleLesson = MerchantMapping.idFor("SPARKLE JEWELLERS")

    /** A purchase on A, filed by hand, which teaches the merchant index. */
    private suspend fun giftOnA(): String {
        val id = a.transactions.upsert(purchase("SPARKLE JEWELLERS", 98_765)).id
        a.transactions.setCategory(id, grocery, CategorySource.MANUAL)
        return id
    }

    @Test
    fun `the lesson and the link of a gift that is hidden later are taken back, and return on reveal`() = runBlocking {
        val id = giftOnA()
        val other = a.transactions.upsert(purchase("CORNER MARKET", 1_200)).id
        val link = a.reconciliation.link(
            LinkType.REIMBURSEMENT, listOf(id, other), LinkStatus.SUGGESTED, 0.5f,
            "Refund of 987.65 from SPARKLE JEWELLERS", DetectedBy.RULE,
        ).id
        syncBoth()
        assertNotNull(b.merchantMappings.getRaw(sparkleLesson))
        assertNotNull(b.reconciliation.getRaw(link))

        tick()
        a.transactions.markSecret(id, a.uid)
        a.sync()
        assertEquals(stubKeys, backend.shared("merchant_mappings").getValue(sparkleLesson).keys)
        assertEquals(stubKeys, backend.shared("reconciliation_links").getValue(link).keys)
        assertFalse(backend.sharedDump().contains("SPARKLE"))

        // Gone from the partner's database, not just from the screen. The owner keeps both.
        b.sync()
        assertNull(b.merchantMappings.getRaw(sparkleLesson))
        assertNull(b.reconciliation.getRaw(link))
        assertNotNull(b.transactions.get(other))
        assertEquals(0, b.dirtyCount())
        assertEquals(grocery, a.merchantMappings.lookup("SPARKLE JEWELLERS")?.subcategoryId)
        assertNotNull(a.reconciliation.get(link))
        val writes = backend.writeCount
        syncBoth()
        assertEquals("nothing left to take back", writes, backend.writeCount)

        tick()
        a.transactions.reveal(id)
        syncBoth()
        assertEquals(grocery, b.merchantMappings.lookup("SPARKLE JEWELLERS")?.subcategoryId)
        assertEquals("Refund of 987.65 from SPARKLE JEWELLERS", b.reconciliation.get(link)?.reason)
        assertEquals(0, a.dirtyCount())
        assertEquals(0, b.dirtyCount())
    }

    @Test
    fun `forgetting the merchant of a hidden gift, or deleting the gift, does not bring its name out`() = runBlocking {
        val id = giftOnA()
        syncBoth()
        tick()
        a.transactions.markSecret(id, a.uid)
        syncBoth()

        tick()
        a.merchantMappings.forget("SPARKLE JEWELLERS")
        syncBoth()
        assertFalse(backend.sharedDump().contains("SPARKLE"))
        tick()
        a.transactions.delete(id)
        syncBoth()
        assertFalse(backend.sharedDump().contains("SPARKLE"))
        assertNull(b.merchantMappings.getRaw(sparkleLesson))
        assertNull(b.transactions.getRaw(id))
    }

    @Test
    fun `a lesson about a shop with purchases in the open stays shared, or is shared again`() = runBlocking {
        val open = a.transactions.upsert(purchase("CORNER MARKET", 1_200)).id
        a.transactions.setCategory(open, grocery, CategorySource.MANUAL)
        val hidden = a.transactions.upsert(purchase("CORNER MARKET", 9_900)).id
        val gift = giftOnA()
        syncBoth()
        tick()
        a.transactions.markSecret(hidden, a.uid)
        a.transactions.markSecret(gift, a.uid)
        syncBoth()
        assertEquals(grocery, b.merchantMappings.lookup("CORNER MARKET")?.subcategoryId)
        assertNull(b.merchantMappings.lookup("SPARKLE JEWELLERS"))

        // The partner then shops at the jeweller's too. What B learned from that is not lost to A's stub.
        tick()
        val own = b.transactions.upsert(purchase("SPARKLE JEWELLERS", 5_000)).id
        b.transactions.setCategory(own, restaurant, CategorySource.MANUAL)
        b.sync()
        assertEquals(restaurant, b.merchantMappings.lookup("SPARKLE JEWELLERS")?.subcategoryId)
        syncBoth()
        syncBoth()
        for (device in listOf(a, b)) {
            assertEquals(restaurant, device.merchantMappings.lookup("SPARKLE JEWELLERS")?.subcategoryId)
            assertNotNull(device.transactions.get(own))
        }
        assertNull(b.transactions.getRaw(gift))
        assertFalse(backend.sharedDump().contains("\"amountCents\":98765"))
        assertEquals(0, a.dirtyCount())
        assertEquals(0, b.dirtyCount())
    }

    @Test
    fun `a lesson the partner had not synced yet is taken back as well`() = runBlocking {
        val id = a.transactions.upsert(purchase("SPARKLE JEWELLERS")).id
        syncBoth()
        tick()
        b.transactions.setCategory(id, grocery, CategorySource.MANUAL) // on B, offline
        tick()
        a.transactions.markSecret(id, a.uid)
        a.sync()

        b.sync() // uploads the lesson before it learns that the row is hidden
        assertNull(b.transactions.getRaw(id))
        a.sync()
        assertFalse(backend.sharedDump().contains("SPARKLE"))
        b.sync()
        assertNull(b.merchantMappings.getRaw(sparkleLesson))
        assertEquals(0, b.dirtyCount())
        assertEquals("B's lesson is kept for later", grocery, a.merchantMappings.lookup("SPARKLE JEWELLERS")?.subcategoryId)
    }

    @Test
    fun `what the partner had just changed about a lesson is kept when it is taken back`() = runBlocking {
        val id = giftOnA()
        syncBoth()
        tick()
        b.merchantMappings.learn("SPARKLE JEWELLERS", restaurant, MappingSource.MANUAL)
        b.sync()
        tick()
        a.transactions.markSecret(id, a.uid)
        a.sync() // pushes before it pulls
        assertFalse(backend.sharedDump().contains("SPARKLE"))
        assertEquals(restaurant, a.merchantMappings.lookup("SPARKLE JEWELLERS")?.subcategoryId)
        tick()
        a.transactions.reveal(id)
        syncBoth()
        assertEquals(restaurant, b.merchantMappings.lookup("SPARKLE JEWELLERS")?.subcategoryId)
    }

    @Test
    fun `a new merchant without a purchase in the open waits while something is hidden`() = runBlocking {
        a.merchantMappings.learn("OLD SHOP", grocery, MappingSource.MANUAL)
        syncBoth()
        tick()
        val id = giftOnA()
        a.transactions.markSecret(id, a.uid)
        a.merchantMappings.learn("OLD SHOP", restaurant, MappingSource.MANUAL) // no news, so it does not wait
        // Claude names the shop of a statement row that is still being reviewed, the way the statement does.
        a.merchantMappings.learn("SPARKLE JEWELLERS TORONTO", grocery, MappingSource.AI)
        syncBoth()
        assertFalse(backend.sharedDump().contains("SPARKLE"))

        // The statement then gives the gift that name. Neither name is the partner's business.
        tick()
        a.transactions.update(id) { it.copy(normalizedMerchant = "SPARKLE JEWELLERS TORONTO") }
        syncBoth()
        assertFalse(backend.sharedDump().contains("SPARKLE"))
        assertEquals(mapOf("OLD SHOP" to restaurant), b.merchantMappings.getAll().associate { it.normalizedMerchant to it.subcategoryId })
        val writes = backend.writeCount
        syncBoth()
        assertEquals("nothing left to hold back", writes, backend.writeCount)

        // A merchant with a purchase in the open does not wait.
        tick()
        val open = a.transactions.upsert(purchase("CORNER MARKET", 1_200)).id
        a.transactions.setCategory(open, grocery, CategorySource.MANUAL)
        syncBoth()
        assertEquals(setOf("CORNER MARKET", "OLD SHOP"), b.merchantMappings.getAll().map { it.normalizedMerchant }.toSet())

        tick()
        a.transactions.reveal(id)
        syncBoth()
        assertEquals(
            setOf("CORNER MARKET", "OLD SHOP", "SPARKLE JEWELLERS", "SPARKLE JEWELLERS TORONTO"),
            b.merchantMappings.getAll().map { it.normalizedMerchant }.toSet(),
        )
        assertEquals(0, a.dirtyCount())
        assertTrue(backend.private(a.uid, "merchant_mappings").isEmpty())
    }

    @Test
    fun `hiding one purchase does not take the lesson away from the partner when another follows`() = runBlocking {
        val id = giftOnA()
        syncBoth()
        tick()
        a.transactions.markSecret(id, a.uid)
        val next = a.transactions.upsert(purchase("SPARKLE JEWELLERS", 1_500)).id // before B syncs again
        syncBoth()
        assertNull(b.transactions.getRaw(id))
        assertNotNull(b.transactions.get(next))
        assertEquals(grocery, b.merchantMappings.lookup("SPARKLE JEWELLERS")?.subcategoryId)
    }

    @Test
    fun `a shop where both have hidden something is shared again after one reveal`() = runBlocking {
        val gift = giftOnA()
        val other = b.transactions.upsert(purchase("SPARKLE JEWELLERS", 1_500)).id
        syncBoth()
        tick()
        a.transactions.markSecret(gift, a.uid)
        syncBoth()
        assertNotNull("B's purchase is in the open", b.merchantMappings.lookup("SPARKLE JEWELLERS"))
        tick()
        b.transactions.markSecret(other, b.uid)
        b.sync()
        syncBoth()
        assertFalse(backend.sharedDump().contains("SPARKLE"))
        for (phone in listOf(a, b)) {
            assertNotNull(phone.merchantMappings.lookup("SPARKLE JEWELLERS"))
            assertTrue(backend.private(phone.uid, "merchant_mappings").containsKey(sparkleLesson))
        }

        tick()
        a.transactions.reveal(gift) // the stub is B's
        syncBoth()
        syncBoth()
        assertEquals(grocery, SyncDocs.string(backend.shared("merchant_mappings").getValue(sparkleLesson), "subcategoryId"))
        assertFalse(backend.shared("transactions").getValue(other).toString().contains("SPARKLE"))
        for (phone in listOf(a, b)) {
            assertEquals(grocery, phone.merchantMappings.lookup("SPARKLE JEWELLERS")?.subcategoryId)
            assertEquals(0, phone.dirtyCount())
        }
    }

    @Test
    fun `a new phone of the owner gets back what belongs to a hidden gift`() = runBlocking {
        val id = giftOnA()
        val other = a.transactions.upsert(purchase("CORNER MARKET", 1_200)).id
        val link = a.reconciliation.link(
            LinkType.REIMBURSEMENT, listOf(id, other), LinkStatus.AUTO_APPLIED, 0.9f,
            "Refund of 987.65 from SPARKLE JEWELLERS", DetectedBy.RULE,
        ).id
        syncBoth()
        tick()
        a.transactions.markSecret(id, a.uid)
        syncBoth()

        val context = ApplicationProvider.getApplicationContext<Context>()
        val replacement = TestDevice(context, backend, a.uid, "nodeC", time::get) { today }
        try {
            replacement.sync()
            assertEquals(a.uid, replacement.transactions.get(id)?.secretOwnerUid)
            assertEquals(grocery, replacement.merchantMappings.lookup("SPARKLE JEWELLERS")?.subcategoryId)
            assertEquals(link, replacement.reconciliation.get(link)?.id)
            assertFalse(backend.sharedDump().contains("SPARKLE"))

            tick()
            replacement.transactions.reveal(id)
            replacement.sync()
            b.sync()
            assertEquals(grocery, b.merchantMappings.lookup("SPARKLE JEWELLERS")?.subcategoryId)
            assertEquals(LinkStatus.AUTO_APPLIED, b.reconciliation.get(link)?.status)
            for (collection in listOf("merchant_mappings", "reconciliation_links")) {
                assertTrue(backend.private(a.uid, collection).isEmpty())
            }
        } finally {
            replacement.close()
        }
    }

    @Test
    fun `what an older build left on the server about a hidden gift is cleaned up`() = runBlocking {
        val id = giftOnA()
        syncBoth()
        val document = backend.shared("merchant_mappings").getValue(sparkleLesson)
        tick()
        a.transactions.markSecret(id, a.uid)
        syncBoth()

        // Builds up to 13 left the document alone, and merge their own copy back into a stub.
        val stub = backend.shared("merchant_mappings").getValue(sparkleLesson)
        for (left in listOf(document, JsonObject(document + stub))) {
            backend.store(b.uid, "older-build").transact {
                TxResult(mapOf(DocRef(RemoteCollection(RemoteScope.SHARED, "merchant_mappings"), sparkleLesson) to left), Unit)
            }
            assertTrue(backend.sharedDump().contains("SPARKLE"))
            a.sync()
            assertEquals(stubKeys, backend.shared("merchant_mappings").getValue(sparkleLesson).keys)
            b.sync()
            assertNull(b.merchantMappings.getRaw(sparkleLesson))
        }
    }

    @Test
    fun `running engines take a hidden gift's shop back as well`() = runBlocking {
        a.engine.start()
        b.engine.start()
        val id = giftOnA()
        a.engine.notifyLocalChange()
        eventually { b.transactions.get(id) != null && b.merchantMappings.getRaw(sparkleLesson) != null }

        tick()
        a.transactions.markSecret(id, a.uid)
        a.engine.notifyLocalChange()
        eventually { b.transactions.getRaw(id) == null && b.merchantMappings.getRaw(sparkleLesson) == null }

        // The owner files it elsewhere, and a statement gives it another name.
        tick()
        fun kept() = backend.private(a.uid, "merchant_mappings")
        a.merchantMappings.learn("SPARKLE JEWELLERS", restaurant, MappingSource.MANUAL)
        a.merchantMappings.learn("SPARKLE JEWELLERS TORONTO", restaurant, MappingSource.AI)
        a.engine.notifyLocalChange()
        eventually { kept()[sparkleLesson]?.let { SyncDocs.string(it, "subcategoryId") } == restaurant }
        a.transactions.update(id) { it.copy(normalizedMerchant = "SPARKLE JEWELLERS TORONTO") }
        a.engine.notifyLocalChange()
        eventually { kept().containsKey(MerchantMapping.idFor("SPARKLE JEWELLERS TORONTO")) }
        assertFalse(backend.sharedDump().contains("SPARKLE"))

        tick()
        a.transactions.reveal(id)
        a.engine.notifyLocalChange()
        eventually { b.transactions.get(id) != null && b.merchantMappings.lookup("SPARKLE JEWELLERS")?.subcategoryId == restaurant }
    }

    @Test
    fun `running engines take back what the partner's phone says about a hidden gift's shop`() = runBlocking {
        val id = giftOnA()
        a.transactions.markSecret(id, a.uid) // never shared, so there is no stub to stop the partner's phone
        a.engine.start()
        b.engine.start()
        eventually { backend.private(a.uid, "merchant_mappings").containsKey(sparkleLesson) }
        delay(200) // for the last push of the start: from here on only what A receives can make it push
        assertTrue(backend.shared("merchant_mappings").isEmpty())

        tick()
        b.merchantMappings.learn("SPARKLE JEWELLERS", grocery, MappingSource.AI) // for a row still being reviewed
        b.engine.notifyLocalChange()
        eventually {
            backend.shared("merchant_mappings")[sparkleLesson]?.keys == stubKeys && b.merchantMappings.getRaw(sparkleLesson) == null
        }
    }

    @Test
    fun `a secret gift is revealed by its owner's phone once the reveal date arrives`() = runBlocking {
        val id = a.transactions.upsert(purchase("SPARKLE JEWELLERS")).id
        a.transactions.markSecret(id, a.uid, revealDate = LocalDate.of(2026, 3, 14))
        syncBoth()
        assertNull(b.transactions.getRaw(id))

        today = LocalDate.of(2026, 3, 13)
        syncBoth()
        assertNull(b.transactions.getRaw(id))

        today = LocalDate.of(2026, 3, 14)
        tick()
        b.sync() // the partner's phone cannot reveal it
        assertNull(b.transactions.getRaw(id))
        syncBoth()
        assertNull(a.transactions.get(id)?.secretOwnerUid)
        assertNotNull(b.transactions.get(id))
    }

    @Test
    fun `the partner's unsynced edit cannot bring a hidden row back`() = runBlocking {
        val id = a.transactions.upsert(purchase("SPARKLE JEWELLERS")).id
        syncBoth()

        tick()
        b.transactions.setNote(id, "what is this?") // B edits while A hides it
        tick()
        a.transactions.markSecret(id, a.uid)
        a.sync()
        b.sync()

        assertNull(b.transactions.getRaw(id))
        assertEquals(0, b.dirtyCount())
        assertEquals(setOf("id", "secretStub", "secretOwnerUid", "updatedAt"), backend.shared("transactions").getValue(id).keys)
        assertFalse(backend.sharedDump().contains("SPARKLE"))
    }

    @Test
    fun `the partner's edit that reached the server first is kept inside the secret row`() = runBlocking {
        val id = a.transactions.upsert(purchase("SPARKLE JEWELLERS")).id
        syncBoth()

        tick()
        b.transactions.setCategory(id, restaurant, CategorySource.MANUAL, learn = false)
        b.sync()
        tick()
        a.transactions.markSecret(id, a.uid)
        syncBoth()

        assertEquals(restaurant, a.transactions.get(id)?.subcategoryId)
        assertEquals(a.uid, a.transactions.get(id)?.secretOwnerUid)
        assertNull(b.transactions.getRaw(id))
        assertFalse(backend.sharedDump().contains("SPARKLE"))
    }

    @Test
    fun `a phone never uploads a row that is someone else's secret`() = runBlocking {
        // Cannot arise through the app (markSecret is always called with the signed-in uid), but
        // the engine must hold the line anyway.
        val id = b.transactions.upsert(purchase("SPARKLE JEWELLERS").copy(secretOwnerUid = a.uid)).id
        b.sync()
        assertFalse(backend.shared("transactions").containsKey(id))
        assertTrue(backend.private(b.uid, "transactions").isEmpty())
        assertFalse(backend.sharedDump().contains("SPARKLE"))
    }

    // ---- engine behaviour ------------------------------------------------------------------------

    @Test
    fun `running engines pick up each other's changes through the listeners`() = runBlocking {
        a.engine.start()
        b.engine.start()
        val id = a.transactions.upsert(purchase()).id
        a.engine.notifyLocalChange()
        eventually { b.transactions.get(id) != null }

        tick()
        b.transactions.setNote(id, "seen on B")
        b.engine.notifyLocalChange()
        eventually { a.transactions.get(id)?.note == "seen on B" }
        eventually { a.dirtyCount() == 0 && b.dirtyCount() == 0 }
        eventually { a.engine.state.value is SyncState.Idle && b.engine.state.value is SyncState.Idle }
        assertNotNull((a.engine.state.value as SyncState.Idle).lastSyncAt)
    }

    @Test
    fun `a failed push reports an error, keeps the rows dirty and recovers`() = runBlocking {
        val id = a.transactions.upsert(purchase()).id
        backend.offline = true
        a.engine.syncNow()
        assertTrue(a.engine.state.value is SyncState.Error)
        assertEquals(1, a.dirtyCount())

        // A running engine retries by itself once the server is reachable again.
        a.engine.start()
        a.engine.notifyLocalChange()
        delay(150)
        assertEquals(1, a.dirtyCount())
        backend.offline = false
        eventually { a.dirtyCount() == 0 }
        eventually { a.engine.state.value is SyncState.Idle }
        assertTrue(backend.shared("transactions").containsKey(id))
    }

    @Test
    fun `ending the session disables sync and keeps local data`() = runBlocking {
        val id = a.transactions.upsert(purchase()).id
        a.engine.start()
        a.engine.notifyLocalChange()
        eventually { a.dirtyCount() == 0 }

        a.session.value = null // sign-out, or leaving the household
        eventually { a.engine.state.value == SyncState.Disabled }
        assertNotNull(a.transactions.get(id))

        val offlineEdit = a.transactions.upsert(purchase("BOOK STORE")).id
        a.engine.syncNow() // no session: nothing happens
        assertFalse(backend.shared("transactions").containsKey(offlineEdit))
        assertEquals(1, a.dirtyCount())
    }

    @Test
    fun `joining a different household uploads rows that were already synced elsewhere`() = runBlocking {
        val id = a.transactions.upsert(purchase()).id
        a.sync()
        assertEquals(0, a.dirtyCount())

        val other = FakeRemoteBackend()
        a.session.value = SyncSession(a.uid, "household-2", other.store(a.uid, a.node))
        a.sync()

        assertTrue(other.shared("transactions").containsKey(id))
        assertEquals(0, a.dirtyCount())
    }

    private suspend fun eventually(condition: suspend () -> Boolean) {
        withTimeout(10_000) {
            while (!condition()) delay(25)
        }
    }
}
