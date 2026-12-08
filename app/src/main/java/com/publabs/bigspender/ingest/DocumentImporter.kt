package com.publabs.bigspender.ingest

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import com.publabs.bigspender.ai.TextImportLimits
import com.publabs.bigspender.data.entity.ImportBatch
import com.publabs.bigspender.data.model.BatchStatus
import com.publabs.bigspender.data.model.SourceType
import com.publabs.bigspender.data.repo.ImportRepository
import java.io.File
import java.util.UUID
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
) {
    val succeeded: Boolean get() = error == null
}

/**
 * The screenshot / PDF / pasted-text import flow behind the picker, the paste screen and the share
 * target: read the files or text, keep a private copy, extract with Claude, stage for review.
 *
 * The copy lives in `filesDir/imports/<id>/` and is referenced by `ImportBatch.rawPayloadPath`.
 * It is what [retry] re-reads after a failed extraction (no network, no API key yet); the pipeline
 * deletes it when the batch is committed or discarded.
 */
class DocumentImporter(
    context: Context,
    private val source: ScreenshotPdfSource,
    private val pipeline: DefaultImportPipeline,
    private val imports: ImportRepository,
) {
    private val appContext = context.applicationContext
    private val payloadRoot: File get() = File(appContext.filesDir, PAYLOAD_DIR)

    /**
     * Imports images and/or a PDF from content URIs (picker results or [SharedContent]).
     * @param mimeTypes optional MIME type per URI, used when the provider does not report one.
     * @param defaultAccountId account to use when the document does not identify one.
     * @throws IllegalArgumentException when a URI cannot be read or has an unsupported type.
     */
    suspend fun importUris(
        uris: List<Uri>,
        mimeTypes: List<String?> = emptyList(),
        defaultAccountId: String? = null,
        useAiCategories: Boolean = true,
    ): ImportOutcome {
        require(uris.isNotEmpty()) { "Nothing to import" }
        val documents = withContext(Dispatchers.IO) {
            uris.mapIndexed { i, uri ->
                val resolver = appContext.contentResolver
                val mime = (resolver.getType(uri) ?: mimeTypes.getOrNull(i) ?: mimeFromName(uri.lastPathSegment))?.lowercase()
                require(ScreenshotPdfSource.accepts(mime)) { "Unsupported file type: ${mime ?: "unknown"}" }
                val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalArgumentException("Could not open the shared file")
                require(bytes.size <= MAX_BYTES) { "That file is too large (over ${MAX_BYTES / (1024 * 1024)} MB)" }
                SourceDocument(bytes, mime!!, uri.lastPathSegment)
            }
        }
        return importDocuments(documents, defaultAccountId, useAiCategories)
    }

    /** Imports documents already in memory. */
    suspend fun importDocuments(
        documents: List<SourceDocument>,
        defaultAccountId: String? = null,
        useAiCategories: Boolean = true,
    ): ImportOutcome {
        require(documents.isNotEmpty()) { "Nothing to import" }
        val directory = withContext(Dispatchers.IO) { savePayload(documents) }
        return extractAndStage(Payload.Documents(documents), directory, defaultAccountId, useAiCategories)
    }

    /**
     * Imports text copied from a bank's website transaction list (pasted, or shared as text).
     * The text is saved as the batch payload, so a failed extraction can be retried like a file.
     * @param accountId the account the user chose for this text; it then applies to every row,
     *   whatever the text seems to say. Null means "detect automatically".
     * @param onProgress long texts are read in parts: how many are done, of how many.
     * @throws IllegalArgumentException when the text is empty or over [TextImportLimits].
     */
    suspend fun importText(
        text: String,
        accountId: String? = null,
        useAiCategories: Boolean = true,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): ImportOutcome {
        require(text.isNotBlank()) { "There is no text to import" }
        val problem = TextImportLimits.problem(text.length, text.count { it == '\n' } + 1)
        require(problem == null) { problem!! }
        val directory = withContext(Dispatchers.IO) {
            newPayloadDirectory().also { directory ->
                File(directory, TEXT_FILE).writeText(text)
                if (accountId != null) File(directory, ACCOUNT_FILE).writeText(accountId)
            }
        }
        return extractAndStage(Payload.Text(text, accountId), directory, accountId, useAiCategories, onProgress = onProgress)
    }

    /**
     * Runs extraction again for a batch whose first attempt failed, from the saved files or text.
     * On success the failed batch is replaced by a new staged batch (see [ImportOutcome.batchId]).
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
        val directory = batch.rawPayloadPath?.let(::File)
        val payload = withContext(Dispatchers.IO) { directory?.let(::loadPayload) }
        check(payload != null) { "The original files are no longer available; import them again" }
        val account = defaultAccountId ?: (payload as? Payload.Text)?.accountId
        val outcome = extractAndStage(payload, directory!!, account, useAiCategories, replacing = batch, onProgress = onProgress)
        if (outcome.succeeded) imports.deleteBatch(batch.id)
        return outcome
    }

    /** What a batch was made from, as given or as read back from its saved copy. */
    private sealed interface Payload {
        class Documents(val documents: List<SourceDocument>) : Payload

        /** [accountId] is the account the user chose on the paste screen, if any. */
        class Text(val text: String, val accountId: String?) : Payload
    }

    private suspend fun extractAndStage(
        payload: Payload,
        directory: File,
        defaultAccountId: String?,
        useAiCategories: Boolean,
        replacing: ImportBatch? = null,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): ImportOutcome {
        val sourceType = when (payload) {
            is Payload.Documents -> ScreenshotPdfSource.sourceTypeFor(payload.documents.map { it.mimeType })
            is Payload.Text -> TEXT_SOURCE_TYPE
        }
        val fallbackLabel = when {
            payload is Payload.Text -> "Pasted text"
            (payload as Payload.Documents).documents.size > 1 -> "${payload.documents.size} files"
            sourceType == SourceType.PDF -> "PDF"
            else -> "Screenshot"
        }
        val result = try {
            when (payload) {
                is Payload.Documents -> source.readAll(payload.documents)
                is Payload.Text -> source.readText(payload.text, onProgress).let { read ->
                    // An account chosen by hand is a fact; what the text suggests is only a guess.
                    if (payload.accountId == null) read else read.copy(candidates = read.candidates.map { it.copy(accountId = payload.accountId) })
                }
            }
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
                pipeline.suggestWithAi(batchId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Suggestions are optional; the rows are staged either way.
            }
        }
        return ImportOutcome(batchId, result.candidates.size, result.warnings)
    }

    private fun newPayloadDirectory(): File {
        val directory = File(payloadRoot, UUID.randomUUID().toString())
        check(directory.mkdirs() || directory.isDirectory) { "Could not create ${directory.path}" }
        return directory
    }

    private fun savePayload(documents: List<SourceDocument>): File {
        val directory = newPayloadDirectory()
        documents.forEachIndexed { i, document ->
            File(directory, "%03d.%s".format(i, extensionFor(document.mimeType))).writeBytes(document.bytes)
        }
        return directory
    }

    private fun loadPayload(directory: File): Payload? {
        val text = File(directory, TEXT_FILE)
        if (text.isFile) {
            val account = File(directory, ACCOUNT_FILE).takeIf { it.isFile }?.readText()?.trim()?.takeIf(String::isNotEmpty)
            return Payload.Text(text.readText(), account)
        }
        val documents = directory.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }.mapNotNull { file ->
            val mime = mimeFromName(file.name) ?: return@mapNotNull null
            SourceDocument(file.readBytes(), mime, file.name)
        }
        return documents.takeIf { it.isNotEmpty() }?.let(Payload::Documents)
    }

    /** Removes saved files that no batch refers to any more (call occasionally, e.g. at start-up). */
    suspend fun purgeOrphanedPayloads(referenced: Collection<String?>) = withContext(Dispatchers.IO) {
        val keep = referenced.filterNotNull().mapTo(HashSet()) { File(it).absolutePath }
        payloadRoot.listFiles().orEmpty().filter { it.absolutePath !in keep }.forEach { it.deleteRecursively() }
    }

    companion object {
        const val PAYLOAD_DIR = "imports"

        /** The pasted text of a text import, and beside it the account chosen for it (if one was). */
        const val TEXT_FILE = "paste.txt"
        const val ACCOUNT_FILE = "account"

        /**
         * Pasted text is stored as [SourceType.PDF]: both are a bank's own list of posted rows as
         * text. A new enum constant would be written into synced transactions, and a phone still
         * on an older build cannot decode a constant it does not know: the sync engine skips such
         * a row and moves on, so the row would never arrive there.
         */
        val TEXT_SOURCE_TYPE = SourceType.PDF

        /** Claude's document limit is well above this; phones produce 1-5 MB screenshots. */
        const val MAX_BYTES = 25 * 1024 * 1024

        private val EXTENSIONS = mapOf(
            "image/png" to "png", "image/jpeg" to "jpg", "image/webp" to "webp", "image/gif" to "gif",
            "application/pdf" to "pdf",
        )

        fun extensionFor(mimeType: String): String = EXTENSIONS[mimeType.lowercase()] ?: "bin"

        fun mimeFromName(name: String?): String? {
            val extension = name?.substringAfterLast('.', "")?.lowercase().orEmpty()
            if (extension.isEmpty()) return null
            if (extension == "jpeg") return "image/jpeg"
            return EXTENSIONS.entries.firstOrNull { it.value == extension }?.key
                ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        }
    }
}
