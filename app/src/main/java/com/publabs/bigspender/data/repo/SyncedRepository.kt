package com.publabs.bigspender.data.repo

import androidx.room.withTransaction
import com.publabs.bigspender.data.AppDatabase
import com.publabs.bigspender.data.dao.SyncedDao
import com.publabs.bigspender.domain.sync.ApplyResult
import com.publabs.bigspender.domain.sync.FieldClocks
import com.publabs.bigspender.domain.sync.Hlc
import com.publabs.bigspender.domain.sync.HlcClock
import com.publabs.bigspender.domain.sync.SyncCodec
import com.publabs.bigspender.domain.sync.SyncMeta
import com.publabs.bigspender.domain.sync.SyncStore
import com.publabs.bigspender.domain.sync.SyncedEntity
import com.publabs.bigspender.domain.sync.mergeFields
import com.publabs.bigspender.domain.sync.stampWrite
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonPrimitive

/** Runs a block atomically. Backed by a Room transaction in the app; nestable. */
interface TransactionRunner {
    suspend fun <R> run(block: suspend () -> R): R
}

class RoomTransactionRunner(private val db: AppDatabase) : TransactionRunner {
    override suspend fun <R> run(block: suspend () -> R): R = db.withTransaction { block() }
}

/**
 * Base of every repository for a synced table. It owns the write discipline sync depends on:
 *
 *  - [upsert] / [update] / [delete] compare the new row with the stored one, stamp every data field
 *    that changed with a fresh HLC in `fieldClocks`, set `updatedAt` and `dirty = true`.
 *    A write that changes nothing is a no-op (the row is not marked dirty).
 *  - [delete] writes a tombstone (`deleted = true`); nothing is ever physically removed.
 *  - [getDirty] / [markClean] / [applyRemote] are the hooks for the sync engine ([SyncStore]).
 *
 * `updatedAt`, `fieldClocks` and `dirty` on an entity handed to [upsert] are ignored; the stored
 * values are authoritative. Prefer [update] over read-modify-[upsert]: it re-reads the row inside
 * the transaction, so a field merged in from the other phone meanwhile is not overwritten.
 */
abstract class SyncedRepository<T : SyncedEntity>(
    final override val collection: String,
    serializer: KSerializer<T>,
    private val syncedDao: SyncedDao<T>,
    protected val clock: HlcClock,
    protected val tx: TransactionRunner,
) : SyncStore<T> {

    final override val codec: SyncCodec<T> = SyncCodec(serializer)

    /** Inserts or updates a row, stamping changed fields. Returns the row as stored. */
    open suspend fun upsert(entity: T): T = tx.run { stampAndStore(listOf(entity)).single() }

    open suspend fun upsertAll(entities: List<T>): List<T> =
        if (entities.isEmpty()) emptyList() else tx.run { stampAndStore(entities) }

    /**
     * Applies [transform] to the current (non-deleted) row and stores the result.
     * Returns the stored row, or null when there is no such row.
     */
    suspend fun update(id: String, transform: (T) -> T): T? = tx.run {
        val current = syncedDao.getRaw(id)?.takeUnless { it.deleted } ?: return@run null
        val changed = transform(current)
        require(changed.id == id) { "update() must not change the id" }
        stampAndStore(listOf(changed)).single()
    }

    /** Tombstones the row. Returns false when it does not exist or is already deleted. */
    open suspend fun delete(id: String): Boolean = tx.run {
        val current = syncedDao.getRaw(id)?.takeUnless { it.deleted } ?: return@run false
        val stamp = clock.now()
        val fields = codec.dataFields(current) + (SyncMeta.DELETED to JsonPrimitive(true))
        val clocks = FieldClocks.parse(current.fieldClocks) + (SyncMeta.DELETED to stamp)
        syncedDao.upsertAll(listOf(codec.assemble(id, fields, clocks, stamp.wallMs, dirty = true)))
        true
    }

    /**
     * Adds a row that the other phone may add by itself under the same id, unless it is already
     * here, deleted or not: then that row is returned as it is.
     *
     * Its fields get the oldest clock there is. A copy that one phone adds late then never undoes
     * what was done with the row on the other (filing it, deleting it, matching it with a statement).
     */
    suspend fun insertOnce(entity: T): T = tx.run {
        syncedDao.getRaw(entity.id) ?: run {
            val fields = codec.dataFields(entity)
            val stamp = Hlc.oldest(clock.nodeId)
            val stored = codec.assemble(entity.id, fields, fields.keys.associateWith { stamp }, clock.now().wallMs, dirty = true)
            syncedDao.upsertAll(listOf(stored))
            stored
        }
    }

    /** The row even if tombstoned (for sync and diagnostics). */
    suspend fun getRaw(id: String): T? = syncedDao.getRaw(id)

    // ---- SyncStore ---------------------------------------------------------------------------

    override suspend fun getDirty(): List<T> = syncedDao.getDirty()

    override suspend fun markClean(pushed: List<T>) {
        if (pushed.isEmpty()) return
        tx.run { pushed.forEach { syncedDao.markClean(it.id, it.updatedAt, it.fieldClocks) } }
    }

    override suspend fun applyRemote(remote: T): ApplyResult<T> = tx.run { applyOne(remote) }

    override suspend fun applyRemote(remotes: List<T>): List<ApplyResult<T>> =
        if (remotes.isEmpty()) emptyList() else tx.run { remotes.map { applyOne(it) } }

    // ---- internals ---------------------------------------------------------------------------

    /**
     * What reads show for a row that has never been saved, if anything. Its first save then stamps
     * only what differs from this, so values nobody chose never outvote the other phone's.
     */
    protected open fun unsaved(id: String): T? = null

    private suspend fun stampAndStore(entities: List<T>): List<T> {
        val out = ArrayList<T>(entities.size)
        val toWrite = ArrayList<T>(entities.size)
        for (entity in entities) {
            val old = syncedDao.getRaw(entity.id)
            val before = (old ?: unsaved(entity.id))?.let(codec::dataFields)
            val write = stampWrite(before, FieldClocks.parse(old?.fieldClocks), codec.dataFields(entity), clock::now)
            if (write == null) {
                out += old ?: entity
                continue
            }
            val stored = codec.assemble(entity.id, write.fields, write.clocks, write.stamp.wallMs, dirty = true)
            out += stored
            toWrite += stored
        }
        if (toWrite.isNotEmpty()) syncedDao.upsertAll(toWrite)
        return out
    }

    private suspend fun applyOne(remote: T): ApplyResult<T> {
        val remoteClocks = FieldClocks.parse(remote.fieldClocks)
        remoteClocks.values.maxOrNull()?.let(clock::observe)

        val local = syncedDao.getRaw(remote.id)
        if (local == null) {
            val stored = codec.decode(codec.encode(remote), dirty = false)
            syncedDao.upsertAll(listOf(stored))
            return ApplyResult(stored, localChanged = true, remoteNeedsUpdate = false)
        }

        val merge = mergeFields(
            codec.dataFields(local),
            FieldClocks.parse(local.fieldClocks),
            codec.dataFields(remote),
            remoteClocks,
        )
        val merged = codec.assemble(
            id = local.id,
            fields = merge.fields,
            clocks = merge.clocks,
            updatedAt = maxOf(local.updatedAt, remote.updatedAt),
            dirty = merge.remoteNeedsUpdate,
        )
        if (merged != local) syncedDao.upsertAll(listOf(merged))
        return ApplyResult(merged, merge.localChanged, merge.remoteNeedsUpdate)
    }
}
