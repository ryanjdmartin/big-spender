package com.publabs.bigspender.ingest

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat

/** One file (image, PDF or CSV export) another app handed to Big Spender. */
data class SharedDocument(val uri: Uri, val mimeType: String?)

/** The files of one share or "Open with" action, in the order the other app listed them. */
data class SharedContent(val documents: List<SharedDocument>) {
    val uris: List<Uri> get() = documents.map { it.uri }
    val mimeTypes: List<String?> get() = documents.map { it.mimeType }
}

/**
 * Reads `ACTION_SEND` / `ACTION_SEND_MULTIPLE` (Share) and `ACTION_VIEW` (Open with, e.g. from the
 * browser's download notification) intents. The manifest registers MainActivity for images, PDFs
 * and the MIME types a CSV download goes by. The types here are only what the sender claims: the
 * importer decides what each file is from its content. Typical use from the activity:
 *
 *     ShareIntentParser.parse(intent, contentResolver)?.let { shared ->
 *         // navigate to the import screen, then
 *         container.documentImporter.importUris(shared.uris, shared.mimeTypes)
 *     }
 *
 * Call it from `onCreate` and `onNewIntent`. The URI permission granted by the sharing app lasts
 * for the activity's task, so start the import (which copies the bytes) promptly.
 */
object ShareIntentParser {

    fun isShare(intent: Intent?): Boolean = when (intent?.action) {
        Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> true
        Intent.ACTION_VIEW -> intent.data?.scheme.let { it == "content" || it == "file" }
        else -> false
    }

    /** MIME types Android apps give a CSV file (besides the catch-alls `text/plain` and `application/octet-stream`). */
    fun isCsvType(mimeType: String?): Boolean = mimeType?.lowercase() in CSV_TYPES

    /** The files handed over, or null when [intent] is not a share / open or carries nothing usable. */
    fun parse(intent: Intent?, resolver: ContentResolver? = null): SharedContent? {
        if (intent == null || !isShare(intent)) return null
        val uris = LinkedHashSet<Uri>()
        when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.let(uris::add)
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(uris::add)
            else -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(uris::addAll)
        }
        intent.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(uris::add)
        }
        val declared = intent.type?.takeUnless { it.endsWith("/*") || it == "*/*" }
        val documents = uris.map { uri ->
            val mime = runCatching { resolver?.getType(uri) }.getOrNull()
                ?: declared
                ?: DocumentImporter.mimeFromName(uri.lastPathSegment)
            SharedDocument(uri, mime?.lowercase())
        }.filter { document ->
            val mime = document.mimeType
            mime == null || ScreenshotPdfSource.accepts(mime) || mime.startsWith("image/") || isCsvType(mime) ||
                mime.startsWith("text/") || mime == "application/octet-stream" ||
                document.uri.lastPathSegment?.endsWith(".csv", ignoreCase = true) == true
        }
        return documents.takeIf { it.isNotEmpty() }?.let(::SharedContent)
    }

    private val CSV_TYPES = setOf(
        "text/csv", "text/comma-separated-values", "application/csv", "text/x-csv", "application/x-csv",
        "text/x-comma-separated-values", "application/vnd.ms-excel",
    )
}
