package com.publabs.bigspender.ingest.notification

import com.publabs.bigspender.data.entity.CapturedNotification
import com.publabs.bigspender.ingest.CandidateTransaction
import android.content.Intent
import android.net.Uri
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.model.AccountType
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.Institution
import com.publabs.bigspender.data.model.SourceType
import com.publabs.bigspender.domain.ingest.StagedMatchKind
import com.publabs.bigspender.domain.notification.ParsedNotification
import com.publabs.bigspender.ingest.ShareIntentParser
import com.publabs.bigspender.testutil.TestApp
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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

/** Bank notification capture end to end (minus the Android listener itself). Invented alert texts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class NotificationIngestorTest {

    private lateinit var t: TestApp
    private lateinit var ingestor: NotificationIngestor
    private var clock = 0L

    private val cibc = "com.cibc.android.mobi"
    private val zone = ZoneId.of("America/Toronto")
    private val noon = LocalDate.parse("2026-03-02").atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
    private val purchase = "A purchase of \$45.67 was made at FARM BOY #36 on your card ending in 1234"

    @Before
    fun setUp() {
        t = TestApp()
        clock = noon
        ingestor = NotificationIngestor(t.app.accounts, t.app.notifications, t.app.importPipeline, zone = { zone }, now = { clock })
    }

    @After
    fun tearDown() = t.close()

    private suspend fun stored() = t.app.notifications.observeRecent(100).first()

    @Test
    fun `an alert once stored as its whole text is re-read, and a released hold then meets its purchase`() = runBlocking<Unit> {
        val hold = (ingestor.onNotification(cibc, "", "CIBC Dividend Visa Card, 1234 SOME GAS BAR \$250.00", noon) as CaptureResult.Captured).transaction
        // What an earlier build made of the release: found the amount, kept the whole alert as the name.
        val text = "CIBC Dividend Visa Card, 1234 SOME GAS BAR \$250.00 credit"
        val old = t.app.importPipeline.addDirect(
            CandidateTransaction(
                accountId = t.visa, date = LocalDate.parse("2026-03-02"), amountCents = 25_000, direction = Direction.INCOME,
                rawDescription = text, provisional = true,
            ),
            SourceType.NOTIFICATION,
        )
        t.app.notifications.save(CapturedNotification(packageName = cibc, title = "", text = text, postedAt = noon + 60_000, parsedOk = true, transactionId = old.id))

        val repaired = ingestor.repairDescriptions(t.app.transactions)
        assertEquals(listOf(old.id), repaired.map { it.id })
        val now = t.app.transactions.get(old.id)!!
        assertEquals("SOME GAS BAR", now.rawDescription)
        assertEquals(t.app.transactions.get(hold.id)!!.normalizedMerchant, now.normalizedMerchant)
        assertEquals(Direction.INCOME, now.direction)
        // Nothing left to repair, and rows that parsed properly are never touched.
        assertTrue(ingestor.repairDescriptions(t.app.transactions).isEmpty())

        t.app.reconciliationService.runForRange(now.date, now.date, useAi = false)
        val group = t.app.transactions.get(old.id)!!.linkGroupId
        assertNotNull(group)
        assertEquals(group, t.app.transactions.get(hold.id)!!.linkGroupId)
    }

    @Test
    fun `a purchase alert becomes a provisional, categorised transaction`() = runBlocking<Unit> {
        val result = ingestor.onNotification(cibc, "CIBC", purchase, noon) as CaptureResult.Captured
        val tx = result.transaction
        assertEquals(t.visa, tx.accountId)
        assertEquals(LocalDate.parse("2026-03-02"), tx.date)
        assertEquals(4_567, tx.amountCents)
        assertEquals(Direction.EXPENSE, tx.direction)
        assertEquals("FARM BOY #36", tx.rawDescription)
        assertEquals("Farm Boy", tx.merchant)
        assertTrue(tx.provisional)
        assertEquals(SourceType.NOTIFICATION, tx.sourceType)
        // Same normalise / categorise path as an import: the seeded Farm Boy rule applies.
        assertEquals(t.grocery, tx.subcategoryId)
        assertEquals(CategorySource.RULE, tx.categorySource)

        val notification = stored().single()
        assertTrue(notification.parsedOk)
        assertEquals(tx.id, notification.transactionId)
        assertEquals(purchase, notification.text)
        // It counts in totals straight away (provisional rows are included by default).
        assertEquals(1, t.all().size)
    }

    @Test
    fun `notifications from other apps are dropped without being stored`() = runBlocking<Unit> {
        assertEquals(CaptureResult.NotABankApp, ingestor.onNotification("com.example.chat", "Sam", "I paid \$45.67 at FARM BOY", noon))
        assertEquals(CaptureResult.NotABankApp, ingestor.onNotification("com.example.shop", "Order", purchase, noon))
        assertTrue(stored().isEmpty())
        assertTrue(t.all().isEmpty())
        // The package list follows the accounts: removing it from the account stops capture.
        t.app.accounts.update(t.visa) { it.copy(notificationPackage = null) }
        assertEquals(CaptureResult.NotABankApp, ingestor.onNotification(cibc, "CIBC", purchase, noon))
        assertTrue(stored().isEmpty())
    }

    @Test
    fun `the same alert delivered twice creates one transaction`() = runBlocking<Unit> {
        assertTrue(ingestor.onNotification(cibc, "CIBC", purchase, noon) is CaptureResult.Captured)
        assertEquals(CaptureResult.Duplicate, ingestor.onNotification(cibc, "CIBC", purchase, noon))
        assertEquals(CaptureResult.Duplicate, ingestor.onNotification(cibc, "CIBC", purchase, noon + 30_000))
        assertEquals(1, t.all().size)
        assertEquals(1, stored().size)
        // The same wording ten minutes later is a second purchase.
        assertTrue(ingestor.onNotification(cibc, "CIBC", purchase, noon + 10 * 60_000) is CaptureResult.Captured)
        assertEquals(2, t.all().size)
    }

    @Test
    fun `alerts that do not parse are kept for teaching the parser`() = runBlocking<Unit> {
        val result = ingestor.onNotification(cibc, "CIBC", "Your statement is ready to view.", noon)
        assertTrue(result is CaptureResult.Unparsed)
        val kept = t.app.notifications.getUnparsed().single()
        assertFalse(kept.parsedOk)
        assertNull(kept.transactionId)
        assertTrue(t.all().isEmpty())
        // One-time codes are stored too (bank package), but never become transactions.
        ingestor.onNotification(cibc, "CIBC", "Your verification code is 123456", noon + 1)
        assertEquals(2, t.app.notifications.getUnparsed().size)
        // Re-parsing an unparsed one changes nothing while no pattern matches; a parsed one is not re-created.
        assertNull(ingestor.reparse(kept.id))
        val ok = ingestor.onNotification(cibc, "CIBC", purchase, noon + 2) as CaptureResult.Captured
        assertNull(ingestor.reparse(ok.notification.id))
        assertEquals(1, t.all().size)
    }

    @Test
    fun `deposits are income and an alert without a merchant keeps its text`() = runBlocking<Unit> {
        val result = ingestor.onNotification("com.td", "TD", "\$75.00 was deposited to your account ending in 9876.", noon)
        val tx = (result as CaptureResult.Captured).transaction
        assertEquals(Direction.INCOME, tx.direction)
        assertEquals(t.td, tx.accountId)
        assertEquals(7_500, tx.amountCents)
        assertTrue(tx.rawDescription.startsWith("\$75.00 was deposited"))
    }

    @Test
    fun `stored notifications are purged after ninety days`() = runBlocking<Unit> {
        ingestor.onNotification(cibc, "CIBC", "Your statement is ready to view.", noon)
        clock = noon + 89L * 24 * 60 * 60 * 1000
        ingestor.onNotification(cibc, "CIBC", "Your statement is ready.", clock)
        assertEquals(2, stored().size)
        clock = noon + 91L * 24 * 60 * 60 * 1000
        ingestor.onNotification(cibc, "CIBC", "Another statement is ready.", clock)
        assertEquals(listOf("Another statement is ready.", "Your statement is ready."), stored().map { it.text })
        assertEquals(NotificationIngestor.RETENTION_DAYS, 90L)
    }

    @Test
    fun `one bank app with several accounts picks by last four digits, then by wording`() {
        val card = Account(id = "card", name = "Example Visa", institution = Institution.TD, type = AccountType.CREDIT_CARD, last4 = "1234")
        val chequing = Account(id = "chq", name = "Example Chequing", institution = Institution.TD, type = AccountType.CHEQUING, last4 = "9876")
        fun pick(last4: String?, wording: String) = NotificationIngestor.pickAccount(
            ParsedNotification(100, Direction.EXPENSE, "X", last4), listOf(chequing, card), wording,
        ).id
        assertEquals("card", pick("1234", "purchase"))
        assertEquals("chq", pick("9876", "purchase on your card"))
        assertEquals("card", pick(null, "A purchase was made on your credit card"))
        assertEquals("chq", pick(null, "A withdrawal from your chequing account"))
        assertEquals("chq", pick(null, "Something happened"))
        assertEquals("chq", pick("0000", "A debit card purchase"))
    }

    @Test
    fun `the statement row later merges into the captured transaction`() = runBlocking<Unit> {
        val captured = (ingestor.onNotification(cibc, "CIBC", purchase, noon) as CaptureResult.Captured).transaction
        t.app.transactions.setNote(captured.id, "party snacks")
        val batchId = t.app.importPipeline.stage(
            listOf(
                t.candidate("FARM BOY #36 GUELPH ON", 4_567, "2026-03-04"),
                t.candidate("BOOK SHOP", 2_500, "2026-03-04"),
            ),
            SourceType.PDF, "CIBC statement",
        )
        assertEquals(
            listOf(StagedMatchKind.PROVISIONAL_MERGE, StagedMatchKind.NEW),
            t.app.importPipeline.reviewRows(batchId).map { it.kind },
        )
        val result = t.app.importPipeline.commit(batchId)
        assertEquals(listOf(captured.id), result.mergedProvisionalIds)
        assertEquals(2, t.all().size)
        val merged = t.app.transactions.get(captured.id)!!
        assertFalse(merged.provisional)
        assertEquals("FARM BOY #36 GUELPH ON", merged.rawDescription)
        assertEquals(LocalDate.parse("2026-03-04"), merged.date)
        assertEquals("party snacks", merged.note)
        assertEquals(t.grocery, merged.subcategoryId)
        // The notification still points at the transaction it created.
        assertEquals(captured.id, stored().single().transactionId)
    }

    @Test
    fun `share intents yield the shared images and PDFs`() {
        val one = Uri.parse("content://example.provider/shots/1.png")
        val two = Uri.parse("content://example.provider/docs/statement.pdf")
        val single = Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, one)
        val parsed = ShareIntentParser.parse(single)!!
        assertEquals(listOf(one), parsed.uris)
        assertEquals(listOf<String?>("image/png"), parsed.mimeTypes)

        val several = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(one, two))
        val both = ShareIntentParser.parse(several)!!
        assertEquals(listOf(one, two), both.uris)
        assertEquals(listOf<String?>("image/png", "application/pdf"), both.mimeTypes)

        assertTrue(ShareIntentParser.isShare(single))
        assertNull(ShareIntentParser.parse(Intent(Intent.ACTION_MAIN)))
        assertNull(ShareIntentParser.parse(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "hello")))
        assertNull(ShareIntentParser.parse(null))
        assertNotNull(NotificationAccess.settingsIntent().action)
        assertFalse(NotificationAccess.isGranted(t.context))
    }
}
