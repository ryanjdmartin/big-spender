package com.publabs.bigspender.data.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.publabs.bigspender.data.model.BatchStatus
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.ChatRole
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.SourceType
import java.time.LocalDate

/* Local-only tables: never synced, rows are really deleted. */

/** One import (a screenshot, a PDF, a manual entry session...) awaiting or past review. */
@Entity(tableName = "import_batches", indices = [Index("status", "createdAt")])
data class ImportBatch(
    @PrimaryKey val id: String = newId(),
    val sourceType: SourceType,
    val createdAt: Long,
    val status: BatchStatus = BatchStatus.STAGED,
    /** What the user sees in the import list, e.g. "CIBC screenshot, 12 rows". */
    val sourceLabel: String = "",
    /** App-private file holding the original image/PDF, if kept. */
    val rawPayloadPath: String? = null,
    val error: String? = null,
)

/** A candidate transaction inside a staged batch, with the pipeline's suggestions. */
@Entity(tableName = "staged_transactions", indices = [Index("batchId", "sortOrder")])
data class StagedTransaction(
    @PrimaryKey val id: String = newId(),
    val batchId: String,
    /** Resolved account, or null when the user still has to pick one. */
    val accountId: String? = null,
    /** Whatever the source said about the account ("Visa ending 1234"). */
    val accountHint: String? = null,
    val date: LocalDate,
    val postedDate: LocalDate? = null,
    val amountCents: Long,
    val direction: Direction,
    val rawDescription: String,
    val merchant: String = "",
    val normalizedMerchant: String = "",
    val provisional: Boolean = false,
    val suggestedSubcategoryId: String? = null,
    val suggestionSource: CategorySource = CategorySource.NONE,
    val suggestionConfidence: Float? = null,
    /** Existing transaction this looks like a duplicate (or the provisional twin) of. */
    val duplicateOfTransactionId: String? = null,
    /** 0..1 similarity to [duplicateOfTransactionId]. */
    val duplicateScore: Float? = null,
    /** Whether commit should write this row. Likely duplicates start unchecked. */
    val include: Boolean = true,
    val note: String? = null,
    /**
     * Position in review. For an import of several documents it also says which document the row
     * came from: `document index * DOCUMENT_STRIDE + position in the document` (see the import
     * pipeline), which is what lets duplicates between documents be recomputed after an edit.
     */
    val sortOrder: Int = 0,
) {
    /** Which document (screenshot, page) of the import the row came from; 0 for a single-document import. */
    val documentIndex: Int get() = sortOrder / DOCUMENT_STRIDE

    companion object {
        /** More rows than one document can hold. */
        const val DOCUMENT_STRIDE = 100_000
    }
}

/** Raw bank notification, kept so the notification parsers can be tuned against real text. */
@Entity(tableName = "captured_notifications", indices = [Index("postedAt"), Index("packageName")])
data class CapturedNotification(
    @PrimaryKey val id: String = newId(),
    val packageName: String,
    val title: String,
    val text: String,
    val postedAt: Long,
    val parsedOk: Boolean = false,
    /** The provisional transaction created from it, if parsing succeeded. */
    val transactionId: String? = null,
)

/** Ask-your-data chat history (per phone). */
@Entity(tableName = "chat_messages", indices = [Index("createdAt")])
data class ChatMessage(
    @PrimaryKey val id: String = newId(),
    val role: ChatRole,
    val content: String,
    val createdAt: Long,
)
