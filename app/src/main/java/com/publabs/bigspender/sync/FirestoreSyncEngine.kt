package com.publabs.bigspender.sync

import android.util.Log
import com.publabs.bigspender.data.dao.SyncMaintenanceDao
import com.publabs.bigspender.data.repo.TransactionRepository
import com.publabs.bigspender.domain.sync.SyncMeta
import com.publabs.bigspender.domain.sync.SyncStore
import com.publabs.bigspender.domain.sync.SyncedEntity
import com.publabs.bigspender.sync.SyncDocs.PushOutcome
import com.publabs.bigspender.sync.SyncDocs.Telltale
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject

/**
 * Keeps Room (the source of truth) and the household's Firestore documents in step.
 *
 * It talks to the server only through [RemoteStore] (see [SyncSession]), so everything here runs
 * unchanged against the in-memory fake in the unit tests.
 *
 * PUSH. For every [SyncStore], dirty rows go out in chunks. Each chunk is one server transaction
 * that reads the current documents, merges per field ([SyncDocs.planPush]) and writes the merged
 * documents. The merged result is then folded back into Room with `applyRemoteJson`, which adopts
 * whatever the partner had changed and clears `dirty` unless the row was edited again meanwhile.
 * A push runs at start, a moment after local data changes, when the network comes back, and from
 * [syncNow]; failures retry with exponential backoff.
 *
 * PULL. One listener per collection (plus the private ones for secret gifts), each resuming from a
 * persisted server-time cursor, so only documents written since the last run are read; the first
 * run reads everything. Documents this install wrote itself are recognised by their node id and
 * skipped. A remote row that loses to newer local values leaves the row dirty, and it is pushed.
 * (`SyncedRepository.applyRemote` feeds the remote HLCs to the device clock.)
 *
 * Secret gifts are described in [SyncDocs], along with the learned merchants and links that would
 * give one away. [telltaleRows] works out which ones those are, at every push.
 *
 * Nothing here deletes local data when sync stops: signing out only ends the session.
 */
class FirestoreSyncEngine(
    private val stores: List<SyncStore<*>>,
    private val transactions: TransactionRepository,
    private val localDao: SyncMaintenanceDao,
    /** This install's HLC node id; marks the documents it writes. */
    private val nodeId: String,
    /** Non-null while a user is signed in and belongs to a household. */
    private val session: StateFlow<SyncSession?>,
    private val prefs: SyncPrefs,
    private val scope: CoroutineScope,
    /** Emits whenever a synced table changed locally (Room invalidation). */
    private val localChanges: Flow<Unit> = emptyFlow(),
    /** Network availability; a change to true retries immediately. */
    private val online: Flow<Boolean> = flowOf(true),
    private val config: Config = Config(),
    private val now: () -> Long = System::currentTimeMillis,
    private val today: () -> LocalDate = LocalDate::now,
    /**
     * Called with the collection name whenever a merge with the server changed a local row (a
     * pulled document, or the partner's values adopted while pushing). Must be quick and must not
     * call back into the engine; see [RemoteChangeReactor].
     */
    private val onRemoteChange: (collection: String) -> Unit = {},
) : SyncEngine {

    data class Config(
        /** Quiet time after a local change before pushing, so a burst of edits is one push. */
        val pushDebounceMs: Long = 1_500,
        /**
         * Rows per server transaction. A row costs one or two reads and at most two writes;
         * Firestore allows 500 writes per transaction, and reads inside a transaction are
         * sequential on Android, so chunks are kept well below the limit.
         */
        val pushBatchSize: Int = 50,
        val minBackoffMs: Long = 2_000,
        val maxBackoffMs: Long = 5 * 60_000,
        /** How often a running engine looks for secret gifts whose reveal date has arrived. */
        val revealCheckMs: Long = 60 * 60_000,
    )

    private val _state = MutableStateFlow<SyncState>(SyncState.Disabled)
    override val state: StateFlow<SyncState> = _state

    /** Serialises every "server result -> Room" step, so a purge and a push cannot interleave. */
    private val applyMutex = Mutex()

    /** One push cycle at a time. */
    private val pushMutex = Mutex()

    private val pushRequests = Channel<Unit>(Channel.CONFLATED)
    private val retryNow = Channel<Unit>(Channel.CONFLATED)

    /** What a telltale row was like when a push withheld it: as long as it is, it needs no other push. */
    private data class Held(val telltale: Telltale, val fieldClocks: String)

    /** By collection and row id, what this session has withheld. Those rows stay dirty. Guarded by [applyMutex]. */
    private val withheld = HashMap<String, HashMap<String, Held>>()

    private var job: Job? = null
    private val busy = AtomicInteger(0)
    private val awaitingFirstSnapshot = ConcurrentHashMap.newKeySet<RemoteCollection>()
    private val pullErrors = ConcurrentHashMap<RemoteCollection, String>()

    @Volatile private var pushError: String? = null
    @Volatile private var active = false

    // ---- SyncEngine ------------------------------------------------------------------------------

    @Synchronized
    override fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            session.collectLatest { current ->
                resetStatus()
                if (current == null) {
                    active = false
                    _state.value = SyncState.Disabled
                } else {
                    active = true
                    try {
                        runSession(current)
                    } finally {
                        active = false
                    }
                }
            }
        }
    }

    @Synchronized
    override fun stop() {
        job?.cancel()
        job = null
        active = false
        resetStatus()
        _state.value = SyncState.Disabled
    }

    /** Asks for a push soon (debounced). Safe from any thread; a no-op while sync is not running. */
    fun notifyLocalChange() {
        pushRequests.trySend(Unit)
    }

    override suspend fun syncNow() {
        val current = session.value ?: return
        try {
            syncOnce(current)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "syncNow failed", e)
            pushError = describe(e)
            publish()
        }
    }

    /** Reveal what is due, push, pull, and push again whatever the pull left dirty. Throws on failure. */
    internal suspend fun syncOnce(current: SyncSession) {
        busy.incrementAndGet()
        publish()
        try {
            prepare(current)
            revealDue(current)
            pushAll(current)
            for (store in stores) {
                for (collection in collectionsOf(store)) {
                    val docs = current.remote.fetch(collection, cursor(current, collection))
                    applyBatch(current, store, collection, docs)
                    pullErrors.remove(collection)
                }
            }
            pushAll(current)
            pushError = null
            markSynced()
        } finally {
            busy.decrementAndGet()
            publish()
        }
    }

    // ---- session ---------------------------------------------------------------------------------

    private suspend fun runSession(current: SyncSession) = coroutineScope {
        _state.value = SyncState.Syncing
        prepare(current)
        for (store in stores) {
            for (collection in collectionsOf(store)) {
                awaitingFirstSnapshot += collection
                launch { listenLoop(current, store, collection) }
            }
        }
        launch { pushLoop(current) }
        launch { localChanges.collect { notifyLocalChange() } }
        launch {
            online.distinctUntilChanged().collect { up ->
                if (up) {
                    retryNow.trySend(Unit)
                    notifyLocalChange()
                }
            }
        }
        launch {
            while (true) {
                try {
                    revealDue(current)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Reveal check failed", e)
                }
                delay(config.revealCheckMs)
            }
        }
        notifyLocalChange()
    }

    /**
     * Rows already pushed to another household are clean, so they would never reach this one.
     * When the household differs from the one last synced, everything is queued again; the push
     * merges per field, so re-sending rows the household already has is harmless.
     */
    private suspend fun prepare(current: SyncSession) {
        applyMutex.withLock { withheld.clear() }
        val last = prefs.getString(KEY_LAST_HOUSEHOLD)
        if (last == current.householdId) return
        for (store in stores) store.beforeJoining()
        if (last != null) localDao.markEverythingDirty()
        prefs.putString(KEY_LAST_HOUSEHOLD, current.householdId)
    }

    /** Secret gifts of this user whose reveal date has arrived become ordinary rows again. */
    private suspend fun revealDue(current: SyncSession) {
        val due = transactions.secretsDue(today()).filter { it.secretOwnerUid == current.uid }
        if (due.isEmpty()) return
        due.forEach { transactions.reveal(it.id) }
        notifyLocalChange()
    }

    private fun collectionsOf(store: SyncStore<*>): List<RemoteCollection> = buildList {
        add(RemoteCollection(RemoteScope.SHARED, store.collection))
        if (hideable(store.collection)) add(RemoteCollection(RemoteScope.PRIVATE, store.collection))
    }

    /** Rows of the collection can be in a user's private collection, with a stub in the shared one. */
    private fun hideable(collection: String) = collection in SyncDocs.SECRET_CAPABLE || collection in SyncDocs.TELLTALE

    // ---- push ------------------------------------------------------------------------------------

    private suspend fun pushLoop(current: SyncSession) {
        for (request in pushRequests) {
            // Let a burst of edits settle; anything arriving meanwhile is folded into this push.
            delay(config.pushDebounceMs)
            pushRequests.tryReceive()
            var attempt = 0
            while (true) {
                busy.incrementAndGet()
                publish()
                val failure = try {
                    pushAll(current)
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    e
                } finally {
                    busy.decrementAndGet()
                }
                if (failure == null) {
                    pushError = null
                    markSynced()
                    publish()
                    break
                }
                Log.w(TAG, "Push failed (attempt ${attempt + 1})", failure)
                pushError = describe(failure)
                publish()
                // Wait out the backoff, or less if the network comes back.
                withTimeoutOrNull(backoff(attempt++)) { retryNow.receive() }
            }
        }
    }

    private suspend fun pushAll(current: SyncSession) = pushMutex.withLock {
        for (store in stores) pushStore(current, store)
    }

    private suspend fun <T : SyncedEntity> pushStore(current: SyncSession, store: SyncStore<T>) {
        val collection = store.collection
        val telltale = telltaleRows(collection, current.uid)
        val held = applyMutex.withLock {
            withheld.getOrPut(collection, ::HashMap).also { it.keys.retainAll(telltale.keys) }.toMap()
        }
        val dirty = store.getDirty().filterNot { it.id in held && held[it.id] == Held(telltale.getValue(it.id), it.fieldClocks) }
        if (dirty.isEmpty()) return

        if (collection == SyncDocs.TRANSACTIONS) {
            // Splits follow their transaction between the shared and the private collection, so
            // whenever a transaction goes out its splits are re-evaluated too (the stores are
            // pushed in order, transactions before splits). Marking them dirty first means a
            // crash in between cannot strand a split in the wrong collection.
            dirty.forEach { localDao.markSplitsDirtyOf(it.id) }
        }

        val rows = dirty.map { store.encode(it) }
        for (chunk in rows.chunked(config.pushBatchSize)) {
            applyMutex.withLock {
                val parentOwners: Map<String, String?> =
                    if (collection == SyncDocs.TRANSACTION_SPLITS) {
                        chunk.mapNotNull { SyncDocs.string(it, SyncDocs.TRANSACTION_ID) }.distinct()
                            .associateWith { localDao.secretOwnerOf(it) }
                    } else {
                        emptyMap()
                    }
                val stamp = now()
                val outcomes = current.remote.transact { read ->
                    val writes = LinkedHashMap<DocRef, JsonObject?>()
                    val results = ArrayList<PushOutcome>(chunk.size)
                    for (row in chunk) {
                        val plan = SyncDocs.planPush(
                            collection = collection,
                            local = row,
                            uid = current.uid,
                            parentSecretOwner = parentOwners[SyncDocs.string(row, SyncDocs.TRANSACTION_ID)],
                            telltale = telltale[idOf(row)] ?: Telltale.NO,
                            now = stamp,
                            read = read,
                        )
                        writes += plan.writes
                        results += plan.outcome
                    }
                    TxResult(writes, results)
                }
                chunk.forEachIndexed { index, row ->
                    when (val outcome = outcomes[index]) {
                        is PushOutcome.Synced ->
                            if (store.applyRemoteJson(outcome.merged).localChanged) onRemoteChange(collection)
                        is PushOutcome.Withheld -> {
                            val id = idOf(row)
                            var clocks = SyncDocs.string(row, SyncMeta.FIELD_CLOCKS)
                            if (outcome.merged != row) {
                                val result = store.applyRemoteJson(outcome.merged)
                                if (result.localChanged) onRemoteChange(collection)
                                markDirty(collection, listOf(id))
                                // Edited here in the meantime: that has yet to be pushed.
                                clocks = result.merged.fieldClocks.takeUnless { result.remoteNeedsUpdate }
                            }
                            if (clocks != null) withheld.getOrPut(collection, ::HashMap)[id] = Held(telltale.getValue(id), clocks)
                        }
                        PushOutcome.PurgeLocal -> purge(current, collection, idOf(row))
                        PushOutcome.Skipped -> Unit
                    }
                }
            }
        }
    }

    private fun idOf(row: JsonObject): String = SyncDocs.string(row, SyncMeta.ID).orEmpty()

    /**
     * The rows that would, or may, give a secret gift of this user away:
     *  - a merchant mapping whose merchant appears only on this user's secret transactions
     *    ("Tiffany -> Gifts" in the partner's merchant index);
     *  - a reconciliation link that involves one of them (its `reason` is free text that may quote
     *    the amount).
     * The certain ones are marked dirty: one that was shared before the transaction was hidden has
     * to be taken back by the push, and all of them have to go out after the reveal.
     */
    private suspend fun telltaleRows(collection: String, uid: String): Map<String, Telltale> {
        val certain = when (collection) {
            SyncDocs.MERCHANT_MAPPINGS -> localDao.mappingsOfSecrets(uid)
            SyncDocs.RECONCILIATION_LINKS -> localDao.linksOfSecrets(uid)
            else -> return emptyMap()
        }
        markDirty(collection, certain)
        val possible = if (collection == SyncDocs.MERCHANT_MAPPINGS) localDao.unplacedMappings(uid) else emptyList()
        return possible.associateWith { Telltale.MAYBE } + certain.associateWith { Telltale.YES }
    }

    private suspend fun markDirty(collection: String, ids: List<String>) {
        for (some in ids.chunked(MAX_SQL_ARGUMENTS)) {
            when (collection) {
                SyncDocs.MERCHANT_MAPPINGS -> localDao.markMappingsDirty(some)
                SyncDocs.RECONCILIATION_LINKS -> localDao.markLinksDirty(some)
            }
        }
    }

    // ---- pull ------------------------------------------------------------------------------------

    private suspend fun <T : SyncedEntity> listenLoop(
        current: SyncSession,
        store: SyncStore<T>,
        collection: RemoteCollection,
    ) {
        var attempt = 0
        while (true) {
            try {
                current.remote.listen(collection, cursor(current, collection)).collect { docs ->
                    applyBatch(current, store, collection, docs)
                    attempt = 0
                    pullErrors.remove(collection)
                    if (awaitingFirstSnapshot.remove(collection) && awaitingFirstSnapshot.isEmpty()) markSynced()
                    publish()
                }
                // A listener that ends without an error is re-attached like a failed one.
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Listener for $collection failed", e)
                pullErrors[collection] = describe(e)
                publish()
            }
            withTimeoutOrNull(backoff(attempt++)) { retryNow.receive() }
        }
    }

    private suspend fun <T : SyncedEntity> applyBatch(
        current: SyncSession,
        store: SyncStore<T>,
        collection: RemoteCollection,
        docs: List<RemoteDoc>,
    ) {
        if (docs.isEmpty()) return
        var needsPush = false
        applyMutex.withLock {
            for (doc in docs) {
                // Our own write coming back: Room already holds it (see pushStore).
                if (doc.node == nodeId) continue
                try {
                    if (applyDoc(current, store, collection, doc)) needsPush = true
                } catch (e: SerializationException) {
                    Log.w(TAG, "Skipping undecodable ${collection.name}/${doc.id}", e)
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "Skipping undecodable ${collection.name}/${doc.id}", e)
                }
            }
            val newest = docs.maxOf { it.serverTime }
            val key = cursorKey(current, collection)
            if (newest > (prefs.getLong(key) ?: Long.MIN_VALUE)) prefs.putLong(key, newest)
        }
        if (needsPush) notifyLocalChange()
    }

    /** @return true when the row is left dirty and needs a push. */
    private suspend fun <T : SyncedEntity> applyDoc(
        current: SyncSession,
        store: SyncStore<T>,
        collection: RemoteCollection,
        doc: RemoteDoc,
    ): Boolean {
        val shared = collection.scope == RemoteScope.SHARED
        if (shared && hideable(collection.name) && SyncDocs.hidesRow(doc.data)) {
            // Hidden by the partner: this phone must not keep the row. Hidden by this user: the
            // private collection holds the row, nothing to do.
            if (SyncDocs.secretOwner(doc.data) != current.uid) purge(current, collection.name, doc.id)
            return false
        }

        val result = store.applyRemoteJson(doc.data)
        if (result.localChanged) onRemoteChange(collection.name)
        var needsPush = result.remoteNeedsUpdate

        // The partner's phone put a row on the server that this one was withholding (they raced):
        // the next push takes it back again.
        if (shared && withheld[collection.name]?.remove(doc.id) != null) needsPush = true

        if (shared && collection.name == SyncDocs.TRANSACTION_SPLITS) {
            // The partner added or edited a split of a transaction this user has since made secret
            // (they raced). Queue it so the next push moves it into the private collection.
            val parent = SyncDocs.string(doc.data, SyncDocs.TRANSACTION_ID)
            if (parent != null && localDao.secretOwnerOf(parent) == current.uid) {
                localDao.markSplitDirty(doc.id)
                needsPush = true
            }
        }
        return needsPush
    }

    private suspend fun purge(current: SyncSession, collection: String, id: String) {
        if (id.isEmpty()) return
        when (collection) {
            SyncDocs.TRANSACTIONS -> {
                // What was learned from it alone goes too, unless the household still shares that.
                // (A stub of the mapping may have come first, while the transaction was here.)
                val mapping = localDao.mappingOf(id)?.takeUnless { isShared(current, SyncDocs.MERCHANT_MAPPINGS, it) }
                localDao.purgeTransaction(id, mapping)
            }
            SyncDocs.TRANSACTION_SPLITS -> localDao.purgeSplit(id)
            SyncDocs.MERCHANT_MAPPINGS -> localDao.purgeMapping(id)
            SyncDocs.RECONCILIATION_LINKS -> localDao.purgeLink(id)
        }
    }

    /** Whether the server has the row in the open. When it does not answer, that counts as no. */
    private suspend fun isShared(current: SyncSession, collection: String, id: String): Boolean = try {
        current.remote.transact { read ->
            val doc = read(DocRef(RemoteCollection(RemoteScope.SHARED, collection), id))
            TxResult(emptyMap(), doc != null && !SyncDocs.hidesRow(doc))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Could not look up $collection/$id", e)
        false
    }

    // ---- bookkeeping -----------------------------------------------------------------------------

    private fun cursorKey(current: SyncSession, collection: RemoteCollection): String =
        "cursor/${current.householdId}/${current.uid}/${collection.scope}/${collection.name}"

    private fun cursor(current: SyncSession, collection: RemoteCollection): Long? =
        prefs.getLong(cursorKey(current, collection))

    private fun backoff(attempt: Int): Long {
        val shifted = config.minBackoffMs shl attempt.coerceAtMost(20)
        return shifted.coerceIn(config.minBackoffMs, config.maxBackoffMs)
    }

    private fun markSynced() {
        prefs.putLong(KEY_LAST_SYNC, now())
    }

    private fun resetStatus() {
        pushError = null
        pullErrors.clear()
        awaitingFirstSnapshot.clear()
    }

    private fun publish() {
        if (session.value == null) {
            _state.value = SyncState.Disabled
            return
        }
        val lastSyncAt = prefs.getLong(KEY_LAST_SYNC)
        val error = pushError ?: pullErrors.values.firstOrNull()
        _state.value = when {
            error != null -> SyncState.Error(error, lastSyncAt)
            busy.get() > 0 || (active && awaitingFirstSnapshot.isNotEmpty()) -> SyncState.Syncing
            else -> SyncState.Idle(lastSyncAt)
        }
    }

    private fun describe(e: Exception): String = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName

    private companion object {
        const val TAG = "SyncEngine"
        const val KEY_LAST_SYNC = "lastSyncAt"
        const val KEY_LAST_HOUSEHOLD = "lastHouseholdId"

        /** Older Android versions take at most 999 arguments in one statement. */
        const val MAX_SQL_ARGUMENTS = 500
    }
}
