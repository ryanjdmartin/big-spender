package com.publabs.bigspender.ui.transactions

import com.publabs.bigspender.data.entity.ReconciliationLink
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.TransactionFilter
import java.time.LocalDate

enum class ExcludedFilter(val label: String) {
    HIDE("Excluded not listed"), SHOW("With excluded"), ONLY("Only excluded")
}

/**
 * Secret gifts ("Hidden" in the app's wording) in the list. Left out unless asked for, so the list can be shown to the person the
 * gift is for; totals are not affected. Applied to the loaded rows ([keeps]), not in the query.
 */
enum class SecretFilter(val label: String) {
    HIDE("Hidden not listed"), SHOW("With hidden"), ONLY("Only hidden");

    fun keeps(isSecret: Boolean): Boolean = when (this) {
        HIDE -> !isSecret
        SHOW -> true
        ONLY -> isSecret
    }
}

/** What the transaction list is filtered by; [toQuery] turns it into the repository's filter. */
data class TxFilterState(
    val text: String = "",
    val from: LocalDate? = null,
    val to: LocalDate? = null,
    val accountId: String? = null,
    /** A whole category; ignored when [subcategoryId] is set. */
    val categoryId: String? = null,
    val subcategoryId: String? = null,
    val direction: Direction? = null,
    val uncategorizedOnly: Boolean = false,
    val provisionalOnly: Boolean = false,
    val excluded: ExcludedFilter = ExcludedFilter.HIDE,
    val secret: SecretFilter = SecretFilter.HIDE,
    /**
     * Also list linked rows that cancel out: transfers between own accounts, card payments, a fee
     * with its rebate, a card hold with its release, a purchase refunded in full (see [cancelledOutLinkIds]). Hidden otherwise.
     */
    val showCancelledOut: Boolean = false,
) {
    fun toQuery(limit: Int = LIST_LIMIT): TransactionFilter = TransactionFilter(
        from = from,
        to = to,
        accountId = accountId,
        categoryId = if (subcategoryId == null && !uncategorizedOnly) categoryId else null,
        subcategoryId = if (uncategorizedOnly) null else subcategoryId,
        direction = direction,
        text = text.trim().takeIf { it.isNotEmpty() },
        excluded = when (excluded) {
            ExcludedFilter.HIDE -> false
            ExcludedFilter.SHOW -> null
            ExcludedFilter.ONLY -> true
        },
        provisional = if (provisionalOnly) true else null,
        uncategorizedOnly = uncategorizedOnly,
        limit = limit,
    )

    /** How many filters differ from the default (the search text counts as one). */
    val activeCount: Int
        get() = listOf(
            text.isNotBlank(), from != null || to != null, accountId != null,
            categoryId != null || subcategoryId != null, direction != null, uncategorizedOnly,
            provisionalOnly, excluded != ExcludedFilter.HIDE, secret != SecretFilter.HIDE, showCancelledOut,
        ).count { it }

    /** Whether [cleared] would change anything: a filter is set besides the search text, which has its own clear button. */
    val canReset: Boolean get() = this != cleared()

    /** What was changed about the normally hidden rows, in words ("Only excluded"). */
    val hiddenItemLabels: List<String>
        get() = listOfNotNull(
            excluded.label.takeIf { excluded != ExcludedFilter.HIDE },
            "With cancelled out".takeIf { showCancelledOut },
            secret.label.takeIf { secret != SecretFilter.HIDE },
        )

    /** The same filter with everything but the search text reset. */
    fun cleared(): TxFilterState = TxFilterState(text = text)

    companion object {
        const val LIST_LIMIT = 2000
    }
}

data class TxRow(
    val tx: Transaction,
    val accountName: String,
    val splitCount: Int,
    /** Filed by hand as an exception: the merchant is not taught this category. */
    val oneOff: Boolean = false,
    /** What the row's applied link makes it ("Card payment"); null when it has none. */
    val linkLabel: String? = null,
    /** The link is what the row is, in place of a category (see [takesNoCategory]). */
    val linkIsCategory: Boolean = false,
)

/**
 * A hand-made choice that is not what the merchant index says for that merchant
 * ([taughtSubcategoryId], null when the merchant is not in the index): a "just this one" filing.
 */
fun isOneOff(tx: Transaction, taughtSubcategoryId: String?): Boolean =
    tx.categorySource == CategorySource.MANUAL && tx.subcategoryId != null && tx.subcategoryId != taughtSubcategoryId

/** The rows of one day, newest day first, with the day's net of what is listed. */
data class DayGroup(val date: LocalDate, val netCents: Long, val rows: List<TxRow>)

/**
 * Groups rows (already newest first) by day. The day's net counts income as plus and spending as
 * minus, leaving out excluded rows and linked transfer legs, which are not spending either.
 */
fun groupByDay(rows: List<TxRow>): List<DayGroup> =
    rows.groupBy { it.tx.date }.entries
        .sortedByDescending { it.key }
        .map { (date, members) ->
            val net = members.filter { !it.tx.excluded && it.tx.linkGroupId == null }
                .sumOf { if (it.tx.direction == Direction.INCOME) it.tx.amountCents else -it.tx.amountCents }
            DayGroup(date, net, members)
        }

/**
 * The pill of a row in an applied link. It names what the row is, not "linked": a card payment is
 * recognised from one side alone, before the other account's side has been imported.
 * [type] is null when the link itself is not on this phone (yet).
 */
/**
 * A transfer between own accounts or a card payment is neither spending nor income, so the link
 * stands where the category would and the row cannot be given one. A reimbursement keeps the
 * category of what it repays.
 */
fun takesNoCategory(type: LinkType?): Boolean = type == LinkType.INTERNAL_TRANSFER || type == LinkType.CARD_PAYMENT

fun linkLabel(type: LinkType?): String = when (type) {
    LinkType.INTERNAL_TRANSFER -> "Transfer"
    LinkType.CARD_PAYMENT -> "Card payment"
    LinkType.REIMBURSEMENT -> "Reimbursement"
    null -> "Linked"
}

/**
 * Ids of the active links whose rows reconcile, so the list can leave them out: every side is
 * there ([legs] are the links' transactions) and there are at least two. A card payment known from
 * one side only (recognised from its description, the other account not imported) stays listed,
 * although the reports already leave it out of the totals. A reimbursement must also give back
 * exactly what the expense cost.
 */
fun cancelledOutLinkIds(links: List<ReconciliationLink>, legs: List<Transaction>): Set<String> {
    val byId = legs.filter { !it.deleted }.associateBy { it.id }
    return links.filter { !it.deleted && it.status.isActive }.mapNotNullTo(HashSet()) { link ->
        val ids = link.transactionIdList
        val rows = ids.mapNotNull(byId::get)
        if (rows.size != ids.size || rows.size < 2) return@mapNotNullTo null
        if (link.type != LinkType.REIMBURSEMENT) return@mapNotNullTo link.id
        val out = rows.filter { it.direction == Direction.EXPENSE }.sumOf { it.amountCents }
        val back = rows.filter { it.direction == Direction.INCOME }.sumOf { it.amountCents }
        link.id.takeIf { out > 0 && out == back }
    }
}
