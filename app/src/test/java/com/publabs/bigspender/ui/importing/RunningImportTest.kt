package com.publabs.bigspender.ui.importing

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.publabs.bigspender.BigSpenderApp
import com.publabs.bigspender.ai.AccountContext
import com.publabs.bigspender.ai.AiServices
import com.publabs.bigspender.ai.DocumentExtractor
import com.publabs.bigspender.ai.DocumentInput
import com.publabs.bigspender.ai.ExtractionResult
import com.publabs.bigspender.domain.categorize.AiCategorizer
import com.publabs.bigspender.domain.categorize.AiCategoryResult
import com.publabs.bigspender.domain.categorize.CategoryOption
import com.publabs.bigspender.domain.categorize.UncategorizedItem
import com.publabs.bigspender.ingest.SharedContent
import com.publabs.bigspender.ingest.SharedDocument
import com.publabs.bigspender.ingest.SourceDocument
import com.publabs.bigspender.testutil.AppDriver
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** What the Import tab of the real app says while a file is being imported. Here Claude never answers, and all transactions are invented. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = BigSpenderApp::class, qualifiers = "w411dp-h1400dp-xhdpi")
class RunningImportTest {

    private val csv = "Date,Description,Amount\n2026-03-10,SHOP A,-5.10\n2026-03-11,SHOP B,-6.10\n".toByteArray()
    private val testOver = CountDownLatch(1)
    private lateinit var app: AppDriver

    @Before
    fun setUp() {
        app = AppDriver()
        val none = AiServices.notConfigured()
        app.container.ai = AiServices(
            object : AiCategorizer {
                override suspend fun categorize(items: List<UncategorizedItem>, categories: List<CategoryOption>): List<AiCategoryResult> = awaitCancellation()
            },
            object : DocumentExtractor {
                override suspend fun extract(document: DocumentInput, accounts: List<AccountContext>): ExtractionResult = awaitCancellation()
            },
            none.receiptSplitter, none.reconciliationAdvisor, none.spendingChat,
        )
    }

    @After
    fun tearDown() {
        testOver.countDown()
        app.close()
    }

    /** Hands [file] over the way another app does. */
    private fun share(file: InputStream, mimeType: String) {
        val uri = Uri.parse("content://bank/file")
        shadowOf(ApplicationProvider.getApplicationContext<BigSpenderApp>().contentResolver).registerInputStream(uri, file)
        ShareImport.handle(app.container, SharedContent(listOf(SharedDocument(uri, mimeType))))
    }

    /** Waits for the card to say one of [texts], and sees that it does not first say that Claude has the file. */
    private fun expectWithoutClaude(vararg texts: String) = app.until("a card saying ${texts.joinToString(" or ")}") {
        assertFalse("The card says that Claude is reading", app.shows("Claude is reading"))
        texts.any(app::shows)
    }

    /** The second takes over from the first after three seconds. */
    private val rowsAreRead = arrayOf("Reading the rows", "Suggesting categories for the rows")

    @Test
    fun `a shared CSV is read by the app, whatever type it comes with`() {
        share(csv.inputStream(), "application/octet-stream")
        expectWithoutClaude(*rowsAreRead)
    }

    @Test
    fun `so is a CSV whose columns were chosen`() {
        runBlocking { app.container.csvImporter.importDocuments(listOf(SourceDocument(csv, "text/csv", "bank.csv")), useAiCategories = false) }
        app.tab("Import")
        app.tap("Review")
        app.tap("Columns")
        app.tap("Import")
        expectWithoutClaude(*rowsAreRead)
    }

    @Test
    fun `a file that is slow to arrive is not said to be read by anyone yet`() {
        val stillDownloading = object : InputStream() {
            override fun read(): Int {
                testOver.await()
                return -1
            }
        }
        share(stillDownloading, "text/csv")
        expectWithoutClaude("Saving a copy of the files · 4s")
    }

    @Test
    fun `a shared screenshot is read by Claude`() {
        share(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47).inputStream(), "image/png")
        app.until("the card saying so") { app.shows("Claude is reading the transactions") }
    }
}
