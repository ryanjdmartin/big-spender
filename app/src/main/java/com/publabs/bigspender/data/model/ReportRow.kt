package com.publabs.bigspender.data.model

import java.time.LocalDate

/**
 * One aggregatable amount for reports. An unsplit transaction yields one row; a split transaction
 * yields one row per split (with [splitId] set and [amountCents] / [subcategoryId] taken from the
 * split) and no row for the parent's own category.
 *
 * The query does no filtering beyond the date range and tombstones: aggregation code decides what
 * to do with [excluded], [provisional] and linked rows. The intended rules are:
 *  - skip rows with `excluded`;
 *  - skip both legs when [linkType] is INTERNAL_TRANSFER or CARD_PAYMENT;
 *  - for REIMBURSEMENT, subtract the INCOME leg from the EXPENSE leg's subcategory instead of
 *    counting it as income (find the legs by grouping on [linkGroupId]).
 * [linkType] / [linkStatus] are only non-null while the link is active (AUTO_APPLIED or CONFIRMED).
 */
data class ReportRow(
    val transactionId: String,
    val splitId: String?,
    val date: LocalDate,
    val accountId: String,
    val direction: Direction,
    /** Amount of this row (the split's amount for split rows). */
    val amountCents: Long,
    /** Amount of the whole transaction. */
    val transactionAmountCents: Long,
    val subcategoryId: String?,
    /** Category of [subcategoryId]; null when uncategorised or the subcategory is unknown locally. */
    val categoryId: String?,
    val merchant: String,
    val excluded: Boolean,
    val provisional: Boolean,
    val secretOwnerUid: String?,
    val linkGroupId: String?,
    val linkType: LinkType?,
    val linkStatus: LinkStatus?,
)

/**
 * Filter for transaction lists. Null / false members do not restrict.
 * [categoryId] and [subcategoryId] also match transactions that have a split in that (sub)category.
 */
data class TransactionFilter(
    val from: LocalDate? = null,
    /** Inclusive. */
    val to: LocalDate? = null,
    val accountId: String? = null,
    val categoryId: String? = null,
    val subcategoryId: String? = null,
    val direction: Direction? = null,
    /** Case-insensitive substring of merchant, raw description or note. */
    val text: String? = null,
    val excluded: Boolean? = null,
    val provisional: Boolean? = null,
    /** Only transactions with no subcategory and no splits. */
    val uncategorizedOnly: Boolean = false,
    val limit: Int = DEFAULT_LIMIT,
) {
    companion object {
        const val DEFAULT_LIMIT = 5000
    }
}
