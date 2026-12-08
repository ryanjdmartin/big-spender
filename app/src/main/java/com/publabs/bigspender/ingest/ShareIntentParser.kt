package com.publabs.bigspender.ingest

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat

/** One image or PDF another app shared with Big Spender. */
data class SharedDocument(val uri: Uri, val mimeType: String?)

/** The documents of one share action, in the order the other app listed them. */
data class SharedContent(val documents: List<SharedDocument>) {
    val uris: List<Uri> get() = documents.map { it.uri }
    val mimeTypes: List<String?> get() = documents.map { it.mimeType }
}

/**
 * Reads `ACTION_SEND` / `ACTION_SEND_MULTIPLE` intents (the manifest registers MainActivity for
 * `image/` and `application/pdf` shares, and for `text/plain` sent on its own). Text selected in a
 * browser and shared arrives through [parseText]. Typical use from the activity:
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

    fun isShare(intent: Intent?): Boolean =
        intent?.action == Intent.ACTION_SEND || intent?.action == Intent.ACTION_SEND_MULTIPLE

    /**
     * Text shared with `ACTION_SEND` as `text/plain` (a selection from a web page), or null when
     * [intent] is something else or the text is blank. A share that carries a file is not text,
     * even when the sending app adds a caption.
     */
    fun parseText(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND) return null
        if (intent.type?.lowercase()?.startsWith("text/") != true) return null
        if (intent.hasExtra(Intent.EXTRA_STREAM)) return null
        return intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }
    }

    /** The shared images / PDFs, or null when [intent] is not a share or carries nothing usable. */
    fun parse(intent: Intent?, resolver: ContentResolver? = null): SharedContent? {
        if (intent == null || !isShare(intent)) return null
        val uris = LinkedHashSet<Uri>()
        if (intent.action == Intent.ACTION_SEND) {
            IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(uris::add)
        } else {
            IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(uris::addAll)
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
        }.filter { it.mimeType == null || ScreenshotPdfSource.accepts(it.mimeType) || it.mimeType.startsWith("image/") }
        return documents.takeIf { it.isNotEmpty() }?.let(::SharedContent)
    }
}
