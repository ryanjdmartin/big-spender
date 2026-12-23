package com.publabs.bigspender.domain.categorize

import com.publabs.bigspender.data.entity.StagedTransaction
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.MappingSource
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.data.repo.AccountRepository
import com.publabs.bigspender.data.repo.CategoryRepository
import com.publabs.bigspender.data.repo.CategoryRuleRepository
import com.publabs.bigspender.data.repo.MerchantMappingRepository
import com.publabs.bigspender.data.repo.TransactionRepository
import com.publabs.bigspender.ai.AiNotConfiguredException
import kotlinx.coroutines.CancellationException

/** One thing to categorise offline (merchant index, then rules). */
data class CategorizationRequest(
    val id: String,
    val rawDescription: String,
    val normalizedMerchant: String,
    val direction: Direction,
    val accountId: String?,
)

/** A Claude answer that was too unsure to apply; shown so the user can accept it by hand. */
data class AiSuggestion(
    /** Transactions (or staged rows) the suggestion is for: all share one merchant. */
    val itemIds: List<String>,
    val subcategoryId: String,
    val confidence: Float,
    val reason: String? = null,
)

data class CategorizeAllResult(
    /** Uncategorised transactions looked at. */
    val examined: Int,
    val byIndex: Int,
    val byRule: Int,
    val byAi: Int,
    val stillUncategorized: Int,
    /** AI answers under [CategorizationEngine.AI_CONFIDENCE_THRESHOLD]: not applied, not learned. */
    val lowConfidence: List<AiSuggestion> = emptyList(),
    /** False when AI was not asked for, has no API key, or there was nothing left to ask. */
    val aiUsed: Boolean = false,
    /** Message of the network / API failure, if the AI step failed (earlier steps still applied). */
    val aiError: String? = null,
)

data class ManualCategoryResult(
    val transaction: Transaction,
    /** Other uncategorised transactions of the same merchant that received the same category. */
    val alsoCategorized: List<Transaction>,
)

/**
 * Applies the categorisation order to staged rows and to stored transactions.
 * It only ever fills in rows that have no category: a MANUAL choice is never overwritten, and an
 * INDEX / RULE / AI result that is already on a transaction is left alone as well.
 */
class CategorizationService(
    private val transactions: TransactionRepository,
    private val merchantMappings: MerchantMappingRepository,
    private val categoryRules: CategoryRuleRepository,
    private val categories: CategoryRepository,
    private val accounts: AccountRepository,
    /** Read on every use, because `AppContainer.ai` is swapped when a key is configured. */
    private val aiCategorizer: () -> AiCategorizer,
) {

    /** Steps 2-3 for a batch of descriptions. Ids without an entry could not be categorised offline. */
    suspend fun decide(requests: List<CategorizationRequest>): Map<String, CategoryDecision> {
        if (requests.isEmpty()) return emptyMap()
        val rules = categoryRules.getEnabled()
        val mappings = merchantMappings.lookupAll(requests.map { it.normalizedMerchant }.filter { it.isNotBlank() })
        val out = HashMap<String, CategoryDecision>()
        for (r in requests) {
            val decision = CategorizationEngine.decide(
                r.rawDescription, r.direction, r.accountId, mappings[r.normalizedMerchant], rules,
            )
            if (decision != null) out[r.id] = decision
        }
        return out
    }

    suspend fun decide(request: CategorizationRequest): CategoryDecision? = decide(listOf(request))[request.id]

    /**
     * Fills in `suggestedSubcategoryId` / `suggestionSource` / `suggestionConfidence` on staged rows
     * from the index and the rules. Rows categorised in review (MANUAL) or by the file (FILE) are kept.
     * Nothing is written; the caller stores the returned rows.
     */
    suspend fun suggestForStaged(rows: List<StagedTransaction>): List<StagedTransaction> {
        val open = rows.filter { !it.isChosen() }
        val decisions = decide(open.map { it.toRequest() })
        return rows.map { row ->
            if (row.isChosen()) return@map row
            val d = decisions[row.id]
            when {
                d != null -> row.copy(
                    suggestedSubcategoryId = d.subcategoryId,
                    suggestionSource = d.source,
                    suggestionConfidence = d.confidence,
                )
                // Keep an earlier (possibly low-confidence) AI suggestion rather than wiping it.
                row.suggestionSource == CategorySource.AI -> row
                else -> row.copy(
                    suggestedSubcategoryId = null,
                    suggestionSource = CategorySource.NONE,
                    suggestionConfidence = null,
                )
            }
        }
    }

    /**
     * Asks Claude about the staged rows that still have no suggestion. Answers at or above the
     * threshold are also cached in the merchant index (as AI). Answers below it stay on the row as
     * a visible suggestion (`suggestionSource == AI` with a low `suggestionConfidence`); commit
     * does not apply those. Returns the rows unchanged when AI is not configured or fails.
     */
    suspend fun aiSuggestForStaged(rows: List<StagedTransaction>): List<StagedTransaction> {
        val open = rows.filter { it.suggestedSubcategoryId == null && it.suggestionSource == CategorySource.NONE }
        if (open.isEmpty()) return rows
        val accountNames = accounts.getAll(includeArchived = true).associate { it.id to it.name }
        val groups = open.groupBy { groupKey(it.normalizedMerchant, it.rawDescription, it.direction) }
        val items = groups.values.map { members ->
            val first = members.first()
            UncategorizedItem(
                id = first.id,
                rawDescription = first.rawDescription,
                merchant = first.merchant,
                normalizedMerchant = first.normalizedMerchant,
                amountCents = first.amountCents,
                direction = first.direction,
                date = first.date,
                accountName = first.accountId?.let(accountNames::get),
            )
        }
        val answers = try {
            askAi(items)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return rows
        }
        val byRow = HashMap<String, AiCategoryResult>()
        for (members in groups.values) {
            val answer = answers[members.first().id] ?: continue
            members.forEach { byRow[it.id] = answer }
            if (answer.confidence >= CategorizationEngine.AI_CONFIDENCE_THRESHOLD) {
                merchantMappings.learn(
                    members.first().normalizedMerchant, answer.subcategoryId!!, MappingSource.AI, answer.confidence,
                )
            }
        }
        return rows.map { row ->
            val answer = byRow[row.id] ?: return@map row
            row.copy(
                suggestedSubcategoryId = answer.subcategoryId,
                suggestionSource = CategorySource.AI,
                suggestionConfidence = answer.confidence,
            )
        }
    }

    /**
     * "Categorise everything": runs the index and the rules over every uncategorised, unsplit
     * transaction, then (with [useAi]) sends what is left to Claude. Safe to call repeatedly.
     */
    suspend fun categorizeAll(useAi: Boolean = true): CategorizeAllResult {
        val open = transactions.query(TransactionFilter(uncategorizedOnly = true, limit = Int.MAX_VALUE))
        if (open.isEmpty()) return CategorizeAllResult(0, 0, 0, 0, 0)
        val decisions = decide(open.map { it.toRequest() })
        var byIndex = 0
        var byRule = 0
        var byAi = 0
        val indexHits = HashMap<String, Int>()
        val left = ArrayList<Transaction>()
        for (t in open) {
            val d = decisions[t.id]
            if (d == null) {
                left += t
                continue
            }
            transactions.setCategory(t.id, d.subcategoryId, d.source, d.confidence, learn = false)
            when (d.source) {
                CategorySource.INDEX -> {
                    byIndex++
                    indexHits.merge(t.normalizedMerchant, 1, Int::plus)
                }
                CategorySource.RULE -> byRule++
                else -> byAi++
            }
        }
        indexHits.forEach { (merchant, count) -> merchantMappings.recordHit(merchant, count) }

        var aiUsed = false
        var aiError: String? = null
        val lowConfidence = ArrayList<AiSuggestion>()
        var stillOpen = left.size
        if (useAi && left.isNotEmpty()) {
            val accountNames = accounts.getAll(includeArchived = true).associate { it.id to it.name }
            val groups = left.groupBy { groupKey(it.normalizedMerchant, it.rawDescription, it.direction) }
            val items = groups.values.map { members ->
                val first = members.first()
                UncategorizedItem(
                    id = first.id,
                    rawDescription = first.rawDescription,
                    merchant = first.merchant,
                    normalizedMerchant = first.normalizedMerchant,
                    amountCents = first.amountCents,
                    direction = first.direction,
                    date = first.date,
                    accountName = accountNames[first.accountId],
                )
            }
            try {
                val answers = askAi(items)
                aiUsed = true
                for (members in groups.values) {
                    val answer = answers[members.first().id] ?: continue
                    val subcategoryId = answer.subcategoryId ?: continue
                    if (answer.confidence < CategorizationEngine.AI_CONFIDENCE_THRESHOLD) {
                        lowConfidence += AiSuggestion(members.map { it.id }, subcategoryId, answer.confidence, answer.reason)
                        continue
                    }
                    merchantMappings.learn(members.first().normalizedMerchant, subcategoryId, MappingSource.AI, answer.confidence)
                    for (t in members) {
                        // Re-check: the user may have categorised it while the request was in flight.
                        val current = transactions.get(t.id) ?: continue
                        if (current.subcategoryId != null) continue
                        transactions.setCategory(t.id, subcategoryId, CategorySource.AI, answer.confidence, learn = false)
                        byAi++
                        stillOpen--
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isNotConfigured(e)) aiError = e.message ?: e.javaClass.simpleName
            }
        }
        return CategorizeAllResult(
            examined = open.size,
            byIndex = byIndex,
            byRule = byRule,
            byAi = byAi,
            stillUncategorized = stillOpen,
            lowConfidence = lowConfidence,
            aiUsed = aiUsed,
            aiError = aiError,
        )
    }

    /**
     * The user picked a category by hand: stores it as MANUAL, teaches the merchant index, and
     * (with [applyToSameMerchant]) gives the same category, as INDEX, to the other transactions of
     * that merchant that are uncategorised or were categorised automatically (index, rule, Claude);
     * ones filed by hand keep their category. Passing null clears the category and teaches nothing.
     * With [teach] false only this transaction changes: a one-off (a gift bought at a shop that is
     * usually for yourself) that must not become what the merchant means. If the merchant had been
     * taught this very category by hand, that lesson is taken back: the index entry is deleted and
     * the merchant's other transactions that got the category from it are uncategorised again.
     * Returns null when the transaction does not exist.
     */
    suspend fun setManualCategory(
        transactionId: String,
        subcategoryId: String?,
        applyToSameMerchant: Boolean = true,
        teach: Boolean = true,
    ): ManualCategoryResult? {
        val updated = transactions.setCategory(transactionId, subcategoryId, CategorySource.MANUAL, learn = teach)
            ?: return null
        if (!teach && subcategoryId != null) unteach(updated.normalizedMerchant, subcategoryId)
        val others = if (subcategoryId != null && applyToSameMerchant && teach) {
            applyMappingToUncategorized(updated.normalizedMerchant, refileAutomatic = true).filter { it.id != updated.id }
        } else {
            emptyList()
        }
        return ManualCategoryResult(updated, others)
    }

    /**
     * Gives transactions the name the current [MerchantNormalizer] produces for a processor-code
     * descriptor ("PayPal TFSAR8UJ") where an earlier build stored the processor or the code alone.
     * Names edited by hand are something else and are left. Returns how many rows changed.
     */
    suspend fun renameProcessorCodeMerchants(): Int {
        var changed = 0
        transactions.query(TransactionFilter(limit = Int.MAX_VALUE)).forEach { t ->
            val now = MerchantNormalizer.processorCode(t.rawDescription) ?: return@forEach
            if (t.normalizedMerchant == now.key) return@forEach
            if (t.normalizedMerchant !in MerchantNormalizer.staleProcessorKeys(now)) return@forEach
            transactions.update(t.id) { it.copy(merchant = now.display, normalizedMerchant = now.key) }
            changed++
        }
        return changed
    }

    private suspend fun unteach(normalizedMerchant: String, subcategoryId: String) {
        if (normalizedMerchant.isBlank()) return
        val mapping = merchantMappings.lookup(normalizedMerchant) ?: return
        if (mapping.source != MappingSource.MANUAL || mapping.subcategoryId != subcategoryId) return
        merchantMappings.delete(mapping.id)
        transactions.query(TransactionFilter(subcategoryId = subcategoryId, limit = Int.MAX_VALUE))
            .filter { it.normalizedMerchant == normalizedMerchant && it.categorySource == CategorySource.INDEX }
            .forEach { transactions.setCategory(it.id, null, CategorySource.NONE) }
    }

    /**
     * Applies the merchant-index entry for [normalizedMerchant] to that merchant's uncategorised,
     * unsplit transactions. With [refileAutomatic] (the user has just taught the merchant) it also
     * moves the merchant's transactions that an earlier lesson, a rule or Claude filed elsewhere;
     * a category chosen by hand or read from a file stays. Returns the transactions it changed.
     */
    suspend fun applyMappingToUncategorized(normalizedMerchant: String, refileAutomatic: Boolean = false): List<Transaction> {
        if (normalizedMerchant.isBlank()) return emptyList()
        val mapping = merchantMappings.lookup(normalizedMerchant) ?: return emptyList()
        val source = if (mapping.source == MappingSource.MANUAL) CategorySource.INDEX else CategorySource.AI
        val confidence = if (mapping.source == MappingSource.MANUAL) {
            CategorizationEngine.INDEX_CONFIDENCE
        } else {
            mapping.confidence ?: CategorizationEngine.AI_CONFIDENCE_THRESHOLD
        }
        if (source == CategorySource.AI && confidence < CategorizationEngine.AI_CONFIDENCE_THRESHOLD) return emptyList()
        val open = transactions.query(TransactionFilter(uncategorizedOnly = true, limit = Int.MAX_VALUE))
            .filter { it.normalizedMerchant == normalizedMerchant }
        val automatic = if (!refileAutomatic || mapping.source != MappingSource.MANUAL) {
            emptyList()
        } else {
            transactions.query(TransactionFilter(limit = Int.MAX_VALUE)).filter {
                it.normalizedMerchant == normalizedMerchant && it.subcategoryId != null && it.subcategoryId != mapping.subcategoryId &&
                    it.categorySource in AUTOMATIC && transactions.getSplits(it.id).isEmpty()
            }
        }
        val targets = open + automatic
        val changed = targets.mapNotNull {
            transactions.setCategory(it.id, mapping.subcategoryId, source, confidence, learn = false)
        }
        if (changed.isNotEmpty()) merchantMappings.recordHit(normalizedMerchant, changed.size)
        return changed
    }

    /** The subcategories offered to Claude (archived ones left out). */
    suspend fun categoryOptions(): List<CategoryOption> = categories.getTree().flatMap { node ->
        node.subcategories.map { CategoryOption(it.id, node.category.name, it.name, node.category.kind) }
    }

    /** Valid answers by item id: a subcategory that was actually offered. Throws on API failure. */
    private suspend fun askAi(items: List<UncategorizedItem>): Map<String, AiCategoryResult> {
        if (items.isEmpty()) return emptyMap()
        val options = categoryOptions()
        if (options.isEmpty()) return emptyMap()
        val offered = options.mapTo(HashSet()) { it.subcategoryId }
        val categorizer = aiCategorizer()
        val out = HashMap<String, AiCategoryResult>()
        for (chunk in items.chunked(AI_BATCH_SIZE)) {
            for (answer in categorizer.categorize(chunk, options)) {
                if (answer.subcategoryId != null && answer.subcategoryId in offered) out[answer.itemId] = answer
            }
        }
        return out
    }

    private fun isNotConfigured(e: Exception): Boolean = e is AiNotConfiguredException

    private fun groupKey(normalizedMerchant: String, rawDescription: String, direction: Direction): String =
        "${normalizedMerchant.ifBlank { rawDescription.trim().lowercase() }}|$direction"

    private fun StagedTransaction.isChosen() =
        suggestionSource == CategorySource.MANUAL || suggestionSource == CategorySource.FILE

    private fun StagedTransaction.toRequest() =
        CategorizationRequest(id, rawDescription, normalizedMerchant, direction, accountId)

    private fun Transaction.toRequest() =
        CategorizationRequest(id, rawDescription, normalizedMerchant, direction, accountId)

    companion object {
        private val AUTOMATIC = setOf(CategorySource.INDEX, CategorySource.RULE, CategorySource.AI)
        /** Merchants per Claude request. */
        const val AI_BATCH_SIZE = 40
    }
}
