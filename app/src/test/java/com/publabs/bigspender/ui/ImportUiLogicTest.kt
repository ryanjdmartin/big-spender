package com.publabs.bigspender.ui

import com.publabs.bigspender.data.entity.ExclusionRule
import com.publabs.bigspender.data.entity.StagedTransaction
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.domain.ingest.StagedMatchKind
import com.publabs.bigspender.ingest.StagedReviewRow
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.domain.csv.CsvDateFormat
import com.publabs.bigspender.domain.csv.CsvMapping
import com.publabs.bigspender.domain.csv.CsvReader
import com.publabs.bigspender.ui.importing.ColumnChoices
import com.publabs.bigspender.ui.importing.ImportProgress
import com.publabs.bigspender.ui.importing.ReceiptMatcher
import com.publabs.bigspender.ui.importing.SubcategoryLabel
import com.publabs.bigspender.ui.importing.ReviewFilter
import com.publabs.bigspender.ui.importing.ReviewSummary
import com.publabs.bigspender.ui.importing.ReviewUiState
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
    fun `review chips write a category path the way the rest of the app does`() {
        assertEquals("Food › Grocery", SubcategoryLabel("s1", "Food", "Grocery", CategoryKind.EXPENSE).path)
    }

    @Test
    fun `the review list can show only the AI suggestions or the rows without a category`() {
        fun ai(cents: Long, sure: Boolean) = row(cents, willApply = sure).let { it.copy(staged = it.staged.copy(suggestionSource = CategorySource.AI)) }
        val rows = listOf(row(100), ai(200, sure = true), ai(300, sure = false), row(400, category = null))
        val state = ReviewUiState(rows = rows, requestedFilter = ReviewFilter.AI)
        assertEquals(mapOf(ReviewFilter.ALL to 4, ReviewFilter.AI to 2, ReviewFilter.NO_CATEGORY to 1), state.filterCounts)
        assertEquals(listOf(200L, 300L), state.shownRows.map { it.staged.amountCents })
        assertEquals(listOf(400L), state.copy(requestedFilter = ReviewFilter.NO_CATEGORY).shownRows.map { it.staged.amountCents })
        // A guess the user took is their pick now; once none are left, everything shows again.
        val handled = state.copy(rows = listOf(row(100), row(200), row(300)))
        assertEquals(ReviewFilter.ALL, handled.filter)
        assertEquals(3, handled.shownRows.size)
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

    @Test
    fun `column choices become a mapping only when they are complete and do not overlap`() {
        assertNull(ColumnChoices().toMapping())
        val single = ColumnChoices(date = 0, format = CsvDateFormat.YMD, description = listOf(2, 1), amount = 3)
        assertEquals(CsvMapping(0, CsvDateFormat.YMD, descriptionColumns = listOf(2, 1), amountColumn = 3), single.toMapping())
        assertTrue(single.copy(swapped = true).toMapping()!!.flipped)
        assertNull(single.copy(format = null).toMapping())
        assertNull(single.copy(description = emptyList()).toMapping())
        assertNull(single.copy(amount = 0).toMapping())
        assertNull(single.copy(amount = 1).toMapping())

        val pair = single.copy(pair = true, out = 3, into = 4)
        assertEquals(CsvMapping(0, CsvDateFormat.YMD, descriptionColumns = listOf(2, 1), outColumn = 3, inColumn = 4), pair.toMapping())
        assertNull(pair.copy(into = 3).toMapping())
        assertNull(pair.copy(into = null).toMapping())
        // The swap chip is for a single column; a pair says which is which by itself.
        assertFalse(pair.copy(swapped = true).toMapping()!!.flipped)
    }

    @Test
    fun `column choices start from a guessed layout and keep its extra columns`() {
        val guess = CsvMapping(
            dateColumn = 2, dateFormat = CsvDateFormat.COMPACT, postedDateColumn = 3, descriptionColumns = listOf(5),
            amountColumn = 4, typeColumn = 6, cardColumn = 1, flipped = true,
        )
        val choices = ColumnChoices.of(guess)
        assertTrue(choices.swapped)
        assertEquals(guess, choices.toMapping())
        // Picking a kept column for something else takes it away from its old role.
        val moved = choices.copy(description = listOf(5, 3)).toMapping()!!
        assertNull(moved.postedDateColumn)
        // A different amount column no longer goes with the old debit / credit column.
        assertNull(choices.copy(amount = 7).toMapping()!!.typeColumn)

        val flippedPair = CsvMapping(0, CsvDateFormat.MDY, descriptionColumns = listOf(1), outColumn = 2, inColumn = 3, flipped = true)
        val shown = ColumnChoices.of(flippedPair)
        assertEquals(3, shown.out)
        assertEquals(2, shown.into)
        assertEquals(flippedPair.copy(outColumn = 3, inColumn = 2, flipped = false), shown.toMapping())
    }

    @Test
    fun `the date format of a picked column is the one most of its cells are written in`() {
        val table = CsvReader.parse("When,What\n03/04/2026,A\n13/04/2026,B\n14/04/2026,C\n")
        assertEquals(CsvDateFormat.DMY, ColumnChoices.dateFormatOf(table, 0))
        assertNull(ColumnChoices.dateFormatOf(table, 1))
    }

    @Test
    fun `progress text counts files and is absent for one file`() {
        assertNull(ImportProgress(0, 1).text)
        assertEquals("Reading file 1 of 3", ImportProgress(0, 3).text)
        assertEquals("Reading file 3 of 3", ImportProgress(2, 3).text)
        assertEquals("Reading file 3 of 3", ImportProgress(3, 3).text)
    }
}
