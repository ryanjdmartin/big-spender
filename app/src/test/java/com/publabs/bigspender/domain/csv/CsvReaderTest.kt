package com.publabs.bigspender.domain.csv

import java.nio.charset.Charset
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The CSV reader and the date / money cell parsers. All rows are invented. */
class CsvReaderTest {
    private fun cells(text: String) = CsvReader.parse(text).records.map { it.cells }

    @Test
    fun `quoted cells keep commas, doubled quotes and line breaks`() {
        val table = CsvReader.parse("Date,Description,Amount\r\n2026-01-05,\"EXAMPLE CAFE, MAIN ST\",-4.50\r\n2026-01-06,\"SAID \"\"HELLO\"\"\",1.00\r\n2026-01-07,\"TWO\nLINES\",2.00\r\n")
        assertEquals(',', table.delimiter)
        assertEquals(
            listOf(
                listOf("Date", "Description", "Amount"),
                listOf("2026-01-05", "EXAMPLE CAFE, MAIN ST", "-4.50"),
                listOf("2026-01-06", "SAID \"HELLO\"", "1.00"),
                listOf("2026-01-07", "TWO\nLINES", "2.00"),
            ),
            table.records.map { it.cells },
        )
        // Line numbers are those of the file, so a warning can point at one.
        assertEquals(listOf(1, 2, 3, 4), table.records.map { it.line })
    }

    @Test
    fun `line numbers count the lines inside quoted cells and blank lines`() {
        val table = CsvReader.parse("a,b\n\n\"x\ny\",1\nc,d\n")
        assertEquals(listOf(1, 3, 5), table.records.map { it.line })
    }

    @Test
    fun `CRLF, LF and bare CR line ends all work, with or without a final one`() {
        val expected = listOf(listOf("a", "b"), listOf("c", "d"))
        assertEquals(expected, cells("a,b\r\nc,d\r\n"))
        assertEquals(expected, cells("a,b\nc,d"))
        assertEquals(expected, cells("a,b\rc,d\r"))
    }

    @Test
    fun `blank lines are dropped and trailing empty columns are kept`() {
        assertEquals(
            listOf(listOf("2026-01-05", "SHOP", "4.50", "", ""), listOf("2026-01-06", "PAY", "", "20.00", "")),
            cells("2026-01-05,SHOP,4.50,,\n\n   \n2026-01-06,PAY,,20.00,\n\n"),
        )
        assertEquals(5, CsvReader.parse("a,b,c,,\n1,2\n").width)
    }

    @Test
    fun `semicolon, tab and pipe delimiters are detected`() {
        assertEquals(';', CsvReader.parse("Date;Libellé;Montant\n05/01/2026;CAFÉ EXEMPLE;-4,50\n06/01/2026;ÉPICERIE;-12,00\n").delimiter)
        assertEquals(listOf("05/01/2026", "CAFÉ EXEMPLE", "-4,50"), cells("Date;Libellé;Montant\n05/01/2026;CAFÉ EXEMPLE;-4,50\n")[1])
        assertEquals('\t', CsvReader.parse("2026-01-05\tSHOP, THE\t4.50\n2026-01-06\tOTHER, SHOP\t5.50\n").delimiter)
        assertEquals('|', CsvReader.parse("2026-01-05|SHOP|4.50\n2026-01-06|OTHER|5.50\n").delimiter)
        // Commas inside quoted cells do not make a semicolon file a comma file.
        assertEquals(';', CsvReader.parse("2026-01-05;\"A, B, C, D\";4.50\n2026-01-06;\"E, F, G, H\";5.50\n").delimiter)
    }

    @Test
    fun `a preamble line does not decide the delimiter`() {
        val table = CsvReader.parse("Export for account ending 0000; made 2026-01-31\n\nDate,Description,Amount\n2026-01-05,SHOP,4.50\n2026-01-06,SHOP,5.50\n")
        assertEquals(',', table.delimiter)
        assertEquals(4, table.records.size)
    }

    @Test
    fun `a byte-order mark is removed`() {
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "Date,Amount\n2026-01-05,1.00\n".toByteArray()
        assertEquals("Date", CsvReader.read(bytes).records[0].cells[0])
        val utf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "Date,Amount\n".toByteArray(Charsets.UTF_16LE)
        assertEquals(listOf("Date", "Amount"), CsvReader.read(utf16).records[0].cells)
    }

    @Test
    fun `text that is not valid UTF-8 is read as Windows-1252`() {
        val text = "Date,Description,Amount\n2026-01-05,CAFÉ MONTRÉAL – EST,4.50\n"
        assertEquals("CAFÉ MONTRÉAL – EST", CsvReader.read(text.toByteArray(Charset.forName("windows-1252"))).records[1].cells[1])
        assertEquals("CAFÉ MONTRÉAL – EST", CsvReader.read(text.toByteArray(Charsets.UTF_8)).records[1].cells[1])
    }

    @Test
    fun `a stray quote does not swallow the rest of the file`() {
        val rows = (1..20).joinToString("\n") { "2026-01-%02d,SHOP %d,%d.00".format(it, it, it) }
        val table = CsvReader.parse("2026-01-01,5\" SUB SHOP,7.00\n2026-01-02,\"BAD QUOTE SHOP,8.00\n$rows\n")
        assertEquals(22, table.records.size)
        assertEquals("5\" SUB SHOP", table.records[0].cells[1])
    }

    @Test
    fun `a quote in the middle of a cell is literal`() {
        assertEquals(listOf("2026-01-01", "JOE'S 12\" PIZZA", "9.00"), cells("2026-01-01,JOE'S 12\" PIZZA,9.00\n").single())
    }

    @Test
    fun `cell access trims and tolerates short rows`() {
        val record = CsvReader.parse("  a  , b \n").records.single()
        assertEquals("a", record.cell(0))
        assertEquals("", record.cell(7))
        assertEquals("", record.cell(null))
        assertEquals(2, record.filledCells)
    }

    // ---- dates

    private val jan31 = LocalDate.of(2026, 1, 31)

    @Test
    fun `every supported date format reads its example`() {
        assertEquals(jan31, CsvDateFormat.YMD.parse("2026-01-31"))
        assertEquals(jan31, CsvDateFormat.YMD.parse("2026/1/31"))
        assertEquals(jan31, CsvDateFormat.COMPACT.parse("20260131"))
        assertEquals(jan31, CsvDateFormat.MDY.parse("01/31/2026"))
        assertEquals(jan31, CsvDateFormat.MDY.parse("1/31/26"))
        assertEquals(jan31, CsvDateFormat.DMY.parse("31/01/2026"))
        assertEquals(jan31, CsvDateFormat.DMONY.parse("31-Jan-26"))
        assertEquals(jan31, CsvDateFormat.DMONY.parse("31 January 2026"))
        assertEquals(jan31, CsvDateFormat.MONDY.parse("Jan 31, 2026"))
        assertEquals(jan31, CsvDateFormat.MONDY.parse("January 31 2026"))
        assertEquals(LocalDate.of(2026, 2, 3), CsvDateFormat.DMONY.parse("3-févr-2026"))
        // A time of day after the date is ignored.
        assertEquals(jan31, CsvDateFormat.YMD.parse("2026-01-31 14:05:00"))
        assertEquals(jan31, CsvDateFormat.MDY.parse("01/31/2026 2:05 PM"))
        assertEquals(jan31, CsvDateFormat.YMD.parse("2026-01-31T14:05:00Z"))
    }

    @Test
    fun `things that are not dates are not read as dates`() {
        assertNull(CsvDateFormat.MDY.parse("31/01/2026"))
        assertNull(CsvDateFormat.YMD.parse("2026-02-30"))
        assertNull(CsvDateFormat.COMPACT.parse("12345678"))
        assertNull(CsvDateFormat.COMPACT.parse("20260105111500"))
        assertTrue(CsvDateFormat.matching("4.50").isEmpty())
        assertTrue(CsvDateFormat.matching("EXAMPLE SHOP").isEmpty())
        assertTrue(CsvDateFormat.matching("-20260131").isEmpty())
        assertEquals(listOf(CsvDateFormat.MDY, CsvDateFormat.DMY), CsvDateFormat.matching("03/04/2026"))
        assertEquals(listOf(CsvDateFormat.DMY), CsvDateFormat.matching("13/04/2026"))
    }

    // ---- money

    private fun cents(text: String) = CsvMoney.parse(text)?.cents

    @Test
    fun `amounts are read exactly in every style banks print them`() {
        assertEquals(123_456L, cents("$1,234.56"))
        assertEquals(123_456L, cents("1234.56"))
        assertEquals(-4_500L, cents("-45.00"))
        assertEquals(-4_500L, cents("45.00-"))
        assertEquals(-4_500L, cents("(45.00)"))
        assertEquals(-4_500L, cents("-$45.00"))
        assertEquals(-4_500L, cents("$-45.00"))
        assertEquals(-4_500L, cents("(\$45.00)"))
        assertEquals(4_500L, cents("+45.00"))
        assertEquals(4_500L, cents("45"))
        assertEquals(4_550L, cents("45.5"))
        assertEquals(50L, cents(".50"))
        assertEquals(123_456L, cents("1 234,56"))
        assertEquals(123_456L, cents("1.234,56"))
        assertEquals(-450L, cents("-4,50"))
        assertEquals(4_500L, cents("45.00 CAD"))
        assertEquals(-4_500L, cents("−45.00"))
        // No floating point: a value that binary fractions cannot hold exactly.
        assertEquals(1_010L, cents("10.10"))
        assertEquals(2_999_999_999L, cents("29,999,999.99"))
    }

    @Test
    fun `CR and DR suffixes are reported as markers`() {
        val credit = CsvMoney.parse("45.00 CR")!!
        assertEquals(4_500L, credit.cents)
        assertEquals(CsvAmount.Marker.CREDIT, credit.marker)
        assertEquals(CsvAmount.Marker.DEBIT, CsvMoney.parse("45.00DR")!!.marker)
        assertNull(CsvMoney.parse("45.00")!!.marker)
    }

    @Test
    fun `things that are not amounts are not read as amounts`() {
        listOf("", "abc", "12.345", "1,23,4", "2026-01-31", "01/31/2026", "4.50 each", "12 34 56 78 90.123", "--", "$").forEach {
            assertNull(it, CsvMoney.parse(it))
        }
        assertEquals(false, CsvMoney.parse("1234")!!.hasDecimals)
        assertEquals(true, CsvMoney.parse("1234.00")!!.hasDecimals)
    }
}
