package com.publabs.bigspender.sync

import android.content.Context
import com.publabs.bigspender.data.AppDatabase
import com.publabs.bigspender.data.repo.AccountRepository
import com.publabs.bigspender.data.repo.CategoryRepository
import com.publabs.bigspender.data.repo.CategoryRuleRepository
import com.publabs.bigspender.data.repo.ExclusionRuleRepository
import com.publabs.bigspender.data.repo.MerchantMappingRepository
import com.publabs.bigspender.data.repo.ReconciliationRepository
import com.publabs.bigspender.data.repo.RoomTransactionRunner
import com.publabs.bigspender.data.repo.SettingsRepository
import com.publabs.bigspender.data.repo.SubcategoryRepository
import com.publabs.bigspender.data.repo.TransactionRepository
import com.publabs.bigspender.data.repo.TransactionSplitRepository
import com.publabs.bigspender.data.seed.Seeder
import com.publabs.bigspender.domain.categorize.CategorizationService
import com.publabs.bigspender.domain.exclude.ExclusionService
import com.publabs.bigspender.domain.sync.HlcClock
import com.publabs.bigspender.domain.sync.SyncStore
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject

/**
 * The server side of the tests: one household's documents in memory, shared by every simulated
 * phone. It mimics what matters about Firestore for the engine: atomic read-merge-write, server
 * write times, "who wrote this", values round-tripped through [FirestoreValues], and private
 * collections that only their owner's store can reach.
 */
class FakeRemoteBackend {
    private class Stored(val data: JsonObject, val serverTime: Long, val node: String)

    private val docs = LinkedHashMap<String, LinkedHashMap<String, Stored>>()
    private var serverClock = 0L
    private val version = MutableStateFlow(0L)

    @Volatile var offline = false

    /** Documents written (sets and deletes) since the backend was created. */
    @Volatile var writeCount = 0
        private set

    fun store(uid: String, node: String): RemoteStore = Store(uid, node)

    fun shared(collection: String): Map<String, JsonObject> = snapshot("shared/$collection")

    fun private(uid: String, collection: String): Map<String, JsonObject> = snapshot("private/$uid/$collection")

    /** Every shared document as text, for "this must not appear anywhere" assertions. */
    fun sharedDump(): String = synchronized(this) {
        docs.filterKeys { it.startsWith("shared/") }.values.flatMap { it.values }.joinToString("\n") { it.data.toString() }
    }

    private fun snapshot(path: String): Map<String, JsonObject> = synchronized(this) {
        docs[path].orEmpty().mapValues { it.value.data }
    }

    private inner class Store(private val uid: String, private val node: String) : RemoteStore {
        private fun path(c: RemoteCollection) = when (c.scope) {
            RemoteScope.SHARED -> "shared/${c.name}"
            RemoteScope.PRIVATE -> "private/$uid/${c.name}"
        }

        override suspend fun <R> transact(block: (read: (DocRef) -> JsonObject?) -> TxResult<R>): R =
            synchronized(this@FakeRemoteBackend) {
                if (offline) throw IOException("offline")
                val result = block { ref -> docs[path(ref.collection)]?.get(ref.id)?.data }
                for ((ref, doc) in result.writes) {
                    val collection = docs.getOrPut(path(ref.collection)) { LinkedHashMap() }
                    if (doc == null) {
                        collection.remove(ref.id)
                    } else {
                        val stored = FirestoreValues.toJson(FirestoreValues.toMap(doc))
                        collection[ref.id] = Stored(stored, ++serverClock, node)
                    }
                    writeCount++
                }
                if (result.writes.isNotEmpty()) version.value = serverClock
                result.value
            }

        override suspend fun fetch(collection: RemoteCollection, after: Long?): List<RemoteDoc> =
            synchronized(this@FakeRemoteBackend) {
                if (offline) throw IOException("offline")
                docs[path(collection)].orEmpty()
                    .filterValues { after == null || it.serverTime > after }
                    .map { (id, stored) -> RemoteDoc(id, stored.data, stored.serverTime, stored.node) }
                    .sortedBy { it.serverTime }
            }

        override fun listen(collection: RemoteCollection, after: Long?): Flow<List<RemoteDoc>> = flow {
            var cursor = after
            var first = true
            version.collect {
                val batch = fetch(collection, cursor)
                if (first || batch.isNotEmpty()) emit(batch)
                first = false
                batch.maxOfOrNull { it.serverTime }?.let { cursor = it }
            }
        }
    }
}

/** One simulated phone: its own Room database, repositories, clock and sync engine. */
class TestDevice(
    context: Context,
    backend: FakeRemoteBackend,
    val uid: String,
    val node: String,
    wallClock: () -> Long,
    today: () -> LocalDate = { LocalDate.of(2026, 3, 1) },
) {
    val db: AppDatabase = AppDatabase.inMemory(context)
    private val clock = HlcClock(node, wallClock)
    private val runner = RoomTransactionRunner(db)

    val accounts = AccountRepository(db.accountDao(), clock, runner)
    val categories = CategoryRepository(db.categoryDao(), db.subcategoryDao(), clock, runner)
    val subcategories = SubcategoryRepository(db.subcategoryDao(), clock, runner)
    val merchantMappings = MerchantMappingRepository(db.merchantMappingDao(), clock, runner)
    val categoryRules = CategoryRuleRepository(db.categoryRuleDao(), clock, runner)
    val exclusionRules = ExclusionRuleRepository(db.exclusionRuleDao(), clock, runner)
    val splits = TransactionSplitRepository(db.transactionSplitDao(), clock, runner)
    val transactions = TransactionRepository(db.transactionDao(), splits, merchantMappings, clock, runner)
    val reconciliation = ReconciliationRepository(db.reconciliationLinkDao(), transactions, clock, runner)
    val settings = SettingsRepository(db.householdSettingsDao(), clock, runner)

    val stores: List<SyncStore<*>> = listOf(
        settings, accounts, categories, subcategories, categoryRules, exclusionRules,
        merchantMappings, transactions, splits, reconciliation,
    )

    val seeder = Seeder(db, runner) { name ->
        context.assets.open("${Seeder.ASSET_DIR}/$name").bufferedReader().use { it.readText() }
    }

    val exclusions = ExclusionService(exclusionRules, transactions, runner)
    val categorization = CategorizationService(transactions, merchantMappings, categoryRules, categories, accounts) {
        error("no AI in sync tests")
    }

    /** Wired like FirebaseSync does, but run by hand with `reactor.runPending()` (no timer). */
    val reactor = RemoteChangeReactor(
        reapplyExclusions = { exclusions.reapplyAll() },
        categorize = { categorization.categorizeAll(useAi = false) },
        debounceMs = 20,
    )

    val session = MutableStateFlow<SyncSession?>(SyncSession(uid, "household-1", backend.store(uid, node)))
    val prefs = InMemorySyncPrefs()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val engine = FirestoreSyncEngine(
        stores = stores,
        transactions = transactions,
        localDao = db.syncMaintenanceDao(),
        nodeId = node,
        session = session,
        prefs = prefs,
        scope = scope,
        config = FirestoreSyncEngine.Config(pushDebounceMs = 20, minBackoffMs = 50, maxBackoffMs = 200),
        now = wallClock,
        today = today,
        onRemoteChange = reactor::onRemoteChange,
    )

    suspend fun sync() = engine.syncOnce(session.value!!)

    suspend fun dirtyCount(): Int = stores.sumOf { it.getDirty().size }

    fun close() {
        engine.stop()
        scope.cancel()
        db.close()
    }
}
