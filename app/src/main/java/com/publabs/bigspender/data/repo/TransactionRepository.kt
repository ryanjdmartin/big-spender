package com.publabs.bigspender.data.repo

import com.publabs.bigspender.data.dao.TransactionDao
import com.publabs.bigspender.data.dao.TransactionSplitDao
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.entity.TransactionSplit
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.MappingSource
import com.publabs.bigspender.data.model.ReportRow
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.domain.search.AmountSearch
import com.publabs.bigspender.domain.sync.ApplyResult
import com.publabs.bigspender.domain.sync.HlcClock
import java.time.LocalDate
import kotlinx.coroutines.flow.Flow

/** One requested part of a split; see [TransactionRepository.setSplits]. */
data class SplitPart(val subcategoryId: String?, val amountCents: Long, val label: String? = null)

class TransactionSplitRepository(
    private val dao: TransactionSplitDao,
    clock: HlcClock,
    tx: TransactionRunner,
) : SyncedRepository<TransactionSplit>("transaction_splits", TransactionSplit.serializer(), dao, clock, tx) {
    fun observeForTransaction(transactionId: String): Flow<List<TransactionSplit>> =
        dao.observeForTransaction(transactionId)

    suspend fun getForTransaction(transactionId: String): List<TransactionSplit> =
        dao.getForTransaction(transactionId)

    /** Splits of many transactions, grouped by transaction id. */
    suspend fun getForTransactions(transactionIds: Collection<String>): Map<String, List<TransactionSplit>> =
        transactionIds.distinct().chunked(500)
            .flatMap { dao.getForTransactions(it) }
            .groupBy { it.transactionId }
}

class TransactionRepository(
    private val dao: TransactionDao,
    private val splits: TransactionSplitRepository,
    private val merchantMappings: MerchantMappingRepository,
    clock: HlcClock,
    tx: TransactionRunner,
) : SyncedRepository<Transaction>("transactions", Transaction.serializer(), dao, clock, tx) {

    // ---- queries -----------------------------------------------------------------------------

    /** Transactions matching [filter], newest first. */
    fun observe(filter: TransactionFilter = TransactionFilter()): Flow<List<Transaction>> = dao.observeFiltered(
        fromDate = filter.from,
        toDate = filter.to,
        accountId = filter.accountId,
        direction = filter.direction,
        subcategoryId = filter.subcategoryId,
        categoryId = filter.categoryId,
        uncategorizedOnly = filter.uncategorizedOnly,
        excluded = filter.excluded,
        provisional = filter.provisional,
        textPattern = likePattern(filter.text),
        amountMin = AmountSearch.cents(filter.text)?.first,
        amountMax = AmountSearch.cents(filter.text)?.last,
        limit = filter.limit,
    )

    suspend fun query(filter: TransactionFilter = TransactionFilter()): List<Transaction> = dao.getFiltered(
        fromDate = filter.from,
        toDate = filter.to,
        accountId = filter.accountId,
        direction = filter.direction,
        subcategoryId = filter.subcategoryId,
        categoryId = filter.categoryId,
        uncategorizedOnly = filter.uncategorizedOnly,
        excluded = filter.excluded,
        provisional = filter.provisional,
        textPattern = likePattern(filter.text),
        amountMin = AmountSearch.cents(filter.text)?.first,
        amountMax = AmountSearch.cents(filter.text)?.last,
        limit = filter.limit,
    )

    suspend fun get(id: String): Transaction? = dao.get(id)
    fun observeById(id: String): Flow<Transaction?> = dao.observe(id)
    suspend fun getByIds(ids: Collection<String>): List<Transaction> =
        ids.distinct().chunked(500).flatMap { dao.getByIds(it) }
    suspend fun getByBatch(batchId: String): List<Transaction> = dao.getByBatch(batchId)
    suspend fun getByLinkGroup(linkGroupId: String): List<Transaction> = dao.getByLinkGroup(linkGroupId)
    suspend fun getByMerchant(normalizedMerchant: String, uncategorizedOnly: Boolean = false): List<Transaction> =
        dao.getByMerchant(normalizedMerchant, uncategorizedOnly)

    fun observeCount(): Flow<Int> = dao.observeCount()

    /** Not excluded, no subcategory, no splits, not a linked transfer or card payment. Drives the inbox badge. */
    fun observeUncategorizedCount(): Flow<Int> = dao.observeUncategorizedCount()

    suspend fun earliestDate(): LocalDate? = dao.earliestDate()

    /**
     * Existing rows a new candidate might duplicate: same account and exact amount with a date in
     * [from]..[to]. [provisional] = true/false restricts to (non-)provisional rows; null takes both.
     * Scoring description similarity is the caller's job.
     */
    suspend fun findDuplicateCandidates(
        accountId: String,
        amountCents: Long,
        from: LocalDate,
        to: LocalDate,
        provisional: Boolean? = null,
    ): List<Transaction> = dao.findByAccountAmountDate(accountId, amountCents, from, to, provisional)

    /** Rows in any account with an amount in [minAmountCents]..[maxAmountCents], for reconciliation detectors. */
    suspend fun findByAmountRange(
        from: LocalDate,
        to: LocalDate,
        minAmountCents: Long,
        maxAmountCents: Long,
        direction: Direction? = null,
    ): List<Transaction> = dao.findByAmountRange(from, to, minAmountCents, maxAmountCents, direction)

    /** Rows for report aggregation over [from]..[to] inclusive; see [ReportRow] for the semantics. */
    suspend fun reportRows(from: LocalDate, to: LocalDate): List<ReportRow> = dao.reportRows(from, to)
    fun observeReportRows(from: LocalDate, to: LocalDate): Flow<List<ReportRow>> = dao.observeReportRows(from, to)

    // ---- edits -------------------------------------------------------------------------------

    /**
     * Sets or clears the subcategory. With [source] MANUAL and a non-null subcategory, the merchant
     * index also learns `normalizedMerchant -> subcategory` (unless [learn] is false).
     */
    suspend fun setCategory(
        id: String,
        subcategoryId: String?,
        source: CategorySource,
        confidence: Float? = null,
        learn: Boolean = true,
    ): Transaction? = tx.run {
        val effectiveSource = if (subcategoryId == null) CategorySource.NONE else source
        val updated = update(id) {
            it.copy(
                subcategoryId = subcategoryId,
                categorySource = effectiveSource,
                categoryConfidence = if (subcategoryId == null) null else confidence,
            )
        } ?: return@run null
        if (learn && subcategoryId != null && source == CategorySource.MANUAL) {
            merchantMappings.learn(updated.normalizedMerchant, subcategoryId, MappingSource.MANUAL)
        }
        updated
    }

    /** [setCategory] for many transactions with the same answer (e.g. "apply to all from this merchant"). */
    suspend fun setCategoryForAll(
        ids: Collection<String>,
        subcategoryId: String?,
        source: CategorySource,
        confidence: Float? = null,
    ): List<Transaction> = tx.run {
        ids.mapNotNull { setCategory(it, subcategoryId, source, confidence, learn = false) }.also { done ->
            if (subcategoryId != null && source == CategorySource.MANUAL) {
                done.map { it.normalizedMerchant }.distinct().forEach {
                    merchantMappings.learn(it, subcategoryId, MappingSource.MANUAL)
                }
            }
        }
    }

    /**
     * Replaces the transaction's splits with [parts] (existing splits are tombstoned). An empty
     * list removes the split and the transaction's own subcategory applies again.
     * @throws IllegalArgumentException if any part is not positive or the parts do not add up to
     *   the transaction amount.
     */
    suspend fun setSplits(transactionId: String, parts: List<SplitPart>): List<TransactionSplit> = tx.run {
        val parent = requireNotNull(dao.get(transactionId)) { "No transaction $transactionId" }
        if (parts.isNotEmpty()) {
            require(parts.all { it.amountCents > 0 }) { "Split amounts must be positive" }
            val sum = parts.sumOf { it.amountCents }
            require(sum == parent.amountCents) { "Splits add up to $sum, transaction is ${parent.amountCents}" }
        }
        splits.getForTransaction(transactionId).forEach { splits.delete(it.id) }
        splits.upsertAll(
            parts.mapIndexed { index, part ->
                TransactionSplit(
                    transactionId = transactionId,
                    subcategoryId = part.subcategoryId,
                    amountCents = part.amountCents,
                    label = part.label,
                    sortOrder = index,
                )
            },
        )
    }

    suspend fun clearSplits(transactionId: String) {
        setSplits(transactionId, emptyList())
    }

    fun observeSplits(transactionId: String): Flow<List<TransactionSplit>> = splits.observeForTransaction(transactionId)
    suspend fun getSplits(transactionId: String): List<TransactionSplit> = splits.getForTransaction(transactionId)

    /**
     * Excludes / re-includes a transaction; [ruleId] records the ExclusionRule responsible, if any.
     * [overrideRules] sets or clears `exclusionOverridden` on a re-include (null leaves it as it
     * is); excluding always clears it. Screens should go through `ExclusionService`.
     */
    suspend fun setExcluded(
        id: String,
        excluded: Boolean,
        ruleId: String? = null,
        overrideRules: Boolean? = null,
    ): Transaction? = update(id) {
        it.copy(
            excluded = excluded,
            excludedByRuleId = if (excluded) ruleId else null,
            exclusionOverridden = if (excluded) false else overrideRules ?: it.exclusionOverridden,
        )
    }

    /** Marks a transaction as a secret gift owned by [ownerUid], optionally auto-revealing on [revealDate]. */
    suspend fun markSecret(id: String, ownerUid: String, revealDate: LocalDate? = null): Transaction? =
        update(id) { it.copy(secretOwnerUid = ownerUid, secretRevealDate = revealDate) }

    /** Makes a secret transaction ordinary (shared) again. */
    suspend fun reveal(id: String): Transaction? =
        update(id) { it.copy(secretOwnerUid = null, secretRevealDate = null) }

    /** Secret transactions whose reveal date is on or before [today]; the caller reveals them. */
    suspend fun secretsDue(today: LocalDate): List<Transaction> =
        query(TransactionFilter(limit = Int.MAX_VALUE))
            .filter { it.secretOwnerUid != null && it.secretRevealDate?.let { d -> !d.isAfter(today) } == true }

    suspend fun setNote(id: String, note: String?): Transaction? =
        update(id) { it.copy(note = note?.trim()?.takeIf(String::isNotEmpty)) }

    /**
     * Points the transactions at a reconciliation link (or detaches them with null). Normally
     * called through `ReconciliationRepository`, which keeps the link row and this field in step.
     */
    suspend fun setLinkGroup(ids: Collection<String>, linkGroupId: String?): List<Transaction> = tx.run {
        ids.mapNotNull { id -> update(id) { it.copy(linkGroupId = linkGroupId) } }
    }

    // ---- sync ----------------------------------------------------------------------------------

    override suspend fun applyRemote(remote: Transaction): ApplyResult<Transaction> =
        tx.run { settleExclusionOverride(super.applyRemote(remote)) }

    override suspend fun applyRemote(remotes: List<Transaction>): List<ApplyResult<Transaction>> =
        if (remotes.isEmpty()) emptyList() else tx.run { super.applyRemote(remotes).map { settleExclusionOverride(it) } }

    /**
     * Fields merge one by one, so a manual re-include on one phone (`exclusionOverridden`) and a
     * rule run on the other that excluded the row later can meet as "excluded by a rule, and
     * overridden". The override is the user's decision and wins: the row is re-included here and
     * the correction is pushed. Both phones make the same correction, so they agree.
     */
    private suspend fun settleExclusionOverride(result: ApplyResult<Transaction>): ApplyResult<Transaction> {
        val row = result.merged
        if (row.deleted || !row.exclusionOverridden || !row.excluded || row.excludedByRuleId == null) return result
        val fixed = update(row.id) { it.copy(excluded = false, excludedByRuleId = null) } ?: return result
        return ApplyResult(fixed, localChanged = true, remoteNeedsUpdate = true)
    }

    /** Tombstones the transaction and its splits. */
    override suspend fun delete(id: String): Boolean = tx.run {
        splits.getForTransaction(id).forEach { splits.delete(it.id) }
        super.delete(id)
    }

    /**
     * Deletes every transaction of [accountId] dated [from]..[to] inclusive, on both phones (they
     * are tombstoned like any delete). Returns how many went. A link to a row in another account
     * stays, so the other half of a card payment is still left out of spending.
     */
    suspend fun deleteRange(accountId: String, from: LocalDate, to: LocalDate): Int = tx.run {
        query(TransactionFilter(accountId = accountId, from = from, to = to, limit = Int.MAX_VALUE)).count { delete(it.id) }
    }

    private fun likePattern(text: String?): String? {
        val trimmed = text?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val escaped = trimmed.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        return "%$escaped%"
    }
}
