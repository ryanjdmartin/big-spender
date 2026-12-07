package com.publabs.bigspender.domain.exclude

import com.publabs.bigspender.data.entity.ExclusionRule
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.domain.categorize.MerchantNormalizer
import com.publabs.bigspender.domain.match.PatternMatcher

/** Pure matcher for [ExclusionRule]s (same pattern semantics as category rules). */
object ExclusionMatcher {

    fun applies(rule: ExclusionRule, rawDescription: String, accountId: String?): Boolean {
        if (!rule.enabled || rule.deleted) return false
        if (rule.accountId != null && rule.accountId != accountId) return false
        return PatternMatcher.matches(rule.pattern, rule.isRegex, rawDescription)
    }

    /** The rule that excludes this descriptor, or null. Deterministic: longest pattern, then id. */
    fun firstMatch(rules: List<ExclusionRule>, rawDescription: String, accountId: String?): ExclusionRule? =
        rules.asSequence()
            .filter { applies(it, rawDescription, accountId) }
            .sortedWith(compareByDescending<ExclusionRule> { it.pattern.trim().length }.thenBy { it.id })
            .firstOrNull()

    /** What a full re-run of the rules should do to one transaction. */
    sealed interface Change {
        val transactionId: String

        data class Exclude(override val transactionId: String, val ruleId: String) : Change
        data class Include(override val transactionId: String) : Change
    }

    /**
     * Plans a re-run of [rules] over [transactions]:
     *  - a row excluded by hand (`excluded` with a null rule id) is never touched;
     *  - a row the user re-included by hand (`exclusionOverridden`) is never excluded; should a
     *    merge with the other phone have left it excluded by a rule anyway, it is re-included;
     *  - a row excluded by a rule that no longer matches (deleted, disabled, edited) is re-included,
     *    or handed to another rule that does match;
     *  - a row that is not excluded and matches a rule becomes excluded by it.
     */
    fun plan(rules: List<ExclusionRule>, transactions: List<Transaction>): List<Change> {
        val live = rules.filter { it.enabled && !it.deleted }
        val byId = live.associateBy { it.id }
        val changes = ArrayList<Change>()
        for (t in transactions) {
            if (t.deleted) continue
            if (t.excluded && t.excludedByRuleId == null) continue
            if (t.exclusionOverridden) {
                if (t.excluded) changes += Change.Include(t.id)
                continue
            }
            val current = t.excludedByRuleId?.let(byId::get)
            if (t.excluded && current != null && applies(current, t.rawDescription, t.accountId)) continue
            val match = firstMatch(live, t.rawDescription, t.accountId)
            when {
                match != null -> changes += Change.Exclude(t.id, match.id)
                t.excluded -> changes += Change.Include(t.id)
            }
        }
        return changes
    }

    /**
     * "Exclude all like this": a substring rule built from the transaction's cleaned merchant name
     * (so store numbers, cities and reference codes do not stop it matching the next one). Falls
     * back to the whole descriptor when the cleaned name is not literally part of it.
     */
    fun proposeRule(transaction: Transaction, thisAccountOnly: Boolean = false): ExclusionRule {
        val raw = transaction.rawDescription.trim()
        val display = transaction.merchant.trim().ifEmpty { MerchantNormalizer.normalize(raw).display }
        val pattern = when {
            display.length >= MIN_PATTERN_LENGTH && raw.contains(display, ignoreCase = true) -> display
            else -> raw
        }
        return ExclusionRule(
            pattern = pattern,
            isRegex = false,
            accountId = if (thisAccountOnly) transaction.accountId else null,
            note = "Exclude all like \"${transaction.merchant.ifBlank { raw }}\"",
        )
    }

    private const val MIN_PATTERN_LENGTH = 3
}
