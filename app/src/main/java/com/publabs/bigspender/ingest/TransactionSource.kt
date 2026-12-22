package com.publabs.bigspender.ingest

import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.SourceType
import java.time.LocalDate
import kotlinx.coroutines.flow.Flow

/** A transaction as a source reports it, before staging, dedupe and categorisation. */
data class CandidateTransaction(
    /** Known account, when the source is tied to one (manual entry, a notification's bank app). */
    val accountId: String? = null,
    /** Free-text clue about the account ("CIBC Visa ending 1234") for the pipeline to resolve. */
    val accountHint: String? = null,
    val date: LocalDate,
    /** Positive cents. */
    val amountCents: Long,
    val direction: Direction,
    val rawDescription: String,
    val postedDate: LocalDate? = null,
    /** True for notification captures that a later statement row should replace. */
    val provisional: Boolean = false,
    /** Set when the source itself says the category (a spreadsheet that was already categorised). */
    val subcategoryId: String? = null,
)

/**
 * Plug-in point for anything that produces transactions (screenshot / PDF extraction, bank
 * notifications, manual entry, receipts, and one day open banking). A source only produces
 * [CandidateTransaction]s; everything after that goes through [ImportPipeline].
 */
interface TransactionSource {
    val type: SourceType

    /** Short name for the import screen ("Screenshot", "Bank notification"). */
    val displayName: String
}

/** Raw bytes handed to a document-based source. */
class SourceDocument(val bytes: ByteArray, val mimeType: String, val fileName: String? = null)

data class SourceResult(
    val candidates: List<CandidateTransaction>,
    /** Account clue that applies to the whole document, if the source found one. */
    val accountHint: String? = null,
    /** Label for the batch ("CIBC statement Mar 2026"). */
    val label: String? = null,
    val warnings: List<String> = emptyList(),
)

/** A source that reads a document the user picked (screenshot, PDF, receipt photo). */
interface DocumentTransactionSource : TransactionSource {
    /** MIME types this source accepts, e.g. "image/png", "image/jpeg", "application/pdf". */
    val acceptedMimeTypes: List<String>

    suspend fun read(document: SourceDocument): SourceResult
}

/** A source that emits candidates on its own schedule (notification listener, future bank feed). */
interface StreamingTransactionSource : TransactionSource {
    val candidates: Flow<CandidateTransaction>
}

data class CommitResult(
    val batchId: String,
    /** Ids of transactions created. */
    val insertedIds: List<String>,
    /** Ids of provisional transactions that were replaced/merged by a statement row. */
    val mergedProvisionalIds: List<String>,
    /** Staged rows not written (unchecked, or duplicates). */
    val skipped: Int,
)

/** What undoing an import does (as a preview) or did. */
data class UndoImportResult(
    /** Transactions the import created. */
    val removed: Int,
    /** Transactions that existed before it (typically bank alerts it confirmed): kept, awaiting a statement again. */
    val kept: Int,
)

/**
 * The staging pipeline every source feeds. Nothing reaches the transactions table without a
 * reviewed batch (notification captures may be auto-committed as provisional rows by the caller).
 */
interface ImportPipeline {
    /**
     * Creates a STAGED batch from [candidates]: resolves accounts, normalises merchants, applies
     * exclusion rules, flags likely duplicates and suggests categories. Returns the batch id.
     */
    suspend fun stage(candidates: List<CandidateTransaction>, sourceType: SourceType, label: String): String

    /** Writes the batch's included rows as transactions and marks the batch COMMITTED. */
    suspend fun commit(batchId: String): CommitResult

    /** Marks the batch DISCARDED and drops its staged rows. */
    suspend fun discard(batchId: String)
}
