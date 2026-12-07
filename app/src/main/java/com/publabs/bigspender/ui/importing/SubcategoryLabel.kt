package com.publabs.bigspender.ui.importing

import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.repo.CategoryWithSubcategories

/** A subcategory as the review and receipt chips show it. */
data class SubcategoryLabel(val id: String, val category: String, val name: String, val kind: CategoryKind) {
    val path: String get() = "$category > $name"
}

fun List<CategoryWithSubcategories>.toLabels(): List<SubcategoryLabel> = flatMap { node ->
    node.subcategories.map { SubcategoryLabel(it.id, node.category.name, it.name, node.category.kind) }
}
