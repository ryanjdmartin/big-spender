package com.publabs.bigspender.ai

import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.data.model.ReportRow
import java.time.LocalDate

/** One amount that counts towards spending or income, after exclusions and reconciliation. */
internal data class SpendFact(
    val transactionId: String,
    val date: LocalDate,
    val accountId: String,
    val direction: Direction,
    /** Positive cents, net of reimbursements. */
    val amountCents: Long,
    val subcategoryId: String?,
    val categoryId: String?,
    val merchant: String,
)

/**
 * The numbers the chat tools aggregate.
 *
 * TODO(unify): `domain/report` is getting the canonical aggregation. This interface is the seam:
 * replace [ReportRowSpendingQuery] with an adapter over it and delete the logic below.
 */
internal fun interface SpendingQuery {
    /** Facts dated [from]..[to] inclusive. */
    suspend fun facts(from: LocalDate, to: LocalDate): List<SpendFact>
}

/**
 * Straightforward implementation of the rules in [ReportRow]'s KDoc:
 *  - excluded rows are dropped;
 *  - both legs of an active internal transfer or card payment are dropped;
 *  - in an active reimbursement the income legs are subtracted from the expense legs (shared
 *    across the expense's split rows in proportion) and are not income; anything repaid beyond
 *    the expense stays income; an income leg whose expense is not found counts as income;
 *  - split rows arrive already separated, each with its own subcategory and amount.
 * Provisional (notification-captured) rows count: they are real spending awaiting their statement row.
 *
 * A reimbursement usually arrives days or weeks after the expense, so rows are loaded for a
 * window padded by [linkWindowDays] on both sides and netted before the date filter is applied.
 * The net amount is reported on the expense's date and subcategory.
 */
internal class ReportRowSpendingQuery(
    private val linkWindowDays: Long = 120,
    private val rows: suspend (from: LocalDate, to: LocalDate) -> List<ReportRow>,
) : SpendingQuery {

    override suspend fun facts(from: LocalDate, to: LocalDate): List<SpendFact> {
        if (to.isBefore(from)) return emptyList()
        val loaded = rows(from.minusDays(linkWindowDays), to.plusDays(linkWindowDays))
        return net(loaded).filter { !it.date.isBefore(from) && !it.date.isAfter(to) }
    }

    internal companion object {
        fun net(rows: List<ReportRow>): List<SpendFact> {
            val kept = rows.filter { row ->
                !row.excluded && row.linkType != LinkType.INTERNAL_TRANSFER && row.linkType != LinkType.CARD_PAYMENT
            }
            // Identity of a row within this list (data-class equality could merge identical split rows).
            val indexed = kept.withIndex().toList()
            val net = LongArray(kept.size) { kept[it].amountCents }

            indexed.filter { it.value.linkType == LinkType.REIMBURSEMENT && it.value.linkGroupId != null }
                .groupBy { it.value.linkGroupId }
                .values.forEach { group ->
                    val expenses = group.filter { it.value.direction == Direction.EXPENSE }
                    val incomes = group.filter { it.value.direction == Direction.INCOME }
                    if (expenses.isEmpty() || incomes.isEmpty()) return@forEach
                    val expenseTotal = expenses.sumOf { it.value.amountCents }
                    val repaid = incomes.sumOf { it.value.amountCents }
                    val applied = minOf(repaid, expenseTotal)
                    // Take the repayment off the expense rows, and the same amount off the income rows.
                    allocateProportionally(applied, expenses.map { it.value.amountCents })
                        .forEachIndexed { i, share -> net[expenses[i].index] -= share }
                    allocateProportionally(applied, incomes.map { it.value.amountCents })
                        .forEachIndexed { i, share -> net[incomes[i].index] -= share }
                }
            return indexed.mapNotNull { (i, row) ->
                if (net[i] <= 0) return@mapNotNull null
                SpendFact(row.transactionId, row.date, row.accountId, row.direction, net[i], row.subcategoryId, row.categoryId, row.merchant)
            }
        }
    }
}
