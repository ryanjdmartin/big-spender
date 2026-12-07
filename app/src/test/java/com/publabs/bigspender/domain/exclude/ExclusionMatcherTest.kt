package com.publabs.bigspender.domain.exclude

import com.publabs.bigspender.data.entity.ExclusionRule
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.domain.categorize.MerchantNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExclusionMatcherTest {

    private fun tx(id: String, description: String, account: String = "chq", excluded: Boolean = false, ruleId: String? = null): Transaction {
        val m = MerchantNormalizer.normalize(description)
        return Transaction(
            id = id, accountId = account, amountCents = 1_000, rawDescription = description, merchant = m.display,
            normalizedMerchant = m.key, excluded = excluded, excludedByRuleId = ruleId,
        )
    }

    private val fee = ExclusionRule(id = "fee", pattern = "monthly account fee")
    private val regex = ExclusionRule(id = "rx", pattern = "^service charge \\d+", isRegex = true)

    @Test
    fun `matching follows the category-rule semantics`() {
        assertEquals("fee", ExclusionMatcher.firstMatch(listOf(fee, regex), "MONTHLY ACCOUNT FEE", "chq")?.id)
        assertEquals("rx", ExclusionMatcher.firstMatch(listOf(fee, regex), "Service Charge 12", "chq")?.id)
        assertNull(ExclusionMatcher.firstMatch(listOf(fee, regex), "OTHER SERVICE CHARGE 12", "chq"))
        assertNull(ExclusionMatcher.firstMatch(listOf(fee.copy(enabled = false)), "MONTHLY ACCOUNT FEE", "chq"))
        assertNull(ExclusionMatcher.firstMatch(listOf(fee.copy(accountId = "visa")), "MONTHLY ACCOUNT FEE", "chq"))
        assertNull(ExclusionMatcher.firstMatch(listOf(ExclusionRule(id = "bad", pattern = "(", isRegex = true)), "(", "chq"))
    }

    @Test
    fun `a row the user re-included is never excluded by a re-run`() {
        val kept = tx("a", "MONTHLY ACCOUNT FEE").copy(exclusionOverridden = true)
        assertTrue(ExclusionMatcher.plan(listOf(fee), listOf(kept)).isEmpty())
        // A merge with the other phone left it excluded by the rule and overridden: the override wins.
        val mixed = tx("b", "MONTHLY ACCOUNT FEE", excluded = true, ruleId = "fee").copy(exclusionOverridden = true)
        assertEquals(listOf(ExclusionMatcher.Change.Include("b")), ExclusionMatcher.plan(listOf(fee), listOf(mixed)))
        // Excluded by hand is the user's later word and stays.
        val byHand = tx("c", "MONTHLY ACCOUNT FEE", excluded = true).copy(exclusionOverridden = true)
        assertTrue(ExclusionMatcher.plan(listOf(fee), listOf(byHand)).isEmpty())
    }

    @Test
    fun `re-running excludes new matches and leaves everything else alone`() {
        val rows = listOf(
            tx("a", "MONTHLY ACCOUNT FEE"),
            tx("b", "EXAMPLE GROCER"),
            tx("c", "MONTHLY ACCOUNT FEE", excluded = true, ruleId = "fee"),
        )
        assertEquals(listOf(ExclusionMatcher.Change.Exclude("a", "fee")), ExclusionMatcher.plan(listOf(fee), rows))
    }

    @Test
    fun `removing a rule re-includes exactly its rows and never a manual exclusion`() {
        val rows = listOf(
            tx("byRule", "MONTHLY ACCOUNT FEE", excluded = true, ruleId = "fee"),
            tx("byHand", "MONTHLY ACCOUNT FEE", excluded = true, ruleId = null),
            tx("otherRule", "Service Charge 3", excluded = true, ruleId = "rx"),
        )
        // "fee" was deleted (or disabled): only its row comes back.
        assertEquals(listOf(ExclusionMatcher.Change.Include("byRule")), ExclusionMatcher.plan(listOf(regex), rows))
        assertEquals(
            listOf(ExclusionMatcher.Change.Include("byRule")),
            ExclusionMatcher.plan(listOf(fee.copy(enabled = false), regex), rows),
        )
    }

    @Test
    fun `editing a rule so it no longer matches re-includes, and another rule can take over`() {
        val rows = listOf(tx("a", "MONTHLY ACCOUNT FEE", excluded = true, ruleId = "fee"))
        assertEquals(
            listOf(ExclusionMatcher.Change.Include("a")),
            ExclusionMatcher.plan(listOf(fee.copy(pattern = "annual fee")), rows),
        )
        val broader = ExclusionRule(id = "any-fee", pattern = "account fee")
        assertEquals(
            listOf(ExclusionMatcher.Change.Exclude("a", "any-fee")),
            ExclusionMatcher.plan(listOf(fee.copy(pattern = "annual fee"), broader), rows),
        )
    }

    @Test
    fun `exclude all like this proposes the cleaned merchant name`() {
        val rule = ExclusionMatcher.proposeRule(tx("a", "EXAMPLE GYM #204 GUELPH ON"))
        assertEquals("Example Gym", rule.pattern)
        assertNull(rule.accountId)
        assertTrue(ExclusionMatcher.applies(rule, "EXAMPLE GYM #17 KITCHENER ON", "visa"))
        assertEquals("chq", ExclusionMatcher.proposeRule(tx("a", "EXAMPLE GYM #204"), thisAccountOnly = true).accountId)

        // When the cleaned name is not literally in the descriptor, the descriptor itself is used.
        val odd = tx("b", "SQ *EXAMPLE CAFE").copy(merchant = "Renamed By User")
        assertEquals("SQ *EXAMPLE CAFE", ExclusionMatcher.proposeRule(odd).pattern)
    }
}
