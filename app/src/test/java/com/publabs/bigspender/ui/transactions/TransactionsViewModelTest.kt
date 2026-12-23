package com.publabs.bigspender.ui.transactions

import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.testutil.TestApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the list shows, and what "Select all" picks from it. All transactions are invented. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TransactionsViewModelTest {

    private lateinit var t: TestApp

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        t = TestApp()
    }

    @After
    fun tearDown() {
        t.close()
        Dispatchers.resetMain()
    }

    @Test
    fun `select all takes the rows the filters show`() = runBlocking<Unit> {
        val visa = listOf(t.put("SHOP ONE", 100, "2026-03-01"), t.put("SHOP TWO", 200, "2026-03-02"))
        t.put("SHOP THREE", 300, "2026-03-02", account = t.td)
        val hidden = t.put("SHOP FOUR", 400, "2026-03-02")
        t.app.exclusions.setManuallyExcluded(hidden.id, true)

        val vm = TransactionsViewModel(t.app, TxFilterState(accountId = t.visa))
        withTimeout(10_000) {
            vm.state.first { it.count == 2 }
            vm.selectAllShown()
            val state = vm.state.first { it.selection.isNotEmpty() }
            assertEquals(visa.map { it.id }.toSet(), state.selection)
        }
    }

    @Test
    fun `a linked card payment is not listed or counted as uncategorised until its link is undone`() = runBlocking<Unit> {
        val shop = t.put("SHOP ONE", 100, "2026-03-01")
        val out = t.put("CARD PAYMENT", 5_000, "2026-03-02", account = t.td)
        val back = t.put("PAYMENT THANK YOU", 5_000, "2026-03-02", direction = Direction.INCOME)
        val link = t.app.reconciliationService.linkManually(LinkType.CARD_PAYMENT, listOf(out.id, back.id))

        val vm = TransactionsViewModel(t.app)
        withTimeout(10_000) {
            assertEquals(setOf(shop.id), vm.state.first { it.count == 1 }.shownIds)
            assertEquals(1, t.app.transactions.observeUncategorizedCount().first())
            vm.setFilter { it.copy(showCancelledOut = true) }
            val shown = vm.state.first { it.count == 3 }.groups.orEmpty().flatMap { it.rows }
            assertEquals(listOf(null, "Card payment", "Card payment"), shown.sortedBy { it.tx.amountCents }.map { it.linkLabel })
            vm.setFilter { it.cleared() }
            vm.state.first { it.count == 1 }
            t.app.reconciliationService.undo(link.id)
            vm.state.first { it.count == 3 }
            assertEquals(3, t.app.transactions.observeUncategorizedCount().first())
        }
    }
}
