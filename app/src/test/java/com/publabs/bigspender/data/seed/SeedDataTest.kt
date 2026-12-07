package com.publabs.bigspender.data.seed

import com.publabs.bigspender.data.entity.CategoryRule
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.domain.util.Uuid5
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeedDataTest {

    private val sample = """
        category,subcategory,monthly_budget,autofill_keywords (remaining columns)
        Food,Grocery,900.00,Zehrs,Wal-Mart Grocery,Farm Boy
        Food,Treats,50.00
        Goods,Household/toiletries,100.00,Wal-Mart Household,Amzn Mktp
        Utilities,Internet,332.45,Rogers
    """.trimIndent()

    private val sampleIncome = """
        category,subcategory,monthly_budget,autofill_keywords (remaining columns)
        Other,Tax benefits,0.00,Child Tax
    """.trimIndent()

    @Test
    fun `builds categories, subcategories and budgets`() {
        val plan = SeedData.build(sample, sampleIncome)
        assertEquals(listOf("Food", "Goods", "Utilities", "Other"), plan.categories.map { it.name })
        assertEquals(listOf(0, 1, 2, 0), plan.categories.map { it.sortOrder })
        assertEquals(CategoryKind.INCOME, plan.categories.last().kind)

        val grocery = plan.subcategories.single { it.name == "Grocery" }
        assertEquals(90_000L, grocery.monthlyBudgetCents)
        assertEquals(plan.categories.first().id, grocery.categoryId)
        assertEquals(1, plan.subcategories.single { it.name == "Treats" }.sortOrder)
        assertEquals(33_245L, plan.subcategories.single { it.name == "Internet" }.monthlyBudgetCents)
        assertNull(plan.subcategories.single { it.name == "Tax benefits" }.monthlyBudgetCents)
    }

    @Test
    fun `keywords become contains-rules and walmart is grocery only at low priority`() {
        val plan = SeedData.build(sample, sampleIncome)
        val grocery = plan.subcategories.single { it.name == "Grocery" }
        val household = plan.subcategories.single { it.name == "Household/toiletries" }
        val byPattern = plan.rules.associateBy { it.pattern }

        assertEquals(setOf("Zehrs", "wal-mart", "walmart", "Farm Boy", "Amzn Mktp", "Rogers", "Child Tax"), byPattern.keys)
        assertEquals(grocery.id, byPattern.getValue("wal-mart").subcategoryId)
        assertEquals(grocery.id, byPattern.getValue("walmart").subcategoryId)
        assertEquals(CategoryRule.LOW_PRIORITY, byPattern.getValue("walmart").priority)
        assertEquals(CategoryRule.DEFAULT_PRIORITY, byPattern.getValue("Zehrs").priority)
        assertEquals(household.id, byPattern.getValue("Amzn Mktp").subcategoryId)
        assertEquals(Direction.EXPENSE, byPattern.getValue("Zehrs").direction)
        assertEquals(Direction.INCOME, byPattern.getValue("Child Tax").direction)
        assertTrue(plan.rules.none { it.isRegex })
        assertTrue(plan.rules.all { it.enabled })
    }

    @Test
    fun `seed is deterministic so two phones produce identical rows`() {
        val a = SeedData.build(sample, sampleIncome)
        val b = SeedData.build(sample, sampleIncome)
        assertEquals(a, b)
        val all = a.accounts + a.categories + a.subcategories + a.rules
        assertTrue(all.all { it.updatedAt == 0L && it.fieldClocks == "{}" && it.dirty && !it.deleted })
        assertEquals(all.size, all.map { it.id }.toSet().size)
        assertEquals(SeedData.categoryId(CategoryKind.EXPENSE, "Food"), a.categories.first().id)
    }

    @Test
    fun `uuid5 is stable, name-sensitive and a valid version 5 uuid`() {
        val id = Uuid5.of("category:EXPENSE/Food")
        assertEquals(id, Uuid5.of("category:EXPENSE/Food"))
        assertNotEquals(id, Uuid5.of("category:INCOME/Food"))
        assertEquals(5, java.util.UUID.fromString(id).version())
    }

    @Test
    fun `four accounts with owner labels`() {
        val accounts = SeedData.accounts()
        assertEquals(
            listOf("CIBC Visa" to "Ryan", "BMO Mastercard" to "Julie", "TD Chequing" to "Shared", "Scotiabank Chequing" to "Shared"),
            accounts.map { it.name to it.ownerLabel },
        )
        assertTrue(accounts.all { it.ownerUid == null })
    }

    @Test
    fun `the bundled asset files parse and match docs`() {
        // Unit tests run with the module directory as the working directory.
        val assets = File("src/main/assets/seed")
        val expense = File(assets, Seeder.EXPENSE_FILE).readText()
        val income = File(assets, Seeder.INCOME_FILE).readText()
        val plan = SeedData.build(expense, income)

        assertEquals(14, plan.categories.count { it.kind == CategoryKind.EXPENSE })
        assertEquals(3, plan.categories.count { it.kind == CategoryKind.INCOME })
        assertEquals(46, plan.subcategories.size)
        assertEquals(plan.subcategories.size, plan.subcategories.map { it.id }.toSet().size)
        // Two different "Gas" subcategories must not collide.
        assertEquals(2, plan.subcategories.count { it.name == "Gas" })
        assertFalse(plan.rules.any { it.pattern.startsWith("Wal-Mart") })
        assertTrue(plan.rules.any { it.pattern == "walmart" })
        assertTrue(plan.rules.all { rule -> plan.subcategories.any { it.id == rule.subcategoryId } })

        val docs = File("../docs/sheet-seed")
        if (docs.isDirectory) {
            assertEquals(File(docs, Seeder.EXPENSE_FILE).readText(), expense)
            assertEquals(File(docs, Seeder.INCOME_FILE).readText(), income)
        }
    }
}
