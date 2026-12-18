package com.publabs.bigspender.domain.etransfer

import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.repo.TransactionRepository
import com.publabs.bigspender.domain.categorize.CategorizationService
import com.publabs.bigspender.domain.categorize.MerchantNormalizer
import com.publabs.bigspender.domain.categorize.NormalizedMerchant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/**
 * One line of a bank's Interac e-Transfer history: who the money went to or came from.
 * [direction] is the household's: EXPENSE for a transfer sent, INCOME for one received.
 */
data class EtransferEntry(
    val date: LocalDate,
    val amountCents: Long,
    val direction: Direction,
    val person: String,
    val memo: String? = null,
)

/**
 * An [entry] and the bank row it most likely is.
 *
 * @property transaction null when no stored row fits.
 * @property uncertain several rows fit equally well and other entries of the same amount name
 *   different people, so which row is whose cannot be told from date and amount.
 * @property alreadyLabelled the row already carries this person's name.
 */
data class EtransferMatch(
    val entry: EtransferEntry,
    val transaction: Transaction?,
    val uncertain: Boolean = false,
    val alreadyLabelled: Boolean = false,
)

/**
 * Puts names on e-transfer rows. A bank statement says only "SEND E-TFR ***FxJ" (the code differs
 * on every transfer), while the bank's e-Transfer history lists the person, date and amount. The
 * two are joined on direction, exact amount and date (within [WINDOW_DAYS]). Pure, no I/O.
 */
object EtransferMatcher {
    const val WINDOW_DAYS = 3L

    private val DESCRIPTOR = Regex("\\bE-?\\s?TFR\\b|\\bE-?\\s?TRANSFER\\b|\\bINTERAC\\b|\\bEMT\\b", RegexOption.IGNORE_CASE)

    /** Whether a bank description is an Interac e-Transfer line. */
    fun isEtransfer(rawDescription: String): Boolean = DESCRIPTOR.containsMatchIn(rawDescription)

    /** The name a labelled row gets: "E-transfer to Sam Example" / "E-transfer from Sam Example". */
    fun label(entry: EtransferEntry): NormalizedMerchant {
        val person = entry.person.trim().replace(Regex("\\s+"), " ")
        val display = (if (entry.direction == Direction.INCOME) "E-transfer from " else "E-transfer to ") + person
        return NormalizedMerchant(display, MerchantNormalizer.keyOf(display))
    }

    fun match(entries: List<EtransferEntry>, transactions: List<Transaction>): List<EtransferMatch> {
        val pool = transactions.filter { !it.deleted && isEtransfer(it.rawDescription) }
        val used = HashSet<String>()
        // Rows that already carry an entry's name are settled first, so they are not handed to
        // another entry of the same amount.
        val settled = HashMap<Int, Transaction>()
        entries.forEachIndexed { index, entry ->
            val key = label(entry).key
            candidates(entry, pool, used).firstOrNull { it.normalizedMerchant == key }?.let {
                settled[index] = it
                used += it.id
            }
        }
        return entries.mapIndexed { index, entry ->
            settled[index]?.let { return@mapIndexed EtransferMatch(entry, it, alreadyLabelled = true) }
            val fitting = candidates(entry, pool, used)
            if (fitting.isEmpty()) return@mapIndexed EtransferMatch(entry, null)
            val nearest = fitting.minOf { days(it.date, entry.date) }
            val best = fitting.filter { days(it.date, entry.date) == nearest }.sortedWith(compareBy({ it.date }, { it.id }))
            val chosen = best.first()
            used += chosen.id
            val rivals = entries.any {
                it !== entry && it.direction == entry.direction && it.amountCents == entry.amountCents &&
                    days(it.date, entry.date) <= WINDOW_DAYS && !it.person.trim().equals(entry.person.trim(), ignoreCase = true)
            }
            EtransferMatch(entry, chosen, uncertain = best.size > 1 && rivals)
        }
    }

    private fun candidates(entry: EtransferEntry, pool: List<Transaction>, used: Set<String>): List<Transaction> =
        pool.filter {
            it.id !in used && it.direction == entry.direction && it.amountCents == entry.amountCents &&
                days(it.date, entry.date) <= WINDOW_DAYS
        }

    private fun days(a: LocalDate, b: LocalDate): Long = abs(ChronoUnit.DAYS.between(a, b))
}

/** Writes confirmed matches: the row gets the person's name, and anything already taught for that person. */
class EtransferLabeler(
    private val transactions: TransactionRepository,
    private val categorization: CategorizationService,
) {
    /** @return how many rows were labelled. */
    suspend fun apply(matches: List<EtransferMatch>): Int {
        var done = 0
        val keys = LinkedHashSet<String>()
        for (match in matches) {
            val row = match.transaction ?: continue
            val label = EtransferMatcher.label(match.entry)
            val memo = match.entry.memo?.trim()?.takeIf { it.isNotEmpty() }
            val updated = transactions.update(row.id) {
                it.copy(
                    merchant = label.display,
                    normalizedMerchant = label.key,
                    // The message typed with the transfer says what it was for; keep a note the user wrote.
                    note = it.note?.takeIf(String::isNotBlank) ?: memo,
                )
            } ?: continue
            done++
            keys += updated.normalizedMerchant
        }
        // Someone always paid for the same thing (rent, a sitter) may already be taught.
        keys.forEach { categorization.applyMappingToUncategorized(it) }
        return done
    }
}
