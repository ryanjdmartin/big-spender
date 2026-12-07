package com.publabs.bigspender.data.dao

import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Upsert

/**
 * Operations every synced table's DAO offers. The "raw" methods see tombstones and are meant for
 * the repositories' sync bookkeeping; app code reads through the filtered queries instead.
 */
interface SyncedDao<T> {
    @Upsert
    suspend fun upsertAll(items: List<T>)

    /** Inserts rows whose id is not present yet; existing rows are left alone. Used by the seeder. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnore(items: List<T>)

    /** The row with this id even if it is a tombstone. */
    suspend fun getRaw(id: String): T?

    /** Rows with unpushed changes, tombstones included. */
    suspend fun getDirty(): List<T>

    /** Clears `dirty` only if the row is still the version that was pushed. */
    suspend fun markClean(id: String, updatedAt: Long, fieldClocks: String)

    /** Number of rows including tombstones (0 means the table has never held data). */
    suspend fun countAll(): Int
}
