package com.publabs.bigspender.domain.categorize

import com.publabs.bigspender.data.entity.CategoryRule
import com.publabs.bigspender.data.entity.MerchantMapping
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.MappingSource
import com.publabs.bigspender.domain.match.PatternMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CategorizationEngineTest {

    private fun rule(
        pattern: String,
        sub: String,
        priority: Int = CategoryRule.DEFAULT_PRIORITY,
        isRegex: Boolean = false,
        direction: Direction? = null,
        accountId: String? = null,
        enabled: Boolean = true,
    ) = CategoryRule(
        id = "r-$pattern-$sub", pattern = pattern, isRegex = isRegex, subcategoryId = sub, direction = direction,
        accountId = accountId, priority = priority, enabled = enabled,
    )

    private fun match(rules: List<CategoryRule>, text: String, direction: Direction = Direction.EXPENSE, account: String? = "a1") =
        CategoryRuleMatcher.match(rules, text, direction, account)?.subcategoryId

    @Test
    fun `substring rules match case-insensitively against the raw description`() {
        val rules = listOf(rule("farm boy", "grocery"))
        assertEquals("grocery", match(rules, "FARM BOY #36 GUELPH ON"))
        assertNull(match(rules, "FARMERS MARKET"))
    }

    @Test
    fun `highest priority wins, then the longest pattern`() {
        val rules = listOf(
            rule("walmart", "grocery", priority = CategoryRule.LOW_PRIORITY),
            rule("walmart pharmacy", "drugs", priority = CategoryRule.LOW_PRIORITY),
            rule("pharmacy", "household"),
        )
        // Default priority beats the longer low-priority pattern.
        assertEquals("household", match(rules, "WALMART PHARMACY #1"))
        // Among equal priorities the longer pattern wins, whatever the list order.
        assertEquals("drugs", match(rules.take(2), "WALMART PHARMACY #1"))
        assertEquals("drugs", match(rules.take(2).reversed(), "WALMART PHARMACY #1"))
        assertEquals("grocery", match(rules, "WALMART SUPERCENTRE"))
    }

    @Test
    fun `direction and account filters restrict a rule`() {
        val rules = listOf(
            rule("example corp", "salary", direction = Direction.INCOME),
            rule("coffee", "treats", accountId = "visa"),
        )
        assertEquals("salary", match(rules, "EXAMPLE CORP PAYROLL", Direction.INCOME))
        assertNull(match(rules, "EXAMPLE CORP STORE", Direction.EXPENSE))
        assertEquals("treats", match(rules, "COFFEE PLACE", account = "visa"))
        assertNull(match(rules, "COFFEE PLACE", account = "chequing"))
        assertNull(match(rules, "COFFEE PLACE", account = null))
    }

    @Test
    fun `regex rules use containsMatchIn and a broken regex never throws`() {
        val rules = listOf(
            rule("^uber\\s*(eats)?\\b", "restaurant", isRegex = true),
            rule("([unclosed", "broken", isRegex = true, priority = 500),
            rule("   ", "blank", priority = 500),
        )
        assertEquals("restaurant", match(rules, "Uber Eats Toronto"))
        assertNull(match(rules, "SUPERUBER"))
        assertNull(match(rules, "([unclosed literal text"))
        assertFalse(PatternMatcher.isValid("([unclosed", isRegex = true))
        assertTrue(PatternMatcher.isValid("([unclosed", isRegex = false))
        assertFalse(PatternMatcher.isValid(" ", isRegex = false))
    }

    @Test
    fun `disabled, deleted and target-less rules are ignored`() {
        assertNull(match(listOf(rule("coffee", "treats", enabled = false)), "COFFEE"))
        assertNull(match(listOf(rule("coffee", "treats").copy(deleted = true)), "COFFEE"))
        assertNull(match(listOf(rule("coffee", "")), "COFFEE"))
    }

    private fun mapping(sub: String, source: MappingSource, confidence: Float? = null) =
        MerchantMapping(id = "m", normalizedMerchant = "corner cafe", subcategoryId = sub, source = source, confidence = confidence)

    private val rules = listOf(rule("cafe", "treats"))

    @Test
    fun `a manual index entry beats the rules`() {
        val d = CategorizationEngine.decide("CORNER CAFE #2", Direction.EXPENSE, "a1", mapping("restaurant", MappingSource.MANUAL), rules)!!
        assertEquals("restaurant", d.subcategoryId)
        assertEquals(CategorySource.INDEX, d.source)
    }

    @Test
    fun `a rule beats a cached AI answer, which is used when no rule matches`() {
        val ai = mapping("restaurant", MappingSource.AI, 0.8f)
        val withRule = CategorizationEngine.decide("CORNER CAFE #2", Direction.EXPENSE, "a1", ai, rules)!!
        assertEquals(CategorySource.RULE, withRule.source)
        assertEquals("treats", withRule.subcategoryId)
        assertEquals(rules.single().id, withRule.ruleId)

        val withoutRule = CategorizationEngine.decide("CORNER CAFE #2", Direction.EXPENSE, "a1", ai, emptyList())!!
        assertEquals(CategorySource.AI, withoutRule.source)
        assertEquals(0.8f, withoutRule.confidence)
    }

    @Test
    fun `a cached AI answer under the threshold and a tombstoned mapping decide nothing`() {
        assertNull(CategorizationEngine.decide("X", Direction.EXPENSE, "a1", mapping("r", MappingSource.AI, 0.4f), emptyList()))
        assertNull(
            CategorizationEngine.decide("X", Direction.EXPENSE, "a1", mapping("r", MappingSource.MANUAL).copy(deleted = true), emptyList()),
        )
        assertNull(CategorizationEngine.decide("X", Direction.EXPENSE, "a1", null, emptyList()))
    }
}
