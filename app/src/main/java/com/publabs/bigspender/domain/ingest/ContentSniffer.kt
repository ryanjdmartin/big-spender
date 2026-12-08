package com.publabs.bigspender.domain.ingest

/**
 * Says what a picked or shared file is from its first bytes. Android reports a downloaded CSV as
 * `text/csv`, `text/comma-separated-values`, `application/vnd.ms-excel`, `text/plain` or
 * `application/octet-stream` depending on the app, so the declared type cannot route an import.
 */
object ContentSniffer {
    const val CSV_MIME = "text/csv"
    private const val TEXT_SAMPLE = 4096

    /**
     * The MIME type to treat [bytes] as: PDF and image types by their magic numbers, [CSV_MIME] for
     * anything that reads as text, or null for binary content of no known kind.
     */
    fun mimeOf(bytes: ByteArray): String? {
        fun starts(vararg prefix: Int) = bytes.size >= prefix.size && prefix.indices.all { (bytes[it].toInt() and 0xFF) == prefix[it] }
        fun ascii(offset: Int, text: String) =
            bytes.size >= offset + text.length && text.indices.all { bytes[offset + it] == text[it].code.toByte() }
        return when {
            ascii(0, "%PDF-") -> "application/pdf"
            starts(0x89, 0x50, 0x4E, 0x47) -> "image/png"
            starts(0xFF, 0xD8, 0xFF) -> "image/jpeg"
            ascii(0, "GIF8") -> "image/gif"
            ascii(0, "RIFF") && ascii(8, "WEBP") -> "image/webp"
            looksLikeText(bytes) -> CSV_MIME
            else -> null
        }
    }

    /** No NUL bytes and next to no control characters in the first few kilobytes (UTF-16 with a byte-order mark also counts). */
    fun looksLikeText(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = if (bytes.size > 1) bytes[1].toInt() and 0xFF else 0
        if ((b0 == 0xFF && b1 == 0xFE) || (b0 == 0xFE && b1 == 0xFF)) return true
        val sample = minOf(bytes.size, TEXT_SAMPLE)
        var control = 0
        for (i in 0 until sample) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0) return false
            if (b < 0x20 && b != 0x09 && b != 0x0A && b != 0x0D) control++
        }
        return control * 100 <= sample
    }
}
