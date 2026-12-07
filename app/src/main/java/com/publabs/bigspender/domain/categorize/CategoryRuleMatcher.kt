package com.publabs.bigspender.domain.categorize

import com.publabs.bigspender.data.entity.CategoryRule
import com.publabs.bigspender.data.entity.MerchantMapping
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.MappingSource
import com.publabs.bigspender.domain.match.PatternMatcher

/** Pure matcher for [CategoryRule]s; semantics are the ones documented on the entity. */
object CategoryRuleMatcher {

    /** True when [rule] is usable and applies to this descriptor / direction / account. */
    fun applies(rule: CategoryRule, rawDescription: String, direction: Direction, accountId: String?): Boolean {
        if (!rule.enabled || rule.deleted || rule.subcategoryId.isBlank()) return false
        if (rule.direction != null && rule.direction != direction) return false
        if (rule.accountId != null && rule.accountId != accountId) return false
        return PatternMatcher.matches(rule.pattern, rule.isRegex, rawDescription)
    }

    /**
     * The winning rule: highest priority, then longest pattern, then (to be deterministic on both
     * phones) pattern text and id. [rules] may be in any order.
     */
    fun match(
        rules: List<CategoryRule>,
        rawDescription: String,
        direction: Direction,
        accountId: String?,
    ): CategoryRule? = rules.asSequence()
        .filter { applies(it, rawDescription, direction, accountId) }
        .sortedWith(ORDER)
        .firstOrNull()

    private val ORDER: Comparator<CategoryRule> =
        compareByDescending<CategoryRule> { it.priority }
            .thenByDescending { it.pattern.trim().length }
            .thenBy { it.pattern }
            .thenBy { it.id }
}

/** What steps 2-3 (or a cached AI answer) decided for one description. */
data class CategoryDecision(
    val subcategoryId: String,
    val source: CategorySource,
    /** 0..1. */
    val confidence: Float,
    /** The rule that matched, for RULE decisions. */
    val ruleId: String? = null,
)

/**
 * The offline part of the categorisation order. Precedence:
 *  1. a MANUAL merchant-index entry (the household taught it) -> [CategorySource.INDEX];
 *  2. keyword / regex rules -> [CategorySource.RULE];
 *  3. an AI-written merchant-index entry (a cached Claude answer) -> [CategorySource.AI], used only
 *     when its confidence reaches [AI_CONFIDENCE_THRESHOLD].
 * A rule therefore never overrides something a person taught, and a rule added later does beat an
 * old AI guess.
 */
object CategorizationEngine {
    /** AI answers below this are shown as suggestions at most; they are never applied or learned. */
    const val AI_CONFIDENCE_THRESHOLD = 0.6f
    const val INDEX_CONFIDENCE = 1.0f
    const val RULE_CONFIDENCE = 0.9f

    fun decide(
        rawDescription: String,
        direction: Direction,
        accountId: String?,
        mapping: MerchantMapping?,
        rules: List<CategoryRule>,
    ): CategoryDecision? {
        val live = mapping?.takeUnless { it.deleted || it.subcategoryId.isBlank() }
        if (live != null && live.source == MappingSource.MANUAL) {
            return CategoryDecision(live.subcategoryId, CategorySource.INDEX, INDEX_CONFIDENCE)
        }
        CategoryRuleMatcher.match(rules, rawDescription, direction, accountId)?.let {
            return CategoryDecision(it.subcategoryId, CategorySource.RULE, RULE_CONFIDENCE, ruleId = it.id)
        }
        if (live != null && live.source == MappingSource.AI) {
            val confidence = live.confidence ?: AI_CONFIDENCE_THRESHOLD
            if (confidence >= AI_CONFIDENCE_THRESHOLD) {
                return CategoryDecision(live.subcategoryId, CategorySource.AI, confidence)
            }
        }
        return null
    }
}
