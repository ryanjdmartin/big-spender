package com.publabs.bigspender.domain.categorize

import com.publabs.bigspender.data.entity.CategoryRule
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.MappingSource
import com.publabs.bigspender.data.model.SourceType
import com.publabs.bigspender.data.repo.SplitPart
import com.publabs.bigspender.data.seed.SeedData
import com.publabs.bigspender.testutil.TestApp
import com.publabs.bigspender.ui.manage.usageText
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Moving and deleting subcategories and categories, against the seeded tree. All transactions are invented. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class CategoryEditorTest {

    private lateinit var t: TestApp
    private val editor get() = t.app.categoryEditor

    @Before
    fun setUp() {
        t = TestApp()
    }

    @After
    fun tearDown() = t.close()

    /** A treat, a split with a treats part, a merchant and a rule filing under Treats, and a waiting import suggesting it. */
    private suspend fun fileUnderTreats(): Triple<String, String, String> {
        val treat = t.put("CANDY SHOP", 500, "2026-03-01", subcategoryId = t.treats)
        t.app.transactions.update(treat.id) { it.copy(categorySource = CategorySource.MANUAL) }
        val mixed = t.put("BIG STORE", 3_000, "2026-03-02", subcategoryId = t.grocery)
        t.app.transactions.setSplits(mixed.id, listOf(SplitPart(t.grocery, 2_000), SplitPart(t.treats, 1_000)))
        t.app.merchantMappings.learn("candy shop", t.treats, MappingSource.MANUAL)
        t.app.categoryRules.upsert(CategoryRule(pattern = "ZZ SWEETS", subcategoryId = t.treats))
        val batch = t.app.importPipeline.stage(listOf(t.candidate("ZZ SWEETS 12", 700, "2026-03-05")), SourceType.CSV, "csv")
        assertEquals(t.treats, t.app.imports.getStaged(batch).single().suggestedSubcategoryId)
        return Triple(treat.id, mixed.id, batch)
    }

    @Test
    fun `deleting a subcategory with a replacement refiles everything under it`() = runBlocking<Unit> {
        val (treat, mixed, batch) = fileUnderTreats()
        val before = editor.usage(listOf(t.treats))
        assertEquals(2, before.transactions)
        assertEquals(1, before.merchants)
        assertTrue(before.rules >= 1)

        assertEquals(before, editor.deleteSubcategory(t.treats, moveTo = t.restaurant))

        assertNull(t.app.subcategories.get(t.treats))
        val moved = t.app.transactions.get(treat)!!
        assertEquals(t.restaurant, moved.subcategoryId)
        assertEquals(CategorySource.MANUAL, moved.categorySource)
        assertEquals(listOf(t.grocery, t.restaurant), t.app.transactions.getSplits(mixed).map { it.subcategoryId })
        assertEquals(t.restaurant, t.app.merchantMappings.lookup("candy shop")!!.subcategoryId)
        assertEquals(t.restaurant, t.app.categoryRules.observeAll().first().single { it.pattern == "ZZ SWEETS" }.subcategoryId)
        assertEquals(t.restaurant, t.app.imports.getStaged(batch).single().suggestedSubcategoryId)
        assertTrue(editor.usage(listOf(t.treats)).isEmpty)
    }

    @Test
    fun `deleting a subcategory without a replacement leaves its transactions uncategorised for good`() = runBlocking<Unit> {
        val (treat, mixed, batch) = fileUnderTreats()
        editor.deleteSubcategory(t.treats)

        val cleared = t.app.transactions.get(treat)!!
        assertNull(cleared.subcategoryId)
        assertEquals(CategorySource.NONE, cleared.categorySource)
        assertEquals(listOf(t.grocery, null), t.app.transactions.getSplits(mixed).map { it.subcategoryId })
        // Nothing can file under it again.
        assertNull(t.app.merchantMappings.lookup("candy shop"))
        assertTrue(t.app.categoryRules.observeAll().first().none { it.subcategoryId == t.treats })
        val staged = t.app.imports.getStaged(batch).single()
        assertNull(staged.suggestedSubcategoryId)
        assertEquals(CategorySource.NONE, staged.suggestionSource)
        assertEquals(0, t.app.categorization.categorizeAll(useAi = false).let { t.all().count { it.subcategoryId == t.treats } })
        // The rest of the tree is untouched.
        assertNotNull(t.app.subcategories.get(t.grocery))
        assertThrows(IllegalArgumentException::class.java) { runBlocking { editor.deleteSubcategory(t.grocery, moveTo = t.grocery) } }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { editor.deleteSubcategory(t.grocery, moveTo = t.treats) } }
    }

    @Test
    fun `deleting a category takes its subcategories with it`() = runBlocking<Unit> {
        val (treat, mixed, _) = fileUnderTreats()
        val food = t.app.subcategories.get(t.grocery)!!.categoryId
        // A replacement inside the category being deleted is refused, and nothing changes.
        assertThrows(IllegalArgumentException::class.java) { runBlocking { editor.deleteCategory(food, moveTo = t.restaurant) } }
        assertNotNull(t.app.categories.get(food))

        editor.deleteCategory(food, moveTo = t.dental)
        assertNull(t.app.categories.get(food))
        assertTrue(t.app.subcategories.getAll(includeArchived = true).none { it.categoryId == food })
        assertEquals(t.dental, t.app.transactions.get(treat)!!.subcategoryId)
        assertEquals(t.dental, t.app.transactions.get(mixed)!!.subcategoryId)
        assertEquals(listOf(t.dental, t.dental), t.app.transactions.getSplits(mixed).map { it.subcategoryId })
    }

    @Test
    fun `a subcategory moves to another category of its kind and keeps what is filed under it`() = runBlocking<Unit> {
        val (treat, _, _) = fileUnderTreats()
        val health = t.app.subcategories.get(t.dental)!!.categoryId
        val moved = editor.moveSubcategory(t.treats, health)!!
        assertEquals(health, moved.categoryId)
        assertEquals(moved.sortOrder, t.app.subcategories.getByCategory(health).maxOf { it.sortOrder })
        assertEquals(1, t.app.subcategories.getByCategory(health).count { it.sortOrder == moved.sortOrder })
        assertEquals(t.treats, t.app.transactions.get(treat)!!.subcategoryId)
        assertTrue(t.app.subcategories.getDirty().any { it.id == t.treats })

        val income = t.app.subcategories.get(t.salary)!!.categoryId
        assertThrows(IllegalArgumentException::class.java) { runBlocking { editor.moveSubcategory(t.treats, income) } }
        assertEquals(health, t.app.subcategories.get(t.treats)!!.categoryId)
    }

    @Test
    fun `the delete dialog says what is filed under it`() {
        assertEquals("Nothing is filed under Treats.", usageText("Treats", SubcategoryUsage()))
        assertEquals("1 transaction is filed under Treats.", usageText("Treats", SubcategoryUsage(transactions = 1)))
        assertEquals(
            "12 transactions are filed under Treats. 2 merchants and 1 rule file new ones there.",
            usageText("Treats", SubcategoryUsage(12, 2, 1)),
        )
        assertEquals("1 rule files new ones there.", usageText("Treats", SubcategoryUsage(rules = 1)))
    }
}
