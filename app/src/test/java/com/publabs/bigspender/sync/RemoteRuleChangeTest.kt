package com.publabs.bigspender.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.publabs.bigspender.data.entity.CategoryRule
import com.publabs.bigspender.data.entity.ExclusionRule
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.seed.SeedData
import com.publabs.bigspender.domain.categorize.MerchantNormalizer
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rules arriving from the other phone are re-run over local transactions ([RemoteChangeReactor]),
 * and two phones doing that to each other settle instead of ping-ponging. Same two simulated
 * phones and fake server as [SyncEngineTest]; the reactors are run by hand after each sync.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RemoteRuleChangeTest {

    private val time = AtomicLong(1_765_000_000_000L)
    private lateinit var backend: FakeRemoteBackend
    private lateinit var a: TestDevice
    private lateinit var b: TestDevice

    private val grocery = SeedData.subcategoryId(CategoryKind.EXPENSE, "Food", "Grocery")
    private val restaurant = SeedData.subcategoryId(CategoryKind.EXPENSE, "Food", "Restaurant")
    private val chequing = SeedData.accountId("td-chequing")

    @Before
    fun setUp() = runBlocking<Unit> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        backend = FakeRemoteBackend()
        a = TestDevice(context, backend, "uid-a", "nodeA", time::get)
        b = TestDevice(context, backend, "uid-b", "nodeB", time::get)
        a.seeder.seedIfEmpty()
        b.seeder.seedIfEmpty()
        settle()
    }

    @After
    fun tearDown() {
        a.close()
        b.close()
    }

    private fun tick(ms: Long = 1_000) {
        time.addAndGet(ms)
    }

    private fun row(description: String, cents: Long, date: String = "2026-02-10"): Transaction {
        val merchant = MerchantNormalizer.normalize(description)
        return Transaction(
            accountId = chequing, date = LocalDate.parse(date), amountCents = cents, direction = Direction.EXPENSE,
            rawDescription = description, merchant = merchant.display, normalizedMerchant = merchant.key,
        )
    }

    /**
     * Sync and react on both phones, round after round, until a whole round passes in which
     * nothing was written to the server, no reactor had work and nothing is waiting to be pushed.
     * Returns the number of rounds that did something; fails if the phones never settle.
     */
    private suspend fun settle(maxRounds: Int = 8): Int {
        repeat(maxRounds) { round ->
            val writes = backend.writeCount
            var reacted = false
            for (device in listOf(a, b)) {
                device.sync()
                if (device.reactor.runPending()) reacted = true
            }
            if (!reacted && backend.writeCount == writes && a.dirtyCount() == 0 && b.dirtyCount() == 0) return round
        }
        fail("The phones were still exchanging changes after $maxRounds rounds")
        error("unreachable")
    }

    /** After settling, more syncing must change nothing at all. */
    private suspend fun assertQuiet() {
        val writes = backend.writeCount
        repeat(3) {
            for (device in listOf(a, b)) {
                device.sync()
                assertFalse("${device.node} had rule work again", device.reactor.runPending())
            }
        }
        assertEquals(writes, backend.writeCount)
        assertEquals(0, a.dirtyCount() + b.dirtyCount())
    }

    @Test
    fun `an exclusion rule from the partner is applied to rows the partner never saw`() = runBlocking {
        val seenByBoth = a.transactions.upsert(row("MONTHLY ACCOUNT FEE", 1_695, "2026-01-31")).id
        settle()

        tick()
        // B has a newer fee that A does not know about when A makes the rule.
        val onlyOnB = b.transactions.upsert(row("MONTHLY ACCOUNT FEE", 1_695, "2026-02-28")).id
        val other = b.transactions.upsert(row("EXAMPLE GROCER", 4_210)).id
        val rule = ExclusionRule(pattern = "monthly account fee")
        assertEquals(1, a.exclusions.saveRule(rule).excluded)

        val rounds = settle()
        assertTrue("took $rounds rounds", rounds <= 4)
        for (device in listOf(a, b)) {
            assertEquals(rule.id, device.transactions.get(seenByBoth)?.excludedByRuleId)
            assertEquals(rule.id, device.transactions.get(onlyOnB)?.excludedByRuleId)
            assertTrue(device.transactions.get(onlyOnB)!!.excluded)
            assertFalse(device.transactions.get(other)!!.excluded)
        }
        assertQuiet()

        // Deleting the rule on B brings the rows back on A as well.
        tick()
        assertEquals(2, b.exclusions.deleteRule(rule.id).reincluded)
        settle()
        for (device in listOf(a, b)) {
            assertFalse(device.transactions.get(seenByBoth)!!.excluded)
            assertNull(device.transactions.get(onlyOnB)!!.excludedByRuleId)
        }
        assertQuiet()
    }

    @Test
    fun `a manual re-include on one phone survives rule runs on both`() = runBlocking {
        val fee = a.transactions.upsert(row("MONTHLY ACCOUNT FEE", 1_695)).id
        val rule = ExclusionRule(pattern = "monthly account fee")
        a.exclusions.saveRule(rule)
        settle()
        assertTrue(b.transactions.get(fee)!!.excluded)

        tick()
        // B wants it in the totals; before that reaches A, A edits the rule (which re-runs it there).
        assertTrue(b.exclusions.setManuallyExcluded(fee, false)!!.exclusionOverridden)
        tick()
        a.exclusions.saveRule(rule.copy(pattern = "account fee"))

        settle()
        for (device in listOf(a, b)) {
            val row = device.transactions.get(fee)!!
            assertFalse(device.node, row.excluded)
            assertTrue(device.node, row.exclusionOverridden)
            assertNull(device.node, row.excludedByRuleId)
            // A later run on either phone leaves it alone.
            assertEquals(0, device.exclusions.reapplyAll().excluded)
        }
        assertQuiet()

        // The same race the other way round: the rule run on A is the later edit of `excluded`.
        tick()
        val second = a.transactions.upsert(row("MONTHLY ACCOUNT FEE", 1_695, "2026-03-31")).id
        a.exclusions.reapplyAll()
        settle()
        tick()
        b.exclusions.setManuallyExcluded(second, false)
        b.sync()
        tick()
        // A excludes it by hand-free means again before pulling: disable and re-enable the rule.
        a.exclusions.setRuleEnabled(rule.id, false)
        tick()
        a.exclusions.setRuleEnabled(rule.id, true)
        settle()
        for (device in listOf(a, b)) {
            assertFalse(device.node, device.transactions.get(second)!!.excluded)
            assertTrue(device.node, device.transactions.get(second)!!.exclusionOverridden)
        }
        assertQuiet()
    }

    @Test
    fun `a merchant mapping learned on one phone categorises the partner's rows and the phones settle`() = runBlocking {
        val onA = a.transactions.upsert(row("CORNER MARKET #12", 4_250)).id
        // Each phone also holds uncategorised rows of that merchant the other has not seen yet.
        val alsoOnA = a.transactions.upsert(row("CORNER MARKET #12", 1_100, "2026-02-12")).id
        val onB = b.transactions.upsert(row("CORNER MARKET #7", 2_300, "2026-02-11")).id
        val unrelated = b.transactions.upsert(row("ZQX HOLDINGS", 900)).id

        tick()
        // The user categorises one by hand on A: the merchant index learns it there.
        a.transactions.setCategory(onA, grocery, CategorySource.MANUAL)

        val rounds = settle()
        assertTrue("took $rounds rounds", rounds <= 5)
        for (device in listOf(a, b)) {
            assertEquals(grocery, device.transactions.get(onB)?.subcategoryId)
            assertEquals(CategorySource.INDEX, device.transactions.get(onB)?.categorySource)
            assertEquals(grocery, device.transactions.get(alsoOnA)?.subcategoryId)
            assertEquals(CategorySource.MANUAL, device.transactions.get(onA)?.categorySource)
            assertNull(device.transactions.get(unrelated)?.subcategoryId)
        }
        assertEquals(
            a.merchantMappings.lookup("corner market")?.hitCount,
            b.merchantMappings.lookup("corner market")?.hitCount,
        )
        assertQuiet()
    }

    @Test
    fun `a category rule from the partner categorises local uncategorised rows only`() = runBlocking {
        val open = b.transactions.upsert(row("ZQX HOLDINGS 4417", 900)).id
        val byHand = b.transactions.upsert(row("ZQX HOLDINGS 4418", 950)).id
        b.transactions.setCategory(byHand, restaurant, CategorySource.MANUAL, learn = false)
        settle()

        tick()
        a.categoryRules.upsert(CategoryRule(pattern = "zqx holdings", subcategoryId = grocery))
        // Nothing re-runs rules on A for a plain repository write; B reacts to the rule arriving.
        settle()
        for (device in listOf(a, b)) {
            assertEquals(grocery, device.transactions.get(open)?.subcategoryId)
            assertEquals(CategorySource.RULE, device.transactions.get(open)?.categorySource)
            assertEquals(restaurant, device.transactions.get(byHand)?.subcategoryId)
        }
        assertQuiet()
    }
}
