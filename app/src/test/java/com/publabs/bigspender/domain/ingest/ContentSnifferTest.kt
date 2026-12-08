package com.publabs.bigspender.domain.ingest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ContentSnifferTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun `files are recognised by their first bytes, whatever they were called`() {
        assertEquals("application/pdf", ContentSniffer.mimeOf("%PDF-1.7 rest".toByteArray()))
        assertEquals("image/png", ContentSniffer.mimeOf(bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0)))
        assertEquals("image/jpeg", ContentSniffer.mimeOf(bytes(0xFF, 0xD8, 0xFF, 0xE0, 0, 0x10)))
        assertEquals("image/gif", ContentSniffer.mimeOf("GIF89a".toByteArray() + bytes(0, 0)))
        assertEquals("image/webp", ContentSniffer.mimeOf("RIFF".toByteArray() + bytes(1, 0, 0, 0) + "WEBPVP8 ".toByteArray()))
    }

    @Test
    fun `text of any encoding is taken for a CSV file and binary content for nothing`() {
        assertEquals(ContentSniffer.CSV_MIME, ContentSniffer.mimeOf("Date,Description,Amount\r\n2026-01-05,SHOP,4.50\r\n".toByteArray()))
        assertEquals(ContentSniffer.CSV_MIME, ContentSniffer.mimeOf(bytes(0xEF, 0xBB, 0xBF) + "a;b\tc\n".toByteArray()))
        assertEquals(ContentSniffer.CSV_MIME, ContentSniffer.mimeOf("CAFÉ,1.00\n".toByteArray(charset("windows-1252"))))
        assertEquals(ContentSniffer.CSV_MIME, ContentSniffer.mimeOf(bytes(0xFF, 0xFE) + "a,b\n".toByteArray(Charsets.UTF_16LE)))
        // A spreadsheet file (a zip) and other binary content are not text.
        assertNull(ContentSniffer.mimeOf(bytes(0x50, 0x4B, 0x03, 0x04, 0x14, 0, 0x06, 0, 0x08, 0)))
        assertNull(ContentSniffer.mimeOf(bytes(1, 2, 3, 4, 5)))
        assertNull(ContentSniffer.mimeOf(ByteArray(0)))
        assertTrue(ContentSniffer.looksLikeText("plain".toByteArray()))
        assertFalse(ContentSniffer.looksLikeText(bytes(0x41, 0x00, 0x42)))
    }
}
