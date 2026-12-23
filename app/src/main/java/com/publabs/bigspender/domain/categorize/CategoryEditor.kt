package com.publabs.bigspender.domain.categorize

import com.publabs.bigspender.data.entity.Subcategory
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.data.repo.CategoryRepository
import com.publabs.bigspender.data.repo.CategoryRuleRepository
import com.publabs.bigspender.data.repo.ImportRepository
import com.publabs.bigspender.data.repo.MerchantMappingRepository
import com.publabs.bigspender.data.repo.SubcategoryRepository
import com.publabs.bigspender.data.repo.TransactionRepository
import com.publabs.bigspender.data.repo.TransactionRunner
import com.publabs.bigspender.data.repo.TransactionSplitRepository
import kotlinx.coroutines.flow.first

/** What is filed under some subcategories: transactions (their own category or a split part), merchants, rules. */
data class SubcategoryUsage(val transactions: Int = 0, val merchants: Int = 0, val rules: Int = 0) {
    val isEmpty: Boolean get() = transactions == 0 && merchants == 0 && rules == 0
}

/**
 * Structural edits of the category tree that reach past the tree itself: moving a subcategory to
 * another category, and deleting (as opposed to archiving) a subcategory or a whole category.
 */
class CategoryEditor(
    private val categories: CategoryRepository,
    private val subcategories: SubcategoryRepository,
    private val transactions: TransactionRepository,
    private val splits: TransactionSplitRepository,
    private val merchantMappings: MerchantMappingRepository,
    private val categoryRules: CategoryRuleRepository,
    private val imports: ImportRepository,
    private val tx: TransactionRunner,
) {
    /** What deleting [subcategoryIds] would touch. */
    suspend fun usage(subcategoryIds: Collection<String>): SubcategoryUsage {
        val ids = subcategoryIds.toSet()
        return SubcategoryUsage(
            transactions = ids.flatMapTo(HashSet()) { id -> filedUnder(id).map { it.id } }.size,
            merchants = merchantMappings.getAll().count { it.subcategoryId in ids },
            rules = categoryRules.observeAll().first().count { it.subcategoryId in ids },
        )
    }

    /** Subcategories of a category, archived ones included. */
    suspend fun subcategoryIdsOf(categoryId: String): List<String> =
        subcategories.getAll(includeArchived = true).filter { it.categoryId == categoryId }.map { it.id }

    /**
     * Puts a subcategory under another category of the same kind, last in its list. Its
     * transactions, budget, merchants and rules come along, since they refer to the subcategory.
     *
     * @throws IllegalArgumentException when the category is unknown or of the other kind.
     */
    suspend fun moveSubcategory(id: String, categoryId: String): Subcategory? = tx.run {
        val sub = subcategories.get(id) ?: return@run null
        if (sub.categoryId == categoryId) return@run sub
        val target = requireNotNull(categories.get(categoryId)) { "That category no longer exists" }
        val from = categories.get(sub.categoryId)
        require(from == null || from.kind == target.kind) { "An expense subcategory cannot move under an income category, or the reverse" }
        val last = subcategories.getAll(includeArchived = true).filter { it.categoryId == categoryId }.maxOfOrNull { it.sortOrder } ?: -1
        subcategories.update(id) { it.copy(categoryId = categoryId, sortOrder = last + 1) }
    }

    /**
     * Deletes a subcategory on both phones. With [moveTo], everything filed under it is filed
     * under that subcategory instead (transactions keep how they were categorised). Without, its
     * transactions and split parts become uncategorised, and the merchants and rules that filed
     * under it are deleted, so nothing is categorised into it again.
     *
     * @return what was moved or cleared.
     * @throws IllegalArgumentException when [moveTo] is the subcategory itself or does not exist.
     */
    suspend fun deleteSubcategory(id: String, moveTo: String? = null): SubcategoryUsage = delete(listOf(id), moveTo, categoryId = null)

    /** [deleteSubcategory] for every subcategory of a category, then the category itself. */
    suspend fun deleteCategory(id: String, moveTo: String? = null): SubcategoryUsage = delete(subcategoryIdsOf(id), moveTo, categoryId = id)

    private suspend fun delete(ids: List<String>, moveTo: String?, categoryId: String?): SubcategoryUsage = tx.run {
        if (moveTo != null) {
            require(moveTo !in ids) { "Pick a different subcategory to move things to" }
            requireNotNull(subcategories.get(moveTo)) { "The subcategory to move things to no longer exists" }
        }
        var moved = SubcategoryUsage()
        for (id in ids) moved = moved + clear(id, moveTo)
        ids.forEach { subcategories.delete(it) }
        if (categoryId != null) categories.delete(categoryId)
        moved
    }

    private suspend fun filedUnder(subcategoryId: String) =
        transactions.query(TransactionFilter(subcategoryId = subcategoryId, limit = Int.MAX_VALUE))

    private suspend fun clear(id: String, moveTo: String?): SubcategoryUsage {
        val rows = filedUnder(id)
        for (row in rows) {
            if (row.subcategoryId == id) {
                transactions.update(row.id) {
                    if (moveTo != null) it.copy(subcategoryId = moveTo)
                    else it.copy(subcategoryId = null, categorySource = CategorySource.NONE, categoryConfidence = null)
                }
            }
            transactions.getSplits(row.id).filter { it.subcategoryId == id }.forEach { part ->
                splits.update(part.id) { it.copy(subcategoryId = moveTo) }
            }
        }
        val mappings = merchantMappings.getAll().filter { it.subcategoryId == id }
        val rules = categoryRules.observeAll().first().filter { it.subcategoryId == id }
        if (moveTo != null) {
            mappings.forEach { m -> merchantMappings.update(m.id) { it.copy(subcategoryId = moveTo) } }
            rules.forEach { r -> categoryRules.update(r.id) { it.copy(subcategoryId = moveTo) } }
        } else {
            mappings.forEach { merchantMappings.delete(it.id) }
            rules.forEach { categoryRules.delete(it.id) }
        }
        // Imports waiting for review may suggest it too.
        imports.replaceSuggestedSubcategory(id, moveTo)
        return SubcategoryUsage(rows.size, mappings.size, rules.size)
    }

    private operator fun SubcategoryUsage.plus(other: SubcategoryUsage) =
        SubcategoryUsage(transactions + other.transactions, merchants + other.merchants, rules + other.rules)
}
