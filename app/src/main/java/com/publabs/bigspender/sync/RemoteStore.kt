package com.publabs.bigspender.sync

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/*
 * The sync engine's view of the server. FirestoreRemoteStore is the real one; the unit tests use
 * an in-memory fake, which is how the merge / push / pull logic is tested without a Firebase project.
 *
 * A store is bound to one household and one signed-in user:
 *   SHARED  collection "transactions" -> households/{hid}/transactions
 *   PRIVATE collection "transactions" -> households/{hid}/private/{uid}/transactions
 */

enum class RemoteScope {
    /** Readable and writable by every household member. */
    SHARED,

    /** Readable and writable only by the signed-in user (secret gifts). */
    PRIVATE,
}

data class RemoteCollection(val scope: RemoteScope, val name: String)

data class DocRef(val collection: RemoteCollection, val id: String)

/** A document as delivered by [RemoteStore.listen] / [RemoteStore.fetch]. */
data class RemoteDoc(
    val id: String,
    /** The row in wire form, without the store's own bookkeeping fields. */
    val data: JsonObject,
    /**
     * Server-assigned write time; only ever compared with other values from the same store.
     * It is the pull cursor: unlike a row's own `updatedAt` it cannot be behind a cursor another
     * phone already passed (a phone that was offline, or whose clock is slow, would otherwise
     * write documents the partner's `updatedAt > lastSeen` query never returns).
     */
    val serverTime: Long,
    /** `nodeId` of the install that wrote this version, so a phone can skip its own writes. */
    val node: String?,
)

/** What a [RemoteStore.transact] block decided: documents to set (or delete, with null) and a result. */
class TxResult<R>(val writes: Map<DocRef, JsonObject?>, val value: R)

interface RemoteStore {
    /**
     * Runs [block] atomically against the server. The block reads the documents it needs through
     * `read` (null = no such document), then returns what to write. It may run more than once
     * (retry after a concurrent write), so it must not have side effects. Fails when offline.
     */
    suspend fun <R> transact(block: (read: (DocRef) -> JsonObject?) -> TxResult<R>): R

    /**
     * Documents of [collection] written after [after] (all of them when null), then every later
     * change as it happens. The first emission arrives even when there is nothing to deliver.
     */
    fun listen(collection: RemoteCollection, after: Long?): Flow<List<RemoteDoc>>

    /** One-shot version of [listen], read from the server. */
    suspend fun fetch(collection: RemoteCollection, after: Long?): List<RemoteDoc>
}

/** Who is syncing, into which household, through which store. Null session = sync disabled. */
class SyncSession(val uid: String, val householdId: String, val remote: RemoteStore)

/** Small persistent key-value store for pull cursors and the last sync time. */
interface SyncPrefs {
    fun getLong(key: String): Long?
    fun putLong(key: String, value: Long)
    fun getString(key: String): String?
    fun putString(key: String, value: String)
}

class InMemorySyncPrefs : SyncPrefs {
    private val values = java.util.concurrent.ConcurrentHashMap<String, Any>()
    override fun getLong(key: String): Long? = values[key] as? Long
    override fun putLong(key: String, value: Long) { values[key] = value }
    override fun getString(key: String): String? = values[key] as? String
    override fun putString(key: String, value: String) { values[key] = value }
}
