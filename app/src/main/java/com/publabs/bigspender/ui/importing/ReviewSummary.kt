package com.publabs.bigspender.ui.importing

import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.domain.ingest.StagedMatchKind
import com.publabs.bigspender.ingest.StagedReviewRow

/** What committing a staged batch would do, for the review screen's summary bar. */
data class ReviewSummary(
    val totalRows: Int = 0,
    /** Ticked rows commit inserts as new transactions. */
    val newCount: Int = 0,
    /** Ticked rows that complete an alert-captured (provisional) transaction instead of inserting. */
    val mergeCount: Int = 0,
    /** Rows left out because they are already stored or repeat another screenshot. */
    val duplicatesSkipped: Int = 0,
    /** Rows the user unticked that are not duplicates. */
    val uncheckedCount: Int = 0,
    /** Ticked rows waiting for a "same transaction?" answer (inserted as new unless confirmed). */
    val possibleMatches: Int = 0,
    /** Rows to be written that an exclusion rule will leave out of totals. */
    val excludedByRule: Int = 0,
    /** Rows to be written without a category that will apply. */
    val uncategorized: Int = 0,
    /** Ticked rows with no account; commit refuses while this is not zero. */
    val missingAccount: Int = 0,
    val expenseCents: Long = 0,
    val incomeCents: Long = 0,
) {
    /** Rows commit will write (insert or merge). */
    val writeCount: Int get() = newCount + mergeCount
    val canCommit: Boolean get() = writeCount > 0 && missingAccount == 0

    companion object {
        fun of(rows: List<StagedReviewRow>): ReviewSummary {
            var new = 0
            var merge = 0
            var duplicates = 0
            var unchecked = 0
            var possible = 0
            var excluded = 0
            var uncategorized = 0
            var missingAccount = 0
            var expense = 0L
            var income = 0L
            for (row in rows) {
                val staged = row.staged
                if (!staged.include) {
                    if (row.kind == StagedMatchKind.DUPLICATE || row.kind == StagedMatchKind.IN_BATCH_DUPLICATE) duplicates++ else unchecked++
                    continue
                }
                // Commit never writes a row that still points at a settled transaction, ticked or not.
                if (row.kind == StagedMatchKind.DUPLICATE) {
                    duplicates++
                    continue
                }
                if (row.kind == StagedMatchKind.PROVISIONAL_MERGE) merge++ else new++
                if (row.kind == StagedMatchKind.POSSIBLE_PROVISIONAL_MATCH) possible++
                if (staged.accountId == null) missingAccount++
                if (row.excludedByRule != null) excluded++
                if (staged.suggestedSubcategoryId == null || !row.categoryWillApply) uncategorized++
                if (staged.direction == Direction.EXPENSE) expense += staged.amountCents else income += staged.amountCents
            }
            return ReviewSummary(
                totalRows = rows.size, newCount = new, mergeCount = merge, duplicatesSkipped = duplicates,
                uncheckedCount = unchecked, possibleMatches = possible, excludedByRule = excluded,
                uncategorized = uncategorized, missingAccount = missingAccount, expenseCents = expense, incomeCents = income,
            )
        }
    }
}

/** Which rows of an import the review list shows. */
enum class ReviewFilter(val label: String) {
    ALL("All"), AI("AI suggestions"), NO_CATEGORY("No category");

    fun keeps(row: StagedReviewRow): Boolean = when (this) {
        ALL -> true
        // Claude's answers, sure or not; a guess the user took becomes their own pick and leaves.
        AI -> row.staged.suggestedSubcategoryId != null && row.staged.suggestionSource == CategorySource.AI
        NO_CATEGORY -> row.staged.suggestedSubcategoryId == null
    }
}
