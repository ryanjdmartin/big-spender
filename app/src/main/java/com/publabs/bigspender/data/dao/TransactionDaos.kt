package com.publabs.bigspender.data.dao

import androidx.room.Dao
import androidx.room.Query
import com.publabs.bigspender.data.entity.ReconciliationLink
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.entity.TransactionSplit
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkStatus
import com.publabs.bigspender.data.model.ReportRow
import java.time.LocalDate
import kotlinx.coroutines.flow.Flow

private const val FILTER_QUERY = """
    SELECT t.* FROM transactions t
    WHERE t.deleted = 0
    AND (:fromDate IS NULL OR t.date >= :fromDate)
    AND (:toDate IS NULL OR t.date <= :toDate)
    AND (:accountId IS NULL OR t.accountId = :accountId)
    AND (:direction IS NULL OR t.direction = :direction)
    AND (:subcategoryId IS NULL OR t.subcategoryId = :subcategoryId OR t.id IN (
        SELECT s.transactionId FROM transaction_splits s WHERE s.deleted = 0 AND s.subcategoryId = :subcategoryId))
    AND (:categoryId IS NULL
        OR t.subcategoryId IN (SELECT sc.id FROM subcategories sc WHERE sc.categoryId = :categoryId)
        OR t.id IN (
            SELECT s.transactionId FROM transaction_splits s
            JOIN subcategories sc ON sc.id = s.subcategoryId
            WHERE s.deleted = 0 AND sc.categoryId = :categoryId))
    AND (:uncategorizedOnly = 0 OR (t.subcategoryId IS NULL AND t.id NOT IN (
        SELECT s.transactionId FROM transaction_splits s WHERE s.deleted = 0)))
    AND (:excluded IS NULL OR t.excluded = :excluded)
    AND (:provisional IS NULL OR t.provisional = :provisional)
    AND (:textPattern IS NULL
        OR t.merchant LIKE :textPattern ESCAPE '\'
        OR t.rawDescription LIKE :textPattern ESCAPE '\'
        OR IFNULL(t.note, '') LIKE :textPattern ESCAPE '\'
        OR (:amountMin IS NOT NULL AND t.amountCents BETWEEN :amountMin AND :amountMax))
    ORDER BY t.date DESC, t.updatedAt DESC, t.id
    LIMIT :limit
"""

private const val REPORT_QUERY = """
    SELECT t.id AS transactionId,
           s.id AS splitId,
           t.date AS date,
           t.accountId AS accountId,
           t.direction AS direction,
           CASE WHEN s.id IS NULL THEN t.amountCents ELSE s.amountCents END AS amountCents,
           t.amountCents AS transactionAmountCents,
           CASE WHEN s.id IS NULL THEN t.subcategoryId ELSE s.subcategoryId END AS subcategoryId,
           sc.categoryId AS categoryId,
           t.merchant AS merchant,
           t.excluded AS excluded,
           t.provisional AS provisional,
           t.secretOwnerUid AS secretOwnerUid,
           t.linkGroupId AS linkGroupId,
           l.type AS linkType,
           l.status AS linkStatus
    FROM transactions t
    LEFT JOIN transaction_splits s ON s.transactionId = t.id AND s.deleted = 0
    LEFT JOIN subcategories sc
        ON sc.id = CASE WHEN s.id IS NULL THEN t.subcategoryId ELSE s.subcategoryId END
    LEFT JOIN reconciliation_links l
        ON l.id = t.linkGroupId AND l.deleted = 0 AND l.status IN ('AUTO_APPLIED', 'CONFIRMED')
    WHERE t.deleted = 0 AND t.date >= :fromDate AND t.date <= :toDate
    ORDER BY t.date, t.id, s.sortOrder
"""

@Dao
interface TransactionDao : SyncedDao<Transaction> {
    /**
     * See `TransactionFilter`; [textPattern] is a ready-made LIKE pattern with `\` as the escape, and
     * [amountMin]..[amountMax] the cents the same text means when it reads as an amount (matched as well).
     */
    @Query(FILTER_QUERY)
    fun observeFiltered(
        fromDate: LocalDate?,
        toDate: LocalDate?,
        accountId: String?,
        direction: Direction?,
        subcategoryId: String?,
        categoryId: String?,
        uncategorizedOnly: Boolean,
        excluded: Boolean?,
        provisional: Boolean?,
        textPattern: String?,
        amountMin: Long?,
        amountMax: Long?,
        limit: Int,
    ): Flow<List<Transaction>>

    @Query(FILTER_QUERY)
    suspend fun getFiltered(
        fromDate: LocalDate?,
        toDate: LocalDate?,
        accountId: String?,
        direction: Direction?,
        subcategoryId: String?,
        categoryId: String?,
        uncategorizedOnly: Boolean,
        excluded: Boolean?,
        provisional: Boolean?,
        textPattern: String?,
        amountMin: Long?,
        amountMax: Long?,
        limit: Int,
    ): List<Transaction>

    @Query("SELECT * FROM transactions WHERE id = :id AND deleted = 0")
    suspend fun get(id: String): Transaction?

    @Query("SELECT * FROM transactions WHERE id = :id AND deleted = 0")
    fun observe(id: String): Flow<Transaction?>

    @Query("SELECT * FROM transactions WHERE deleted = 0 AND id IN (:ids)")
    suspend fun getByIds(ids: List<String>): List<Transaction>

    @Query("SELECT * FROM transactions WHERE deleted = 0 AND importBatchId = :batchId ORDER BY date DESC, id")
    suspend fun getByBatch(batchId: String): List<Transaction>

    @Query("SELECT * FROM transactions WHERE deleted = 0 AND linkGroupId = :linkGroupId ORDER BY date, id")
    suspend fun getByLinkGroup(linkGroupId: String): List<Transaction>

    @Query(
        "SELECT * FROM transactions WHERE deleted = 0 AND normalizedMerchant = :normalizedMerchant " +
            "AND (:uncategorizedOnly = 0 OR subcategoryId IS NULL) ORDER BY date DESC, id",
    )
    suspend fun getByMerchant(normalizedMerchant: String, uncategorizedOnly: Boolean): List<Transaction>

    /** Dedupe / provisional-match candidates: same account and amount within a date window. */
    @Query(
        "SELECT * FROM transactions WHERE deleted = 0 AND accountId = :accountId AND amountCents = :amountCents " +
            "AND date >= :fromDate AND date <= :toDate " +
            "AND (:provisional IS NULL OR provisional = :provisional) ORDER BY date, id",
    )
    suspend fun findByAccountAmountDate(
        accountId: String,
        amountCents: Long,
        fromDate: LocalDate,
        toDate: LocalDate,
        provisional: Boolean?,
    ): List<Transaction>

    /** Reconciliation candidates: any account, an amount range and a date window. */
    @Query(
        "SELECT * FROM transactions WHERE deleted = 0 AND date >= :fromDate AND date <= :toDate " +
            "AND amountCents >= :minAmountCents AND amountCents <= :maxAmountCents " +
            "AND (:direction IS NULL OR direction = :direction) ORDER BY date, id",
    )
    suspend fun findByAmountRange(
        fromDate: LocalDate,
        toDate: LocalDate,
        minAmountCents: Long,
        maxAmountCents: Long,
        direction: Direction?,
    ): List<Transaction>

    @Query("SELECT COUNT(*) FROM transactions WHERE deleted = 0")
    fun observeCount(): Flow<Int>

    @Query(
        "SELECT COUNT(*) FROM transactions t WHERE t.deleted = 0 AND t.excluded = 0 AND t.subcategoryId IS NULL " +
            "AND t.secretOwnerUid IS NULL " +
            "AND t.id NOT IN (SELECT s.transactionId FROM transaction_splits s WHERE s.deleted = 0) " +
            // Transfers and card payments are not spending, so they need no category.
            "AND (t.linkGroupId IS NULL OR t.linkGroupId NOT IN (SELECT l.id FROM reconciliation_links l WHERE l.deleted = 0 " +
            "AND l.status IN ('AUTO_APPLIED', 'CONFIRMED') AND l.type IN ('INTERNAL_TRANSFER', 'CARD_PAYMENT')))",
    )
    fun observeUncategorizedCount(): Flow<Int>

    @Query("SELECT MIN(date) FROM transactions WHERE deleted = 0")
    suspend fun earliestDate(): LocalDate?

    @Query(REPORT_QUERY)
    suspend fun reportRows(fromDate: LocalDate, toDate: LocalDate): List<ReportRow>

    @Query(REPORT_QUERY)
    fun observeReportRows(fromDate: LocalDate, toDate: LocalDate): Flow<List<ReportRow>>

    @Query("SELECT * FROM transactions WHERE id = :id")
    override suspend fun getRaw(id: String): Transaction?

    @Query("SELECT * FROM transactions WHERE dirty = 1")
    override suspend fun getDirty(): List<Transaction>

    @Query("UPDATE transactions SET dirty = 0 WHERE id = :id AND updatedAt = :updatedAt AND fieldClocks = :fieldClocks")
    override suspend fun markClean(id: String, updatedAt: Long, fieldClocks: String)

    @Query("SELECT COUNT(*) FROM transactions")
    override suspend fun countAll(): Int
}

@Dao
interface TransactionSplitDao : SyncedDao<TransactionSplit> {
    @Query("SELECT * FROM transaction_splits WHERE deleted = 0 AND transactionId = :transactionId ORDER BY sortOrder, id")
    fun observeForTransaction(transactionId: String): Flow<List<TransactionSplit>>

    @Query("SELECT * FROM transaction_splits WHERE deleted = 0 AND transactionId = :transactionId ORDER BY sortOrder, id")
    suspend fun getForTransaction(transactionId: String): List<TransactionSplit>

    @Query("SELECT * FROM transaction_splits WHERE deleted = 0 AND transactionId IN (:transactionIds) ORDER BY transactionId, sortOrder, id")
    suspend fun getForTransactions(transactionIds: List<String>): List<TransactionSplit>

    @Query("SELECT * FROM transaction_splits WHERE id = :id AND deleted = 0")
    suspend fun get(id: String): TransactionSplit?

    @Query("SELECT * FROM transaction_splits WHERE id = :id")
    override suspend fun getRaw(id: String): TransactionSplit?

    @Query("SELECT * FROM transaction_splits WHERE dirty = 1")
    override suspend fun getDirty(): List<TransactionSplit>

    @Query("UPDATE transaction_splits SET dirty = 0 WHERE id = :id AND updatedAt = :updatedAt AND fieldClocks = :fieldClocks")
    override suspend fun markClean(id: String, updatedAt: Long, fieldClocks: String)

    @Query("SELECT COUNT(*) FROM transaction_splits")
    override suspend fun countAll(): Int
}

@Dao
interface ReconciliationLinkDao : SyncedDao<ReconciliationLink> {
    /** The reconciliation log, newest first. */
    @Query("SELECT * FROM reconciliation_links WHERE deleted = 0 ORDER BY createdAt DESC, id")
    fun observeAll(): Flow<List<ReconciliationLink>>

    @Query("SELECT * FROM reconciliation_links WHERE deleted = 0 AND status = :status ORDER BY createdAt DESC, id")
    fun observeByStatus(status: LinkStatus): Flow<List<ReconciliationLink>>

    @Query("SELECT * FROM reconciliation_links WHERE deleted = 0 AND status = :status ORDER BY createdAt DESC, id")
    suspend fun getByStatus(status: LinkStatus): List<ReconciliationLink>

    @Query("SELECT * FROM reconciliation_links WHERE deleted = 0")
    suspend fun getAll(): List<ReconciliationLink>

    @Query("SELECT COUNT(*) FROM reconciliation_links WHERE deleted = 0 AND status = 'SUGGESTED'")
    fun observeSuggestedCount(): Flow<Int>

    @Query("SELECT * FROM reconciliation_links WHERE id = :id AND deleted = 0")
    suspend fun get(id: String): ReconciliationLink?

    @Query("SELECT * FROM reconciliation_links WHERE id = :id")
    override suspend fun getRaw(id: String): ReconciliationLink?

    @Query("SELECT * FROM reconciliation_links WHERE dirty = 1")
    override suspend fun getDirty(): List<ReconciliationLink>

    @Query("UPDATE reconciliation_links SET dirty = 0 WHERE id = :id AND updatedAt = :updatedAt AND fieldClocks = :fieldClocks")
    override suspend fun markClean(id: String, updatedAt: Long, fieldClocks: String)

    @Query("SELECT COUNT(*) FROM reconciliation_links")
    override suspend fun countAll(): Int
}
