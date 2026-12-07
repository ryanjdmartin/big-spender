package com.publabs.bigspender.ui.importing

import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.domain.ingest.DedupeItem
import com.publabs.bigspender.domain.ingest.DuplicateScorer
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/** A stored transaction a receipt might belong to. */
data class ReceiptCandidate(
    val transaction: Transaction,
    /** 0..1; higher is a better match. */
    val score: Float,
    val exactAmount: Boolean,
    /** Days between the receipt date and the transaction (null when the receipt shows no date). */
    val daysApart: Long?,
    val merchantSimilarity: Float,
)

/** Finds the card transaction a photographed receipt belongs to. Pure. */
object ReceiptMatcher {
    /** A receipt's purchase date and the bank's date differ by a few days at most. */
    const val DATE_WINDOW_DAYS = 5L

    /** A tip added on the terminal makes the charge larger than the printed total by up to this share. */
    const val NEAR_AMOUNT_TOLERANCE = 0.25

    const val MAX_CANDIDATES = 8
    private const val AMOUNT_WEIGHT = 0.5f
    private const val DATE_WEIGHT = 0.3f
    private const val MERCHANT_WEIGHT = 0.2f
    private const val MIN_MERCHANT_ONLY = 0.6f

    /** The date range worth loading transactions for. */
    fun searchWindow(receiptDate: LocalDate?, today: LocalDate): Pair<LocalDate, LocalDate> =
        if (receiptDate != null) {
            receiptDate.minusDays(DATE_WINDOW_DAYS) to receiptDate.plusDays(DATE_WINDOW_DAYS)
        } else {
            today.minusDays(60) to today
        }

    /**
     * Ranks [transactions] (expenses only) against the receipt. A candidate needs the same or a
     * near amount; when the receipt total could not be read, a clearly similar merchant name instead.
     * Dates outside [DATE_WINDOW_DAYS] disqualify when the receipt shows a date.
     */
    fun rank(
        totalCents: Long?,
        date: LocalDate?,
        merchant: String?,
        transactions: List<Transaction>,
    ): List<ReceiptCandidate> {
        val receiptItem = merchant?.takeIf { it.isNotBlank() }?.let { dedupeItem("receipt", it) }
        return transactions.asSequence()
            .filter { !it.deleted && it.direction == Direction.EXPENSE }
            .mapNotNull { t ->
                val days = date?.let { d ->
                    listOfNotNull(t.date, t.postedDate).minOf { abs(ChronoUnit.DAYS.between(d, it)) }
                }
                if (days != null && days > DATE_WINDOW_DAYS) return@mapNotNull null
                val similarity = receiptItem?.let {
                    DuplicateScorer.descriptionSimilarity(it, dedupeItem(t.id, t.rawDescription, t.normalizedMerchant))
                } ?: 0f
                val amountScore = amountScore(totalCents, t.amountCents)
                if (amountScore <= 0f && !(totalCents == null && similarity >= MIN_MERCHANT_ONLY)) return@mapNotNull null
                val dateScore = if (days == null) 0.3f else 1f - days.toFloat() / (DATE_WINDOW_DAYS + 1)
                ReceiptCandidate(
                    transaction = t,
                    score = AMOUNT_WEIGHT * amountScore + DATE_WEIGHT * dateScore + MERCHANT_WEIGHT * similarity,
                    exactAmount = totalCents != null && totalCents == t.amountCents,
                    daysApart = days,
                    merchantSimilarity = similarity,
                )
            }
            .sortedWith(compareByDescending<ReceiptCandidate> { it.score }.thenByDescending { it.transaction.date })
            .take(MAX_CANDIDATES)
            .toList()
    }

    /** 1 for the exact amount, falling to 0.2 at the edge of [NEAR_AMOUNT_TOLERANCE], 0 beyond it. */
    private fun amountScore(receiptCents: Long?, transactionCents: Long): Float {
        if (receiptCents == null || receiptCents <= 0) return 0f
        if (receiptCents == transactionCents) return 1f
        val difference = abs(receiptCents - transactionCents).toDouble() / maxOf(receiptCents, transactionCents)
        if (difference > NEAR_AMOUNT_TOLERANCE) return 0f
        return (0.6 - 0.4 * difference / NEAR_AMOUNT_TOLERANCE).toFloat()
    }

    private fun dedupeItem(key: String, description: String, normalizedMerchant: String? = null) =
        if (normalizedMerchant != null) {
            DedupeItem(key, null, LocalDate.EPOCH, null, 0, Direction.EXPENSE, description, normalizedMerchant)
        } else {
            DedupeItem(key, null, LocalDate.EPOCH, null, 0, Direction.EXPENSE, description)
        }
}

object SplitMath {
    /**
     * Scales [amounts] proportionally so they add up to [target] exactly (the last non-zero part
     * absorbs the rounding). Returns null when that is impossible: nothing to scale, or a part
     * would become zero or negative.
     */
    fun scaleToTotal(amounts: List<Long>, target: Long): List<Long>? {
        val total = amounts.sum()
        if (amounts.isEmpty() || total <= 0 || target <= 0 || amounts.any { it < 0 }) return null
        val scaled = amounts.map { it * target / total }.toMutableList()
        val last = scaled.indexOfLast { it > 0 }.takeIf { it >= 0 } ?: scaled.lastIndex
        scaled[last] += target - scaled.sum()
        return scaled.takeIf { parts -> parts.all { it > 0 } }
    }
}
