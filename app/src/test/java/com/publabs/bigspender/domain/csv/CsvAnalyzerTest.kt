package com.publabs.bigspender.domain.csv

import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.model.AccountType
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.Direction.EXPENSE
import com.publabs.bigspender.data.model.Direction.INCOME
import com.publabs.bigspender.data.model.Institution
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Layout inference, bank profiles, sign rules and account detection. Every file below is invented:
 * the layouts follow what the banks' exports are said to look like, the rows are made up.
 */
class CsvAnalyzerTest {
    private fun analyze(text: String) = CsvAnalyzer.analyze(CsvReader.parse(text))

    /** Inference plus the sign decision, as the importer applies them. */
    private fun read(text: String, accountType: AccountType?, fileName: String? = null): List<CsvRow> {
        val analysis = analyze(text)
        val profile = CsvProfiles.match(analysis, fileName)
        val decision = CsvSigns.decide(analysis.table, analysis.mapping!!, analysis.signCertain, accountType, profile?.positiveIsExpense)
        return CsvRows.parse(analysis.table, analysis.mapping!!.copy(flipped = decision.flipped)).rows
    }

    private fun List<CsvRow>.brief() = map { Triple(it.date.toString(), it.amountCents, it.direction) }

    // ---- the five known shapes

    private val td = """
        01/05/2026,EXAMPLE GROCER #12,45.10,,1954.90
        01/06/2026,PAYROLL DEPOSIT ACME,,1500.00,3454.90
        01/09/2026,COFFEE PLACE,4.75,,3450.15
        01/15/2026,HYDRO BILL PYMT,120.00,,3330.15
        01/20/2026,E-TRANSFER RECEIVED,,60.00,3390.15
    """.trimIndent()

    @Test
    fun `TD account activity - no header, withdrawal and deposit columns, balance`() {
        val a = analyze(td)
        assertNull(a.header)
        assertEquals("D,T,N,N,N", a.shape)
        assertEquals("s:,:D,T,N,N,N", a.signature)
        assertTrue(a.confident)
        val m = a.mapping!!
        assertEquals(CsvMapping(0, CsvDateFormat.MDY, descriptionColumns = listOf(1), outColumn = 2, inColumn = 3, balanceColumn = 4), m)
        assertTrue(a.warnings.isEmpty())
        assertEquals("TD account activity", CsvProfiles.match(a, "accountactivity.csv")!!.label)
        assertEquals("TD account activity", CsvProfiles.match(a, "download (3).csv")!!.label)
        assertEquals(
            listOf(
                Triple("2026-01-05", 4_510L, EXPENSE), Triple("2026-01-06", 150_000L, INCOME), Triple("2026-01-09", 475L, EXPENSE),
                Triple("2026-01-15", 12_000L, EXPENSE), Triple("2026-01-20", 6_000L, INCOME),
            ),
            read(td, AccountType.CHEQUING).brief(),
        )
        assertEquals(195_490L, read(td, AccountType.CHEQUING)[0].balanceCents)
    }

    @Test
    fun `CIBC bank account - no header, ISO dates, debit and credit columns`() {
        val text = """
            2026-01-05,EXAMPLE GROCER,45.10,
            2026-01-06,PAYROLL ACME,,1500.00
            2026-01-09,COFFEE PLACE,4.75,
        """.trimIndent()
        val a = analyze(text)
        assertEquals("D,T,N,N", a.shape)
        assertTrue(a.confident)
        assertEquals(CsvMapping(0, CsvDateFormat.YMD, descriptionColumns = listOf(1), outColumn = 2, inColumn = 3), a.mapping)
        assertEquals("CIBC bank account", CsvProfiles.match(a, "cibc.csv")!!.label)
        assertEquals(listOf(EXPENSE, INCOME, EXPENSE), read(text, AccountType.CHEQUING).map { it.direction })
    }

    @Test
    fun `CIBC credit card - a fifth column with the masked card number`() {
        val text = """
            2026-01-05,"EXAMPLE GROCER, GUELPH",45.10,,4500********1234
            2026-01-07,COFFEE PLACE,4.75,,4500********1234
            2026-01-12,PAYMENT THANK YOU,,300.00,4500********1234
        """.trimIndent()
        val a = analyze(text)
        assertEquals("D,T,N,N,C", a.shape)
        assertTrue(a.confident)
        assertEquals(CsvMapping(0, CsvDateFormat.YMD, descriptionColumns = listOf(1), outColumn = 2, inColumn = 3, cardColumn = 4), a.mapping)
        assertEquals("CIBC credit card", CsvProfiles.match(a, null)!!.label)
        val rows = read(text, AccountType.CREDIT_CARD)
        assertEquals(listOf(EXPENSE, EXPENSE, INCOME), rows.map { it.direction })
        assertEquals("EXAMPLE GROCER, GUELPH", rows[0].description)
        assertEquals(setOf("1234"), rows.map { it.cardLast4 }.toSet())
    }

    @Test
    fun `a card month without a payment is still a debit and credit pair, with the same signature`() {
        val text = """
            2026-01-05,EXAMPLE GROCER,45.10,,4500********1234
            2026-01-07,COFFEE PLACE,4.75,,4500********1234
        """.trimIndent()
        val a = analyze(text)
        assertEquals("s:,:D,T,N,N,C", a.signature)
        assertEquals(2, a.mapping!!.outColumn)
        assertEquals(3, a.mapping!!.inColumn)
        assertNull(a.mapping!!.amountColumn)
        assertEquals(listOf(EXPENSE, EXPENSE), read(text, AccountType.CREDIT_CARD).map { it.direction })
    }

    private val bmoCard = """
        Following data is valid as of 20260201101500 (Year/Month/Day/Hour/Minute/Second)

        Item #,Card #,Transaction Date,Posting Date,Transaction Amount,Description
        1,'5191230000001234',20260105,20260106,45.10,EXAMPLE GROCER #12
        2,'5191230000001234',20260107,20260108,12.00,COFFEE PLACE
        3,'5191230000001234',20260110,20260112,-200.00,PAYMENT RECEIVED - THANK YOU
        4,'5191230000001234',20260111,20260112,8.25,PARKING LOT 4
        5,'5191230000001234',20260114,20260115,63.40,EXAMPLE PHARMACY
    """.trimIndent()

    @Test
    fun `BMO credit card - preamble line, header, compact dates, purchases positive`() {
        val a = analyze(bmoCard)
        assertEquals(listOf("Item #", "Card #", "Transaction Date", "Posting Date", "Transaction Amount", "Description"), a.header)
        assertEquals(2, a.leadingRecords)
        assertEquals(5, a.dataRows)
        assertEquals("h:,:item #|card #|transaction date|posting date|transaction amount|description", a.signature)
        assertTrue(a.confident)
        assertEquals(
            CsvMapping(2, CsvDateFormat.COMPACT, postedDateColumn = 3, descriptionColumns = listOf(5), amountColumn = 4, cardColumn = 1),
            a.mapping,
        )
        val profile = CsvProfiles.match(a, "statement.csv")!!
        assertEquals("BMO credit card", profile.label)
        assertEquals(true, profile.positiveIsExpense)

        val rows = read(bmoCard, AccountType.CREDIT_CARD)
        assertEquals(listOf(EXPENSE, EXPENSE, INCOME, EXPENSE, EXPENSE), rows.map { it.direction })
        assertEquals(20_000L, rows[2].amountCents)
        assertEquals(LocalDate.of(2026, 1, 5), rows[0].date)
        assertEquals(LocalDate.of(2026, 1, 6), rows[0].postedDate)
        assertEquals("1234", rows[0].cardLast4)
        assertEquals(4, rows[0].line)
    }

    @Test
    fun `BMO bank account - debit and credit words decide, whatever the sign`() {
        val text = """
            Following data is valid as of 20260201101500 (Year/Month/Day/Hour/Minute/Second)

            First Bank Card,Transaction Type,Date Posted, Transaction Amount,Description
            '500766000000001',DEBIT,20260105,-45.10,[PO]EXAMPLE GROCER
            '500766000000001',CREDIT,20260106,1500.0,[DD]ACME PAYROLL
            '500766000000001',DEBIT,20260109,-4.75,[PO]COFFEE PLACE
        """.trimIndent()
        val a = analyze(text)
        assertTrue(a.confident)
        assertEquals(
            CsvMapping(2, CsvDateFormat.COMPACT, descriptionColumns = listOf(4), amountColumn = 3, typeColumn = 1, cardColumn = 0),
            a.mapping,
        )
        assertEquals("BMO bank account", CsvProfiles.match(a, null)!!.label)
        val rows = read(text, AccountType.CHEQUING)
        assertEquals(listOf(EXPENSE, INCOME, EXPENSE), rows.map { it.direction })
        assertEquals(150_000L, rows[1].amountCents)
        assertTrue(rows.none { it.fromSign })
        // The same file without its header line is still recognised by its shape.
        val bare = analyze(text.lines().drop(3).joinToString("\n"))
        assertEquals("C,Y,D,N,T", bare.shape)
        assertEquals(a.mapping, bare.mapping)
        assertEquals("BMO bank account", CsvProfiles.match(bare, null)!!.label)
    }

    @Test
    fun `Scotiabank - header with a sub-description, one signed amount`() {
        val text = """
            Date,Description,Sub-description,Type of Transaction,Amount
            2026-01-05,Point of sale purchase,EXAMPLE GROCER,Debit,-45.10
            2026-01-06,Payroll deposit,ACME LTD,Credit,1500.00
            2026-01-09,Point of sale purchase,COFFEE PLACE,Debit,-4.75
        """.trimIndent()
        val a = analyze(text)
        assertTrue(a.confident)
        assertEquals(CsvMapping(0, CsvDateFormat.YMD, descriptionColumns = listOf(1, 2), amountColumn = 4, typeColumn = 3), a.mapping)
        assertEquals("Scotiabank", CsvProfiles.match(a, "anything.csv")!!.label)
        val rows = read(text, AccountType.CHEQUING)
        assertEquals("Point of sale purchase EXAMPLE GROCER", rows[0].description)
        assertEquals(listOf(EXPENSE, INCOME, EXPENSE), rows.map { it.direction })
    }

    @Test
    fun `Scotiabank without a header - amount second, two text columns`() {
        val text = """
            1/5/2026,-45.10,-,"POS PURCHASE","EXAMPLE GROCER"
            1/6/2026,1500.00,-,"PAYROLL DEP","ACME LTD"
            1/20/2026,-4.75,-,"POS PURCHASE","COFFEE PLACE"
        """.trimIndent()
        val a = analyze(text)
        assertEquals("D,N,X,T,T", a.shape)
        assertTrue(a.confident)
        assertEquals(CsvMapping(0, CsvDateFormat.MDY, descriptionColumns = listOf(3, 4), amountColumn = 1), a.mapping)
        assertEquals("Scotiabank", CsvProfiles.match(a, "pcbanking.csv")!!.label)
        val rows = read(text, AccountType.CHEQUING)
        assertEquals(listOf(EXPENSE, INCOME, EXPENSE), rows.map { it.direction })
        assertEquals("POS PURCHASE EXAMPLE GROCER", rows[0].description)
    }

    // ---- inference when nothing is known about the file

    @Test
    fun `columns in an unfamiliar order are found from their content`() {
        val text = """
            EXAMPLE GROCER;CAD;2026-01-05;-45,10
            ACME PAYROLL;CAD;2026-01-06;1500,00
            COFFEE PLACE;CAD;2026-01-09;-4,75
        """.trimIndent()
        val a = analyze(text)
        assertTrue(a.confident)
        // The currency column says the same thing on every row, so it is not part of the description.
        assertEquals(CsvMapping(2, CsvDateFormat.YMD, descriptionColumns = listOf(0), amountColumn = 3), a.mapping)
        assertEquals(listOf(4_510L, 150_000L, 475L), read(text, null).map { it.amountCents })
    }

    @Test
    fun `an amount and a running balance are told apart by which one explains the other`() {
        val text = """
            2026-01-05,EXAMPLE GROCER,954.90,-45.10
            2026-01-06,ACME PAYROLL,2454.90,1500.00
            2026-01-09,COFFEE PLACE,2450.15,-4.75
            2026-01-12,BOOK SHOP,2430.15,-20.00
        """.trimIndent()
        val a = analyze(text)
        assertTrue(a.confident)
        assertEquals(3, a.mapping!!.amountColumn)
        assertEquals(2, a.mapping!!.balanceColumn)
    }

    @Test
    fun `header names are believed only when the cells agree`() {
        // "Amount" is over the text and "Details" over the numbers: content wins.
        val text = """
            Date,Amount,Details
            2026-01-05,EXAMPLE GROCER,-45.10
            2026-01-06,ACME PAYROLL,1500.00
        """.trimIndent()
        val a = analyze(text)
        assertEquals(2, a.mapping!!.amountColumn)
        assertEquals(listOf(1), a.mapping!!.descriptionColumns)
    }

    @Test
    fun `named debit and credit columns settle the sign, and French names work`() {
        val text = """
            Date;Libellé;Retraits;Dépôts;Solde
            05/01/2026;ÉPICERIE EXEMPLE;45,10;;1 954,90
            13/01/2026;PAIE ACME;;1 500,00;3 454,90
        """.trimIndent()
        val a = analyze(text)
        assertTrue(a.signCertain)
        assertTrue(a.confident)
        assertEquals(CsvMapping(0, CsvDateFormat.DMY, descriptionColumns = listOf(1), outColumn = 2, inColumn = 3, balanceColumn = 4), a.mapping)
        assertEquals("h:;:date|libelle|retraits|depots|solde", a.signature)
    }

    @Test
    fun `footer and total lines are skipped and reported, not imported`() {
        val table = CsvReader.parse(
            """
            Date,Description,Amount
            2026-01-05,EXAMPLE GROCER,-45.10
            2026-01-06,ACME PAYROLL,1500.00
            ,Total,1454.90
            Exported 2026-02-01 by online banking
            """.trimIndent(),
        )
        val a = CsvAnalyzer.analyze(table)
        assertEquals(2, a.dataRows)
        val parsed = CsvRows.parse(table, a.mapping!!)
        assertEquals(2, parsed.rows.size)
        assertEquals(1, parsed.leadingLines)
        assertEquals(listOf(4, 5), parsed.skippedLines)
    }

    @Test
    fun `a file inference cannot be sure of is not confident, and one with no transactions has no mapping`() {
        // Two amount-like columns that are neither a pair nor an amount and its balance.
        val unsure = analyze(
            """
            2026-01-05,EXAMPLE GROCER,45.10,33.00
            2026-01-06,ACME SHOP,15.00,11.00
            2026-01-09,COFFEE PLACE,4.75,3.50
            """.trimIndent(),
        )
        assertFalse(unsure.confident)
        assertNotNull(unsure.mapping)
        // No description column at all.
        assertFalse(analyze("2026-01-05,45.10\n2026-01-06,15.00\n").confident)
        val none = analyze("Name,Phone\nSomeone,555-0100\n")
        assertNull(none.mapping)
        assertFalse(none.confident)
        assertEquals(0, none.dataRows)
    }

    // ---- dates

    private fun dated(vararg dates: String) = analyze(dates.joinToString("\n") { "$it,SHOP,-1.00" })

    @Test
    fun `slash dates are disambiguated by scanning the whole column`() {
        val dayFirst = dated("03/04/2026", "05/04/2026", "13/04/2026")
        assertEquals(CsvDateFormat.DMY, dayFirst.mapping!!.dateFormat)
        assertTrue(dayFirst.warnings.isEmpty())

        val monthFirst = dated("03/04/2026", "03/05/2026", "03/13/2026")
        assertEquals(CsvDateFormat.MDY, monthFirst.mapping!!.dateFormat)
        assertTrue(monthFirst.warnings.isEmpty())

        val ambiguous = dated("03/04/2026", "05/04/2026", "06/04/2026")
        assertEquals(CsvDateFormat.MDY, ambiguous.mapping!!.dateFormat)
        assertTrue(ambiguous.warnings.single().contains("month/day or day/month"))
        assertTrue(ambiguous.confident)
    }

    @Test
    fun `month names and compact dates are recognised in a column`() {
        assertEquals(CsvDateFormat.DMONY, dated("05-Jan-26", "31-Jan-26").mapping!!.dateFormat)
        assertEquals(CsvDateFormat.MONDY, analyze("\"Jan 5, 2026\",SHOP,-1.00\n\"Jan 31, 2026\",SHOP,-2.00\n").mapping!!.dateFormat)
        assertEquals(CsvDateFormat.COMPACT, dated("20260105", "20260131").mapping!!.dateFormat)
    }

    // ---- which way round

    private fun signed(vararg amounts: String) = amounts.mapIndexed { i, a -> "2026-01-%02d,SHOP %d,%s".format(i + 1, i, a) }.joinToString("\n")

    private fun decide(text: String, type: AccountType?, positiveIsExpense: Boolean? = null): CsvSignDecision {
        val a = analyze(text)
        return CsvSigns.decide(a.table, a.mapping!!, a.signCertain, type, positiveIsExpense)
    }

    @Test
    fun `a bank account's signed column is read as written`() {
        val text = signed("-45.10", "-12.00", "1500.00", "-4.75", "-8.00", "-20.00")
        val decision = decide(text, AccountType.CHEQUING)
        assertFalse(decision.flipped)
        assertNull(decision.warning)
        assertEquals(listOf(EXPENSE, EXPENSE, INCOME, EXPENSE, EXPENSE, EXPENSE), read(text, AccountType.CHEQUING).map { it.direction })
    }

    @Test
    fun `a card whose purchases are positive is flipped, and one whose purchases are negative is not`() {
        val positive = signed("45.10", "12.00", "-200.00", "4.75", "8.00", "20.00")
        assertTrue(decide(positive, AccountType.CREDIT_CARD).flipped)
        assertEquals(listOf(EXPENSE, EXPENSE, INCOME, EXPENSE, EXPENSE, EXPENSE), read(positive, AccountType.CREDIT_CARD).map { it.direction })

        val negative = signed("-45.10", "-12.00", "200.00", "-4.75", "-8.00", "-20.00")
        assertFalse(decide(negative, AccountType.CREDIT_CARD).flipped)
        assertEquals(EXPENSE, read(negative, AccountType.CREDIT_CARD)[0].direction)
        // Too few rows for a majority: a card is taken to list purchases as positive.
        assertTrue(decide(signed("45.10", "12.00"), AccountType.CREDIT_CARD).flipped)
    }

    @Test
    fun `a profile's sign is used but overruled, with a warning, when most rows would be money in`() {
        // Told "positive is spending", and most rows are positive: fine.
        val usual = decide(signed("45.10", "12.00", "-200.00", "4.75", "8.00", "20.00"), AccountType.CREDIT_CARD, positiveIsExpense = true)
        assertTrue(usual.flipped)
        assertNull(usual.warning)
        // Told the same of a file whose rows are nearly all negative: the claim is wrong for this file.
        val odd = decide(signed("-45.10", "-12.00", "200.00", "-4.75", "-8.00", "-20.00"), AccountType.CREDIT_CARD, positiveIsExpense = true)
        assertFalse(odd.flipped)
        assertTrue(odd.warning!!.contains("swapped"))
        // A bank account whose export lists withdrawals as positive numbers.
        val bank = decide(signed("45.10", "12.00", "-1500.00", "4.75", "8.00", "20.00"), AccountType.CHEQUING)
        assertTrue(bank.flipped)
        assertNotNull(bank.warning)
    }

    @Test
    fun `a running balance settles the sign exactly, for a bank account and for a card`() {
        // Withdrawals printed as positive numbers; the balance falls by each.
        val text = """
            2026-01-05,EXAMPLE GROCER,45.10,954.90
            2026-01-06,COFFEE PLACE,4.90,950.00
            2026-01-09,ACME PAYROLL,-1500.00,2450.00
            2026-01-12,BOOK SHOP,50.00,2400.00
        """.trimIndent()
        val bank = decide(text, AccountType.CHEQUING)
        assertTrue(bank.flipped)
        assertNull(bank.warning)
        assertEquals(listOf(EXPENSE, EXPENSE, INCOME, EXPENSE), read(text, AccountType.CHEQUING).map { it.direction })
        // The same numbers on a card, where the balance is what is owed: positive rows raise it, so they are purchases...
        val card = """
            2026-01-05,EXAMPLE GROCER,45.10,1045.10
            2026-01-06,COFFEE PLACE,4.90,1050.00
            2026-01-09,PAYMENT,-500.00,550.00
            2026-01-12,BOOK SHOP,50.00,600.00
        """.trimIndent()
        assertTrue(decide(card, AccountType.CREDIT_CARD).flipped)
        // ...and newest-first files work too.
        val newestFirst = text.lines().reversed().joinToString("\n")
        assertTrue(decide(newestFirst, AccountType.CHEQUING).flipped)
    }

    @Test
    fun `an unnamed pair in the unusual order is swapped with a warning`() {
        // Deposits first, withdrawals second: read the usual way nearly everything would be income.
        val text = """
            2026-01-05,EXAMPLE GROCER,,45.10
            2026-01-06,COFFEE PLACE,,4.75
            2026-01-07,ACME PAYROLL,1500.00,
            2026-01-09,BOOK SHOP,,20.00
            2026-01-10,PARKING,,8.00
            2026-01-11,BAKERY,,6.50
        """.trimIndent()
        val decision = decide(text, AccountType.CHEQUING)
        assertTrue(decision.flipped)
        assertNotNull(decision.warning)
        assertEquals(listOf(EXPENSE, EXPENSE, INCOME, EXPENSE, EXPENSE, EXPENSE), read(text, AccountType.CHEQUING).map { it.direction })
    }

    @Test
    fun `named columns, type words and CR DR suffixes are never second-guessed`() {
        val named = "Date,Description,Debit,Credit\n" + (1..6).joinToString("\n") { "2026-01-0$it,PAY $it,,10.00" }
        assertFalse(decide(named, AccountType.CHEQUING).flipped)
        assertNull(decide(named, AccountType.CHEQUING).warning)

        val suffixed = signed("45.10 DR", "12.00 DR", "1500.00 CR", "4.75 DR", "8.00 DR", "20.00 DR")
        assertFalse(decide(suffixed, AccountType.CREDIT_CARD).flipped)
        assertEquals(listOf(EXPENSE, EXPENSE, INCOME, EXPENSE, EXPENSE, EXPENSE), read(suffixed, AccountType.CREDIT_CARD).map { it.direction })
    }

    @Test
    fun `flipping a mapping inverts every row and the note says what is assumed`() {
        val table = CsvReader.parse(signed("45.10", "-200.00"))
        val mapping = CsvAnalyzer.analyze(table).mapping!!
        assertEquals(listOf(INCOME, EXPENSE), CsvRows.parse(table, mapping).rows.map { it.direction })
        assertEquals(listOf(EXPENSE, INCOME), CsvRows.parse(table, mapping.copy(flipped = true)).rows.map { it.direction })
        assertEquals("Negative amounts treated as money out, positive as money in", mapping.signNote())
        assertEquals("Positive amounts treated as purchases (money out)", mapping.copy(flipped = true).signNote())
        val pair = CsvMapping(0, CsvDateFormat.YMD, descriptionColumns = listOf(1), outColumn = 2, inColumn = 3)
        assertEquals("Column 3 treated as money out, column 4 as money in", pair.signNote())
        assertEquals("\"Credit\" column treated as money out, \"Debit\" column as money in", pair.copy(flipped = true).signNote(listOf("Date", "What", "Debit", "Credit")))
    }

    @Test
    fun `a negative entry in a debit column is a reversal, and a zero row is not a transaction`() {
        val table = CsvReader.parse("2026-01-05,REFUND OF FEE,-5.00,\n2026-01-06,NOTHING,0.00,\n2026-01-07,SHOP,5.00,\n")
        val rows = CsvRows.parse(table, CsvMapping(0, CsvDateFormat.YMD, descriptionColumns = listOf(1), outColumn = 2, inColumn = 3)).rows
        assertEquals(listOf(Triple("2026-01-05", 500L, INCOME), Triple("2026-01-07", 500L, EXPENSE)), rows.brief())
    }

    // ---- account detection

    private val visa = Account(id = "visa", name = "CIBC Visa", institution = Institution.CIBC, type = AccountType.CREDIT_CARD, last4 = "1234")
    private val mastercard = Account(id = "mc", name = "BMO Mastercard", institution = Institution.BMO, type = AccountType.CREDIT_CARD)
    private val tdChequing = Account(id = "td", name = "TD Chequing", institution = Institution.TD, type = AccountType.CHEQUING)
    private val scotia = Account(id = "scotia", name = "Scotiabank Chequing", institution = Institution.SCOTIABANK, type = AccountType.CHEQUING)
    private val accounts = listOf(visa, mastercard, tdChequing, scotia)
    private val tdProfile = CsvProfiles.ALL.first { it.label == "TD account activity" }

    @Test
    fun `a card number in the rows names the account`() {
        val guess = CsvAccounts.detect("download.csv", setOf("1234"), tdProfile, accounts)!!
        assertEquals("visa", guess.accountId)
        assertTrue(guess.certain)
        // A number no account has decides nothing by itself.
        assertNull(CsvAccounts.detect("download.csv", setOf("9999"), null, accounts))
    }

    @Test
    fun `the file name names the account`() {
        assertEquals("scotia", CsvAccounts.detect("Scotiabank_Chequing_2026-01.csv", emptySet(), null, accounts)!!.accountId)
        assertEquals("mc", CsvAccounts.detect("bmo mastercard jan.CSV", emptySet(), tdProfile, accounts)!!.accountId)
        assertTrue(CsvAccounts.detect("td-chequing.csv", emptySet(), null, accounts)!!.certain)
        assertNull(CsvAccounts.detect("accountactivity.csv", emptySet(), null, accounts))
    }

    @Test
    fun `the layout's bank is a guess the user is told about, and only when one account fits`() {
        val guess = CsvAccounts.detect("accountactivity.csv", emptySet(), tdProfile, accounts)!!
        assertEquals("td", guess.accountId)
        assertFalse(guess.certain)
        assertTrue(guess.reason.contains("TD account activity"))

        val savings = Account(id = "td-savings", name = "Rainy day", institution = Institution.TD, type = AccountType.SAVINGS)
        // Two TD accounts: the profile's account type picks the chequing one...
        assertEquals("td", CsvAccounts.detect("x.csv", emptySet(), tdProfile, accounts + savings)!!.accountId)
        // ...and two chequing accounts at TD leave it to the user.
        val second = Account(id = "td2", name = "Joint", institution = Institution.TD, type = AccountType.CHEQUING)
        assertNull(CsvAccounts.detect("x.csv", emptySet(), tdProfile, accounts + second))
        assertNull(CsvAccounts.detect("x.csv", emptySet(), tdProfile, listOf(visa, tdChequing.copy(archived = true))))
    }

    @Test
    fun `direction helper reads debit and credit words in both languages`() {
        assertEquals(Direction.EXPENSE, CsvRows.typeDirection("Debit"))
        assertEquals(Direction.EXPENSE, CsvRows.typeDirection("DR"))
        assertEquals(Direction.EXPENSE, CsvRows.typeDirection("Retrait"))
        assertEquals(Direction.INCOME, CsvRows.typeDirection("CREDIT"))
        assertEquals(Direction.INCOME, CsvRows.typeDirection("Dépôt"))
        assertNull(CsvRows.typeDirection("Point of sale"))
    }
}
