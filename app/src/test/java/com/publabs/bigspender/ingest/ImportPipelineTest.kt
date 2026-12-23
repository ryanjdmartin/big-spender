package com.publabs.bigspender.ingest

import com.publabs.bigspender.ai.AiNotConfiguredException
import com.publabs.bigspender.ai.ExtractionResult
import com.publabs.bigspender.data.entity.ExclusionRule
import com.publabs.bigspender.data.model.BatchStatus
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkStatus
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.data.model.MappingSource
import com.publabs.bigspender.data.model.SourceType
import com.publabs.bigspender.data.repo.SplitPart
import com.publabs.bigspender.domain.ingest.StagedMatchKind
import com.publabs.bigspender.testutil.FakeCategorizer
import com.publabs.bigspender.testutil.FakeExtractor
import com.publabs.bigspender.testutil.TestApp
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The staging pipeline against the real (in-memory) database. All transactions are invented. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ImportPipelineTest {

    private lateinit var t: TestApp
    private val pipeline get() = t.app.importPipeline

    @Before
    fun setUp() {
        t = TestApp()
    }

    @After
    fun tearDown() = t.close()

    private suspend fun kinds(batchId: String) = pipeline.reviewRows(batchId).map { it.kind }

    @Test
    fun `stage normalises, resolves accounts and suggests categories, commit writes the rows`() = runBlocking<Unit> {
        val batchId = pipeline.stage(
            listOf(
                t.candidate("FARM BOY #36 GUELPH ON", 4_567, "2026-03-02", account = null, hint = "CIBC Visa ending 1234"),
                t.candidate("NEW PLACE NOBODY KNOWS", 1_000, "2026-03-03", account = null, hint = "mystery card"),
            ),
            SourceType.SCREENSHOT, "Test screenshot",
        )
        val batch = t.app.imports.getBatch(batchId)!!
        assertEquals(BatchStatus.STAGED, batch.status)
        assertEquals("Test screenshot", batch.sourceLabel)
        val staged = t.app.imports.getStaged(batchId)
        assertEquals(listOf(0, 1), staged.map { it.sortOrder })
        assertEquals("Farm Boy", staged[0].merchant)
        assertEquals("farm boy", staged[0].normalizedMerchant)
        assertEquals(t.visa, staged[0].accountId)
        assertEquals(t.grocery, staged[0].suggestedSubcategoryId)
        assertEquals(CategorySource.RULE, staged[0].suggestionSource)
        // The second row's account could not be worked out and it has no category.
        assertNull(staged[1].accountId)
        assertEquals("mystery card", staged[1].accountHint)
        assertEquals(CategorySource.NONE, staged[1].suggestionSource)
        assertTrue(staged.all { it.include })
        assertEquals(listOf(StagedMatchKind.NEW, StagedMatchKind.NEW), kinds(batchId))

        // A ticked row without an account blocks the commit, and nothing is written.
        assertThrows(IllegalStateException::class.java) { runBlocking { pipeline.commit(batchId) } }
        assertTrue(t.all().isEmpty())

        pipeline.setStagedAccount(staged[1].id, t.mastercard)
        val result = pipeline.commit(batchId)
        assertEquals(2, result.insertedIds.size)
        assertEquals(0, result.skipped)
        assertTrue(result.mergedProvisionalIds.isEmpty())
        assertEquals(BatchStatus.COMMITTED, t.app.imports.getBatch(batchId)!!.status)

        val farm = t.all().single { it.normalizedMerchant == "farm boy" }
        assertEquals(t.grocery, farm.subcategoryId)
        assertEquals(CategorySource.RULE, farm.categorySource)
        assertEquals(SourceType.SCREENSHOT, farm.sourceType)
        assertEquals(batchId, farm.importBatchId)
        assertFalse(farm.provisional)
        assertTrue(farm.dirty)
        val other = t.all().single { it.id != farm.id }
        assertEquals(t.mastercard, other.accountId)
        assertNull(other.subcategoryId)

        // A batch commits once.
        assertThrows(IllegalStateException::class.java) { runBlocking { pipeline.commit(batchId) } }
        assertEquals(2, t.all().size)
    }

    @Test
    fun `committing one import re-checks the others still waiting for review`() = runBlocking<Unit> {
        // A screenshot and a CSV covering the same purchase are both staged before either is added.
        val first = pipeline.stage(
            listOf(t.candidate("FARM BOY #36 GUELPH ON", 4_567, "2026-03-02", account = t.visa)),
            SourceType.SCREENSHOT, "Screenshot",
        )
        val second = pipeline.stage(
            listOf(
                t.candidate("FARM BOY #36 GUELPH ON", 4_567, "2026-03-02", account = t.visa),
                t.candidate("SOMEWHERE ELSE", 999, "2026-03-02", account = t.visa),
            ),
            SourceType.SCREENSHOT, "Second screenshot",
        )
        assertEquals(listOf(StagedMatchKind.NEW, StagedMatchKind.NEW), kinds(second))

        pipeline.commit(first)

        assertEquals(listOf(StagedMatchKind.DUPLICATE, StagedMatchKind.NEW), kinds(second))
        assertEquals(1, pipeline.commit(second).insertedIds.size)
        assertEquals(2, t.app.transactions.query().size)
    }

    @Test
    fun `picking the account for the whole batch re-runs duplicate detection`() = runBlocking<Unit> {
        t.put("CORNER CAFE", 450, "2026-03-03")
        val batchId = pipeline.stage(
            listOf(
                t.candidate("CORNER CAFE", 450, "2026-03-03", account = null),
                t.candidate("BOOK SHOP", 2_500, "2026-03-04", account = null),
            ),
            SourceType.SCREENSHOT, "No account visible",
        )
        // Without an account nothing can be compared.
        assertEquals(listOf(StagedMatchKind.NEW, StagedMatchKind.NEW), kinds(batchId))
        pipeline.setBatchAccount(batchId, t.visa)
        assertEquals(listOf(StagedMatchKind.DUPLICATE, StagedMatchKind.NEW), kinds(batchId))
        assertEquals(listOf(false, true), t.app.imports.getStaged(batchId).map { it.include })
        // On the other card it is not a duplicate after all, and the tick comes back.
        pipeline.setBatchAccount(batchId, t.mastercard)
        assertEquals(listOf(StagedMatchKind.NEW, StagedMatchKind.NEW), kinds(batchId))
        assertTrue(t.app.imports.getStaged(batchId).all { it.include })
    }

    @Test
    fun `identical rows in one document are repeats, and multiplicity decides what is new`() = runBlocking<Unit> {
        // Three identical insurer charges on one date, none stored yet: all of them are new.
        val charges = List(3) { t.candidate("EXAMPLE INSURANCE CO", 8_450, "2026-03-15", account = t.mastercard) }
        val first = pipeline.stage(charges.take(2), SourceType.SCREENSHOT, "two charges")
        assertEquals(listOf(StagedMatchKind.NEW, StagedMatchKind.NEW), kinds(first))
        assertEquals(2, pipeline.commit(first).insertedIds.size)

        // The statement shows all three; two are already stored, so exactly one is new.
        val second = pipeline.stage(charges, SourceType.PDF, "statement")
        val review = pipeline.reviewRows(second)
        assertEquals(2, review.count { it.kind == StagedMatchKind.DUPLICATE })
        assertEquals(1, review.count { it.kind == StagedMatchKind.NEW })
        assertEquals(2, review.mapNotNull { it.matched?.id }.distinct().size)
        assertTrue(review.filter { it.kind == StagedMatchKind.DUPLICATE }.all { !it.staged.include && it.staged.duplicateScore!! > 0.6f })
        val result = pipeline.commit(second)
        assertEquals(1, result.insertedIds.size)
        assertEquals(2, result.skipped)
        assertEquals(3, t.all().size)

        // Importing the same statement again adds nothing.
        val third = pipeline.stage(charges, SourceType.PDF, "statement again")
        assertTrue(kinds(third).all { it == StagedMatchKind.DUPLICATE })
        assertEquals(0, pipeline.commit(third).insertedIds.size)
        assertEquals(3, t.all().size)
    }

    @Test
    fun `overlapping screenshots in one import dedupe against each other and the database`() = runBlocking<Unit> {
        fun coffee() = t.candidate("CORNER CAFE", 450, "2026-03-03")
        val a = listOf(t.candidate("EXAMPLE GROCER", 4_210, "2026-03-01"), coffee(), coffee())
        val b = listOf(coffee(), coffee(), t.candidate("BOOK SHOP", 2_500, "2026-03-04"))
        // The grocer row is already stored from last week's import.
        t.put("EXAMPLE GROCER #12 GUELPH ON", 4_210, "2026-03-01")

        val batchId = pipeline.stageDocuments(listOf(a, b), SourceType.SCREENSHOT, "2 screenshots")
        assertEquals(
            listOf(
                StagedMatchKind.DUPLICATE, StagedMatchKind.NEW, StagedMatchKind.NEW,
                StagedMatchKind.IN_BATCH_DUPLICATE, StagedMatchKind.IN_BATCH_DUPLICATE, StagedMatchKind.NEW,
            ),
            kinds(batchId),
        )
        val result = pipeline.commit(batchId)
        assertEquals(3, result.insertedIds.size)
        assertEquals(3, result.skipped)
        assertEquals(2, t.all().count { it.normalizedMerchant == "corner cafe" })

        // A later screenshot that overlaps what is now stored.
        val later = pipeline.stage(b + t.candidate("BAKERY", 900, "2026-03-05"), SourceType.SCREENSHOT, "next screenshot")
        assertEquals(1, pipeline.commit(later).insertedIds.size)
        assertEquals(5, t.all().size)
    }

    @Test
    fun `editing a row recomputes the duplicates between screenshots`() = runBlocking<Unit> {
        // The second screenshot repeats the cafe row, but its amount was misread (5.40 for 4.50).
        val first = listOf(t.candidate("EXAMPLE GROCER", 4_210, "2026-03-01"), t.candidate("CORNER CAFE", 450, "2026-03-03"))
        val second = listOf(t.candidate("CORNER CAFE", 540, "2026-03-03"), t.candidate("BOOK SHOP", 2_500, "2026-03-04"))
        val batchId = pipeline.stageDocuments(listOf(first, second), SourceType.SCREENSHOT, "2 screenshots")
        assertEquals(List(4) { StagedMatchKind.NEW }, kinds(batchId))
        val staged = t.app.imports.getStaged(batchId)
        assertEquals(listOf(0, 0, 1, 1), staged.map { it.documentIndex })
        assertEquals(listOf("EXAMPLE GROCER", "CORNER CAFE", "CORNER CAFE", "BOOK SHOP"), staged.map { it.rawDescription })
        val misread = staged[2]

        // Fixing the amount makes it the repeat it is: flagged and unticked.
        pipeline.editStaged(misread.id, amountCents = 450)
        assertEquals(
            listOf(StagedMatchKind.NEW, StagedMatchKind.NEW, StagedMatchKind.IN_BATCH_DUPLICATE, StagedMatchKind.NEW),
            kinds(batchId),
        )
        assertFalse(t.app.imports.getStagedById(misread.id)!!.include)

        // An unrelated edit leaves the flag, and a tick the user removed elsewhere, alone.
        pipeline.setStagedInclude(staged[3].id, false)
        pipeline.editStaged(staged[0].id, date = LocalDate.parse("2026-03-02"))
        assertEquals(StagedMatchKind.IN_BATCH_DUPLICATE, kinds(batchId)[2])
        assertEquals(listOf(true, true, false, false), t.app.imports.getStaged(batchId).map { it.include })

        // Editing the earlier row away from it ends the repeat: the row is new and ticked again.
        pipeline.editStaged(staged[1].id, rawDescription = "HARDWARE STORE", amountCents = 1_999)
        assertEquals(List(4) { StagedMatchKind.NEW }, kinds(batchId))
        assertEquals(listOf(true, true, true, false), t.app.imports.getStaged(batchId).map { it.include })

        pipeline.setStagedInclude(staged[3].id, true)
        assertEquals(4, pipeline.commit(batchId).insertedIds.size)
    }

    @Test
    fun `ticking a flagged duplicate means it is not one`() = runBlocking<Unit> {
        t.put("CORNER CAFE", 450, "2026-03-03")
        val batchId = pipeline.stage(listOf(t.candidate("CORNER CAFE", 450, "2026-03-03")), SourceType.SCREENSHOT, "s")
        val row = t.app.imports.getStaged(batchId).single()
        assertFalse(row.include)
        assertNotNull(row.duplicateOfTransactionId)
        pipeline.setStagedInclude(row.id, true)
        assertEquals(listOf(StagedMatchKind.NEW), kinds(batchId))
        assertEquals(1, pipeline.commit(batchId).insertedIds.size)
        assertEquals(2, t.all().size)
    }

    @Test
    fun `a statement row merges into its notification capture`() = runBlocking<Unit> {
        val captured = pipeline.addDirect(
            t.candidate("FARM STAND #36", 4_567, "2026-03-02", provisional = true), SourceType.NOTIFICATION,
        )
        assertTrue(captured.provisional)
        t.app.transactions.setCategory(captured.id, t.restaurant, CategorySource.MANUAL)
        t.app.transactions.setNote(captured.id, "lunch with the team")
        t.app.transactions.setSplits(captured.id, listOf(SplitPart(t.restaurant, 4_000), SplitPart(t.treats, 567)))

        val batchId = pipeline.stage(
            listOf(t.candidate("FARM STAND #36 GUELPH ON", 4_567, "2026-03-04")), SourceType.PDF, "statement",
        )
        val review = pipeline.reviewRows(batchId).single()
        assertEquals(StagedMatchKind.PROVISIONAL_MERGE, review.kind)
        assertEquals(captured.id, review.matched?.id)
        assertTrue(review.staged.include)

        val result = pipeline.commit(batchId)
        assertEquals(listOf(captured.id), result.mergedProvisionalIds)
        assertTrue(result.insertedIds.isEmpty())
        assertEquals(0, result.skipped)

        val merged = t.all().single()
        assertEquals(captured.id, merged.id)
        // The statement wins for date, description and amount...
        assertEquals(LocalDate.parse("2026-03-04"), merged.date)
        assertEquals("FARM STAND #36 GUELPH ON", merged.rawDescription)
        assertEquals(4_567, merged.amountCents)
        assertFalse(merged.provisional)
        assertEquals(SourceType.PDF, merged.sourceType)
        assertEquals(batchId, merged.importBatchId)
        // ...and the stored row keeps what the user did to it.
        assertEquals(t.restaurant, merged.subcategoryId)
        assertEquals(CategorySource.MANUAL, merged.categorySource)
        assertEquals("lunch with the team", merged.note)
        assertEquals(listOf(4_000L, 567L), t.app.transactions.getSplits(merged.id).map { it.amountCents })
    }

    @Test
    fun `an uncategorised capture takes the statement row's suggestion when merged`() = runBlocking<Unit> {
        val captured = pipeline.addDirect(
            t.candidate("Purchase alert 4567", 4_567, "2026-03-02", provisional = true), SourceType.NOTIFICATION,
        )
        assertNull(captured.subcategoryId)
        // Same amount, a day later, unrecognisable name: only a possible match until confirmed.
        val batchId = pipeline.stage(listOf(t.candidate("FARM BOY #36 GUELPH ON", 4_567, "2026-03-03")), SourceType.PDF, "st")
        val row = pipeline.reviewRows(batchId).single()
        assertEquals(StagedMatchKind.POSSIBLE_PROVISIONAL_MATCH, row.kind)
        pipeline.confirmProvisionalMatch(row.staged.id)
        assertEquals(listOf(StagedMatchKind.PROVISIONAL_MERGE), kinds(batchId))
        pipeline.commit(batchId)
        val merged = t.all().single()
        assertEquals(captured.id, merged.id)
        assertEquals(t.grocery, merged.subcategoryId)
        assertEquals(CategorySource.RULE, merged.categorySource)
        assertEquals("farm boy", merged.normalizedMerchant)
    }

    @Test
    fun `a tip or pre-authorisation difference is a possible match the user confirms`() = runBlocking<Unit> {
        val preAuth = pipeline.addDirect(
            t.candidate("BISTRO EXAMPLE", 5_000, "2026-03-02", provisional = true), SourceType.NOTIFICATION,
        )
        t.app.transactions.setSplits(preAuth.id, listOf(SplitPart(t.restaurant, 4_000), SplitPart(t.treats, 1_000)))
        val statementRow = t.candidate("BISTRO EXAMPLE GUELPH ON", 5_900, "2026-03-03")

        // Not confirmed: review shows it ticked as a possible match; nothing is merged yet.
        val unconfirmed = pipeline.stage(listOf(statementRow), SourceType.PDF, "statement")
        val row = pipeline.reviewRows(unconfirmed).single()
        assertEquals(StagedMatchKind.POSSIBLE_PROVISIONAL_MATCH, row.kind)
        assertEquals(preAuth.id, row.matched?.id)
        assertTrue(row.staged.include)
        pipeline.discard(unconfirmed)

        // Confirmed: merged, the final amount wins, and the split still adds up.
        val confirmed = pipeline.stage(listOf(statementRow), SourceType.PDF, "statement")
        pipeline.confirmProvisionalMatch(t.app.imports.getStaged(confirmed).single().id)
        val result = pipeline.commit(confirmed)
        assertEquals(listOf(preAuth.id), result.mergedProvisionalIds)
        val merged = t.all().single()
        assertEquals(5_900, merged.amountCents)
        assertFalse(merged.provisional)
        assertEquals(listOf(4_720L, 1_180L), t.app.transactions.getSplits(merged.id).map { it.amountCents })
    }

    @Test
    fun `an unconfirmed possible match is inserted and the capture is left alone`() = runBlocking<Unit> {
        val preAuth = pipeline.addDirect(
            t.candidate("BISTRO EXAMPLE", 5_000, "2026-03-02", provisional = true), SourceType.NOTIFICATION,
        )
        val batchId = pipeline.stage(listOf(t.candidate("BISTRO EXAMPLE", 5_900, "2026-03-03")), SourceType.PDF, "st")
        val result = pipeline.commit(batchId)
        assertEquals(1, result.insertedIds.size)
        assertTrue(result.mergedProvisionalIds.isEmpty())
        assertEquals(2, t.all().size)
        assertTrue(t.app.transactions.get(preAuth.id)!!.provisional)

        // "These are different": clearMatch has the same outcome, explicitly.
        val again = pipeline.stage(listOf(t.candidate("BISTRO EXAMPLE", 5_500, "2026-03-03")), SourceType.PDF, "st2")
        val row = t.app.imports.getStaged(again).single()
        assertEquals(preAuth.id, row.duplicateOfTransactionId)
        pipeline.clearMatch(row.id)
        assertEquals(listOf(StagedMatchKind.NEW), kinds(again))
    }

    @Test
    fun `a category picked in review is manual, teaches the index and reaches older rows`() = runBlocking<Unit> {
        val older = t.put("NEW PLACE NOBODY KNOWS #4", 2_000, "2026-02-01")
        val batchId = pipeline.stage(listOf(t.candidate("NEW PLACE NOBODY KNOWS #9", 1_000, "2026-03-03")), SourceType.SCREENSHOT, "s")
        val row = t.app.imports.getStaged(batchId).single()
        pipeline.setStagedCategory(row.id, t.restaurant)
        pipeline.setStagedNote(row.id, "  birthday  ")
        // A refresh (after any other edit) keeps the manual pick.
        pipeline.editStaged(row.id, amountCents = 1_100)
        val edited = t.app.imports.getStagedById(row.id)!!
        assertEquals(CategorySource.MANUAL, edited.suggestionSource)
        assertEquals(1_100, edited.amountCents)

        val inserted = t.app.transactions.get(pipeline.commit(batchId).insertedIds.single())!!
        assertEquals(t.restaurant, inserted.subcategoryId)
        assertEquals(CategorySource.MANUAL, inserted.categorySource)
        assertEquals("birthday", inserted.note)
        val mapping = t.app.merchantMappings.lookup("new place nobody knows")!!
        assertEquals(MappingSource.MANUAL, mapping.source)
        assertEquals(t.restaurant, mapping.subcategoryId)
        val olderNow = t.app.transactions.get(older.id)!!
        assertEquals(t.restaurant, olderNow.subcategoryId)
        assertEquals(CategorySource.INDEX, olderNow.categorySource)

        // The next import of that merchant is categorised from the index.
        val next = pipeline.stage(listOf(t.candidate("NEW PLACE NOBODY KNOWS #2", 700, "2026-03-09")), SourceType.SCREENSHOT, "s")
        assertEquals(CategorySource.INDEX, t.app.imports.getStaged(next).single().suggestionSource)
        pipeline.commit(next)
        assertEquals(2, t.app.merchantMappings.lookup("new place nobody knows")!!.hitCount)
    }

    @Test
    fun `fixing a misread amount re-runs duplicate detection`() = runBlocking<Unit> {
        t.put("BOOK SHOP", 2_500, "2026-03-04")
        val batchId = pipeline.stage(listOf(t.candidate("BOOK SHOP", 2_580, "2026-03-04")), SourceType.SCREENSHOT, "s")
        val row = t.app.imports.getStaged(batchId).single()
        assertEquals(listOf(StagedMatchKind.NEW), kinds(batchId))
        pipeline.editStaged(row.id, amountCents = 2_500)
        assertEquals(listOf(StagedMatchKind.DUPLICATE), kinds(batchId))
        assertFalse(t.app.imports.getStagedById(row.id)!!.include)
        assertThrows(IllegalArgumentException::class.java) { runBlocking { pipeline.editStaged(row.id, amountCents = 0) } }
    }

    @Test
    fun `exclusion rules apply at commit and review shows them beforehand`() = runBlocking<Unit> {
        val rule = t.app.exclusionRules.upsert(ExclusionRule(pattern = "monthly account fee"))
        val batchId = pipeline.stage(
            listOf(
                t.candidate("MONTHLY ACCOUNT FEE", 1_695, "2026-03-31", account = t.td),
                t.candidate("EXAMPLE GROCER", 4_210, "2026-03-30", account = t.td),
            ),
            SourceType.PDF, "statement",
        )
        assertEquals(listOf(rule.id, null), pipeline.reviewRows(batchId).map { it.excludedByRule?.id })
        pipeline.commit(batchId)
        val fee = t.all().single { it.rawDescription == "MONTHLY ACCOUNT FEE" }
        assertTrue(fee.excluded)
        assertEquals(rule.id, fee.excludedByRuleId)
        assertFalse(t.all().single { it.id != fee.id }.excluded)
    }

    @Test
    fun `AI suggestions apply above the threshold and stay visible below it`() = runBlocking<Unit> {
        val ai = FakeCategorizer(mapOf("sure thing shop" to (t.clothing to 0.9f), "vague vendor" to (t.restaurant to 0.4f)))
        t.useAi(categorizer = ai)
        val batchId = pipeline.stage(
            listOf(
                t.candidate("SURE THING SHOP #1", 3_000, "2026-03-02"),
                t.candidate("SURE THING SHOP #2", 3_500, "2026-03-03"),
                t.candidate("VAGUE VENDOR", 1_200, "2026-03-04"),
                t.candidate("FARM BOY #36", 4_000, "2026-03-05"),
            ),
            SourceType.SCREENSHOT, "s",
        )
        assertEquals(3, pipeline.suggestWithAi(batchId))
        // One question per merchant, and nothing the rules already answered.
        assertEquals(listOf("sure thing shop", "vague vendor"), ai.asked.map { it.normalizedMerchant })
        val review = pipeline.reviewRows(batchId)
        assertEquals(listOf(true, true, false, true), review.map { it.categoryWillApply })
        assertEquals(CategorySource.AI, review[2].staged.suggestionSource)
        assertEquals(t.restaurant, review[2].staged.suggestedSubcategoryId)
        assertEquals(0.4f, review[2].staged.suggestionConfidence)

        pipeline.commit(batchId)
        val sure = t.all().filter { it.normalizedMerchant == "sure thing shop" }
        assertTrue(sure.all { it.subcategoryId == t.clothing && it.categorySource == CategorySource.AI && it.categoryConfidence == 0.9f })
        val vague = t.all().single { it.normalizedMerchant == "vague vendor" }
        assertNull(vague.subcategoryId)
        assertEquals(CategorySource.NONE, vague.categorySource)
        // Only the confident answer was cached in the merchant index, marked as AI.
        assertEquals(MappingSource.AI, t.app.merchantMappings.lookup("sure thing shop")!!.source)
        assertNull(t.app.merchantMappings.lookup("vague vendor"))
    }

    @Test
    fun `AI being unavailable never blocks staging`() = runBlocking<Unit> {
        val batchId = pipeline.stage(listOf(t.candidate("VAGUE VENDOR", 1_200, "2026-03-04")), SourceType.SCREENSHOT, "s")
        assertEquals(0, pipeline.suggestWithAi(batchId))
        t.useAi(categorizer = FakeCategorizer(emptyMap()).apply { failWith = RuntimeException("offline") })
        assertEquals(0, pipeline.suggestWithAi(batchId))
        assertEquals(1, pipeline.commit(batchId).insertedIds.size)
    }

    @Test
    fun `discard drops the staged rows and writes nothing`() = runBlocking<Unit> {
        val batchId = pipeline.stage(listOf(t.candidate("EXAMPLE GROCER", 4_210, "2026-03-01")), SourceType.SCREENSHOT, "s")
        pipeline.discard(batchId)
        assertEquals(BatchStatus.DISCARDED, t.app.imports.getBatch(batchId)!!.status)
        assertTrue(t.app.imports.getStaged(batchId).isEmpty())
        assertTrue(t.all().isEmpty())
        assertThrows(IllegalStateException::class.java) { runBlocking { pipeline.commit(batchId) } }
    }

    @Test
    fun `commit triggers reconciliation for the imported dates`() = runBlocking<Unit> {
        val batchId = pipeline.stage(
            listOf(
                t.candidate("BMO MC Z7J2Q5", 152_340, "2026-03-20", account = t.td),
                t.candidate("PAYMENT RECEIVED - THANK YOU", 152_340, "2026-03-21", account = t.mastercard, direction = Direction.INCOME),
                t.candidate("EXAMPLE GROCER", 4_210, "2026-03-19", account = t.mastercard),
            ),
            SourceType.PDF, "two statements",
        )
        pipeline.commit(batchId)
        val link = t.app.reconciliation.getAll().single()
        assertEquals(LinkType.CARD_PAYMENT, link.type)
        assertEquals(LinkStatus.AUTO_APPLIED, link.status)
        assertEquals(2, t.all().count { it.linkGroupId == link.id })
        assertNull(t.all().single { it.rawDescription == "EXAMPLE GROCER" }.linkGroupId)
    }

    @Test
    fun `direct entry still normalises, categorises and excludes`() = runBlocking<Unit> {
        t.app.exclusionRules.upsert(ExclusionRule(pattern = "account fee"))
        val coffee = pipeline.addDirect(t.candidate("Tim Hortons #1234 Guelph ON", 525, "2026-03-02"))
        assertEquals("Tim Hortons", coffee.merchant)
        assertEquals(t.treats, coffee.subcategoryId)
        assertEquals(CategorySource.RULE, coffee.categorySource)
        assertEquals(SourceType.MANUAL, coffee.sourceType)
        assertFalse(coffee.provisional)

        val fee = pipeline.addDirect(t.candidate("Monthly account fee", 1_695, "2026-03-31", account = null, hint = "TD chequing"))
        assertEquals(t.td, fee.accountId)
        assertTrue(fee.excluded)
        assertNotNull(fee.excludedByRuleId)

        // The user's own category is MANUAL and teaches the index.
        val older = t.put("Yard Sale", 500, "2026-02-01")
        val manual = pipeline.addDirect(t.candidate("Yard sale", 2_000, "2026-03-07"), subcategoryId = t.clothing, note = " lamp ")
        assertEquals(CategorySource.MANUAL, manual.categorySource)
        assertEquals("lamp", manual.note)
        assertEquals(t.clothing, t.app.merchantMappings.lookup("yard sale")!!.subcategoryId)
        assertEquals(t.clothing, t.app.transactions.get(older.id)!!.subcategoryId)

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { pipeline.addDirect(t.candidate("x", 100, "2026-03-07", account = null)) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { pipeline.addDirect(t.candidate("x", 0, "2026-03-07")) }
        }
    }

    // ---- screenshot / PDF importer -----------------------------------------------------------

    private fun png(name: String) = SourceDocument(byteArrayOf(1, 2, 3, name.length.toByte()), "image/png", name)

    @Test
    fun `documents are extracted, staged and their private copy removed on commit`() = runBlocking<Unit> {
        val extractor = FakeExtractor(
            ExtractionResult(
                candidates = listOf(
                    t.candidate("FARM BOY #36 GUELPH ON", 4_567, "2026-03-02", account = null),
                    t.candidate("CORNER CAFE", 450, "2026-03-03", account = null),
                ),
                accountHint = "BMO Mastercard ending 9911",
                warnings = listOf("One row was cut off"),
                label = "BMO Mastercard, Mar 2026",
            ),
        )
        t.useAi(extractor = extractor)
        val outcome = t.app.documentImporter.importDocuments(listOf(png("a.png"), png("b.png")))
        assertTrue(outcome.succeeded)
        assertEquals(2, outcome.rowCount)
        assertEquals(listOf("One row was cut off"), outcome.warnings)
        assertEquals(2, extractor.seen.size)

        val batch = t.app.imports.getBatch(outcome.batchId)!!
        assertEquals(SourceType.SCREENSHOT, batch.sourceType)
        assertEquals("BMO Mastercard, Mar 2026, 2 rows", batch.sourceLabel)
        val payload = File(batch.rawPayloadPath!!)
        assertEquals(listOf("000.png", "001.png"), payload.list()!!.sorted())
        assertTrue(payload.absolutePath.startsWith(t.context.filesDir.absolutePath))
        // The document-level hint resolved the account for every row.
        assertTrue(t.app.imports.getStaged(batch.id).all { it.accountId == t.mastercard })

        pipeline.commit(batch.id)
        assertFalse(payload.exists())
        assertNull(t.app.imports.getBatch(batch.id)!!.rawPayloadPath)
        assertEquals(2, t.all().size)
    }

    @Test
    fun `a failed extraction keeps the files so it can be retried`() = runBlocking<Unit> {
        val extractor = FakeExtractor(failWith = AiNotConfiguredException())
        t.useAi(extractor = extractor)
        val failed = t.app.documentImporter.importDocuments(
            listOf(SourceDocument(byteArrayOf(9, 9), "application/pdf", "statement.pdf")), defaultAccountId = t.td,
        )
        assertFalse(failed.succeeded)
        assertEquals(0, failed.rowCount)
        val failedBatch = t.app.imports.getBatch(failed.batchId)!!
        assertEquals(BatchStatus.STAGED, failedBatch.status)
        assertEquals(SourceType.PDF, failedBatch.sourceType)
        assertNotNull(failedBatch.error)
        val payload = File(failedBatch.rawPayloadPath!!)
        assertEquals(listOf("000.pdf"), payload.list()!!.toList())

        // Still failing: the same batch stays, with the latest error.
        extractor.failWith = RuntimeException("No connection")
        val again = t.app.documentImporter.retry(failed.batchId)
        assertEquals(failed.batchId, again.batchId)
        assertEquals("No connection", t.app.imports.getBatch(failed.batchId)!!.error)

        // The key is added; retry reads the saved file and stages a fresh batch.
        extractor.failWith = null
        extractor.result = ExtractionResult(listOf(t.candidate("EXAMPLE GROCER", 4_210, "2026-03-01", account = null)))
        val retried = t.app.documentImporter.retry(failed.batchId, defaultAccountId = t.td)
        assertTrue(retried.succeeded)
        assertEquals("application/pdf", extractor.seen.last().mimeType)
        assertEquals(listOf<Byte>(9, 9), extractor.seen.last().bytes.toList())
        assertNull(t.app.imports.getBatch(failed.batchId))
        assertEquals(t.td, t.app.imports.getStaged(retried.batchId).single().accountId)
        assertEquals(1, t.app.imports.observeBatches().first().size)

        // Discarding removes the saved file as well.
        pipeline.discard(retried.batchId)
        assertFalse(payload.exists())
        assertThrows(IllegalStateException::class.java) { runBlocking { t.app.documentImporter.retry(retried.batchId) } }
    }

    @Test
    fun `unsupported files are refused before anything is stored`() = runBlocking<Unit> {
        t.useAi(extractor = FakeExtractor(ExtractionResult(emptyList())))
        val outcome = t.app.documentImporter.importDocuments(listOf(SourceDocument(byteArrayOf(1), "text/plain", "notes.txt")))
        assertFalse(outcome.succeeded)
        assertTrue(outcome.error!!.contains("text/plain"))
        assertTrue(t.all().isEmpty())
    }

    // ---- undo ----------------------------------------------------------------------------------

    @Test
    fun `undoing an import removes what it added, with splits and links, and nothing else`() = runBlocking<Unit> {
        val older = t.put("CORNER BAKERY", 900, "2026-03-01")
        val card = t.put("PAYMENT THANK YOU", 50_000, "2026-03-05", direction = Direction.INCOME)
        val batchId = pipeline.stage(
            listOf(
                t.candidate("FARM BOY #36 GUELPH ON", 4_567, "2026-03-02"),
                t.candidate("CARD PAYMENT", 50_000, "2026-03-05", account = t.td),
            ),
            SourceType.CSV, "CSV",
        )
        val ids = pipeline.commit(batchId).insertedIds
        val farm = t.all().single { it.normalizedMerchant == "farm boy" }
        val payment = t.all().single { it.accountId == t.td }
        t.app.transactions.setSplits(farm.id, listOf(SplitPart(t.grocery, 4_000), SplitPart(t.treats, 567)))
        if (t.app.transactions.get(card.id)!!.linkGroupId == null) {
            t.app.reconciliationService.linkManually(LinkType.CARD_PAYMENT, listOf(payment.id, card.id))
        }

        assertEquals(UndoImportResult(removed = 2, kept = 0), pipeline.previewUndo(batchId))
        assertEquals(UndoImportResult(removed = 2, kept = 0), pipeline.undo(batchId))

        assertEquals(setOf(older.id, card.id), t.all().map { it.id }.toSet())
        assertTrue(t.app.transactions.getSplits(farm.id).isEmpty())
        assertTrue(t.app.reconciliation.getAll().none { link -> link.transactionIdList.any { it in ids } })
        assertEquals(BatchStatus.UNDONE, t.app.imports.getBatch(batchId)!!.status)
        assertTrue(t.app.imports.getStaged(batchId).isEmpty())
        // The deletions reach the other phone as tombstones.
        assertTrue(t.app.transactions.getDirty().filter { it.id in ids }.let { rows -> rows.size == 2 && rows.all { it.deleted } })
        // An import is undone once, and one that was never added cannot be.
        assertThrows(IllegalStateException::class.java) { runBlocking { pipeline.undo(batchId) } }
    }

    @Test
    fun `undoing keeps the bank alert a statement confirmed, ready to be confirmed again`() = runBlocking<Unit> {
        val captured = pipeline.addDirect(t.candidate("FARM BOY", 4_567, "2026-03-02", provisional = true), SourceType.NOTIFICATION)
        val rows = listOf(t.candidate("FARM BOY #36 GUELPH ON", 4_567, "2026-03-03"), t.candidate("CORNER BAKERY", 900, "2026-03-03"))
        val first = pipeline.stage(rows, SourceType.PDF, "st")
        assertEquals(listOf(captured.id), pipeline.commit(first).mergedProvisionalIds)

        assertEquals(UndoImportResult(removed = 1, kept = 1), pipeline.undo(first))
        val left = t.all().single()
        assertEquals(captured.id, left.id)
        assertTrue(left.provisional)
        assertNull(left.importBatchId)

        val again = pipeline.commit(pipeline.stage(rows, SourceType.PDF, "st"))
        assertEquals(listOf(captured.id), again.mergedProvisionalIds)
        assertEquals(1, again.insertedIds.size)
    }

    @Test
    fun `undoing re-checks an import waiting for review`() = runBlocking<Unit> {
        val first = pipeline.stage(listOf(t.candidate("FARM BOY #36 GUELPH ON", 4_567, "2026-03-02")), SourceType.SCREENSHOT, "a")
        pipeline.commit(first)
        val waiting = pipeline.stage(listOf(t.candidate("FARM BOY #36 GUELPH ON", 4_567, "2026-03-02")), SourceType.CSV, "b")
        assertEquals(listOf(StagedMatchKind.DUPLICATE), kinds(waiting))
        assertThrows(IllegalStateException::class.java) { runBlocking { pipeline.undo(waiting) } }

        pipeline.undo(first)
        assertEquals(listOf(StagedMatchKind.NEW), kinds(waiting))
        assertTrue(t.app.imports.getStaged(waiting).single().include)
    }

    @Test
    fun `a batch still getting its suggestions is not listed for review`() = runBlocking<Unit> {
        val batch = t.app.importPipeline.stage(listOf(t.candidate("CORNER CAFE", 450, "2026-03-05")), SourceType.CSV, "csv")
        val imports = t.app.imports
        assertEquals(listOf(batch), imports.observeBatches(BatchStatus.STAGED).first().map { it.id })
        imports.whilePreparing(batch) {
            assertEquals(emptyList<String>(), imports.observeBatches(BatchStatus.STAGED).first().map { it.id })
            assertEquals(emptyList<String>(), imports.observeBatches().first().map { it.id })
        }
        assertEquals(listOf(batch), imports.observeBatches().first().map { it.id })
        // Listed again when the suggestions fail, too.
        runCatching { imports.whilePreparing(batch) { error("no network") } }
        assertEquals(listOf(batch), imports.observeBatches().first().map { it.id })
    }
}
