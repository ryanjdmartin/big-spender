package com.publabs.bigspender.data.repo

import com.publabs.bigspender.data.dao.AccountDao
import com.publabs.bigspender.data.dao.CategoryDao
import com.publabs.bigspender.data.dao.CategoryRuleDao
import com.publabs.bigspender.data.dao.ExclusionRuleDao
import com.publabs.bigspender.data.dao.HouseholdSettingsDao
import com.publabs.bigspender.data.dao.MerchantMappingDao
import com.publabs.bigspender.data.dao.SubcategoryDao
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.entity.Category
import com.publabs.bigspender.data.entity.CategoryRule
import com.publabs.bigspender.data.entity.ExclusionRule
import com.publabs.bigspender.data.entity.HouseholdSettings
import com.publabs.bigspender.data.entity.MerchantMapping
import com.publabs.bigspender.data.entity.Subcategory
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.MappingSource
import com.publabs.bigspender.domain.sync.FieldClocks
import com.publabs.bigspender.domain.sync.HlcClock
import com.publabs.bigspender.domain.sync.SyncMeta
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

class AccountRepository(
    private val dao: AccountDao,
    clock: HlcClock,
    tx: TransactionRunner,
) : SyncedRepository<Account>("accounts", Account.serializer(), dao, clock, tx) {
    fun observeAll(includeArchived: Boolean = false): Flow<List<Account>> = dao.observeAll(includeArchived)
    fun observe(id: String): Flow<Account?> = dao.observe(id)
    suspend fun getAll(includeArchived: Boolean = false): List<Account> = dao.getAll(includeArchived)
    suspend fun get(id: String): Account? = dao.get(id)

    /** Accounts whose bank app has this package name (several accounts can share one bank app). */
    suspend fun findByNotificationPackage(packageName: String): List<Account> =
        dao.findByNotificationPackage(packageName)
}

/** A category with its subcategories, in display order. */
data class CategoryWithSubcategories(val category: Category, val subcategories: List<Subcategory>)

class CategoryRepository(
    private val dao: CategoryDao,
    private val subcategoryDao: SubcategoryDao,
    clock: HlcClock,
    tx: TransactionRunner,
) : SyncedRepository<Category>("categories", Category.serializer(), dao, clock, tx) {
    fun observeAll(includeArchived: Boolean = false): Flow<List<Category>> = dao.observeAll(includeArchived)
    fun observeByKind(kind: CategoryKind, includeArchived: Boolean = false): Flow<List<Category>> =
        dao.observeByKind(kind, includeArchived)
    suspend fun getAll(includeArchived: Boolean = false): List<Category> = dao.getAll(includeArchived)
    suspend fun get(id: String): Category? = dao.get(id)

    /** The whole two-level tree (expense categories first), for pickers and the budget screen. */
    fun observeTree(includeArchived: Boolean = false): Flow<List<CategoryWithSubcategories>> =
        combine(dao.observeAll(includeArchived), subcategoryDao.observeAll(includeArchived)) { cats, subs ->
            buildTree(cats, subs)
        }

    suspend fun getTree(includeArchived: Boolean = false): List<CategoryWithSubcategories> =
        buildTree(dao.getAll(includeArchived), subcategoryDao.getAll(includeArchived))

    private fun buildTree(cats: List<Category>, subs: List<Subcategory>): List<CategoryWithSubcategories> {
        val byCategory = subs.groupBy { it.categoryId }
        return cats.map { CategoryWithSubcategories(it, byCategory[it.id].orEmpty()) }
    }
}

class SubcategoryRepository(
    private val dao: SubcategoryDao,
    clock: HlcClock,
    tx: TransactionRunner,
) : SyncedRepository<Subcategory>("subcategories", Subcategory.serializer(), dao, clock, tx) {
    fun observeAll(includeArchived: Boolean = false): Flow<List<Subcategory>> = dao.observeAll(includeArchived)
    fun observeByCategory(categoryId: String, includeArchived: Boolean = false): Flow<List<Subcategory>> =
        dao.observeByCategory(categoryId, includeArchived)
    suspend fun getAll(includeArchived: Boolean = false): List<Subcategory> = dao.getAll(includeArchived)
    suspend fun getByCategory(categoryId: String): List<Subcategory> = dao.getByCategory(categoryId)
    suspend fun get(id: String): Subcategory? = dao.get(id)

    suspend fun setBudget(id: String, monthlyBudgetCents: Long?): Subcategory? =
        update(id) { it.copy(monthlyBudgetCents = monthlyBudgetCents) }
}

/** The learned merchant index (normalised merchant key -> subcategory). */
class MerchantMappingRepository(
    private val dao: MerchantMappingDao,
    clock: HlcClock,
    tx: TransactionRunner,
) : SyncedRepository<MerchantMapping>("merchant_mappings", MerchantMapping.serializer(), dao, clock, tx) {
    fun observeAll(): Flow<List<MerchantMapping>> = dao.observeAll()
    suspend fun getAll(): List<MerchantMapping> = dao.getAll()
    suspend fun get(id: String): MerchantMapping? = dao.get(id)
    suspend fun lookup(normalizedMerchant: String): MerchantMapping? = dao.getByMerchant(normalizedMerchant)

    suspend fun lookupAll(normalizedMerchants: Collection<String>): Map<String, MerchantMapping> =
        normalizedMerchants.distinct().chunked(500)
            .flatMap { dao.getByMerchants(it) }
            .associateBy { it.normalizedMerchant }

    /**
     * Records that [normalizedMerchant] belongs to [subcategoryId].
     * A MANUAL entry always replaces what is there; an AI entry never replaces a MANUAL one
     * (the existing mapping is returned unchanged in that case). Blank keys are ignored.
     */
    suspend fun learn(
        normalizedMerchant: String,
        subcategoryId: String,
        source: MappingSource,
        confidence: Float? = null,
    ): MerchantMapping? {
        if (normalizedMerchant.isBlank()) return null
        return tx.run {
            val id = MerchantMapping.idFor(normalizedMerchant)
            val existing = getRaw(id)
            if (existing != null && !existing.deleted &&
                existing.source == MappingSource.MANUAL && source == MappingSource.AI
            ) {
                return@run existing
            }
            upsert(
                MerchantMapping(
                    id = id,
                    normalizedMerchant = normalizedMerchant,
                    subcategoryId = subcategoryId,
                    source = source,
                    confidence = confidence,
                    hitCount = existing?.takeUnless { it.deleted }?.hitCount ?: 0,
                ),
            )
        }
    }

    /** Bumps the usage counter after the index categorised [count] transactions. */
    suspend fun recordHit(normalizedMerchant: String, count: Int = 1): MerchantMapping? =
        update(MerchantMapping.idFor(normalizedMerchant)) { it.copy(hitCount = it.hitCount + count) }

    suspend fun forget(normalizedMerchant: String): Boolean = delete(MerchantMapping.idFor(normalizedMerchant))
}

class CategoryRuleRepository(
    private val dao: CategoryRuleDao,
    clock: HlcClock,
    tx: TransactionRunner,
) : SyncedRepository<CategoryRule>("category_rules", CategoryRule.serializer(), dao, clock, tx) {
    fun observeAll(): Flow<List<CategoryRule>> = dao.observeAll()
    suspend fun get(id: String): CategoryRule? = dao.get(id)

    /** Enabled rules in evaluation order (highest priority, then longest pattern, first). */
    suspend fun getEnabled(): List<CategoryRule> = dao.getEnabled()
}

class ExclusionRuleRepository(
    private val dao: ExclusionRuleDao,
    clock: HlcClock,
    tx: TransactionRunner,
) : SyncedRepository<ExclusionRule>("exclusion_rules", ExclusionRule.serializer(), dao, clock, tx) {
    fun observeAll(): Flow<List<ExclusionRule>> = dao.observeAll()
    suspend fun get(id: String): ExclusionRule? = dao.get(id)
    suspend fun getEnabled(): List<ExclusionRule> = dao.getEnabled()
}

/** The single household settings row. Reads return defaults until something has been saved. */
class SettingsRepository(
    private val dao: HouseholdSettingsDao,
    clock: HlcClock,
    tx: TransactionRunner,
) : SyncedRepository<HouseholdSettings>("household_settings", HouseholdSettings.serializer(), dao, clock, tx) {
    fun observe(): Flow<HouseholdSettings> = dao.observe().map { it ?: HouseholdSettings() }
    suspend fun get(): HouseholdSettings = dao.get() ?: HouseholdSettings()

    /** A phone that saves something here before it joins the household must not bring blank keys along. */
    override fun unsaved(id: String): HouseholdSettings = HouseholdSettings()

    /**
     * Builds up to 13 did bring them along: their first save gave every field its clock. A field that
     * still has the default value and that clock (`deleted` keeps it, nothing else ever sets it) is
     * one nobody chose.
     */
    override suspend fun beforeJoining(): Unit = tx.run {
        val row = getRaw(HouseholdSettings.ID) ?: return@run
        val clocks = FieldClocks.parse(row.fieldClocks)
        val firstSave = clocks[SyncMeta.DELETED] ?: return@run
        val fields = codec.dataFields(row)
        val defaults = codec.dataFields(HouseholdSettings())
        val chosen = clocks.filterNot { (field, clock) -> clock == firstSave && fields[field] == defaults[field] }
        dao.upsertAll(listOf(codec.assemble(row.id, fields, chosen, row.updatedAt, dirty = true)))
    }

    /** Read-modify-write of the settings row, creating it on first use. */
    suspend fun save(transform: (HouseholdSettings) -> HouseholdSettings): HouseholdSettings = tx.run {
        val current = dao.get() ?: HouseholdSettings()
        upsert(transform(current).copy(id = HouseholdSettings.ID, deleted = false))
    }

    suspend fun setClaudeApiKey(key: String?): HouseholdSettings =
        save { it.copy(claudeApiKey = key?.trim()?.takeIf(String::isNotEmpty)) }
}
