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

    /** The merchant mapping, if there is one, of the merchant that a transaction is from. */
    @Query(
        "SELECT m.id FROM merchant_mappings m JOIN transactions t ON t.normalizedMerchant = m.normalizedMerchant " +
            "WHERE t.id = :transactionId",
    )
    suspend fun mappingOf(transactionId: String): String?

    /** Physically removes a merchant mapping, unless a live transaction here is from that merchant. */
    @Query(
        "DELETE FROM merchant_mappings WHERE id = :id AND NOT EXISTS (SELECT 1 FROM transactions t " +
            "WHERE t.deleted = 0 AND t.normalizedMerchant = merchant_mappings.normalizedMerchant)",
    )
    suspend fun purgeMapping(id: String)

    @Query("DELETE FROM reconciliation_links WHERE id = :id")
    suspend fun purgeLink(id: String)

    /**
     * Physically removes a transaction and its splits (tombstoned ones too), and the merchant
     * [mapping] if nothing else here is from that merchant.
     */
    @Transaction
    suspend fun purgeTransaction(id: String, mapping: String?) {
        purgeSplitsOf(id)
        purgeTransactionRow(id)
        if (mapping != null) purgeMapping(mapping)
    }

    /** Queues every split of a transaction (tombstones included) for the next push. */
    @Query("UPDATE transaction_splits SET dirty = 1 WHERE transactionId = :transactionId")
    suspend fun markSplitsDirtyOf(transactionId: String)

    @Query("UPDATE transaction_splits SET dirty = 1 WHERE id = :id")
    suspend fun markSplitDirty(id: String)

    /**
     * Merchant mappings, tombstones included, whose merchant is only on secret gifts of [uid]. A
     * gift that was deleted still counts: deleting it must not bring the name out.
     */
    @Query(
        "SELECT m.id FROM merchant_mappings m WHERE m.normalizedMerchant IN " +
            "(SELECT normalizedMerchant FROM transactions WHERE secretOwnerUid = :uid) " +
            "AND NOT EXISTS (SELECT 1 FROM transactions t WHERE t.deleted = 0 " +
            "AND t.normalizedMerchant = m.normalizedMerchant AND (t.secretOwnerUid IS NULL OR t.secretOwnerUid != :uid))",
    )
    suspend fun mappingsOfSecrets(uid: String): List<String>

    /** Unsent merchant mappings that no live transaction in the open is from, while [uid] hides anything. */
    @Query(
        "SELECT m.id FROM merchant_mappings m WHERE m.dirty = 1 " +
            "AND EXISTS (SELECT 1 FROM transactions WHERE secretOwnerUid = :uid) " +
            "AND NOT EXISTS (SELECT 1 FROM transactions t WHERE t.deleted = 0 " +
            "AND t.normalizedMerchant = m.normalizedMerchant AND (t.secretOwnerUid IS NULL OR t.secretOwnerUid != :uid))",
    )
    suspend fun unplacedMappings(uid: String): List<String>

    /** Links, tombstones included, with a secret gift of [uid] (deleted or not) among their transactions. */
    @Query(
        "SELECT DISTINCT l.id FROM transactions t CROSS JOIN reconciliation_links l " +
            "WHERE t.secretOwnerUid = :uid AND instr(l.transactionIds, '\"' || t.id || '\"') > 0",
    )
    suspend fun linksOfSecrets(uid: String): List<String>

    @Query("UPDATE merchant_mappings SET dirty = 1 WHERE dirty = 0 AND id IN (:ids)")
    suspend fun markMappingsDirty(ids: List<String>)

    @Query("UPDATE reconciliation_links SET dirty = 1 WHERE dirty = 0 AND id IN (:ids)")
    suspend fun markLinksDirty(ids: List<String>)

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
