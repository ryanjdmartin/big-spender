package com.publabs.bigspender.ui

import com.publabs.bigspender.BigSpenderApp
import com.publabs.bigspender.data.model.BatchStatus
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.SourceType
import com.publabs.bigspender.data.seed.SeedData
import com.publabs.bigspender.ingest.CandidateTransaction
import com.publabs.bigspender.ingest.SourceDocument
import com.publabs.bigspender.testutil.AppDriver
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Where the real app goes when something that is open over a tab leads to a tab. All transactions are invented. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = BigSpenderApp::class, qualifiers = "w411dp-h1400dp-xhdpi")
class TabNavigationTest {

    private val tabs = listOf("Overview", "Transactions", "Import", "Categories")
    private lateinit var app: AppDriver

    @Before
    fun setUp() {
        app = AppDriver()
    }

    @After
    fun tearDown() = app.close()

    private fun titleOf(tab: String) = if (tab == "Categories") "Categories & budgets" else tab
    private fun waitingImports() = runBlocking { app.container.imports.observeBatches(BatchStatus.STAGED).first() }

    @Test
    fun `View transactions shows the list, over whichever tab the Inbox was opened`() {
        tabs.forEachIndexed { i, tab ->
            runBlocking {
                val purchase = CandidateTransaction(
                    accountId = SeedData.accountId("cibc-visa"), date = LocalDate.of(2026, 3, 10 + i), amountCents = 1_000L + i,
                    direction = Direction.EXPENSE, rawDescription = "SHOP $i",
                )
                app.container.importPipeline.stage(listOf(purchase), SourceType.SCREENSHOT, "1 screenshot")
            }
            app.tab(tab)
            app.icon("Inbox")
            app.tap("An import is waiting for review")
            app.tap("Add 1")
            app.tap("View transactions")
            assertEquals("from the Inbox over $tab", "Transactions", app.title)
            app.back()
            assertEquals("Back from there", "Overview", app.title)
        }
    }

    @Test
    fun `an import that needs a retry leads to the Import tab, over whichever tab the Inbox was opened`() {
        runBlocking {
            val batch = app.container.imports.createBatch(SourceType.SCREENSHOT, "1 screenshot", emptyList())
            app.container.imports.upsertBatch(batch.copy(error = "no connection"))
        }
        for (tab in tabs) {
            app.tab(tab)
            app.icon("Inbox")
            app.tap("An import needs a retry")
            assertEquals("from the Inbox over $tab", "Import", app.title)
        }
    }

    @Test
    fun `choosing columns goes on to the import's new review, over whichever tab the Inbox was opened`() {
        val file = SourceDocument("Date,Description,Amount\n2026-03-10,SHOP A,-5.10\n2026-03-11,SHOP B,-6.10\n".toByteArray(), "text/csv", "bank.csv")
        runBlocking { app.container.csvImporter.importDocuments(listOf(file)) }
        for (tab in tabs) {
            val before = waitingImports().single().id
            app.tab(tab)
            app.icon("Inbox")
            app.tap("An import is waiting for review")
            app.tap("Columns")
            app.tap("Import")
            app.until("the review of the import read again, from the Inbox over $tab") { app.title == "bank.csv, 2 rows" }
            // Staged once, in place of the one that was waiting.
            assertNotEquals(before, waitingImports().single().id)
            app.back()
            assertEquals("Import", app.title)
        }
    }

    @Test
    fun `a tab opens its top screen, whatever is open over it`() {
        val icons = listOf("Inbox", "Assistant")
        val menu = listOf("Rules", "Learned merchants", "Exclusions", "Transfers & payments", "Accounts", "Settings")
        (icons + menu).forEachIndexed { i, screen ->
            val tab = tabs[i % tabs.size]
            app.tab("Transactions")
            if (screen in icons) {
                app.icon(screen)
            } else {
                app.icon("More")
                app.tap(screen)
            }
            assertNotEquals("Transactions", app.title)
            app.tab(tab)
            assertEquals("the $tab tab, with $screen open", titleOf(tab), app.title)
            if (tab != "Overview") {
                app.back()
                assertEquals("Back from the $tab tab, with $screen open before", "Overview", app.title)
            }
        }
    }
}
