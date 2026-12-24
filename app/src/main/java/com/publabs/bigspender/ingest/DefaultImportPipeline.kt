package com.publabs.bigspender.ingest

import kotlinx.coroutines.flow.first
import com.publabs.bigspender.data.entity.ExclusionRule
import com.publabs.bigspender.data.entity.ImportBatch
import com.publabs.bigspender.data.entity.StagedTransaction
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.BatchStatus
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.MappingSource
import com.publabs.bigspender.data.model.SourceType
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.data.repo.AccountRepository
import com.publabs.bigspender.data.repo.ExclusionRuleRepository
import com.publabs.bigspender.data.repo.ImportRepository
import com.publabs.bigspender.data.repo.MerchantMappingRepository
import com.publabs.bigspender.data.repo.SplitPart
import com.publabs.bigspender.data.repo.TransactionRepository
import com.publabs.bigspender.data.repo.TransactionRunner
import com.publabs.bigspender.domain.categorize.CategorizationEngine
import com.publabs.bigspender.domain.categorize.CategorizationRequest
import com.publabs.bigspender.domain.categorize.CategorizationService
import com.publabs.bigspender.domain.categorize.MerchantNormalizer
import com.publabs.bigspender.domain.exclude.ExclusionMatcher
import com.publabs.bigspender.domain.ingest.AccountResolver
import com.publabs.bigspender.domain.ingest.DuplicateMatcher
import com.publabs.bigspender.domain.ingest.DuplicateScorer
import com.publabs.bigspender.domain.ingest.ProvisionalMatcher
import com.publabs.bigspender.domain.ingest.StagedMatch
import com.publabs.bigspender.domain.ingest.StagedMatchKind
import com.publabs.bigspender.domain.ingest.toDedupeItem
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** A staged row with everything the review screen needs to draw it. */
data class StagedReviewRow(
    val staged: StagedTransaction,
    val kind: StagedMatchKind,
    /** The stored transaction it duplicates or would merge into, if any. */
    val matched: Transaction?,
    /** The exclusion rule that will exclude the row from totals on commit, if any. */
    val excludedByRule: ExclusionRule?,
    /** False when the suggestion is an AI guess under the confidence threshold (shown, not applied). */
    val categoryWillApply: Boolean,
)

/**
 * The staging pipeline. Besides [ImportPipeline] it offers the edits the review screen makes to a
 * staged batch and a direct path ([addDirect]) for manual entry and notification captures.
 *
 * [afterCommit] is called with the date range of the rows a commit or direct add wrote (the
 * container wires reconciliation detection to it); its failures never fail the commit.
 * [removeLinked] clears the reconciliation links of transactions an undo is about to delete, then
 * calls the given block to delete them.
 */
class DefaultImportPipeline(
    private val accounts: AccountRepository,
    private val transactions: TransactionRepository,
    private val imports: ImportRepository,
    private val exclusionRules: ExclusionRuleRepository,
    private val merchantMappings: MerchantMappingRepository,
    private val categorization: CategorizationService,
    private val tx: TransactionRunner,
    private val currentUid: () -> String? = { null },
    private val afterCommit: suspend (from: LocalDate, to: LocalDate) -> Unit = { _, _ -> },
    private val removeLinked: suspend (ids: Set<String>, remove: suspend () -> Unit) -> Unit = { _, remove -> remove() },
) : ImportPipeline {

    // ---- staging -------------------------------------------------------------------------------

    override suspend fun stage(candidates: List<CandidateTransaction>, sourceType: SourceType, label: String): String =
        stageDocuments(listOf(candidates), sourceType, label)

    /**
     * [stage] for an import made of several documents (e.g. screenshots extracted one by one).
     * Rows repeated between documents are flagged as in-batch duplicates; rows repeated inside one
     * document are kept, because legitimate repeats exist.
     *
     * @param defaultAccountId account for candidates that carry neither an id nor a resolvable hint.
     * @param documentAccountHint clue that applies to every row ("CIBC Visa ending 1234").
     * @param rawPayloadPath app-private copy of the source files, deleted on commit / discard.
     */
    suspend fun stageDocuments(
        documents: List<List<CandidateTransaction>>,
        sourceType: SourceType,
        label: String,
        defaultAccountId: String? = null,
        documentAccountHint: String? = null,
        rawPayloadPath: String? = null,
    ): String {
        val allAccounts = accounts.getAll()
        val knownIds = accounts.getAll(includeArchived = true).mapTo(HashSet()) { it.id }
        val hinted = AccountResolver.resolve(documentAccountHint, allAccounts)?.id
        // Thousands of rows usually carry a handful of distinct clues (or none): resolve each once.
        val resolvedHints = HashMap<String, String?>()
        val exactDates = sourceType == SourceType.CSV
        val stagedDocs = documents.mapIndexed { documentIndex, document ->
            document.mapIndexed { position, c ->
                val merchant = MerchantNormalizer.normalize(c.rawDescription)
                StagedTransaction(
                    batchId = "",
                    // Keeps the row's document, so refresh() can redo the between-documents comparison.
                    sortOrder = documentIndex * StagedTransaction.DOCUMENT_STRIDE + position,
                    accountId = c.accountId?.takeIf { it in knownIds }
                        ?: c.accountHint?.let { hint -> resolvedHints.getOrPut(hint) { AccountResolver.resolve(hint, allAccounts)?.id } }
                        ?: hinted
                        ?: defaultAccountId,
                    accountHint = c.accountHint ?: documentAccountHint,
                    date = c.date,
                    postedDate = c.postedDate,
                    amountCents = c.amountCents,
                    direction = c.direction,
                    rawDescription = c.rawDescription.trim(),
                    merchant = merchant.display,
                    normalizedMerchant = merchant.key,
                    provisional = c.provisional,
                    suggestedSubcategoryId = c.subcategoryId,
                    suggestionSource = if (c.subcategoryId == null) CategorySource.NONE else CategorySource.FILE,
                )
            }
        }
        var rows = categorization.suggestForStaged(stagedDocs.flatten())

        if (stagedDocs.size > 1) {
            val inBatch = DuplicateMatcher.acrossDocuments(stagedDocs.map { doc -> doc.map { it.toDedupeItem(exactDates) } })
            rows = rows.map { row ->
                val match = inBatch[row.id] ?: return@map row
                row.copy(duplicateOfTransactionId = null, duplicateScore = match.score, include = false)
            }
        }
        rows = matchAgainstDatabase(rows, resetInclude = true, exactDates = exactDates)
        return imports.createBatch(sourceType, label, rows, rawPayloadPath, keepSortOrder = true).id
    }

    /**
     * Redoes the between-documents comparison of [stageDocuments] for rows that were edited.
     * A row that now repeats one from an earlier document is flagged (and unticked); a flagged row
     * that no longer repeats anything is opened up for the database comparison again. Rows that
     * stay flagged keep the user's tick; a match the user confirmed by hand is left alone.
     */
    private fun matchAcrossDocuments(rows: List<StagedTransaction>, exactDates: Boolean): List<StagedTransaction> {
        val documents = rows.groupBy { it.documentIndex }.toSortedMap().values.toList()
        if (documents.size < 2) return rows
        val inBatch = DuplicateMatcher.acrossDocuments(documents.map { doc -> doc.map { it.toDedupeItem(exactDates) } })
        return rows.map { row ->
            val match = inBatch[row.id]
            val wasFlagged = isInBatchDuplicate(row)
            when {
                isUserConfirmedMatch(row) -> row
                match != null -> row.copy(
                    duplicateOfTransactionId = null,
                    duplicateScore = match.score,
                    include = if (wasFlagged) row.include else false,
                )
                wasFlagged -> row.copy(duplicateScore = null)
                else -> row
            }
        }
    }

    /**
     * Compares the rows that are not in-batch duplicates with stored transactions: first with
     * provisional (notification / pending) rows to merge into, then with ordinary rows for
     * duplicates. One stored row is claimed by at most one staged row.
     */
    private suspend fun matchAgainstDatabase(
        rows: List<StagedTransaction>,
        resetInclude: Boolean,
        /** What each row was before this pass; worked out from [rows] when not given. */
        previousKinds: Map<String, StagedMatchKind>? = null,
        /** The batch is a bank's own export (CSV): see [DedupeItem.exactDates]. */
        exactDates: Boolean = false,
    ): List<StagedTransaction> {
        val open = rows.filter { !isInBatchDuplicate(it) && !isUserConfirmedMatch(it) && it.accountId != null }
        val previous = previousKinds ?: if (resetInclude) emptyMap() else kindsOf(rows)
        val matches = HashMap<String, Pair<Transaction, Float>>()
        if (open.isNotEmpty()) {
            val from = open.minOf { it.date }.minusDays(DuplicateScorer.DATE_WINDOW_DAYS + 1)
            val to = open.maxOf { maxOf(it.date, it.postedDate ?: it.date) }.plusDays(DuplicateScorer.DATE_WINDOW_DAYS + 1)
            val stored = transactions.query(TransactionFilter(from = from, to = to, limit = Int.MAX_VALUE))
            val storedById = stored.associateBy { it.id }
            val claimed = rows.filter { isUserConfirmedMatch(it) }.mapNotNullTo(HashSet()) { it.duplicateOfTransactionId }
            val items = open.map { it.toDedupeItem(exactDates) }

            val provisional = stored.filter { it.provisional && it.id !in claimed }.map { it.toDedupeItem() }
            val merges = DuplicateMatcher.matchOneToOne(items, provisional, MIN_PROVISIONAL_SCORE, ProvisionalMatcher::score)
            merges.values.forEach { matches[it.candidateKey] = storedById.getValue(it.matchedKey) to it.score }

            val settled = stored.filter { !it.provisional }.map { it.toDedupeItem() }
            val duplicates = DuplicateMatcher.matchOneToOne(items.filter { it.key !in merges }, settled, exactAmountOnly = true)
            // A detected score stays under CONFIRMED_SCORE, which marks a match the user confirmed.
            duplicates.values.forEach {
                matches[it.candidateKey] = storedById.getValue(it.matchedKey) to it.score.coerceAtMost(MAX_DETECTED_SCORE)
            }
        }
        val openIds = open.mapTo(HashSet()) { it.id }
        return rows.map { row ->
            if (isInBatchDuplicate(row) || isUserConfirmedMatch(row)) return@map row
            val match = matches[row.id].takeIf { row.id in openIds }
            val updated = row.copy(duplicateOfTransactionId = match?.first?.id, duplicateScore = match?.second)
            val kind = StagedMatch.kindOf(updated, match?.first)
            val include = when {
                resetInclude -> StagedMatch.defaultInclude(kind)
                // Keep the user's tick unless the row changed between "duplicate" and "not a duplicate".
                StagedMatch.defaultInclude(kind) != StagedMatch.defaultInclude(previous[row.id] ?: kind) ->
                    StagedMatch.defaultInclude(kind)
                else -> row.include
            }
            updated.copy(include = include)
        }
    }

    private suspend fun kindsOf(rows: List<StagedTransaction>): Map<String, StagedMatchKind> {
        val matched = transactions.getByIds(rows.mapNotNull { it.duplicateOfTransactionId }).associateBy { it.id }
        return rows.associate { it.id to StagedMatch.kindOf(it, it.duplicateOfTransactionId?.let(matched::get)) }
    }

    private fun isInBatchDuplicate(row: StagedTransaction) =
        row.duplicateOfTransactionId == null && row.duplicateScore != null

    private fun isUserConfirmedMatch(row: StagedTransaction) =
        row.duplicateOfTransactionId != null && (row.duplicateScore ?: 0f) >= ProvisionalMatcher.CONFIRMED_SCORE

    /**
     * Re-runs merchant normalisation, category suggestions and duplicate detection for a staged
     * batch after an edit. The edit helpers below call it; category picks made in review survive.
     */
    suspend fun refresh(batchId: String) = refresh(batchId, previousKinds = null)

    /** [previousKinds]: what the rows were before stored transactions they matched were deleted. */
    private suspend fun refresh(batchId: String, previousKinds: Map<String, StagedMatchKind>?) {
        val stored = imports.getStaged(batchId)
        if (stored.isEmpty()) return
        val before = previousKinds ?: kindsOf(stored)
        val rows = stored.map { row ->
            val merchant = MerchantNormalizer.normalize(row.rawDescription)
            row.copy(merchant = merchant.display, normalizedMerchant = merchant.key)
        }
        val exactDates = imports.getBatch(batchId)?.sourceType == SourceType.CSV
        val suggested = matchAcrossDocuments(categorization.suggestForStaged(rows), exactDates)
        imports.upsertStaged(matchAgainstDatabase(suggested, resetInclude = false, previousKinds = before, exactDates = exactDates))
    }

    /** Asks Claude for the rows without a suggestion. Returns how many rows received one. */
    suspend fun suggestWithAi(batchId: String): Int {
        val rows = imports.getStaged(batchId)
        val updated = categorization.aiSuggestForStaged(rows)
        val changed = updated.filterIndexed { i, row -> row != rows[i] }
        if (changed.isNotEmpty()) imports.upsertStaged(changed)
        return changed.size
    }

    // ---- review --------------------------------------------------------------------------------

    suspend fun reviewRows(batchId: String): List<StagedReviewRow> = buildReviewRows(imports.getStaged(batchId))

    fun observeReviewRows(batchId: String): Flow<List<StagedReviewRow>> =
        imports.observeStaged(batchId).map { buildReviewRows(it) }

    private suspend fun buildReviewRows(rows: List<StagedTransaction>): List<StagedReviewRow> {
        val matched = transactions.getByIds(rows.mapNotNull { it.duplicateOfTransactionId }).associateBy { it.id }
        val rules = exclusionRules.getEnabled()
        return rows.map { row ->
            val match = row.duplicateOfTransactionId?.let(matched::get)
            StagedReviewRow(
                staged = row,
                kind = StagedMatch.kindOf(row, match),
                matched = match,
                excludedByRule = ExclusionMatcher.firstMatch(rules, row.rawDescription, row.accountId),
                categoryWillApply = categoryToApply(row) != null,
            )
        }
    }

    /** Sets the account of every row in the batch (the usual fix when a screenshot named none). */
    suspend fun setBatchAccount(batchId: String, accountId: String) {
        imports.upsertStaged(imports.getStaged(batchId).map { it.copy(accountId = accountId) })
        refresh(batchId)
    }

    /**
     * Swaps money in and money out for every row of one document of the batch (a CSV file whose
     * sign convention was guessed the wrong way round), then re-runs suggestions and detection.
     */
    suspend fun flipDirections(batchId: String, documentIndex: Int) {
        val rows = imports.getStaged(batchId).filter { it.documentIndex == documentIndex }
        if (rows.isEmpty()) return
        imports.upsertStaged(
            rows.map { it.copy(direction = if (it.direction == Direction.EXPENSE) Direction.INCOME else Direction.EXPENSE) },
        )
        refresh(batchId)
    }

    suspend fun setStagedAccount(stagedId: String, accountId: String) {
        val row = imports.getStagedById(stagedId) ?: return
        imports.upsertStaged(row.copy(accountId = accountId))
        refresh(row.batchId)
    }

    /** The user's category pick in review (null clears it). Committed as a MANUAL choice. */
    suspend fun setStagedCategory(stagedId: String, subcategoryId: String?) {
        val row = imports.getStagedById(stagedId) ?: return
        imports.upsertStaged(
            row.copy(
                suggestedSubcategoryId = subcategoryId,
                suggestionSource = if (subcategoryId == null) CategorySource.NONE else CategorySource.MANUAL,
                suggestionConfidence = null,
            ),
        )
    }

    /**
     * Ticks or unticks a row. Ticking a row flagged as a duplicate means "this is not a duplicate":
     * the flag is cleared and commit inserts it.
     */
    suspend fun setStagedInclude(stagedId: String, include: Boolean) {
        val row = imports.getStagedById(stagedId) ?: return
        if (!include) {
            imports.upsertStaged(row.copy(include = false))
            return
        }
        val matched = row.duplicateOfTransactionId?.let { transactions.get(it) }
        val kind = StagedMatch.kindOf(row, matched)
        val cleared = kind == StagedMatchKind.DUPLICATE || kind == StagedMatchKind.IN_BATCH_DUPLICATE
        imports.upsertStaged(
            if (cleared) row.copy(include = true, duplicateOfTransactionId = null, duplicateScore = null)
            else row.copy(include = true),
        )
    }

    /** Ticks every row that is not flagged as a duplicate, or unticks everything. */
    suspend fun setAllIncluded(batchId: String, include: Boolean) {
        val rows = imports.getStaged(batchId)
        val matched = transactions.getByIds(rows.mapNotNull { it.duplicateOfTransactionId }).associateBy { it.id }
        imports.upsertStaged(
            rows.map { row ->
                val kind = StagedMatch.kindOf(row, row.duplicateOfTransactionId?.let(matched::get))
                row.copy(include = include && StagedMatch.defaultInclude(kind))
            },
        )
    }

    /** "Yes, this is the final version of that pending transaction": commit will merge them. */
    suspend fun confirmProvisionalMatch(stagedId: String) {
        val row = imports.getStagedById(stagedId) ?: return
        if (row.duplicateOfTransactionId == null) return
        imports.upsertStaged(row.copy(duplicateScore = ProvisionalMatcher.CONFIRMED_SCORE, include = true))
    }

    /** "These are different transactions": forgets the duplicate / merge match; commit inserts the row. */
    suspend fun clearMatch(stagedId: String) {
        val row = imports.getStagedById(stagedId) ?: return
        imports.upsertStaged(row.copy(duplicateOfTransactionId = null, duplicateScore = null, include = true))
    }

    /** Fixes a misread value on a staged row; only non-null arguments change. Re-runs detection. */
    suspend fun editStaged(
        stagedId: String,
        date: LocalDate? = null,
        amountCents: Long? = null,
        direction: Direction? = null,
        rawDescription: String? = null,
    ) {
        val row = imports.getStagedById(stagedId) ?: return
        require(amountCents == null || amountCents > 0) { "Amount must be positive" }
        imports.upsertStaged(
            row.copy(
                date = date ?: row.date,
                amountCents = amountCents ?: row.amountCents,
                direction = direction ?: row.direction,
                rawDescription = rawDescription?.trim() ?: row.rawDescription,
            ),
        )
        refresh(row.batchId)
    }

    suspend fun setStagedNote(stagedId: String, note: String?) {
        val row = imports.getStagedById(stagedId) ?: return
        imports.upsertStaged(row.copy(note = note?.trim()?.takeIf(String::isNotEmpty)))
    }

    // ---- commit / discard ----------------------------------------------------------------------

    /**
     * @throws IllegalStateException when the batch is not STAGED or a ticked row has no account.
     */
    override suspend fun commit(batchId: String): CommitResult = commit(batchId, onStored = {})

    /**
     * [commit] for a screen: [onStored] gets the result as soon as the rows are in and the batch is
     * COMMITTED. The follow-ups after that (other waiting imports are checked again, links are
     * looked for) can ask Claude, so this may return only minutes later.
     */
    suspend fun commit(batchId: String, onStored: (CommitResult) -> Unit): CommitResult {
        val batch = checkNotNull(imports.getBatch(batchId)) { "No import batch $batchId" }
        check(batch.status == BatchStatus.STAGED) { "Import is already ${batch.status.name.lowercase()}" }
        val rows = imports.getStaged(batchId)
        val included = rows.filter { it.include }
        val missingAccount = included.count { it.accountId == null }
        check(missingAccount == 0) { "$missingAccount row(s) still need an account" }

        val rules = exclusionRules.getEnabled()
        val uid = currentUid()
        val inserted = ArrayList<Transaction>()
        val merged = ArrayList<Transaction>()
        val taught = LinkedHashSet<String>()
        val indexHits = HashMap<String, Int>()

        tx.run {
            for (row in included) {
                val matched = row.duplicateOfTransactionId?.let { transactions.get(it) }
                val category = categoryToApply(row)
                val rule = ExclusionMatcher.firstMatch(rules, row.rawDescription, row.accountId)
                when (StagedMatch.kindOf(row, matched)) {
                    // Only reachable when the provisional twin was settled by another import meanwhile.
                    StagedMatchKind.DUPLICATE -> continue
                    StagedMatchKind.PROVISIONAL_MERGE -> {
                        val result = merge(matched!!, row, batch, category, rule) ?: continue
                        merged += result
                        if (category != null && result.subcategoryId == category.subcategoryId &&
                            matched.subcategoryId == null
                        ) {
                            noteCategory(row, category, taught, indexHits)
                        }
                    }
                    else -> {
                        inserted += transactions.upsert(
                            Transaction(
                                accountId = row.accountId!!,
                                date = row.date,
                                postedDate = row.postedDate,
                                amountCents = row.amountCents,
                                direction = row.direction,
                                rawDescription = row.rawDescription,
                                merchant = row.merchant,
                                normalizedMerchant = row.normalizedMerchant,
                                subcategoryId = category?.subcategoryId,
                                categorySource = category?.source ?: CategorySource.NONE,
                                categoryConfidence = category?.confidence,
                                note = row.note,
                                excluded = rule != null,
                                excludedByRuleId = rule?.id,
                                provisional = row.provisional,
                                sourceType = batch.sourceType,
                                importBatchId = batch.id,
                                createdByUid = uid,
                            ),
                        )
                        if (category != null) noteCategory(row, category, taught, indexHits)
                    }
                }
            }
            for (merchant in taught) {
                val row = included.last { it.normalizedMerchant == merchant && it.suggestionSource == CategorySource.MANUAL }
                merchantMappings.learn(merchant, row.suggestedSubcategoryId!!, MappingSource.MANUAL)
            }
            indexHits.forEach { (merchant, count) -> merchantMappings.recordHit(merchant, count) }
            imports.upsertBatch(batch.copy(status = BatchStatus.COMMITTED, rawPayloadPath = null, error = null))
        }
        val result = CommitResult(
            batchId = batchId,
            insertedIds = inserted.map { it.id },
            mergedProvisionalIds = merged.map { it.id },
            skipped = rows.size - inserted.size - merged.size,
        )
        onStored(result)

        deletePayload(batch)
        // Other imports still waiting for review were checked for duplicates before these rows
        // existed; check them again so an overlapping screenshot and CSV cannot both be added.
        if (inserted.isNotEmpty() || merged.isNotEmpty()) refreshWaiting(except = batchId)
        // A category picked in review also applies to that merchant's older uncategorised rows.
        taught.forEach { categorization.applyMappingToUncategorized(it) }
        val written = inserted + merged
        if (written.isNotEmpty()) notifyCommitted(written.minOf { it.date }, written.maxOf { it.date })
        return result
    }

    private suspend fun waitingIds(except: String): List<String> =
        imports.observeBatches(BatchStatus.STAGED).first().map { it.id }.filter { it != except }

    private suspend fun refreshWaiting(except: String) =
        waitingIds(except).forEach { other -> runCatching { refresh(other) } }

    // ---- undo ----------------------------------------------------------------------------------

    private class UndoPlan(val remove: List<Transaction>, val keep: List<Transaction>)

    /**
     * A row the import merged into existed before it. The staged rows, kept after a commit, tell
     * which those are: a merged row still has the id its staged row was matched to.
     */
    private suspend fun undoPlan(batchId: String): UndoPlan {
        val mergedIds = imports.getStaged(batchId).filter { it.include }.mapNotNullTo(HashSet()) { it.duplicateOfTransactionId }
        val (keep, remove) = transactions.getByBatch(batchId).partition { it.id in mergedIds }
        return UndoPlan(remove, keep)
    }

    /** What [undo] would do now. */
    suspend fun previewUndo(batchId: String): UndoImportResult =
        undoPlan(batchId).let { UndoImportResult(removed = it.remove.size, kept = it.keep.size) }

    /**
     * Takes a committed import back out: the transactions it created are deleted (with their splits
     * and links, whatever was edited on them since), and the batch is marked UNDONE. A provisional
     * row it had confirmed stays, provisional again, with the statement's date and amount (what the
     * alert said is not stored), so that importing the statement again merges with it again.
     * Categories taught to merchants during review are kept.
     *
     * @throws IllegalStateException when the batch is not a committed one.
     */
    suspend fun undo(batchId: String): UndoImportResult {
        val batch = checkNotNull(imports.getBatch(batchId)) { "No import batch $batchId" }
        check(batch.status == BatchStatus.COMMITTED) { "Only an import that was added can be undone" }
        val plan = undoPlan(batchId)
        // Taken before the rows go, so that a waiting row unticked as their duplicate is ticked again.
        val waiting = waitingIds(except = batchId).associateWith { kindsOf(imports.getStaged(it)) }
        removeLinked(plan.remove.mapTo(HashSet()) { it.id }) {
            tx.run {
                plan.remove.forEach { transactions.delete(it.id) }
                plan.keep.forEach { row -> transactions.update(row.id) { it.copy(provisional = true, importBatchId = null) } }
                imports.getStaged(batchId).forEach { imports.deleteStaged(it.id) }
                imports.upsertBatch(batch.copy(status = BatchStatus.UNDONE))
            }
        }
        val touched = plan.remove + plan.keep
        if (touched.isNotEmpty()) {
            // Rows of waiting imports that were duplicates of these no longer are, and the other side
            // of a removed transfer or card payment may match something else.
            waiting.forEach { (other, before) -> runCatching { refresh(other, before) } }
            notifyCommitted(touched.minOf { it.date }, touched.maxOf { it.date })
        }
        return UndoImportResult(removed = plan.remove.size, kept = plan.keep.size)
    }

    private class AppliedCategory(val subcategoryId: String, val source: CategorySource, val confidence: Float?)

    /** The staged suggestion as it will be written, or null (none, or an AI guess under the threshold). */
    private fun categoryToApply(row: StagedTransaction): AppliedCategory? {
        val subcategoryId = row.suggestedSubcategoryId ?: return null
        return when (row.suggestionSource) {
            CategorySource.NONE -> null
            CategorySource.AI ->
                if ((row.suggestionConfidence ?: 0f) >= CategorizationEngine.AI_CONFIDENCE_THRESHOLD) {
                    AppliedCategory(subcategoryId, CategorySource.AI, row.suggestionConfidence)
                } else {
                    null
                }
            // Somebody chose it, row by row, before the import: kept like a choice made here. It is
            // not taught ([noteCategory] sees the staged source), because one file can hold years
            // of one-off choices for the same shop.
            CategorySource.MANUAL, CategorySource.FILE -> AppliedCategory(subcategoryId, CategorySource.MANUAL, null)
            else -> AppliedCategory(subcategoryId, row.suggestionSource, row.suggestionConfidence)
        }
    }

    private fun noteCategory(
        row: StagedTransaction,
        category: AppliedCategory,
        taught: MutableSet<String>,
        indexHits: MutableMap<String, Int>,
    ) {
        if (row.normalizedMerchant.isBlank()) return
        if (row.suggestionSource == CategorySource.FILE) return
        when (category.source) {
            CategorySource.MANUAL -> taught += row.normalizedMerchant
            CategorySource.INDEX -> indexHits.merge(row.normalizedMerchant, 1, Int::plus)
            else -> Unit
        }
    }

    /**
     * Statement row meets its notification capture: the statement's date, description and amount
     * win; the stored row keeps its id, category, note, splits, links and secrecy.
     */
    private suspend fun merge(
        existing: Transaction,
        row: StagedTransaction,
        batch: ImportBatch,
        category: AppliedCategory?,
        rule: ExclusionRule?,
    ): Transaction? {
        val updated = transactions.update(existing.id) { current ->
            val takeCategory = current.subcategoryId == null && category != null
            val takeExclusion = !current.excluded && rule != null && !current.exclusionOverridden
            current.copy(
                accountId = row.accountId ?: current.accountId,
                date = row.date,
                postedDate = row.postedDate,
                amountCents = row.amountCents,
                direction = row.direction,
                rawDescription = row.rawDescription,
                merchant = row.merchant,
                normalizedMerchant = row.normalizedMerchant,
                subcategoryId = if (takeCategory) category!!.subcategoryId else current.subcategoryId,
                categorySource = if (takeCategory) category!!.source else current.categorySource,
                categoryConfidence = if (takeCategory) category!!.confidence else current.categoryConfidence,
                note = current.note ?: row.note,
                excluded = current.excluded || takeExclusion,
                excludedByRuleId = if (takeExclusion) rule!!.id else current.excludedByRuleId,
                provisional = row.provisional,
                sourceType = batch.sourceType,
                importBatchId = batch.id,
            )
        } ?: return null
        if (existing.amountCents != updated.amountCents) rescaleSplits(updated)
        return updated
    }

    /** Keeps a split transaction's parts adding up after a merge changed the total (tip added). */
    private suspend fun rescaleSplits(transaction: Transaction) {
        val splits = transactions.getSplits(transaction.id)
        if (splits.isEmpty()) return
        val oldTotal = splits.sumOf { it.amountCents }
        if (oldTotal <= 0 || oldTotal == transaction.amountCents) return
        val scaled = splits.map { it.amountCents * transaction.amountCents / oldTotal }.toMutableList()
        scaled[scaled.lastIndex] += transaction.amountCents - scaled.sum()
        if (scaled.any { it <= 0 }) {
            transactions.clearSplits(transaction.id)
        } else {
            transactions.setSplits(
                transaction.id,
                splits.mapIndexed { i, s -> SplitPart(s.subcategoryId, scaled[i], s.label) },
            )
        }
    }

    override suspend fun discard(batchId: String) {
        val batch = imports.getBatch(batchId) ?: return
        if (batch.status == BatchStatus.COMMITTED) return
        tx.run {
            imports.getStaged(batchId).forEach { imports.deleteStaged(it.id) }
            imports.upsertBatch(batch.copy(status = BatchStatus.DISCARDED, rawPayloadPath = null))
        }
        deletePayload(batch)
    }

    private fun deletePayload(batch: ImportBatch) {
        val path = batch.rawPayloadPath ?: return
        runCatching { File(path).deleteRecursively() }
    }

    // ---- direct entry --------------------------------------------------------------------------

    /**
     * Adds one transaction without a review step: manual entry and notification captures. It still
     * gets merchant normalisation, the index / rule categorisation and the exclusion rules.
     *
     * @param subcategoryId the user's own pick (stored as MANUAL and taught to the merchant index).
     * @param sharedIds for a transaction that the other phone may add as well (a bank alert): the
     *   ids it can have, the one to add it under first. When a row with one of them is already here,
     *   deleted or not, nothing is added and that row is returned.
     * @throws IllegalArgumentException when the candidate has no resolvable account or a non-positive amount.
     */
    suspend fun addDirect(
        candidate: CandidateTransaction,
        sourceType: SourceType = SourceType.MANUAL,
        subcategoryId: String? = null,
        note: String? = null,
        sharedIds: List<String> = emptyList(),
    ): Transaction {
        require(candidate.amountCents > 0) { "Amount must be positive" }
        sharedIds.firstNotNullOfOrNull { transactions.getRaw(it) }?.let { return it }
        val accountId = candidate.accountId
            ?: AccountResolver.resolve(candidate.accountHint, accounts.getAll())?.id
        requireNotNull(accountId) { "Pick an account" }
        val merchant = MerchantNormalizer.normalize(candidate.rawDescription)
        val decision = if (subcategoryId != null) {
            null
        } else {
            categorization.decide(
                CategorizationRequest("direct", candidate.rawDescription, merchant.key, candidate.direction, accountId),
            )
        }
        val rule = ExclusionMatcher.firstMatch(exclusionRules.getEnabled(), candidate.rawDescription, accountId)
        val row = Transaction(
            accountId = accountId,
            date = candidate.date,
            postedDate = candidate.postedDate,
            amountCents = candidate.amountCents,
            direction = candidate.direction,
            rawDescription = candidate.rawDescription.trim(),
            merchant = merchant.display,
            normalizedMerchant = merchant.key,
            subcategoryId = subcategoryId ?: decision?.subcategoryId,
            categorySource = when {
                subcategoryId != null -> CategorySource.MANUAL
                decision != null -> decision.source
                else -> CategorySource.NONE
            },
            categoryConfidence = if (subcategoryId != null) null else decision?.confidence,
            note = note?.trim()?.takeIf(String::isNotEmpty),
            excluded = rule != null,
            excludedByRuleId = rule?.id,
            provisional = candidate.provisional,
            sourceType = sourceType,
            createdByUid = currentUid(),
        )
        val stored = tx.run {
            val created = if (sharedIds.isEmpty()) {
                transactions.upsert(row)
            } else {
                transactions.insertOnce(row.copy(id = sharedIds.first()))
            }
            if (subcategoryId != null) merchantMappings.learn(merchant.key, subcategoryId, MappingSource.MANUAL)
            if (decision?.source == CategorySource.INDEX) merchantMappings.recordHit(merchant.key)
            created
        }
        if (subcategoryId != null) categorization.applyMappingToUncategorized(merchant.key)
        notifyCommitted(stored.date, stored.date)
        return stored
    }

    private suspend fun notifyCommitted(from: LocalDate, to: LocalDate) {
        try {
            afterCommit(from, to)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Reconciliation is a follow-up; the import itself succeeded.
        }
    }

    private companion object {
        /** Any positive provisional score is at least a "possible match". */
        const val MIN_PROVISIONAL_SCORE = 0.05f
        const val MAX_DETECTED_SCORE = 0.99f
    }
}

/** Manual entry as a [TransactionSource]; its rows go in through [DefaultImportPipeline.addDirect]. */
object ManualEntrySource : TransactionSource {
    override val type: SourceType = SourceType.MANUAL
    override val displayName: String = "Manual entry"
}
