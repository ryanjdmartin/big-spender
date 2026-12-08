package com.publabs.bigspender.ingest

import com.publabs.bigspender.ai.AccountContext
import com.publabs.bigspender.ai.DocumentExtractor
import com.publabs.bigspender.ai.DocumentInput
import com.publabs.bigspender.ai.ExtractionResult
import com.publabs.bigspender.data.model.SourceType
import com.publabs.bigspender.data.repo.AccountRepository

/**
 * Banking-app screenshots and statement PDFs, read by Claude through [DocumentExtractor].
 * Throws what the extractor throws (`AiNotConfiguredException` without an API key).
 */
class ScreenshotPdfSource(
    /** Read on every use, because `AppContainer.ai` is swapped when a key is configured. */
    private val extractor: () -> DocumentExtractor,
    private val accounts: AccountRepository,
) : DocumentTransactionSource {
    override val type: SourceType = SourceType.SCREENSHOT
    override val displayName: String = "Screenshot or PDF"
    override val acceptedMimeTypes: List<String> = ACCEPTED_MIME_TYPES

    override suspend fun read(document: SourceDocument): SourceResult = readAll(listOf(document))

    /**
     * Several documents that belong together (the screenshots of one scroll, in order): rows in the
     * overlap come back once, so repeats that remain are real repeats.
     */
    suspend fun readAll(documents: List<SourceDocument>): SourceResult {
        require(documents.isNotEmpty()) { "Nothing to read" }
        val unsupported = documents.firstOrNull { !accepts(it.mimeType) }
        require(unsupported == null) { "Unsupported file type: ${unsupported?.mimeType}" }
        val context = accountContext()
        val inputs = documents.map { DocumentInput(it.bytes, it.mimeType, it.fileName) }
        val result: ExtractionResult =
            if (inputs.size == 1) extractor().extract(inputs.single(), context) else extractor().extractAll(inputs, context)
        return result.toSourceResult()
    }

    /**
     * Text copied from a bank's website. Long texts are read in parts; [onProgress] reports how
     * many are done. Rows come back in the order of the text with repeats already settled.
     */
    suspend fun readText(text: String, onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): SourceResult {
        require(text.isNotBlank()) { "Nothing to read" }
        return extractor().extractText(text, accountContext(), onProgress = onProgress).toSourceResult()
    }

    private suspend fun accountContext(): List<AccountContext> = accounts.getAll().map {
        AccountContext(it.id, it.name, it.institution.name, it.type.name, it.last4)
    }

    private fun ExtractionResult.toSourceResult(): SourceResult {
        val result = this
        return SourceResult(
            candidates = result.candidates.map { c ->
                c.copy(accountId = c.accountId ?: result.accountId, accountHint = c.accountHint ?: result.accountHint)
            },
            accountHint = result.accountHint,
            label = result.label,
            warnings = result.warnings,
        )
    }

    companion object {
        val ACCEPTED_MIME_TYPES = listOf("image/png", "image/jpeg", "image/webp", "image/gif", "application/pdf")

        fun accepts(mimeType: String?): Boolean = mimeType?.lowercase() in ACCEPTED_MIME_TYPES

        /** PDF when any document is a PDF, otherwise SCREENSHOT. */
        fun sourceTypeFor(mimeTypes: List<String>): SourceType =
            if (mimeTypes.any { it.equals("application/pdf", ignoreCase = true) }) SourceType.PDF else SourceType.SCREENSHOT
    }
}
