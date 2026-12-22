package com.publabs.bigspender.ui.transactions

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

/** "Select all" picks the rows the filters list, and only those. All transactions are invented. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SelectAllTest {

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
}
