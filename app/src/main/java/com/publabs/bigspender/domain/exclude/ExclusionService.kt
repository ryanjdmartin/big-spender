package com.publabs.bigspender.domain.exclude

import com.publabs.bigspender.data.entity.ExclusionRule
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.data.repo.ExclusionRuleRepository
import com.publabs.bigspender.data.repo.TransactionRepository
import com.publabs.bigspender.data.repo.TransactionRunner
import com.publabs.bigspender.domain.match.PatternMatcher

data class ExclusionRunResult(
    /** Transactions newly excluded (or handed from a dead rule to a live one). */
    val excluded: Int,
    /** Transactions re-included because their rule is gone, disabled or no longer matches. */
    val reincluded: Int,
)

/** A rule the UI is about to offer, with what it would do. */
data class ExclusionProposal(
    val rule: ExclusionRule,
    /** Existing, not yet excluded transactions the rule would exclude. */
    val matches: List<Transaction>,
) {
    val matchCount: Int get() = matches.size
}

/**
 * Exclusion rules over stored transactions. Rule-made exclusions carry `excludedByRuleId` and
 * follow their rule (edit, disable, delete); exclusions made by hand have no rule id and are
 * never changed here. A row the user re-included by hand although a rule matches it carries
 * `exclusionOverridden` and is never excluded by a rule run, on this phone or the partner's.
 */
class ExclusionService(
    private val rules: ExclusionRuleRepository,
    private val transactions: TransactionRepository,
    private val tx: TransactionRunner,
) {
    /**
     * Creates or edits a rule and re-applies all rules to history.
     * @throws IllegalArgumentException for a blank pattern or an invalid regex.
     */
    suspend fun saveRule(rule: ExclusionRule): ExclusionRunResult {
        require(PatternMatcher.isValid(rule.pattern, rule.isRegex)) {
            if (rule.isRegex) "That is not a valid regular expression" else "The pattern is empty"
        }
        rules.upsert(rule.copy(pattern = rule.pattern.trim()))
        return reapplyAll()
    }

    suspend fun setRuleEnabled(ruleId: String, enabled: Boolean): ExclusionRunResult {
        rules.update(ruleId) { it.copy(enabled = enabled) }
        return reapplyAll()
    }

    /** Deletes the rule; exactly the transactions it excluded come back into totals. */
    suspend fun deleteRule(ruleId: String): ExclusionRunResult {
        rules.delete(ruleId)
        return reapplyAll()
    }

    /**
     * Brings every transaction in line with the current rules. Also worth calling after a sync
     * delivered rule changes from the other phone. Safe to repeat.
     */
    suspend fun reapplyAll(): ExclusionRunResult {
        val enabled = rules.getEnabled()
        val all = transactions.query(TransactionFilter(limit = Int.MAX_VALUE))
        val plan = ExclusionMatcher.plan(enabled, all)
        if (plan.isEmpty()) return ExclusionRunResult(0, 0)
        var excluded = 0
        var reincluded = 0
        tx.run {
            for (change in plan) {
                when (change) {
                    is ExclusionMatcher.Change.Exclude -> {
                        transactions.setExcluded(change.transactionId, true, change.ruleId)
                        excluded++
                    }
                    is ExclusionMatcher.Change.Include -> {
                        transactions.setExcluded(change.transactionId, false)
                        reincluded++
                    }
                }
            }
        }
        return ExclusionRunResult(excluded, reincluded)
    }

    /** The existing, not yet excluded transactions [rule] would exclude if saved. */
    suspend fun preview(rule: ExclusionRule): List<Transaction> {
        val candidate = rule.copy(enabled = true, deleted = false)
        return transactions.query(TransactionFilter(excluded = false, limit = Int.MAX_VALUE))
            .filter { !it.exclusionOverridden && ExclusionMatcher.applies(candidate, it.rawDescription, it.accountId) }
    }

    /**
     * "Exclude all like this": proposes a rule from the transaction's merchant and shows what it
     * would hit. Nothing is saved until the UI passes `proposal.rule` to [saveRule].
     */
    suspend fun proposeFor(transactionId: String, thisAccountOnly: Boolean = false): ExclusionProposal? {
        val transaction = transactions.get(transactionId) ?: return null
        val rule = ExclusionMatcher.proposeRule(transaction, thisAccountOnly)
        return ExclusionProposal(rule, preview(rule))
    }

    /**
     * Excludes / re-includes one transaction by hand (no rule id, so rule changes never touch it).
     * Re-including a row that a rule excluded, or that a live rule matches, also records the
     * override (`Transaction.exclusionOverridden`), so the next rule run does not exclude it again.
     * [followRules] undoes that.
     */
    suspend fun setManuallyExcluded(transactionId: String, excluded: Boolean): Transaction? = tx.run {
        if (excluded) return@run transactions.setExcluded(transactionId, true, ruleId = null)
        val current = transactions.get(transactionId) ?: return@run null
        val overrides = current.exclusionOverridden || current.excludedByRuleId != null ||
            ExclusionMatcher.firstMatch(rules.getEnabled(), current.rawDescription, current.accountId) != null
        transactions.setExcluded(transactionId, false, overrideRules = overrides)
    }

    /**
     * Drops a manual re-include: the exclusion rules decide about the transaction again (it is
     * excluded straight away if one matches). Returns the row as it is afterwards.
     */
    suspend fun followRules(transactionId: String): Transaction? = tx.run {
        val current = transactions.get(transactionId) ?: return@run null
        if (!current.exclusionOverridden) return@run current
        val rule = ExclusionMatcher.firstMatch(rules.getEnabled(), current.rawDescription, current.accountId)
        if (rule != null) transactions.setExcluded(transactionId, true, rule.id)
        else transactions.setExcluded(transactionId, false, overrideRules = false)
    }
}
