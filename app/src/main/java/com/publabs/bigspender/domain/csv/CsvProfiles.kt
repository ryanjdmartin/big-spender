package com.publabs.bigspender.domain.csv

import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.model.AccountType
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.Institution
import com.publabs.bigspender.domain.ingest.AccountResolver

/**
 * What is known about one bank's export, as data. A profile never says where the columns are:
 * [CsvAnalyzer] works that out from the file itself, so a profile that is out of date costs a
 * hint, not a wrong import. It only adds what a file cannot say about itself: whose export this
 * probably is (to guess the account) and, for a single amount column, which sign is spending.
 *
 * The layouts below are as remembered and as third-party converters describe them; none was
 * checked against a real export.
 */
class BankProfile(
    val label: String,
    val institution: Institution,
    /** Preferred account type when the household has several accounts at [institution]. */
    val accountType: AccountType? = null,
    /** Header names (see [CsvAnalyzer.normalise]) that must all be present. */
    val headerHas: Set<String> = emptySet(),
    /** For files without a header: the column kinds, as in [CsvAnalysis.shape]. */
    val shape: Regex? = null,
    /** What the bank names the download. */
    val fileName: Regex? = null,
    /** True when the single amount column shows purchases as positive numbers. */
    val positiveIsExpense: Boolean? = null,
)

object CsvProfiles {
    val ALL: List<BankProfile> = listOf(
        BankProfile(
            label = "BMO credit card",
            institution = Institution.BMO,
            accountType = AccountType.CREDIT_CARD,
            headerHas = setOf("item #", "card #", "transaction date", "posting date", "transaction amount", "description"),
            positiveIsExpense = true,
        ),
        BankProfile(
            label = "BMO bank account",
            institution = Institution.BMO,
            accountType = AccountType.CHEQUING,
            headerHas = setOf("first bank card", "transaction type", "date posted", "transaction amount", "description"),
            shape = Regex("C,Y,D,N,T"),
        ),
        BankProfile(
            label = "Scotiabank",
            institution = Institution.SCOTIABANK,
            headerHas = setOf("date", "description", "sub description", "type of transaction", "amount"),
            fileName = Regex("scotia|pcbanking"),
        ),
        BankProfile(
            label = "Scotiabank",
            institution = Institution.SCOTIABANK,
            shape = Regex("D,N,X,T,T"),
            fileName = Regex("scotia|pcbanking"),
        ),
        BankProfile(
            label = "TD account activity",
            institution = Institution.TD,
            accountType = AccountType.CHEQUING,
            shape = Regex("D,T,N,N,N"),
            fileName = Regex("accountactivity"),
        ),
        BankProfile(
            label = "CIBC credit card",
            institution = Institution.CIBC,
            accountType = AccountType.CREDIT_CARD,
            shape = Regex("D,T,N,N,C"),
            fileName = Regex("cibc"),
        ),
        BankProfile(
            label = "CIBC bank account",
            institution = Institution.CIBC,
            shape = Regex("D,T,N,N"),
            fileName = Regex("cibc"),
        ),
    )

    /**
     * The profile a file fits: by its header, else by its shape (preferring one whose file name
     * also fits), else by its file name alone.
     */
    fun match(analysis: CsvAnalysis, fileName: String?, profiles: List<BankProfile> = ALL): BankProfile? {
        val name = fileName?.lowercase().orEmpty()
        fun named(profile: BankProfile) = profile.fileName?.containsMatchIn(name) == true
        val header = analysis.header?.mapTo(HashSet()) { CsvAnalyzer.normalise(it) }
        if (header != null) {
            profiles.firstOrNull { it.headerHas.isNotEmpty() && header.containsAll(it.headerHas) }?.let { return it }
        } else {
            val shaped = profiles.filter { it.shape?.matches(analysis.shape) == true }
            (shaped.firstOrNull(::named) ?: shaped.firstOrNull())?.let { return it }
        }
        return profiles.firstOrNull(::named)
    }
}

/** Which account a file belongs to, and how that was worked out. */
class CsvAccountGuess(
    val accountId: String,
    /** False when it is a guess from the layout that the user should glance at. */
    val certain: Boolean,
    val reason: String,
)

object CsvAccounts {
    /**
     * From the strongest clue to the weakest: a card number in the rows whose last four digits
     * are an account's; the file name (banks often put the account in it); the bank the layout
     * belongs to, when the household has one matching account there.
     */
    fun detect(fileName: String?, cardLast4: Set<String>, profile: BankProfile?, accounts: List<Account>): CsvAccountGuess? {
        val live = accounts.filter { !it.archived && !it.deleted }
        live.filter { it.last4?.trim()?.takeIf(String::isNotEmpty) in cardLast4 }.singleOrNull()?.let {
            return CsvAccountGuess(it.id, true, "the card number ending ${it.last4} in the file")
        }
        val words = fileName?.substringBeforeLast('.')?.replace(Regex("[^\\p{L}\\p{N}]+"), " ")?.trim().orEmpty()
        AccountResolver.resolve(words, live)?.let { return CsvAccountGuess(it.id, true, "the file name") }
        if (profile != null) {
            val atBank = live.filter { it.institution == profile.institution }
            val candidates = atBank.filter { it.type == profile.accountType }.ifEmpty { atBank }
            candidates.singleOrNull()?.let { return CsvAccountGuess(it.id, false, "the layout, which looks like a ${profile.label} export") }
        }
        return null
    }
}

/** How in and out were decided for a file, for the user to check. */
class CsvSignDecision(val flipped: Boolean, val warning: String? = null)

/**
 * Decides which way round money in and money out are, when the file does not say so itself.
 * Whatever comes out is shown on the review screen with a way to flip it.
 */
object CsvSigns {
    private const val MIN_ROWS_FOR_MAJORITY = 5
    private const val MIN_SPENDING_SHARE = 0.4

    /**
     * @param mapping the layout, unflipped.
     * @param signCertain header names already say which column is out and which is in.
     * @param accountType the account the file is for, when known.
     * @param positiveIsExpense what a bank profile or Claude says about a single amount column.
     */
    fun decide(
        table: CsvTable,
        mapping: CsvMapping,
        signCertain: Boolean,
        accountType: AccountType?,
        positiveIsExpense: Boolean? = null,
    ): CsvSignDecision {
        val base = mapping.copy(flipped = false)
        val rows = CsvRows.parse(table, base).rows
        if (signCertain || rows.isEmpty()) return CsvSignDecision(false)
        // Debit / credit words or CR / DR suffixes on (nearly) every row leave nothing to decide.
        if (!base.isPair && rows.count { it.fromSign } * 10 < rows.size) return CsvSignDecision(false)

        val card = accountType == AccountType.CREDIT_CARD
        balanceTrend(rows)?.let { incomeRaisesBalance ->
            // A bank account's balance rises with money in; a card's balance (what is owed) rises with purchases.
            return CsvSignDecision(flipped = incomeRaisesBalance == card)
        }

        val spending = rows.count { it.direction == Direction.EXPENSE }.toDouble() / rows.size
        val enough = rows.size >= MIN_ROWS_FOR_MAJORITY
        if (!base.isPair && positiveIsExpense == null && card) {
            // Card exports disagree on the sign of a purchase and nothing else says: most rows of a
            // card are purchases, so the commoner sign is spending (positive, on a tie).
            return CsvSignDecision(flipped = spending <= 0.5)
        }
        val assumed = !base.isPair && positiveIsExpense == true
        val spendingAsAssumed = if (assumed) 1 - spending else spending
        if (enough && spendingAsAssumed < MIN_SPENDING_SHARE) {
            return CsvSignDecision(
                flipped = !assumed,
                warning = "Read the usual way, most rows of this file would be money coming in, so in and out were swapped. " +
                    "Check a few rows and use \"Flip in/out\" if that is wrong.",
            )
        }
        return CsvSignDecision(flipped = assumed)
    }

    /**
     * Compares each row's amount with the change in the running balance (files list rows oldest
     * first or newest first). True when money-in rows raise the balance, false when they lower it,
     * null when there is no balance column or the balances do not follow the amounts.
     */
    fun balanceTrend(rows: List<CsvRow>): Boolean? {
        val withBalance = rows.filter { it.balanceCents != null }
        if (withBalance.size < 3) return null
        // [oldest first, raises], [oldest first, lowers], [newest first, raises], [newest first, lowers]
        val fits = IntArray(4)
        for (i in 1 until withBalance.size) {
            val previous = withBalance[i - 1]
            val current = withBalance[i]
            val change = current.balanceCents!! - previous.balanceCents!!
            fun signed(row: CsvRow) = if (row.direction == Direction.INCOME) row.amountCents else -row.amountCents
            if (change == signed(current)) fits[0]++
            if (change == -signed(current)) fits[1]++
            if (-change == signed(previous)) fits[2]++
            if (-change == -signed(previous)) fits[3]++
        }
        val steps = withBalance.size - 1
        val best = fits.indices.maxBy { fits[it] }
        if (fits[best] < 2 || fits[best] * 10 < steps * 9) return null
        return best % 2 == 0
    }
}
