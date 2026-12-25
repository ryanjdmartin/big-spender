package com.publabs.bigspender.domain.sync

import kotlinx.serialization.json.JsonObject

/** What applying one remote row did locally. */
data class ApplyResult<T>(
    /** The row as it now exists locally. */
    val merged: T,
    /** The local row was created or rewritten. */
    val localChanged: Boolean,
    /** Local still holds newer values than the remote row; it stays dirty and must be pushed. */
    val remoteNeedsUpdate: Boolean,
)

/**
 * The sync engine's view of one synced table. Every synced repository implements this, and
 * `AppContainer.syncStores` lists them all, so the engine can be written once, generically:
 *
 * push: `getDirty()` -> write `encode(row)` to the remote document `collection/row.id` -> `markClean(rows)`
 * pull: remote document -> `applyRemoteJson(json)`; if the result says `remoteNeedsUpdate`, the row
 *       is still dirty and goes out with the next push.
 */
interface SyncStore<T : SyncedEntity> {
    /** Stable collection name, e.g. "transactions". Equal to the Room table name. */
    val collection: String

    val codec: SyncCodec<T>

    /** This phone has joined a household and is about to send it its rows for the first time. */
    suspend fun beforeJoining() = Unit

    /** Rows with unpushed changes, tombstones included. */
    suspend fun getDirty(): List<T>

    /**
     * Clears `dirty` on rows that were pushed. A row edited again after it was read by [getDirty]
     * (its `updatedAt` no longer matches) stays dirty.
     */
    suspend fun markClean(pushed: List<T>)

    /** Merges a remote version of a row into the local database, field by field. */
    suspend fun applyRemote(remote: T): ApplyResult<T>

    suspend fun applyRemote(remotes: List<T>): List<ApplyResult<T>>

    /** Wire form of a row (see [SyncCodec.encode]). */
    fun encode(entity: T): JsonObject = codec.encode(entity)

    /** [applyRemote] for a row in wire form. */
    suspend fun applyRemoteJson(json: JsonObject): ApplyResult<T> = applyRemote(codec.decode(json))
}
