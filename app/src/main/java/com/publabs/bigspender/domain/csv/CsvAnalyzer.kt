package com.publabs.bigspender.domain.csv

/** What a column of the data rows holds, judged from its cells alone. */
enum class CsvColumnKind(val code: Char) {
    DATE('D'),
    /** Amounts and other numbers. An always-empty column counts too: it is usually a debit or credit column with nothing in it this month. */
    NUMBER('N'),
    TEXT('T'),
    CARD('C'),
    /** Debit / credit words. */
    TYPE('Y'),
    OTHER('X'),
}

/** What [CsvAnalyzer] worked out about a file. */
class CsvAnalysis(
    val table: CsvTable,
    /** Header cells as written, when the file has a header row. */
    val header: List<String>?,
    /** Records before the first one that looks like a transaction: preamble lines and the header. */
    val leadingRecords: Int,
    /** How many records look like transactions (a date and an amount somewhere in the row). */
    val dataRows: Int,
    /** Column kinds, e.g. "D,T,N,N,N" for date, text and three number columns. */
    val shape: String,
    /**
     * Identifies the layout for remembered mappings: the header names when there is a header,
     * otherwise the delimiter and [shape].
     */
    val signature: String,
    /** The best guess (with `flipped = false`; see [CsvSigns]), or null when no guess could be made. */
    val mapping: CsvMapping?,
    /** False when the guess needs confirming: by Claude from a sample, or by the user. */
    val confident: Boolean,
    /** True when header names say which column is money out and which is money in. */
    val signCertain: Boolean,
    val warnings: List<String>,
)

/**
 * Works out the layout of a bank export without being told which bank it is: finds where the
 * transactions start (skipping preamble lines), reads a header row when there is one, and
 * otherwise profiles the columns (dates, amounts, text, card numbers).
 */
object CsvAnalyzer {
    private enum class Role { DATE, POSTED, DESCRIPTION, AMOUNT, OUT, IN, BALANCE, CARD, TYPE, STATUS, CATEGORY, SUBCATEGORY }

    /** Header wording -> role, first match wins. Matched against lower-case names with punctuation as spaces. */
    private val HEADER_ROLES: List<Pair<Regex, Role>> = listOf(
        Regex("^sub ?category$") to Role.SUBCATEGORY,
        Regex("^category$") to Role.CATEGORY,
        Regex("\\b(balance|solde)\\b") to Role.BALANCE,
        Regex("\\bstatus\\b") to Role.STATUS,
        Regex("\\btype\\b|\\bdr cr\\b") to Role.TYPE,
        Regex("\\b(card|account|acct|carte|compte)\\b") to Role.CARD,
        Regex("\\b(post(ed|ing)?|settle(d|ment)?|process(ed|ing)?|effective|value)\\b.*\\bdate\\b|\\bdate\\b.*\\b(post(ed|ing)?|settled|processed)\\b") to Role.POSTED,
        Regex("\\bdate\\b") to Role.DATE,
        Regex("\\b(debits?|withdrawals?|withdrawn|money out|paid out|charges?|retraits?)\\b") to Role.OUT,
        Regex("\\b(credits?|deposits?|deposited|money in|paid in|payments?|depots?)\\b") to Role.IN,
        Regex("\\b(amount|montant|cad)\\b") to Role.AMOUNT,
        Regex("\\b(description|desc|details?|payee|merchant|memo|narrative|name|particulars|libelle)\\b") to Role.DESCRIPTION,
    )

    private val CARD_CELL = Regex("[\\dXx*•.\\- ]{8,25}")
    private const val DATE_SHARE = 0.9
    private const val NUMBER_SHARE = 0.95
    private const val PARSE_SHARE = 0.9

    private class Column(val index: Int) {
        var filled = 0
        val dateHits = IntArray(CsvDateFormat.entries.size)
        var numbers = 0
        var decimals = 0
        var nonZero = 0
        var negatives = 0
        var cards = 0
        var types = 0
        var texts = 0
        val distinct = HashSet<String>()
        var kind = CsvColumnKind.OTHER
        var dateFormat: CsvDateFormat? = null
        var dateAmbiguous = false

        /** Amounts have cents; item numbers and cheque numbers do not. */
        val amountLike: Boolean get() = kind == CsvColumnKind.NUMBER && filled > 0 && decimals * 2 >= numbers
        val empty: Boolean get() = filled == 0
    }

    fun analyze(table: CsvTable): CsvAnalysis {
        val records = table.records
        val first = records.indexOfFirst(::looksLikeTransaction)
        if (first < 0) {
            return CsvAnalysis(table, null, 0, 0, "", "s:${table.delimiter}:", null, false, false, emptyList())
        }
        val data = records.subList(first, records.size).filter(::looksLikeTransaction)
        val width = data.maxOf { it.cells.size }
        val columns = (0 until width).map { profile(it, data) }
        val headerRecord = records.getOrNull(first - 1)?.takeIf { looksLikeHeader(it, width) }
        val header = headerRecord?.cells?.map { it.trim() }
        val shape = columns.joinToString(",") { it.kind.code.toString() }
        val signature = if (header != null) {
            "h:${table.delimiter}:" + header.joinToString("|") { normalise(it) }
        } else {
            "s:${table.delimiter}:$shape"
        }

        val warnings = ArrayList<String>()
        val roles = header?.let { namedRoles(it, columns) }.orEmpty()
        fun named(role: Role): List<Int> = roles.filterValues { it == role }.keys.sorted()

        // ---- dates
        val dateColumns = columns.filter { it.kind == CsvColumnKind.DATE }.map { it.index }
        val date = named(Role.DATE).firstOrNull()
            ?: dateColumns.firstOrNull { it !in named(Role.POSTED) }
            ?: named(Role.POSTED).firstOrNull()
        val posted = named(Role.POSTED).firstOrNull { it != date }
            ?: if (header == null) dateColumns.firstOrNull { it != date } else null
        val dateColumn = date?.let { columns[it] }
        if (dateColumn?.dateAmbiguous == true) {
            warnings += "The dates could be month/day or day/month (no day above 12 appears). They were read as month/day; check a few."
        }

        // ---- amounts
        val balanceNamed = named(Role.BALANCE).firstOrNull()
        var out: Int? = null
        var into: Int? = null
        var amount: Int? = null
        var balance: Int? = balanceNamed
        var structureSure = true
        var signCertain = false
        val namedOut = named(Role.OUT).firstOrNull()
        val namedIn = named(Role.IN).firstOrNull()
        val namedAmount = named(Role.AMOUNT).firstOrNull()
        when {
            namedOut != null && namedIn != null -> {
                out = namedOut
                into = namedIn
                signCertain = true
            }
            namedAmount != null -> amount = namedAmount
            else -> {
                val taken = setOfNotNull(balanceNamed, namedOut, namedIn) + named(Role.CARD)
                val candidates = columns.filter { it.amountLike && it.index !in taken }.map { it.index }
                val pair = candidates.indices.firstNotNullOfOrNull { a ->
                    (a + 1 until candidates.size).firstOrNull { b -> complementary(data, candidates[a], candidates[b]) }
                        ?.let { b -> candidates[a] to candidates[b] }
                }
                when {
                    pair != null && candidates.size <= 3 -> {
                        out = pair.first
                        into = pair.second
                        if (balance == null) balance = candidates.firstOrNull { it != out && it != into }
                    }
                    candidates.size == 1 -> amount = candidates[0]
                    candidates.size == 2 && balance == null && date != null && dateColumn?.dateFormat != null -> {
                        // An amount and a running balance: the balance is the column the other one explains.
                        val (a, b) = candidates
                        val probe = CsvMapping(date, dateColumn.dateFormat!!, descriptionColumns = emptyList())
                        val aExplainsB = CsvSigns.balanceTrend(CsvRows.parse(table, probe.copy(amountColumn = a, balanceColumn = b)).rows) != null
                        val bExplainsA = !aExplainsB &&
                            CsvSigns.balanceTrend(CsvRows.parse(table, probe.copy(amountColumn = b, balanceColumn = a)).rows) != null
                        amount = if (bExplainsA) b else a
                        balance = if (bExplainsA) a else b
                        structureSure = aExplainsB || bExplainsA
                    }
                    else -> {
                        amount = candidates.firstOrNull()
                        structureSure = false
                    }
                }
            }
        }

        // An always-empty column right beside the amounts is the other half of a debit / credit pair
        // with nothing in it this time (a card export from a month without a payment). Reading it
        // as a pair keeps the layout, and what is remembered of it, right for the next file. Which
        // half is which follows the usual order (money out first) and is checked by [CsvSigns]. A
        // column with minus signs in it is a signed amount, not half of a pair.
        val single = amount
        if (single != null && namedAmount == null && columns[single].negatives == 0) {
            val spare = listOf(single + 1, single - 1).firstOrNull { i ->
                columns.getOrNull(i)?.empty == true && i != balance && i !in roles.keys
            }
            if (spare != null) {
                out = minOf(single, spare)
                into = maxOf(single, spare)
                amount = null
            }
        }

        // ---- the rest
        val type =(named(Role.TYPE) + columns.filter { it.kind == CsvColumnKind.TYPE }.map { it.index })
            .firstOrNull { columns[it].kind == CsvColumnKind.TYPE }
        val card = named(Role.CARD).firstOrNull() ?: columns.firstOrNull { it.kind == CsvColumnKind.CARD }?.index
        val status = named(Role.STATUS).firstOrNull()
        // A bank's own "category" column is its wording, not the household's: only the pair is used.
        val subcategory = named(Role.SUBCATEGORY).firstOrNull()
        val category = named(Role.CATEGORY).firstOrNull()?.takeIf { subcategory != null }
        val used = setOfNotNull(date, posted, out, into, amount, balance, type, card, status)
        val namedDescriptions = named(Role.DESCRIPTION).filter { it !in used && !columns[it].empty }
        val descriptions = namedDescriptions.ifEmpty {
            val texts = columns.filter { it.kind == CsvColumnKind.TEXT && it.index !in used && it.index !in roles.keys }
            // A column saying the same thing on every row (a currency, an account name) describes nothing.
            texts.filter { texts.size == 1 || data.size < 2 || it.distinct.size > 1 }.ifEmpty { texts }.map { it.index }
        }

        val mapping = if (date != null && dateColumn?.dateFormat != null && (amount != null || (out != null && into != null))) {
            CsvMapping(
                dateColumn = date,
                dateFormat = dateColumn.dateFormat!!,
                postedDateColumn = posted?.takeIf { columns[it].dateFormat == dateColumn.dateFormat },
                descriptionColumns = descriptions,
                amountColumn = amount,
                outColumn = out,
                inColumn = into,
                typeColumn = if (amount != null) type else null,
                balanceColumn = balance,
                cardColumn = card,
                statusColumn = status,
                categoryColumn = category,
                subcategoryColumn = subcategory?.takeIf { category != null },
            )
        } else {
            null
        }
        val parsed = mapping?.let { CsvRows.parse(table, it).rows.size } ?: 0
        val confident = mapping != null && structureSure && descriptions.isNotEmpty() && parsed >= PARSE_SHARE * data.size
        return CsvAnalysis(table, header, first, data.size, shape, signature, mapping, confident, signCertain, warnings)
    }

    /** A date in one cell and an amount in another: enough to tell transactions from preamble, header and footer. */
    private fun looksLikeTransaction(record: CsvRecord): Boolean {
        var date = false
        var amount = false
        for (cell in record.cells) {
            if (cell.isBlank()) continue
            if (CsvDateFormat.matching(cell).isNotEmpty()) date = true else if (CsvMoney.parse(cell) != null) amount = true
        }
        return date && amount
    }

    /** The record just above the first transaction, when it names columns instead of holding values. */
    private fun looksLikeHeader(record: CsvRecord, width: Int): Boolean {
        val filled = record.cells.filter { it.isNotBlank() }
        if (filled.size < 2 || filled.size * 2 < width) return false
        return filled.none { CsvDateFormat.matching(it).isNotEmpty() || CsvMoney.parse(it) != null } &&
            filled.count { cell -> cell.any { it.isLetter() } } * 2 > filled.size
    }

    private fun profile(index: Int, data: List<CsvRecord>): Column {
        val column = Column(index)
        for (record in data) {
            val cell = record.cell(index).removeSurrounding("'")
            if (cell.isEmpty()) continue
            column.filled++
            if (column.distinct.size < 50) column.distinct += cell
            val formats = CsvDateFormat.matching(cell)
            if (formats.isNotEmpty()) {
                formats.forEach { column.dateHits[it.ordinal]++ }
                continue
            }
            val money = CsvMoney.parse(cell)
            val digits = cell.count { it.isDigit() }
            when {
                CARD_CELL.matches(cell) && ((digits >= 12 && money?.hasDecimals != true) || (digits >= 4 && cell.any { it in "Xx*•" })) ->
                    column.cards++
                money != null -> {
                    column.numbers++
                    if (money.hasDecimals) column.decimals++
                    if (money.cents != 0L) column.nonZero++
                    if (money.cents < 0) column.negatives++
                }
                CsvRows.typeDirection(cell) != null -> column.types++
                cell.count { it.isLetter() } >= 2 -> column.texts++
            }
        }
        val filled = column.filled
        val bestDate = column.dateHits.max()
        column.kind = when {
            filled == 0 -> CsvColumnKind.NUMBER
            bestDate >= DATE_SHARE * filled && filled * 2 >= data.size -> CsvColumnKind.DATE
            column.cards >= 0.8 * filled -> CsvColumnKind.CARD
            column.types >= DATE_SHARE * filled -> CsvColumnKind.TYPE
            column.numbers >= NUMBER_SHARE * filled -> CsvColumnKind.NUMBER
            (column.texts + column.types) * 2 >= filled -> CsvColumnKind.TEXT
            else -> CsvColumnKind.OTHER
        }
        if (column.kind == CsvColumnKind.DATE) {
            val best = CsvDateFormat.entries.filter { column.dateHits[it.ordinal] == bestDate }
            // Month-first and day-first read the same cells until a day above 12 shows up; when none
            // does in the whole column, month-first (the Canadian banks' habit) is assumed.
            column.dateAmbiguous = CsvDateFormat.MDY in best && CsvDateFormat.DMY in best
            column.dateFormat = best.first()
        }
        return column
    }

    /** Two columns of which each row fills (at most) one: a money-out / money-in pair. */
    private fun complementary(data: List<CsvRecord>, a: Int, b: Int): Boolean {
        var onlyA = 0
        var onlyB = 0
        var both = 0
        for (record in data) {
            val x = (CsvMoney.parse(record.cell(a))?.cents ?: 0L) != 0L
            val y = (CsvMoney.parse(record.cell(b))?.cents ?: 0L) != 0L
            when {
                x && y -> both++
                x -> onlyA++
                y -> onlyB++
            }
        }
        return onlyA > 0 && onlyB > 0 && both * 20 <= data.size
    }

    private fun namedRoles(header: List<String>, columns: List<Column>): Map<Int, Role> {
        val roles = LinkedHashMap<Int, Role>()
        header.forEachIndexed { index, title ->
            val column = columns.getOrNull(index) ?: return@forEachIndexed
            val name = normalise(title)
            val role = HEADER_ROLES.firstOrNull { it.first.containsMatchIn(name) }?.second ?: return@forEachIndexed
            // A name is only believed when the cells under it agree.
            val fits = when (role) {
                Role.DATE, Role.POSTED -> column.kind == CsvColumnKind.DATE
                Role.AMOUNT, Role.OUT, Role.IN, Role.BALANCE -> column.kind == CsvColumnKind.NUMBER
                Role.TYPE -> column.kind == CsvColumnKind.TYPE
                Role.CARD -> column.kind != CsvColumnKind.DATE && column.kind != CsvColumnKind.TEXT || column.distinct.size <= 2
                Role.STATUS, Role.DESCRIPTION, Role.CATEGORY, Role.SUBCATEGORY -> true
            }
            if (fits) roles[index] = role
        }
        return roles
    }

    /** Lower case, accents and punctuation removed, single spaces: "Sub-description" -> "sub description". */
    fun normalise(title: String): String =
        java.text.Normalizer.normalize(title.lowercase(), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace(Regex("[^a-z0-9#$]+"), " ")
            .trim()
}
