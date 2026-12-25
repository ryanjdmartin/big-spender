package com.publabs.bigspender.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.ai.AiServices
import com.publabs.bigspender.data.AppDatabase
import com.publabs.bigspender.data.entity.HouseholdSettings
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.LinkStatus
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.data.seed.SeedData
import com.publabs.bigspender.domain.sync.Hlc
import com.publabs.bigspender.ingest.CsvMappingStore
import com.publabs.bigspender.ingest.SourceDocument
import com.publabs.bigspender.ingest.notification.CaptureResult
import com.publabs.bigspender.ingest.notification.NotificationIngestor
import com.publabs.bigspender.update.AppUpdater
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Two whole apps joined through [FakeRemoteBackend]: a second phone being set up, and both phones
 * noticing the same thing by themselves. All data is invented.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SecondPhoneTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val backend = FakeRemoteBackend()
    private lateinit var a: Phone
    private lateinit var b: Phone

    private val td = SeedData.accountId("td-chequing")
    private val scotia = SeedData.accountId("scotiabank-chequing")
    private val visa = SeedData.accountId("cibc-visa")
    private val grocery = SeedData.subcategoryId(CategoryKind.EXPENSE, "Food", "Grocery")

    private val day = LocalDate.parse("2026-03-02")
    private val noon = day.atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
    private val minute = 60_000L
    private val purchase = "A purchase of \$25.00 was made at SOME SHOP on your card"

    private inner class Phone(uid: String) {
        init {
            // Each app makes its own node id.
            context.getSharedPreferences("device", Context.MODE_PRIVATE).edit().clear().commit()
        }

        private val db = AppDatabase.inMemory(context)
        val app = AppContainer(context, db).also { it.ai = AiServices.notConfigured() }
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val session = MutableStateFlow<SyncSession?>(SyncSession(uid, "household-1", backend.store(uid, app.nodeId)))
        private val engine = FirestoreSyncEngine(
            stores = app.syncStores,
            transactions = app.transactions,
            localDao = db.syncMaintenanceDao(),
            nodeId = app.nodeId,
            session = session,
            prefs = InMemorySyncPrefs(),
            scope = scope,
        )
        private val ingestor =
            NotificationIngestor(app.accounts, app.notifications, app.importPipeline, zone = { ZoneOffset.UTC }, now = { noon })

        suspend fun sync() = engine.syncOnce(session.value!!)

        /** A first save of the settings by a build up to 13: every field got the clock of that save. */
        suspend fun saveSettingsLikeBuild13(settings: HouseholdSettings) {
            val codec = app.settings.codec
            val fields = codec.dataFields(settings)
            val stamp = Hlc(System.currentTimeMillis(), 0, app.nodeId)
            val row = codec.assemble(settings.id, fields, fields.keys.associateWith { stamp }, stamp.wallMs, dirty = true)
            db.householdSettingsDao().upsertAll(listOf(row))
        }

        suspend fun rows(): List<Transaction> = app.transactions.query(TransactionFilter())

        suspend fun alert(account: String, text: String, at: Long = noon): Transaction =
            (ingestor.onNotification(app.accounts.get(account)!!.notificationPackage!!, "", text, at) as CaptureResult.Captured).transaction

        /** @return how many new rows the file brought. */
        suspend fun importCsv(text: String): Int {
            val file = SourceDocument(text.trimIndent().toByteArray(), "text/csv", "accountactivity.csv")
            val batch = app.documentImporter.importDocuments(listOf(file)).batchId
            return app.csvImporter.commitRemembering(batch) { app.importPipeline.commit(batch) }.insertedIds.size
        }

        fun close() {
            scope.cancel()
            db.close()
        }
    }

    @Before
    fun setUp() = runBlocking {
        a = Phone("uid-a")
        b = Phone("uid-b")
        for (phone in listOf(a, b)) check(phone.app.seeder.seedIfEmpty())
    }

    @After
    fun tearDown() {
        a.close()
        b.close()
    }

    /** Whatever one phone does next is later than all that went before. */
    private suspend fun later() = delay(5)

    private suspend fun syncBoth() {
        a.sync()
        b.sync()
        a.sync()
    }

    // ---- setting up ------------------------------------------------------------------------------

    @Test
    fun `what a phone saved before it joined neither wipes the household's keys nor gets lost`() = runBlocking<Unit> {
        a.app.settings.setClaudeApiKey("made-up-key")
        a.app.updater.saveToken("made-up-token")
        a.sync()

        // A CSV import remembers the file's columns: the new phone's first save, after the keys were entered.
        later()
        assertEquals(
            4,
            b.importCsv(
                """
                01/05/2026,EXAMPLE GROCER #12,45.10,,1954.90
                01/06/2026,PAYROLL DEPOSIT ACME,,1500.00,3454.90
                01/09/2026,COFFEE PLACE,4.75,,3450.15
                01/15/2026,HYDRO BILL PYMT,120.00,,3330.15
                """,
            ),
        )
        assertTrue(b.app.settings.get().extras.contains(CsvMappingStore.EXTRAS_KEY))
        b.sync()
        a.sync()

        for (phone in listOf(a, b)) {
            val settings = phone.app.settings.get()
            assertEquals("made-up-key", settings.claudeApiKey)
            assertEquals("made-up-token", AppUpdater.tokenFrom(settings.extras))
            assertTrue(settings.extras.contains(CsvMappingStore.EXTRAS_KEY))
            assertEquals(4, phone.rows().size)
        }

        // Taking the token out on one phone takes it out on both, and only that.
        later()
        b.app.updater.saveToken("")
        b.sync()
        a.sync()
        for (phone in listOf(a, b)) {
            val settings = phone.app.settings.get()
            assertEquals(null, AppUpdater.tokenFrom(settings.extras))
            assertTrue(settings.extras.contains(CsvMappingStore.EXTRAS_KEY))
            assertEquals("made-up-key", settings.claudeApiKey)
        }
    }

    @Test
    fun `nor does what an older build saved, once the phone is updated and joins`() = runBlocking<Unit> {
        a.app.settings.setClaudeApiKey("made-up-key")
        a.app.updater.saveToken("made-up-token")
        a.sync()
        later()
        b.saveSettingsLikeBuild13(HouseholdSettings(claudeModelFast = "made-up-model"))
        syncBoth()
        for (phone in listOf(a, b)) {
            val settings = phone.app.settings.get()
            assertEquals("made-up-key", settings.claudeApiKey)
            assertEquals("made-up-token", AppUpdater.tokenFrom(settings.extras))
            assertEquals("made-up-model", settings.claudeModelFast)
        }
    }

    // ---- the same alert on both phones -----------------------------------------------------------

    @Test
    fun `an alert that both phones capture is one transaction, which the statement confirms`() = runBlocking<Unit> {
        a.alert(td, purchase)
        b.alert(td, purchase, noon + 20)
        syncBoth()
        for (phone in listOf(a, b)) assertTrue(phone.rows().single().provisional)

        val added = a.importCsv(
            """
            03/02/2026,SOME SHOP,25.00,,975.00
            03/02/2026,OTHER SHOP,10.00,,965.00
            03/03/2026,THIRD SHOP,11.00,,954.00
            03/03/2026,PAY ACME,,100.00,1054.00
            """,
        )
        assertEquals("the alert's purchase is already there", 3, added)
        syncBoth()
        for (phone in listOf(a, b)) {
            assertEquals(4, phone.rows().size)
            assertFalse(phone.rows().any { it.provisional })
        }
    }

    @Test
    fun `equal purchases on one day stay apart`() = runBlocking<Unit> {
        for (phone in listOf(a, b)) {
            phone.alert(td, purchase)
            phone.alert(td, purchase, noon + 10 * minute)
        }
        syncBoth()
        for (phone in listOf(a, b)) assertEquals(2, phone.rows().size)

        // So does one the next day, though the days around an alert are looked at as well.
        for (phone in listOf(a, b)) phone.alert(td, purchase, noon + 24 * 60 * minute)
        syncBoth()
        for (phone in listOf(a, b)) assertEquals(listOf(day, day, day.plusDays(1)), phone.rows().map { it.date }.sorted())
    }

    @Test
    fun `equal purchases with two cards stay apart when each phone is alerted about its own`() = runBlocking<Unit> {
        a.alert(td, "A purchase of \$3.30 was made at SOME TRANSIT on your card ending in 1111")
        syncBoth()
        b.alert(td, "A purchase of \$3.30 was made at SOME TRANSIT on your card ending in 2222")
        syncBoth()
        for (phone in listOf(a, b)) assertEquals(2, phone.rows().size)
    }

    @Test
    fun `an alert that reaches the other phone a day late is still the same purchase`() = runBlocking<Unit> {
        a.alert(td, purchase)
        syncBoth()
        b.alert(td, purchase, noon + 24 * 60 * minute)
        syncBoth()
        for (phone in listOf(a, b)) assertEquals(day, phone.rows().single().date)
    }

    @Test
    fun `a copy that comes late undoes nothing that was done with the transaction`() = runBlocking<Unit> {
        val filed = a.alert(td, purchase)
        a.app.categorization.setManualCategory(filed.id, grocery)
        val deleted = a.alert(td, purchase, noon + 10 * minute)
        a.app.transactions.delete(deleted.id)

        // The other phone has been offline and knows nothing of that when it gets the alerts.
        later()
        b.alert(td, purchase)
        b.alert(td, purchase, noon + 10 * minute)
        assertEquals(2, b.rows().size)
        b.sync()
        a.sync()
        b.sync()

        for (phone in listOf(a, b)) {
            val row = phone.rows().single()
            assertEquals(filed.id, row.id)
            assertEquals(grocery, row.subcategoryId)
            assertEquals(CategorySource.MANUAL, row.categorySource)
        }
        // Nor does an alert that arrives once the phone does know.
        assertEquals(true, b.app.transactions.getRaw(deleted.id)?.deleted)
    }

    @Test
    fun `a gift paid from a shared account stays hidden when the other phone gets the alert late`() = runBlocking<Unit> {
        val gift = a.alert(td, purchase)
        a.app.categorization.setManualCategory(gift.id, grocery)
        a.app.transactions.markSecret(gift.id, "uid-a")
        syncBoth()

        b.alert(td, purchase, noon + minute)
        b.sync()
        a.sync()
        b.sync()
        assertTrue(b.rows().isEmpty())
        assertTrue(b.app.merchantMappings.getAll().isEmpty())
        assertFalse(backend.sharedDump().contains("SOME SHOP", ignoreCase = true))
        assertEquals("uid-a", a.rows().single().secretOwnerUid)
    }

    @Test
    fun `a gift whose statement names the shop differently stays hidden under both names`() = runBlocking<Unit> {
        val gift = a.alert(td, purchase)
        a.app.categorization.setManualCategory(gift.id, grocery)
        a.app.transactions.markSecret(gift.id, "uid-a")
        syncBoth()
        a.importCsv(
            """
            03/02/2026,SOME SHOP JEWELLERS,25.00,,975.00
            03/02/2026,OTHER PLACE,10.00,,965.00
            03/03/2026,THIRD PLACE,11.00,,954.00
            03/03/2026,PAY ACME,,100.00,1054.00
            """,
        )
        val row = a.app.transactions.get(gift.id)!!
        assertFalse(row.provisional)
        assertFalse(row.normalizedMerchant == gift.normalizedMerchant)
        syncBoth()
        assertEquals(3, b.rows().size)
        assertTrue(b.app.merchantMappings.getAll().isEmpty())
        assertFalse(backend.sharedDump().contains("SOME SHOP", ignoreCase = true))
    }

    // ---- the same link on both phones ------------------------------------------------------------

    private suspend fun Phone.transferAlerts() {
        alert(td, "You sent \$500.00 to HOUSE ACCOUNT")
        alert(scotia, "A deposit of \$500.00 was made to your account")
    }

    @Test
    fun `a transfer that both phones notice is asked about once, and the answer stands`() = runBlocking<Unit> {
        a.transferAlerts()
        val asked = a.app.reconciliation.getAll().single()
        assertEquals(LinkStatus.SUGGESTED, asked.status)
        a.app.reconciliationService.reject(asked.id)

        later()
        b.transferAlerts()
        assertEquals(LinkStatus.SUGGESTED, b.app.reconciliation.getAll().single().status)
        syncBoth()
        for (phone in listOf(a, b)) assertEquals(LinkStatus.REJECTED, phone.app.reconciliation.getAll().single().status)
    }

    @Test
    fun `a link that both phones apply is one link, attached to the same rows`() = runBlocking<Unit> {
        for (phone in listOf(a, b)) {
            phone.alert(visa, "CIBC Dividend Visa Card, 1234 SOME GAS BAR \$250.00")
            phone.alert(visa, "CIBC Dividend Visa Card, 1234 SOME GAS BAR \$250.00 credit")
        }
        syncBoth()
        val link = a.app.reconciliation.getAll().single()
        for (phone in listOf(a, b)) {
            assertEquals(LinkStatus.AUTO_APPLIED, phone.app.reconciliation.getAll().single().status)
            assertEquals(listOf(link.id, link.id), phone.rows().map { it.linkGroupId })
        }

        later()
        b.app.reconciliationService.undo(link.id)
        b.sync()
        a.sync()
        for (phone in listOf(a, b)) {
            assertEquals(LinkStatus.UNDONE, phone.app.reconciliation.getAll().single().status)
            assertEquals(listOf(null, null), phone.rows().map { it.linkGroupId })
        }
    }

    @Test
    fun `a link undone on one phone and applied late on the other is never half there`() = runBlocking<Unit> {
        suspend fun Phone.holdAndRelease() {
            alert(visa, "CIBC Dividend Visa Card, 1234 SOME GAS BAR \$250.00")
            alert(visa, "CIBC Dividend Visa Card, 1234 SOME GAS BAR \$250.00 credit")
        }
        a.holdAndRelease()
        a.app.reconciliationService.undo(a.app.reconciliation.getAll().single().id)
        later()
        b.holdAndRelease()
        syncBoth()
        for (phone in listOf(a, b)) {
            val link = phone.app.reconciliation.getAll().single()
            val mark = if (link.status.isActive) link.id else null
            assertEquals(listOf(mark, mark), phone.rows().map { it.linkGroupId })
        }
    }
}
