package com.publabs.bigspender.ui.transactions

import com.publabs.bigspender.data.entity.TransactionSplit
import com.publabs.bigspender.data.repo.SplitPart
import com.publabs.bigspender.ui.centsToInput
import com.publabs.bigspender.ui.parseCents

/** One part of a split as it is being typed. */
data class SplitLine(val subcategoryId: String? = null, val amountText: String = "", val label: String = "") {
    /** Null while the amount is empty or not a number. */
    val amountCents: Long? get() = parseCents(amountText)
}

/** A split being edited for a transaction of [totalCents]. */
data class SplitDraft(val totalCents: Long, val lines: List<SplitLine>) {
    /** Sum of the amounts typed so far (unreadable ones count as zero). */
    val allocatedCents: Long get() = lines.sumOf { it.amountCents ?: 0L }

    /** Still to hand out; negative when the parts add up to more than the transaction. */
    val remainderCents: Long get() = totalCents - allocatedCents

    /** Ready to save: two or more parts, each a positive amount, adding up exactly. */
    val isValid: Boolean
        get() = lines.size >= 2 && lines.all { (it.amountCents ?: 0L) > 0L } && remainderCents == 0L

    fun toParts(): List<SplitPart> = lines.map {
        SplitPart(it.subcategoryId, it.amountCents ?: 0L, it.label.trim().takeIf(String::isNotEmpty))
    }

    fun update(index: Int, transform: (SplitLine) -> SplitLine): SplitDraft =
        copy(lines = lines.mapIndexed { i, line -> if (i == index) transform(line) else line })

    fun add(): SplitDraft = copy(lines = lines + SplitLine(amountText = remainderCents.takeIf { it > 0 }?.let(::centsToInput).orEmpty()))

    fun remove(index: Int): SplitDraft = copy(lines = lines.filterIndexed { i, _ -> i != index })

    /** Gives line [index] whatever is left over (on top of what it has). */
    fun absorbRemainder(index: Int): SplitDraft {
        val line = lines.getOrNull(index) ?: return this
        val target = (line.amountCents ?: 0L) + remainderCents
        return if (target <= 0) this else update(index) { it.copy(amountText = centsToInput(target)) }
    }

    companion object {
        /** From the stored splits, or a fresh two-part draft seeded with the current category. */
        fun of(totalCents: Long, existing: List<TransactionSplit>, currentSubcategoryId: String?): SplitDraft =
            if (existing.isNotEmpty()) {
                SplitDraft(totalCents, existing.sortedBy { it.sortOrder }.map { SplitLine(it.subcategoryId, centsToInput(it.amountCents), it.label.orEmpty()) })
            } else {
                SplitDraft(totalCents, listOf(SplitLine(currentSubcategoryId, centsToInput(totalCents)), SplitLine()))
            }
    }
}
