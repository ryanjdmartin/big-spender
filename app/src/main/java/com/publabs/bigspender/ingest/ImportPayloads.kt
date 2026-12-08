package com.publabs.bigspender.ingest

import android.content.Context
import android.webkit.MimeTypeMap
import com.publabs.bigspender.domain.ingest.ContentSniffer
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The app-private copies of imported files: one directory per import under
 * `filesDir/imports/`, referenced by `ImportBatch.rawPayloadPath`. A copy is what a retry (or a
 * change of CSV columns) re-reads; the pipeline deletes it when the batch is committed or discarded.
 */
class ImportPayloads(context: Context) {
    private val appContext = context.applicationContext
    private val root: File get() = File(appContext.filesDir, PAYLOAD_DIR)

    /** Writes [documents] to a new directory as `000.<ext>`, `001.<ext>`, ... and returns it. */
    fun save(documents: List<SourceDocument>): File {
        val directory = File(root, UUID.randomUUID().toString())
        check(directory.mkdirs() || directory.isDirectory) { "Could not create ${directory.path}" }
        documents.forEachIndexed { i, document ->
            File(directory, "%03d.%s".format(i, extensionFor(document.mimeType))).writeBytes(document.bytes)
        }
        return directory
    }

    /** The documents of [directory] in their original order (files that are not documents are skipped). */
    fun load(directory: File): List<SourceDocument> =
        directory.listFiles().orEmpty().filter { it.isFile && DOCUMENT_NAME.matches(it.name) }.sortedBy { it.name }.mapNotNull { file ->
            val mime = mimeFromName(file.name) ?: return@mapNotNull null
            SourceDocument(file.readBytes(), mime, file.name)
        }

    /** Removes saved files that no batch refers to any more (call occasionally, e.g. at start-up). */
    suspend fun purgeOrphaned(referenced: Collection<String?>) = withContext(Dispatchers.IO) {
        val keep = referenced.filterNotNull().mapTo(HashSet()) { File(it).absolutePath }
        root.listFiles().orEmpty().filter { it.absolutePath !in keep }.forEach { it.deleteRecursively() }
    }

    companion object {
        const val PAYLOAD_DIR = "imports"
        private val DOCUMENT_NAME = Regex("\\d{3}\\.\\w+")

        private val EXTENSIONS = mapOf(
            "image/png" to "png", "image/jpeg" to "jpg", "image/webp" to "webp", "image/gif" to "gif",
            "application/pdf" to "pdf", ContentSniffer.CSV_MIME to "csv",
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
