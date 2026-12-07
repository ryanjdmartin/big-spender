package com.publabs.bigspender.ui.components

import androidx.compose.ui.graphics.Color
import com.publabs.bigspender.data.entity.Category
import com.publabs.bigspender.data.entity.Subcategory
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.repo.CategoryWithSubcategories

/** Colours offered for categories (ARGB), also used in order for categories that have none set. */
val CATEGORY_SWATCHES: List<Long> = listOf(
    0xFF257DE0, 0xFFF47230, 0xFF00B894, 0xFFF2A600, 0xFFEE7FAC, 0xFF008A17, 0xFF6A4CE2, 0xFFEC4647,
    0xFF5C6B7A, 0xFF8D6E63,
)

/**
 * Name and colour lookups over the category tree, tolerant of ids that are unknown on this phone
 * (rows sync in any order). Build it from `categories.observeTree(includeArchived = true)`.
 */
class CategoryLookup(val tree: List<CategoryWithSubcategories>) {
    private val subcategories: Map<String, Subcategory> = tree.flatMap { it.subcategories }.associateBy { it.id }
    private val categories: Map<String, Category> = tree.associate { it.category.id to it.category }
    private val order: Map<String, Int> = tree.mapIndexed { index, node -> node.category.id to index }.toMap()

    fun subcategory(id: String?): Subcategory? = id?.let(subcategories::get)
    fun category(id: String?): Category? = id?.let(categories::get)
    fun categoryOfSubcategory(subcategoryId: String?): Category? = category(subcategory(subcategoryId)?.categoryId)

    /** "Grocery", or null when [subcategoryId] is null or unknown. */
    fun subcategoryName(subcategoryId: String?): String? = subcategory(subcategoryId)?.name

    /** "Food › Grocery"; "Unknown category" for an id this phone does not have (yet). */
    fun fullName(subcategoryId: String?): String? {
        if (subcategoryId == null) return null
        val sub = subcategory(subcategoryId) ?: return UNKNOWN
        val category = category(sub.categoryId)?.name ?: return sub.name
        return "$category › ${sub.name}"
    }

    fun kindOf(subcategoryId: String?): CategoryKind? = categoryOfSubcategory(subcategoryId)?.kind

    fun colorOfCategory(categoryId: String?): Color {
        val category = category(categoryId) ?: return Color(0xFF9C9C9C)
        val argb = category.color ?: CATEGORY_SWATCHES[(order[category.id] ?: 0) % CATEGORY_SWATCHES.size]
        return Color(argb.toInt())
    }

    fun colorOfSubcategory(subcategoryId: String?): Color = colorOfCategory(subcategory(subcategoryId)?.categoryId)

    companion object {
        const val UNKNOWN = "Unknown category"
        val EMPTY = CategoryLookup(emptyList())
    }
}
