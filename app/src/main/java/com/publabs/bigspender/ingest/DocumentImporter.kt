package com.publabs.bigspender.ingest

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.publabs.bigspender.data.entity.ImportBatch
import com.publabs.bigspender.data.model.BatchStatus
import com.publabs.bigspender.data.model.SourceType
import com.publabs.bigspender.data.repo.ImportRepository
import com.publabs.bigspender.domain.ingest.ContentSniffer
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What an import attempt produced. A batch exists either way, so a failure can be retried. */
data class ImportOutcome(
    val batchId: String,
    /** Staged rows waiting for review (0 after a failure). */
    val rowCount: Int,
    val warnings: List<String> = emptyList(),
    /** User-readable reason when extraction failed; the batch then holds only the saved files. */
    val error: String? = null,
    /** True when [error] is a CSV file waiting for the user to say which column is which. */
    val needsColumns: Boolean = false,
) {
    val succeeded: Boolean get() = error == null
}

/**
 * The file import flow behind the pickers, "Open with" and the share target: read the files, keep
 * a private copy ([ImportPayloads]), turn them into rows and stage those for review. Screenshots
 * and PDFs are read by Claude ([ScreenshotPdfSource]); CSV exports are read in code ([CsvImporter]).
 * Which of the two a file is, is decided from its content ([ContentSniffer]), not from the MIME
 * type the sending app reports.
 *
 * The private copy is what [retry] re-reads after a failed extraction (no network, no API key
 * yet); the pipeline deletes it when the batch is committed or discarded.
 */
class DocumentImporter(
    context: Context,
    private val source: ScreenshotPdfSource,
    private val csv: CsvImporter,
    private val payloads: ImportPayloads,
    private val pipeline: DefaultImportPipeline,
    private val imports: ImportRepository,
) {
    private val appContext = context.applicationContext

    /**
     * Imports images, a PDF or CSV exports from content URIs (picker results or [SharedContent]).
     * @param mimeTypes optional MIME type per URI, used when neither the content nor the provider says.
     * @param defaultAccountId account to use when a screenshot or PDF does not identify one.
     * @param onLoaded told what the files are, once they are here (some are downloaded first): true for CSV, false for what Claude reads.
     * @param onProgress for CSV: how many of the files have been read, of how many.
     * @throws IllegalArgumentException when a URI cannot be read or has an unsupported type.
     */
    suspend fun importUris(
        uris: List<Uri>,
        mimeTypes: List<String?> = emptyList(),
        defaultAccountId: String? = null,
        useAiCategories: Boolean = true,
        onLoaded: (csv: Boolean) -> Unit = {},
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): ImportOutcome {
        require(uris.isNotEmpty()) { "Nothing to import" }
        val documents = withContext(Dispatchers.IO) {
            uris.mapIndexed { i, uri ->
                val resolver = appContext.contentResolver
                val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalArgumentException("Could not open the shared file")
                require(bytes.size <= MAX_BYTES) { "That file is too large (over ${MAX_BYTES / (1024 * 1024)} MB)" }
                val name = displayName(uri)
                val declared = (resolver.getType(uri) ?: mimeTypes.getOrNull(i) ?: mimeFromName(name))?.lowercase()
                // What the bytes are wins over what the sender calls them: a CSV download arrives as
                // text/csv, application/vnd.ms-excel, text/plain or application/octet-stream.
                val mime = ContentSniffer.mimeOf(bytes) ?: declared?.takeIf(ScreenshotPdfSource::accepts)
                require(mime != null) {
                    "${name ?: "That file"} is not something Big Spender can read (images, PDFs and CSV files are)."
                }
                SourceDocument(bytes, mime, name)
            }
        }
        onLoaded(documents.all { it.mimeType == ContentSniffer.CSV_MIME })
        return importDocuments(documents, defaultAccountId, useAiCategories, onProgress)
    }

    /** Imports documents already in memory: CSV files (`text/csv`) in code, images and PDFs with Claude. */
    suspend fun importDocuments(
        documents: List<SourceDocument>,
        defaultAccountId: String? = null,
        useAiCategories: Boolean = true,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): ImportOutcome {
        require(documents.isNotEmpty()) { "Nothing to import" }
        val csvCount = documents.count { it.mimeType == ContentSniffer.CSV_MIME }
        if (csvCount == documents.size) return csv.importDocuments(documents, useAiCategories, onProgress)
        require(csvCount == 0) { "Import CSV files separately from screenshots and PDFs." }
        val directory = withContext(Dispatchers.IO) { payloads.save(documents) }
        return extractAndStage(documents, directory, defaultAccountId, useAiCategories)
    }

    /** The name the provider shows for a file ("accountactivity.csv"); banks often put the account in it. */
    private fun displayName(uri: Uri): String? = runCatching {
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment

    /**
     * Runs extraction again for a batch whose first attempt failed, from the saved files. On
     * success the failed batch is replaced by a new staged batch (see [ImportOutcome.batchId]).
     * @throws IllegalStateException when the batch has no saved files to retry from.
     */
    suspend fun retry(
        batchId: String,
        defaultAccountId: String? = null,
        useAiCategories: Boolean = true,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): ImportOutcome {
        val batch = checkNotNull(imports.getBatch(batchId)) { "No import batch $batchId" }
        check(batch.status == BatchStatus.STAGED && batch.error != null) { "This import does not need a retry" }
        if (batch.sourceType == SourceType.CSV) return csv.retry(batch, useAiCategories, onProgress)
        val directory = batch.rawPayloadPath?.let(::File)
        val documents = withContext(Dispatchers.IO) { directory?.let(payloads::load).orEmpty() }
        check(documents.isNotEmpty()) { "The original files are no longer available; import them again" }
        val outcome = extractAndStage(documents, directory!!, defaultAccountId, useAiCategories, replacing = batch)
        if (outcome.succeeded) imports.deleteBatch(batch.id)
        return outcome
    }

    private suspend fun extractAndStage(
        documents: List<SourceDocument>,
        directory: File,
        defaultAccountId: String?,
        useAiCategories: Boolean,
        replacing: ImportBatch? = null,
    ): ImportOutcome {
        val sourceType = ScreenshotPdfSource.sourceTypeFor(documents.map { it.mimeType })
        val fallbackLabel = if (documents.size == 1) {
            if (sourceType == SourceType.PDF) "PDF" else "Screenshot"
        } else {
            "${documents.size} files"
        }
        val result = try {
            source.readAll(documents)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = e.message ?: "Could not read the document"
            val failed = if (replacing != null) {
                replacing.copy(error = message).also { imports.upsertBatch(it) }
            } else {
                imports.createBatch(sourceType, fallbackLabel, emptyList(), directory.absolutePath)
                    .copy(error = message).also { imports.upsertBatch(it) }
            }
            return ImportOutcome(failed.id, 0, error = message)
        }
        val label = buildString {
            append(result.label ?: fallbackLabel)
            append(", ${result.candidates.size} row${if (result.candidates.size == 1) "" else "s"}")
        }
        val batchId = pipeline.stageDocuments(
            documents = listOf(result.candidates),
            sourceType = sourceType,
            label = label,
            defaultAccountId = defaultAccountId,
            documentAccountHint = result.accountHint,
            rawPayloadPath = directory.absolutePath,
        )
        if (useAiCategories) {
            try {
                imports.whilePreparing(batchId) { pipeline.suggestWithAi(batchId) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Suggestions are optional; the rows are staged either way.
            }
        }
        return ImportOutcome(batchId, result.candidates.size, result.warnings)
    }

    companion object {
        /** Claude's document limit is well above this; phones produce 1-5 MB screenshots, and a year of CSV is under 1 MB. */
        const val MAX_BYTES = 25 * 1024 * 1024

        fun mimeFromName(name: String?): String? = ImportPayloads.mimeFromName(name)
    }
}
