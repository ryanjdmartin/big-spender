package com.publabs.bigspender.domain.categorize

import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.Direction
import java.time.LocalDate

/*
 * Contracts for categorisation. Order of precedence (see CLAUDE.md):
 *   1. manual choice  2. merchant index  3. keyword/regex rules  4. AI (answers cached in the index).
 * Steps 2-3 are pure logic over data from the repositories and belong in this package;
 * step 4 is implemented in `ai/` behind [AiCategorizer].
 */

/** A transaction (or staged candidate) that steps 1-3 could not categorise. */
data class UncategorizedItem(
    /** Caller's correlation id (transaction id or staged row id); echoed in [AiCategoryResult.itemId]. */
    val id: String,
    val rawDescription: String,
    val merchant: String,
    val normalizedMerchant: String,
    val amountCents: Long,
    val direction: Direction,
    val date: LocalDate? = null,
    val accountName: String? = null,
)

/** One subcategory the AI may choose. */
data class CategoryOption(
    val subcategoryId: String,
    val categoryName: String,
    val subcategoryName: String,
    val kind: CategoryKind,
)

data class AiCategoryResult(
    val itemId: String,
    /** One of the offered [CategoryOption.subcategoryId] values, or null when the model would not guess. */
    val subcategoryId: String?,
    /** 0..1. */
    val confidence: Float,
    val reason: String? = null,
)

interface AiCategorizer {
    /**
     * Suggests a subcategory for each item. Returns at most one result per item, in any order;
     * items the model could not place may be missing or have a null subcategory.
     * @throws Exception on network / API failure (callers treat that as "no suggestions").
     */
    suspend fun categorize(items: List<UncategorizedItem>, categories: List<CategoryOption>): List<AiCategoryResult>
}
