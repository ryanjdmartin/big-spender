package com.publabs.bigspender.ui.manage

import com.publabs.bigspender.data.entity.MerchantMapping
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.MappingSource
import com.publabs.bigspender.domain.exclude.ExclusionRunResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Pure helpers behind the manage screens. Invented data. */
class ManageLogicTest {

    @Test
    fun movedShiftsOneItemAndRefusesTheEdges() {
        val items = listOf("a", "b", "c")
        assertEquals(listOf("b", "a", "c"), moved(items, 1, -1))
        assertEquals(listOf("a", "c", "b"), moved(items, 1, 1))
        assertNull(moved(items, 0, -1))
        assertNull(moved(items, 2, 1))
        assertNull(moved(items, -1, 1))
    }

    @Test
    fun sortOrderChangesOnlyListsRowsThatMove() {
        // (name, stored sortOrder); the list is the wanted order.
        val wanted = listOf("b" to 1, "a" to 0, "c" to 2)
        assertEquals(listOf(("b" to 1) to 0, ("a" to 0) to 1), sortOrderChanges(wanted) { it.second })
        // Gaps and duplicates in stored orders are normalised to 0..n-1.
        val gappy = listOf("x" to 5, "y" to 5, "z" to 9)
        assertEquals(listOf(0, 1, 2), sortOrderChanges(gappy) { it.second }.map { it.second })
    }

    @Test
    fun rulePreviewCountsByPatternDirectionAndAccount() {
        val rows = listOf(
            Transaction(id = "1", accountId = "visa", rawDescription = "LOBLAWS #1023 TORONTO", direction = Direction.EXPENSE),
            Transaction(id = "2", accountId = "td", rawDescription = "Loblaws refund", direction = Direction.INCOME),
            Transaction(id = "3", accountId = "visa", rawDescription = "TIM HORTONS", direction = Direction.EXPENSE),
        )
        assertEquals(2, countRuleMatches("loblaws", false, null, null, rows))
        assertEquals(1, countRuleMatches("loblaws", false, Direction.EXPENSE, null, rows))
        assertEquals(1, countRuleMatches("loblaws", false, null, "td", rows))
        assertEquals(2, countRuleMatches("^(loblaws|tim)\\b.*\\d*", true, Direction.EXPENSE, "visa", rows))
        assertEquals(0, countRuleMatches("(unclosed", true, null, null, rows))
        assertEquals(0, countRuleMatches("  ", false, null, null, rows))
    }

    @Test
    fun merchantFilterNarrowsBySourceAndText() {
        val all = listOf(
            MerchantMapping(id = "1", normalizedMerchant = "loblaws", subcategoryId = "grocery", source = MappingSource.MANUAL),
            MerchantMapping(id = "2", normalizedMerchant = "zehrs", subcategoryId = "grocery", source = MappingSource.AI, confidence = 0.9f),
            MerchantMapping(id = "3", normalizedMerchant = "acme dental", subcategoryId = "dental", source = MappingSource.AI, confidence = 0.7f),
        )
        val names = mapOf("grocery" to "Food › Grocery", "dental" to "Health › Dental")
        fun ids(query: String, filter: MerchantSourceFilter) = filterMerchants(all, query, filter, names::get).map { it.id }

        assertEquals(listOf("3", "1", "2"), ids("", MerchantSourceFilter.ALL))
        // AI review: least confident first.
        assertEquals(listOf("3", "2"), ids("", MerchantSourceFilter.AI))
        assertEquals(listOf("1"), ids("", MerchantSourceFilter.MANUAL))
        assertEquals(listOf("1", "2"), ids("GROCERY", MerchantSourceFilter.ALL))
        assertEquals(listOf("3"), ids("acme", MerchantSourceFilter.AI))
    }

    @Test
    fun exclusionRunIsDescribedInWords() {
        assertEquals("No existing transactions changed", describeExclusionRun(ExclusionRunResult(0, 0)))
        assertEquals("12 excluded from totals", describeExclusionRun(ExclusionRunResult(12, 0)))
        assertEquals("3 back in totals", describeExclusionRun(ExclusionRunResult(0, 3)))
        assertEquals("12 excluded, 3 back in totals", describeExclusionRun(ExclusionRunResult(12, 3)))
    }

    @Test
    fun enumLabelsAreReadable() {
        assertEquals("Credit card", enumLabel(com.publabs.bigspender.data.model.AccountType.CREDIT_CARD))
    }
}
