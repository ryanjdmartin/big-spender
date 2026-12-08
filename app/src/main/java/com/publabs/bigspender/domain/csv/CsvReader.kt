package com.publabs.bigspender.domain.csv

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** One record of a delimited file. A quoted cell may hold line breaks, so a record can span lines. */
class CsvRecord(
    /** 1-based line of the file the record starts on (blank lines count). */
    val line: Int,
    val cells: List<String>,
) {
    /** The trimmed cell, or "" when [index] is null or past the end of this record. */
    fun cell(index: Int?): String = if (index == null) "" else cells.getOrNull(index)?.trim().orEmpty()

    val filledCells: Int get() = cells.count { it.isNotBlank() }
}

/** A delimited file as read: every non-blank record, including any preamble, header and footer. */
class CsvTable(val delimiter: Char, val records: List<CsvRecord>) {
    val width: Int = records.maxOfOrNull { it.cells.size } ?: 0
}

/**
 * Reads bank exports: RFC 4180 with the liberties banks take. Handles a byte-order mark, UTF-8 or
 * Windows-1252 text, CRLF / LF / CR line ends, comma / semicolon / tab / pipe delimiters, quoted
 * cells holding delimiters, line breaks and doubled quotes, rows of uneven length and blank lines.
 * It does not decide what the rows mean; see [CsvAnalyzer].
 */
object CsvReader {
    private val DELIMITERS = charArrayOf(',', ';', '\t', '|')
    private const val SNIFF_LINES = 60

    /** A quoted cell with more line breaks than this is taken for a stray quote, not a cell. */
    private const val MAX_BREAKS_IN_CELL = 5

    fun read(bytes: ByteArray): CsvTable = parse(decode(bytes))

    /** UTF-8 (with or without a byte-order mark) or UTF-16 with one; anything else as Windows-1252. */
    fun decode(bytes: ByteArray): String {
        fun starts(vararg prefix: Int) = bytes.size >= prefix.size && prefix.indices.all { (bytes[it].toInt() and 0xFF) == prefix[it] }
        val text = when {
            starts(0xEF, 0xBB, 0xBF) -> String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
            starts(0xFF, 0xFE) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            starts(0xFE, 0xFF) -> String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            else -> try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString()
            } catch (e: CharacterCodingException) {
                String(bytes, WINDOWS_1252)
            }
        }
        return text.removePrefix("﻿")
    }

    fun parse(text: String, delimiter: Char = detectDelimiter(text)): CsvTable {
        val quoted = records(text, delimiter, honourQuotes = true)
        val runaway = quoted.any { record -> record.cells.any { cell -> cell.count { it == '\n' } > MAX_BREAKS_IN_CELL } }
        return CsvTable(delimiter, if (runaway) records(text, delimiter, honourQuotes = false) else quoted)
    }

    /**
     * The delimiter that splits the most lines into the same number of cells (a preamble of a few
     * odd lines does not matter). Ties go to the one giving more cells, then to the comma.
     */
    fun detectDelimiter(text: String): Char {
        val lines = text.lineSequence().filter { it.isNotBlank() }.take(SNIFF_LINES).toList()
        var best = ','
        var bestScore = 0
        var bestCount = 0
        for (candidate in DELIMITERS) {
            val counts = lines.map { countOutsideQuotes(it, candidate) }.filter { it > 0 }
            val mode = counts.groupingBy { it }.eachCount().maxWithOrNull(compareBy({ it.value }, { it.key })) ?: continue
            if (mode.value > bestScore || (mode.value == bestScore && mode.key > bestCount)) {
                best = candidate
                bestScore = mode.value
                bestCount = mode.key
            }
        }
        return best
    }

    private fun countOutsideQuotes(line: String, delimiter: Char): Int {
        var inQuotes = false
        var count = 0
        for (c in line) {
            if (c == '"') inQuotes = !inQuotes else if (c == delimiter && !inQuotes) count++
        }
        return count
    }

    private fun records(text: String, delimiter: Char, honourQuotes: Boolean): List<CsvRecord> {
        val out = ArrayList<CsvRecord>()
        var cells = ArrayList<String>()
        val cell = StringBuilder()
        var line = 1
        var recordLine = 1
        var inQuotes = false
        var cellStart = true

        fun endCell() {
            cells.add(cell.toString())
            cell.setLength(0)
            cellStart = true
        }

        fun endRecord() {
            endCell()
            if (cells.any { it.isNotBlank() }) out.add(CsvRecord(recordLine, cells))
            cells = ArrayList()
        }

        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            if (inQuotes) {
                when {
                    c == '"' && i + 1 < n && text[i + 1] == '"' -> {
                        cell.append('"')
                        i++
                    }
                    c == '"' -> inQuotes = false
                    c == '\r' -> {
                        if (i + 1 < n && text[i + 1] == '\n') i++
                        cell.append('\n')
                        line++
                    }
                    else -> {
                        if (c == '\n') line++
                        cell.append(c)
                    }
                }
            } else {
                when {
                    c == '"' && honourQuotes && cellStart -> {
                        inQuotes = true
                        cellStart = false
                        // Spaces before an opening quote are padding, not content.
                        cell.setLength(0)
                    }
                    c == delimiter -> endCell()
                    c == '\r' || c == '\n' -> {
                        if (c == '\r' && i + 1 < n && text[i + 1] == '\n') i++
                        endRecord()
                        line++
                        recordLine = line
                    }
                    else -> {
                        if (c != ' ') cellStart = false
                        cell.append(c)
                    }
                }
            }
            i++
        }
        endRecord()
        return out
    }

    private val WINDOWS_1252: Charset = Charset.forName("windows-1252")
}
