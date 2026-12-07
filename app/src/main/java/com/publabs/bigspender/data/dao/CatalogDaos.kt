package com.publabs.bigspender.data.dao

import androidx.room.Dao
import androidx.room.Query
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.entity.Category
import com.publabs.bigspender.data.entity.CategoryRule
import com.publabs.bigspender.data.entity.ExclusionRule
import com.publabs.bigspender.data.entity.HouseholdSettings
import com.publabs.bigspender.data.entity.MerchantMapping
import com.publabs.bigspender.data.entity.Subcategory
import com.publabs.bigspender.data.model.CategoryKind
import kotlinx.coroutines.flow.Flow

@Dao
interface AccountDao : SyncedDao<Account> {
    @Query("SELECT * FROM accounts WHERE deleted = 0 AND (:includeArchived OR archived = 0) ORDER BY sortOrder, name")
    fun observeAll(includeArchived: Boolean): Flow<List<Account>>

    @Query("SELECT * FROM accounts WHERE deleted = 0 AND (:includeArchived OR archived = 0) ORDER BY sortOrder, name")
    suspend fun getAll(includeArchived: Boolean): List<Account>

    @Query("SELECT * FROM accounts WHERE id = :id AND deleted = 0")
    suspend fun get(id: String): Account?

    @Query("SELECT * FROM accounts WHERE id = :id AND deleted = 0")
    fun observe(id: String): Flow<Account?>

    @Query("SELECT * FROM accounts WHERE deleted = 0 AND archived = 0 AND notificationPackage = :packageName ORDER BY sortOrder")
    suspend fun findByNotificationPackage(packageName: String): List<Account>

    @Query("SELECT * FROM accounts WHERE id = :id")
    override suspend fun getRaw(id: String): Account?

    @Query("SELECT * FROM accounts WHERE dirty = 1")
    override suspend fun getDirty(): List<Account>

    @Query("UPDATE accounts SET dirty = 0 WHERE id = :id AND updatedAt = :updatedAt AND fieldClocks = :fieldClocks")
    override suspend fun markClean(id: String, updatedAt: Long, fieldClocks: String)

    @Query("SELECT COUNT(*) FROM accounts")
    override suspend fun countAll(): Int
}

@Dao
interface CategoryDao : SyncedDao<Category> {
    @Query("SELECT * FROM categories WHERE deleted = 0 AND (:includeArchived OR archived = 0) ORDER BY kind, sortOrder, name")
    fun observeAll(includeArchived: Boolean): Flow<List<Category>>

    @Query("SELECT * FROM categories WHERE deleted = 0 AND (:includeArchived OR archived = 0) ORDER BY kind, sortOrder, name")
    suspend fun getAll(includeArchived: Boolean): List<Category>

    @Query("SELECT * FROM categories WHERE deleted = 0 AND kind = :kind AND (:includeArchived OR archived = 0) ORDER BY sortOrder, name")
    fun observeByKind(kind: CategoryKind, includeArchived: Boolean): Flow<List<Category>>

    @Query("SELECT * FROM categories WHERE id = :id AND deleted = 0")
    suspend fun get(id: String): Category?

    @Query("SELECT * FROM categories WHERE id = :id")
    override suspend fun getRaw(id: String): Category?

    @Query("SELECT * FROM categories WHERE dirty = 1")
    override suspend fun getDirty(): List<Category>

    @Query("UPDATE categories SET dirty = 0 WHERE id = :id AND updatedAt = :updatedAt AND fieldClocks = :fieldClocks")
    override suspend fun markClean(id: String, updatedAt: Long, fieldClocks: String)

    @Query("SELECT COUNT(*) FROM categories")
    override suspend fun countAll(): Int
}

@Dao
interface SubcategoryDao : SyncedDao<Subcategory> {
    @Query("SELECT * FROM subcategories WHERE deleted = 0 AND (:includeArchived OR archived = 0) ORDER BY categoryId, sortOrder, name")
    fun observeAll(includeArchived: Boolean): Flow<List<Subcategory>>

    @Query("SELECT * FROM subcategories WHERE deleted = 0 AND (:includeArchived OR archived = 0) ORDER BY categoryId, sortOrder, name")
    suspend fun getAll(includeArchived: Boolean): List<Subcategory>

    @Query("SELECT * FROM subcategories WHERE deleted = 0 AND categoryId = :categoryId AND (:includeArchived OR archived = 0) ORDER BY sortOrder, name")
    fun observeByCategory(categoryId: String, includeArchived: Boolean): Flow<List<Subcategory>>

    @Query("SELECT * FROM subcategories WHERE deleted = 0 AND categoryId = :categoryId ORDER BY sortOrder, name")
    suspend fun getByCategory(categoryId: String): List<Subcategory>

    @Query("SELECT * FROM subcategories WHERE id = :id AND deleted = 0")
    suspend fun get(id: String): Subcategory?

    @Query("SELECT * FROM subcategories WHERE id = :id")
    override suspend fun getRaw(id: String): Subcategory?

    @Query("SELECT * FROM subcategories WHERE dirty = 1")
    override suspend fun getDirty(): List<Subcategory>

    @Query("UPDATE subcategories SET dirty = 0 WHERE id = :id AND updatedAt = :updatedAt AND fieldClocks = :fieldClocks")
    override suspend fun markClean(id: String, updatedAt: Long, fieldClocks: String)

    @Query("SELECT COUNT(*) FROM subcategories")
    override suspend fun countAll(): Int
}

@Dao
interface MerchantMappingDao : SyncedDao<MerchantMapping> {
    @Query("SELECT * FROM merchant_mappings WHERE deleted = 0 ORDER BY normalizedMerchant")
    fun observeAll(): Flow<List<MerchantMapping>>

    @Query("SELECT * FROM merchant_mappings WHERE deleted = 0")
    suspend fun getAll(): List<MerchantMapping>

    @Query("SELECT * FROM merchant_mappings WHERE deleted = 0 AND normalizedMerchant = :normalizedMerchant")
    suspend fun getByMerchant(normalizedMerchant: String): MerchantMapping?

    @Query("SELECT * FROM merchant_mappings WHERE deleted = 0 AND normalizedMerchant IN (:normalizedMerchants)")
    suspend fun getByMerchants(normalizedMerchants: List<String>): List<MerchantMapping>

    @Query("SELECT * FROM merchant_mappings WHERE id = :id AND deleted = 0")
    suspend fun get(id: String): MerchantMapping?

    @Query("SELECT * FROM merchant_mappings WHERE id = :id")
    override suspend fun getRaw(id: String): MerchantMapping?

    @Query("SELECT * FROM merchant_mappings WHERE dirty = 1")
    override suspend fun getDirty(): List<MerchantMapping>

    @Query("UPDATE merchant_mappings SET dirty = 0 WHERE id = :id AND updatedAt = :updatedAt AND fieldClocks = :fieldClocks")
    override suspend fun markClean(id: String, updatedAt: Long, fieldClocks: String)

    @Query("SELECT COUNT(*) FROM merchant_mappings")
    override suspend fun countAll(): Int
}

@Dao
interface CategoryRuleDao : SyncedDao<CategoryRule> {
    @Query("SELECT * FROM category_rules WHERE deleted = 0 ORDER BY priority DESC, LENGTH(pattern) DESC, pattern")
    fun observeAll(): Flow<List<CategoryRule>>

    /** Enabled rules in evaluation order: highest priority first, then longest pattern. */
    @Query("SELECT * FROM category_rules WHERE deleted = 0 AND enabled = 1 ORDER BY priority DESC, LENGTH(pattern) DESC, pattern")
    suspend fun getEnabled(): List<CategoryRule>

    @Query("SELECT * FROM category_rules WHERE id = :id AND deleted = 0")
    suspend fun get(id: String): CategoryRule?

    @Query("SELECT * FROM category_rules WHERE id = :id")
    override suspend fun getRaw(id: String): CategoryRule?

    @Query("SELECT * FROM category_rules WHERE dirty = 1")
    override suspend fun getDirty(): List<CategoryRule>

    @Query("UPDATE category_rules SET dirty = 0 WHERE id = :id AND updatedAt = :updatedAt AND fieldClocks = :fieldClocks")
    override suspend fun markClean(id: String, updatedAt: Long, fieldClocks: String)

    @Query("SELECT COUNT(*) FROM category_rules")
    override suspend fun countAll(): Int
}

@Dao
interface ExclusionRuleDao : SyncedDao<ExclusionRule> {
    @Query("SELECT * FROM exclusion_rules WHERE deleted = 0 ORDER BY pattern")
    fun observeAll(): Flow<List<ExclusionRule>>

    @Query("SELECT * FROM exclusion_rules WHERE deleted = 0 AND enabled = 1 ORDER BY pattern")
    suspend fun getEnabled(): List<ExclusionRule>

    @Query("SELECT * FROM exclusion_rules WHERE id = :id AND deleted = 0")
    suspend fun get(id: String): ExclusionRule?

    @Query("SELECT * FROM exclusion_rules WHERE id = :id")
    override suspend fun getRaw(id: String): ExclusionRule?

    @Query("SELECT * FROM exclusion_rules WHERE dirty = 1")
    override suspend fun getDirty(): List<ExclusionRule>

    @Query("UPDATE exclusion_rules SET dirty = 0 WHERE id = :id AND updatedAt = :updatedAt AND fieldClocks = :fieldClocks")
    override suspend fun markClean(id: String, updatedAt: Long, fieldClocks: String)

    @Query("SELECT COUNT(*) FROM exclusion_rules")
    override suspend fun countAll(): Int
}

@Dao
interface HouseholdSettingsDao : SyncedDao<HouseholdSettings> {
    @Query("SELECT * FROM household_settings WHERE id = 'settings' AND deleted = 0")
    fun observe(): Flow<HouseholdSettings?>

    @Query("SELECT * FROM household_settings WHERE id = 'settings' AND deleted = 0")
    suspend fun get(): HouseholdSettings?

    @Query("SELECT * FROM household_settings WHERE id = :id")
    override suspend fun getRaw(id: String): HouseholdSettings?

    @Query("SELECT * FROM household_settings WHERE dirty = 1")
    override suspend fun getDirty(): List<HouseholdSettings>

    @Query("UPDATE household_settings SET dirty = 0 WHERE id = :id AND updatedAt = :updatedAt AND fieldClocks = :fieldClocks")
    override suspend fun markClean(id: String, updatedAt: Long, fieldClocks: String)

    @Query("SELECT COUNT(*) FROM household_settings")
    override suspend fun countAll(): Int
}
