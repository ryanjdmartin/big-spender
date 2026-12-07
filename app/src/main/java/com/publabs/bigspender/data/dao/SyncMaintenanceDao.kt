package com.publabs.bigspender.data.dao

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction

/**
 * Local bookkeeping the sync engine needs beyond the generic `SyncStore` hooks. Nothing here stamps
 * field clocks, and the purge methods remove rows physically, so this DAO is for `sync/` only:
 * app code keeps going through the repositories.
 *
 * Purging exists for secret gifts: when the partner hides a transaction, this phone must stop
 * holding it altogether (a tombstone would keep the merchant and amount in the local database).
 */
@Dao
interface SyncMaintenanceDao {
    /** `secretOwnerUid` of a transaction (tombstones included); null when not secret or unknown. */
    @Query("SELECT secretOwnerUid FROM transactions WHERE id = :id")
    suspend fun secretOwnerOf(id: String): String?

    @Query("DELETE FROM transactions WHERE id = :id")
    suspend fun purgeTransactionRow(id: String)

    @Query("DELETE FROM transaction_splits WHERE transactionId = :transactionId")
    suspend fun purgeSplitsOf(transactionId: String)

    @Query("DELETE FROM transaction_splits WHERE id = :id")
    suspend fun purgeSplit(id: String)

    /** Physically removes a transaction and its splits (tombstoned ones too). */
    @Transaction
    suspend fun purgeTransaction(id: String) {
        purgeSplitsOf(id)
        purgeTransactionRow(id)
    }

    /** Queues every split of a transaction (tombstones included) for the next push. */
    @Query("UPDATE transaction_splits SET dirty = 1 WHERE transactionId = :transactionId")
    suspend fun markSplitsDirtyOf(transactionId: String)

    @Query("UPDATE transaction_splits SET dirty = 1 WHERE id = :id")
    suspend fun markSplitDirty(id: String)

    /** Live transactions with this merchant key that are secret gifts of [uid]. */
    @Query(
        "SELECT COUNT(*) FROM transactions WHERE deleted = 0 AND normalizedMerchant = :normalizedMerchant " +
            "AND secretOwnerUid = :uid",
    )
    suspend fun countSecretForMerchant(normalizedMerchant: String, uid: String): Int

    /** Live transactions with this merchant key that are not secret gifts of [uid]. */
    @Query(
        "SELECT COUNT(*) FROM transactions WHERE deleted = 0 AND normalizedMerchant = :normalizedMerchant " +
            "AND (secretOwnerUid IS NULL OR secretOwnerUid != :uid)",
    )
    suspend fun countOpenForMerchant(normalizedMerchant: String, uid: String): Int

    /** How many of [ids] are secret gifts of [uid] (tombstones included). */
    @Query("SELECT COUNT(*) FROM transactions WHERE id IN (:ids) AND secretOwnerUid = :uid")
    suspend fun countSecretAmong(ids: List<String>, uid: String): Int

    // Re-queue everything, for the first sync into a different household than the one the rows
    // were last pushed to. One statement per synced table (table name = SyncStore.collection).

    @Query("UPDATE household_settings SET dirty = 1")
    suspend fun dirtyHouseholdSettings()

    @Query("UPDATE accounts SET dirty = 1")
    suspend fun dirtyAccounts()

    @Query("UPDATE categories SET dirty = 1")
    suspend fun dirtyCategories()

    @Query("UPDATE subcategories SET dirty = 1")
    suspend fun dirtySubcategories()

    @Query("UPDATE category_rules SET dirty = 1")
    suspend fun dirtyCategoryRules()

    @Query("UPDATE exclusion_rules SET dirty = 1")
    suspend fun dirtyExclusionRules()

    @Query("UPDATE merchant_mappings SET dirty = 1")
    suspend fun dirtyMerchantMappings()

    @Query("UPDATE transactions SET dirty = 1")
    suspend fun dirtyTransactions()

    @Query("UPDATE transaction_splits SET dirty = 1")
    suspend fun dirtyTransactionSplits()

    @Query("UPDATE reconciliation_links SET dirty = 1")
    suspend fun dirtyReconciliationLinks()

    @Transaction
    suspend fun markEverythingDirty() {
        dirtyHouseholdSettings()
        dirtyAccounts()
        dirtyCategories()
        dirtySubcategories()
        dirtyCategoryRules()
        dirtyExclusionRules()
        dirtyMerchantMappings()
        dirtyTransactions()
        dirtyTransactionSplits()
        dirtyReconciliationLinks()
    }
}
