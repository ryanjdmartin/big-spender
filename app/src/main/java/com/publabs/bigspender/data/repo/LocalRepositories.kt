package com.publabs.bigspender.data.repo

import com.publabs.bigspender.data.dao.CapturedNotificationDao
import com.publabs.bigspender.data.dao.ChatDao
import com.publabs.bigspender.data.dao.ImportDao
import com.publabs.bigspender.data.entity.CapturedNotification
import com.publabs.bigspender.data.entity.ChatMessage
import com.publabs.bigspender.data.entity.ImportBatch
import com.publabs.bigspender.data.entity.StagedTransaction
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.BatchStatus
import com.publabs.bigspender.data.model.ChatRole
import com.publabs.bigspender.data.model.SourceType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow

/* Repositories for the local-only tables. No sync bookkeeping. */

/** Storage for import batches and their staged rows. The pipeline logic lives in `ingest/`. */
class ImportRepository(
    private val dao: ImportDao,
    private val tx: TransactionRunner,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val preparing = MutableStateFlow<Set<String>>(emptySet())

    /**
     * Runs [block] (category suggestions, which take a minute for a year of rows) for a batch that
     * is staged but not ready: until it ends the batch is left out of [observeBatches], so it
     * cannot be reviewed, added or discarded while the import that made it is still writing to it.
     */
    suspend fun <T> whilePreparing(batchId: String, block: suspend () -> T): T {
        preparing.update { it + batchId }
        try {
            return block()
        } finally {
            preparing.update { it - batchId }
        }
    }

    fun observeBatches(): Flow<List<ImportBatch>> = dao.observeBatches().withoutPreparing()
    fun observeBatches(status: BatchStatus): Flow<List<ImportBatch>> = dao.observeBatchesByStatus(status).withoutPreparing()

    private fun Flow<List<ImportBatch>>.withoutPreparing() =
        combine(preparing) { batches, hidden -> if (hidden.isEmpty()) batches else batches.filterNot { it.id in hidden } }
    fun observeBatch(id: String): Flow<ImportBatch?> = dao.observeBatch(id)
    suspend fun getBatch(id: String): ImportBatch? = dao.getBatch(id)

    fun observeStaged(batchId: String): Flow<List<StagedTransaction>> = dao.observeStaged(batchId)
    suspend fun getStaged(batchId: String): List<StagedTransaction> = dao.getStaged(batchId)
    suspend fun getStagedById(id: String): StagedTransaction? = dao.getStagedById(id)

    /**
     * Creates a STAGED batch holding [staged] (their `batchId` is overwritten). Returns the batch.
     * Rows are numbered in list order unless [keepSortOrder] says they already carry their order.
     */
    suspend fun createBatch(
        sourceType: SourceType,
        sourceLabel: String,
        staged: List<StagedTransaction>,
        rawPayloadPath: String? = null,
        keepSortOrder: Boolean = false,
    ): ImportBatch = tx.run {
        val batch = ImportBatch(
            sourceType = sourceType,
            createdAt = now(),
            sourceLabel = sourceLabel,
            rawPayloadPath = rawPayloadPath,
        )
        dao.upsertBatch(batch)
        dao.upsertStaged(staged.mapIndexed { i, s -> s.copy(batchId = batch.id, sortOrder = if (keepSortOrder) s.sortOrder else i) })
        batch
    }

    suspend fun upsertBatch(batch: ImportBatch) = dao.upsertBatch(batch)
    suspend fun upsertStaged(item: StagedTransaction) = dao.upsertStaged(listOf(item))
    suspend fun upsertStaged(items: List<StagedTransaction>) = dao.upsertStaged(items)
    suspend fun deleteStaged(id: String) = dao.deleteStaged(id)

    /** Staged rows suggesting [subcategoryId] suggest [replacement] instead, or nothing when it is null. */
    suspend fun replaceSuggestedSubcategory(subcategoryId: String, replacement: String?) =
        if (replacement != null) dao.moveSuggestions(subcategoryId, replacement) else dao.clearSuggestions(subcategoryId, CategorySource.NONE)

    suspend fun setBatchStatus(id: String, status: BatchStatus, error: String? = null) =
        dao.setBatchStatus(id, status, error)

    /** Removes a batch and its staged rows entirely (committed transactions are unaffected). */
    suspend fun deleteBatch(id: String) = tx.run {
        dao.deleteStagedForBatch(id)
        dao.deleteBatchRow(id)
    }
}

class NotificationRepository(private val dao: CapturedNotificationDao) {
    fun observeRecent(limit: Int = 200): Flow<List<CapturedNotification>> = dao.observeRecent(limit)
    suspend fun get(id: String): CapturedNotification? = dao.get(id)
    suspend fun getUnparsed(): List<CapturedNotification> = dao.getUnparsed()

    /** True when an alert that this phone captured became the transaction [transactionId]. */
    suspend fun hasTransaction(transactionId: String): Boolean = dao.hasTransaction(transactionId)
    suspend fun save(notification: CapturedNotification) = dao.upsert(notification)
    suspend fun deleteOlderThan(beforeMs: Long) = dao.deleteOlderThan(beforeMs)
}

class ChatRepository(
    private val dao: ChatDao,
    private val now: () -> Long = System::currentTimeMillis,
) {
    fun observeAll(): Flow<List<ChatMessage>> = dao.observeAll()
    suspend fun getRecent(limit: Int = 40): List<ChatMessage> = dao.getRecent(limit)

    suspend fun append(role: ChatRole, content: String): ChatMessage =
        ChatMessage(role = role, content = content, createdAt = now()).also { dao.upsert(it) }

    /** Rewrites a stored message (an assistant answer whose proposed changes were decided). */
    suspend fun replaceContent(message: ChatMessage, content: String) = dao.upsert(message.copy(content = content))

    suspend fun clear() = dao.clear()
}
