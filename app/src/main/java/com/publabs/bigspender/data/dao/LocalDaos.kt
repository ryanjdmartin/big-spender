package com.publabs.bigspender.data.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import com.publabs.bigspender.data.entity.CapturedNotification
import com.publabs.bigspender.data.entity.ChatMessage
import com.publabs.bigspender.data.entity.ImportBatch
import com.publabs.bigspender.data.entity.StagedTransaction
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.BatchStatus
import kotlinx.coroutines.flow.Flow

@Dao
interface ImportDao {
    @Upsert
    suspend fun upsertBatch(batch: ImportBatch)

    @Upsert
    suspend fun upsertStaged(items: List<StagedTransaction>)

    @Query("SELECT * FROM import_batches ORDER BY createdAt DESC")
    fun observeBatches(): Flow<List<ImportBatch>>

    @Query("SELECT * FROM import_batches WHERE status = :status ORDER BY createdAt DESC")
    fun observeBatchesByStatus(status: BatchStatus): Flow<List<ImportBatch>>

    @Query("SELECT * FROM import_batches WHERE id = :id")
    suspend fun getBatch(id: String): ImportBatch?

    @Query("SELECT * FROM import_batches WHERE id = :id")
    fun observeBatch(id: String): Flow<ImportBatch?>

    @Query("UPDATE import_batches SET status = :status, error = :error WHERE id = :id")
    suspend fun setBatchStatus(id: String, status: BatchStatus, error: String?)

    @Query("SELECT * FROM staged_transactions WHERE batchId = :batchId ORDER BY sortOrder, date, id")
    fun observeStaged(batchId: String): Flow<List<StagedTransaction>>

    @Query("SELECT * FROM staged_transactions WHERE batchId = :batchId ORDER BY sortOrder, date, id")
    suspend fun getStaged(batchId: String): List<StagedTransaction>

    @Query("SELECT * FROM staged_transactions WHERE id = :id")
    suspend fun getStagedById(id: String): StagedTransaction?

    @Query("UPDATE staged_transactions SET suggestedSubcategoryId = :to WHERE suggestedSubcategoryId = :from")
    suspend fun moveSuggestions(from: String, to: String)

    @Query(
        "UPDATE staged_transactions SET suggestedSubcategoryId = NULL, suggestionSource = :none, suggestionConfidence = NULL " +
            "WHERE suggestedSubcategoryId = :subcategoryId",
    )
    suspend fun clearSuggestions(subcategoryId: String, none: CategorySource)

    @Query("DELETE FROM staged_transactions WHERE id = :id")
    suspend fun deleteStaged(id: String)

    @Query("DELETE FROM staged_transactions WHERE batchId = :batchId")
    suspend fun deleteStagedForBatch(batchId: String)

    @Query("DELETE FROM import_batches WHERE id = :id")
    suspend fun deleteBatchRow(id: String)
}

@Dao
interface CapturedNotificationDao {
    @Upsert
    suspend fun upsert(notification: CapturedNotification)

    @Query("SELECT * FROM captured_notifications ORDER BY postedAt DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<CapturedNotification>>

    @Query("SELECT * FROM captured_notifications WHERE parsedOk = 0 ORDER BY postedAt DESC")
    suspend fun getUnparsed(): List<CapturedNotification>

    @Query("SELECT * FROM captured_notifications WHERE id = :id")
    suspend fun get(id: String): CapturedNotification?

    @Query("SELECT EXISTS(SELECT 1 FROM captured_notifications WHERE transactionId = :transactionId)")
    suspend fun hasTransaction(transactionId: String): Boolean

    @Query("DELETE FROM captured_notifications WHERE postedAt < :beforeMs")
    suspend fun deleteOlderThan(beforeMs: Long)
}

@Dao
interface ChatDao {
    @Upsert
    suspend fun upsert(message: ChatMessage)

    @Query("SELECT * FROM chat_messages ORDER BY createdAt, id")
    fun observeAll(): Flow<List<ChatMessage>>

    @Query("SELECT * FROM (SELECT * FROM chat_messages ORDER BY createdAt DESC, id DESC LIMIT :limit) ORDER BY createdAt, id")
    suspend fun getRecent(limit: Int): List<ChatMessage>

    @Query("DELETE FROM chat_messages")
    suspend fun clear()
}
