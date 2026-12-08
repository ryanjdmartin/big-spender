package com.publabs.bigspender.ui

import com.publabs.bigspender.data.entity.ExclusionRule
import com.publabs.bigspender.data.entity.StagedTransaction
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.domain.ingest.StagedMatchKind
import com.publabs.bigspender.ingest.StagedReviewRow
import com.publabs.bigspender.ai.TextImportLimits
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.ui.importing.ImportProgress
import com.publabs.bigspender.ui.importing.PasteDraft
import com.publabs.bigspender.ui.importing.ReceiptMatcher
import com.publabs.bigspender.ui.importing.SubcategoryLabel
import com.publabs.bigspender.ui.importing.ReviewSummary
import com.publabs.bigspender.ui.importing.SplitMath
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Review-screen summary maths and receipt-to-transaction matching. All data is invented. */
class ImportUiLogicTest {

    private fun row(
        cents: Long,
        kind: StagedMatchKind = StagedMatchKind.NEW,
        include: Boolean = true,
        direction: Direction = Direction.EXPENSE,
        account: String? = "visa",
        category: String? = "grocery",
        willApply: Boolean = category != null,
        excluded: Boolean = false,
    ) = StagedReviewRow(
        staged = StagedTransaction(
            batchId = "b", accountId = account, date = LocalDate.parse("2026-03-10"), amountCents = cents,
            direction = direction, rawDescription = "ROW $cents", include = include,
            suggestedSubcategoryId = category,
            suggestionSource = if (category == null) CategorySource.NONE else CategorySource.RULE,
        ),
        kind = kind,
        matched = null,
        excludedByRule = if (excluded) ExclusionRule(pattern = "fee") else null,
        categoryWillApply = willApply,
    )

    @Test
    fun `a short paste stays editable and a long one is held with a preview`() {
        val small = PasteDraft("2026-03-01 INVENTED SHOP 4.75" + "\n" + "2026-03-02 INVENTED CAFE 3.10")
        assertFalse(small.isLarge)
        assertTrue(small.canImport)
        assertEquals(small.text, small.preview)
        assertEquals("2 lines · 59 characters", small.countText)
        assertEquals("1 line · 1 character", PasteDraft("x").countText)
        assertFalse(PasteDraft("").canImport)
        assertFalse(PasteDraft("  ").canImport)
        assertEquals(0, PasteDraft("").lines)

        val rows = (1..1_200).map { "2026-03-01 INVENTED SHOP $it " + "x".repeat(180) }
        val large = PasteDraft(rows.joinToString("\n"))
        assertTrue(large.isLarge)
        assertTrue(large.canImport)
        assertEquals(1_200, large.lines)
        // The preview is a screenful however long the text is; the text itself is kept whole.
        val preview = large.preview.lines()
        assertEquals(PasteDraft.PREVIEW_HEAD_LINES + 1 + PasteDraft.PREVIEW_TAIL_LINES, preview.size)
        assertTrue(preview.first().startsWith("2026-03-01 INVENTED SHOP 1 "))
        assertTrue(preview.last().startsWith("2026-03-01 INVENTED SHOP 1200 "))
        assertTrue(preview.all { it.length <= PasteDraft.PREVIEW_LINE_CHARS + 1 })
        assertEquals("… 1,170 more lines …", preview[PasteDraft.PREVIEW_HEAD_LINES])
        assertEquals(rows.last(), large.text.lines().last())

        val tooBig = PasteDraft("x".repeat(TextImportLimits.MAX_CHARS + 1))
        assertFalse(tooBig.canImport)
        assertTrue(tooBig.problem!!.contains("too much text"))
        assertTrue(PasteDraft("a" + "\n".repeat(TextImportLimits.MAX_LINES)).problem != null)

        assertEquals("Reading part 3 of 5", ImportProgress(2, 5).text)
        assertEquals("Reading part 5 of 5", ImportProgress(5, 5).text)
        assertNull(ImportProgress(0, 1).text)
    }

    @Test
    fun `review chips write a category path the way the rest of the app does`() {
        assertEquals("Food › Grocery", SubcategoryLabel("s1", "Food", "Grocery", CategoryKind.EXPENSE).path)
    }

    @Test
    fun `summary counts what commit will write`() {
        val summary = ReviewSummary.of(
            listOf(
                row(1000),
                row(2550, category = null),
                row(40000, direction = Direction.INCOME),
                row(500, kind = StagedMatchKind.DUPLICATE, include = false),
                row(600, kind = StagedMatchKind.IN_BATCH_DUPLICATE, include = false),
                row(700, kind = StagedMatchKind.PROVISIONAL_MERGE),
                row(800, kind = StagedMatchKind.POSSIBLE_PROVISIONAL_MATCH, willApply = false),
                row(900, include = false),
                row(1500, excluded = true),
            ),
        )
        assertEquals(9, summary.totalRows)
        assertEquals(5, summary.newCount)
        assertEquals(1, summary.mergeCount)
        assertEquals(6, summary.writeCount)
        assertEquals(2, summary.duplicatesSkipped)
        assertEquals(1, summary.uncheckedCount)
        assertEquals(1, summary.possibleMatches)
        assertEquals(1, summary.excludedByRule)
        assertEquals(2, summary.uncategorized)
        assertEquals(1000L + 2550 + 700 + 800 + 1500, summary.expenseCents)
        assertEquals(40000L, summary.incomeCents)
        assertTrue(summary.canCommit)
    }

    @Test
    fun `a ticked row that still duplicates a stored transaction is not counted as written`() {
        val summary = ReviewSummary.of(listOf(row(500, kind = StagedMatchKind.DUPLICATE, include = true)))
        assertEquals(0, summary.writeCount)
        assertEquals(1, summary.duplicatesSkipped)
        assertEquals(0L, summary.expenseCents)
        assertFalse(summary.canCommit)
    }

    @Test
    fun `commit is blocked while a ticked row has no account but not by unticked ones`() {
        assertFalse(ReviewSummary.of(listOf(row(100), row(200, account = null))).canCommit)
        assertEquals(1, ReviewSummary.of(listOf(row(100), row(200, account = null))).missingAccount)
        assertTrue(ReviewSummary.of(listOf(row(100), row(200, account = null, include = false))).canCommit)
        assertFalse(ReviewSummary.of(emptyList()).canCommit)
    }

    private fun stored(id: String, description: String, cents: Long, date: String, direction: Direction = Direction.EXPENSE) =
        Transaction(
            id = id, accountId = "visa", date = LocalDate.parse(date), amountCents = cents, direction = direction,
            rawDescription = description, merchant = description, normalizedMerchant = description.lowercase(),
        )

    @Test
    fun `receipt matches the same total near its date and prefers the similar merchant`() {
        val candidates = ReceiptMatcher.rank(
            totalCents = 8423,
            date = LocalDate.parse("2026-03-10"),
            merchant = "Walmart Supercentre",
            transactions = listOf(
                stored("other", "SHELL 1234", 8423, "2026-03-10"),
                stored("walmart", "WALMART SUPERCENTRE", 8423, "2026-03-11"),
                stored("far", "WALMART SUPERCENTRE", 8423, "2026-03-25"),
                stored("refund", "WALMART SUPERCENTRE", 8423, "2026-03-10", Direction.INCOME),
                stored("unrelated", "WALMART SUPERCENTRE", 1200, "2026-03-10"),
            ),
        )
        assertEquals(listOf("walmart", "other"), candidates.map { it.transaction.id })
        assertTrue(candidates.first().exactAmount)
        assertEquals(1L, candidates.first().daysApart)
    }

    @Test
    fun `receipt accepts a near amount for a tip and ranks the exact amount first`() {
        val candidates = ReceiptMatcher.rank(
            totalCents = 5000,
            date = LocalDate.parse("2026-03-10"),
            merchant = "Thai Place",
            transactions = listOf(
                stored("tipped", "THAI PLACE", 5750, "2026-03-10"),
                stored("exact", "THAI PLACE", 5000, "2026-03-10"),
                stored("double", "THAI PLACE", 10000, "2026-03-10"),
            ),
        )
        assertEquals(listOf("exact", "tipped"), candidates.map { it.transaction.id })
        assertFalse(candidates[1].exactAmount)
    }

    @Test
    fun `receipt without a readable total falls back to merchant name`() {
        val transactions = listOf(stored("a", "COSTCO WHOLESALE", 21000, "2026-03-09"), stored("b", "SHELL 1234", 4000, "2026-03-09"))
        val candidates = ReceiptMatcher.rank(null, LocalDate.parse("2026-03-10"), "Costco Wholesale", transactions)
        assertEquals(listOf("a"), candidates.map { it.transaction.id })
        assertTrue(ReceiptMatcher.rank(null, null, null, transactions).isEmpty())
    }

    @Test
    fun `scaling splits keeps the exact total`() {
        assertEquals(listOf(5750L, 3450L, 2300L), SplitMath.scaleToTotal(listOf(5000, 3000, 2000), 11500))
        assertEquals(listOf(5999L, 3000L, 2501L), SplitMath.scaleToTotal(listOf(5217, 2609, 2174), 11500))
        val thirds = SplitMath.scaleToTotal(listOf(100, 100, 100), 1000)!!
        assertEquals(1000L, thirds.sum())
        assertEquals(listOf(333L, 333L, 334L), thirds)
        assertNull(SplitMath.scaleToTotal(emptyList(), 100))
        assertNull(SplitMath.scaleToTotal(listOf(0, 0), 100))
        assertNull(SplitMath.scaleToTotal(listOf(100, 0), 500))
    }
}
