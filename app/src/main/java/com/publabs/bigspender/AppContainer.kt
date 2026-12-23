package com.publabs.bigspender

import android.content.Context
import com.publabs.bigspender.ai.AiServices
import com.publabs.bigspender.data.AppDatabase
import com.publabs.bigspender.data.repo.AccountRepository
import com.publabs.bigspender.data.repo.CategoryRepository
import com.publabs.bigspender.data.repo.CategoryRuleRepository
import com.publabs.bigspender.data.repo.ChatRepository
import com.publabs.bigspender.data.repo.ExclusionRuleRepository
import com.publabs.bigspender.data.repo.ImportRepository
import com.publabs.bigspender.data.repo.MerchantMappingRepository
import com.publabs.bigspender.data.repo.NotificationRepository
import com.publabs.bigspender.data.repo.ReconciliationRepository
import com.publabs.bigspender.data.repo.RoomTransactionRunner
import com.publabs.bigspender.data.repo.SettingsRepository
import com.publabs.bigspender.data.repo.SubcategoryRepository
import com.publabs.bigspender.data.repo.TransactionRepository
import com.publabs.bigspender.data.repo.TransactionRunner
import com.publabs.bigspender.data.repo.TransactionSplitRepository
import com.publabs.bigspender.data.seed.Seeder
import com.publabs.bigspender.domain.sync.HlcClock
import com.publabs.bigspender.domain.sync.SyncStore
import com.publabs.bigspender.sync.AuthRepository
import com.publabs.bigspender.sync.FirebaseSync
import com.publabs.bigspender.sync.HouseholdRepository
import com.publabs.bigspender.sync.LocalAuthRepository
import com.publabs.bigspender.sync.LocalHouseholdRepository
import com.publabs.bigspender.sync.NoOpSyncEngine
import com.publabs.bigspender.sync.SyncEngine
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Manual dependency injection: one instance per process, created by [BigSpenderApp].
 * Screens reach it through `LocalContext.current.appContainer` (see ui/AppContainerAccess.kt).
 *
 * [database] can be supplied by tests (in-memory); production uses the on-disk database.
 */
class AppContainer(
    context: Context,
    val database: AppDatabase = AppDatabase.create(context),
) {
    private val appContext: Context = context.applicationContext

    /** Lives as long as the process; for work that must outlive a screen (seeding, sync, imports). */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Stable id of this install; the node part of every HLC this phone issues. */
    val nodeId: String = loadOrCreateNodeId(appContext)
    val hlcClock: HlcClock = HlcClock(nodeId)
    val transactionRunner: TransactionRunner = RoomTransactionRunner(database)

    // ---- synced repositories -------------------------------------------------------------------
    val accounts = AccountRepository(database.accountDao(), hlcClock, transactionRunner)
    val categories = CategoryRepository(database.categoryDao(), database.subcategoryDao(), hlcClock, transactionRunner)
    val subcategories = SubcategoryRepository(database.subcategoryDao(), hlcClock, transactionRunner)
    val merchantMappings = MerchantMappingRepository(database.merchantMappingDao(), hlcClock, transactionRunner)
    val categoryRules = CategoryRuleRepository(database.categoryRuleDao(), hlcClock, transactionRunner)
    val exclusionRules = ExclusionRuleRepository(database.exclusionRuleDao(), hlcClock, transactionRunner)
    val transactionSplits = TransactionSplitRepository(database.transactionSplitDao(), hlcClock, transactionRunner)
    val transactions = TransactionRepository(
        database.transactionDao(), transactionSplits, merchantMappings, hlcClock, transactionRunner,
    )
    val reconciliation = ReconciliationRepository(
        database.reconciliationLinkDao(), transactions, hlcClock, transactionRunner,
    )
    val settings = SettingsRepository(database.householdSettingsDao(), hlcClock, transactionRunner)

    /**
     * Every synced table, in an order safe for pulling (referenced rows before the rows that
     * reference them). The sync engine iterates this list.
     */
    val syncStores: List<SyncStore<*>> = listOf(
        settings, accounts, categories, subcategories, categoryRules, exclusionRules,
        merchantMappings, transactions, transactionSplits, reconciliation,
    )

    // ---- local-only repositories ---------------------------------------------------------------
    val imports = ImportRepository(database.importDao(), transactionRunner)
    val notifications = NotificationRepository(database.capturedNotificationDao())
    val chat = ChatRepository(database.chatDao())

    val seeder = Seeder(database, transactionRunner) { name ->
        appContext.assets.open("${Seeder.ASSET_DIR}/$name").bufferedReader().use { it.readText() }
    }

    // ---- domain services (categorisation, import, exclusions, reconciliation, reports) -----------
    // They read `ai` / `auth` through lambdas on each use, so swapping those later is picked up.
    val categorization = com.publabs.bigspender.domain.categorize.CategorizationService(
        transactions, merchantMappings, categoryRules, categories, accounts,
    ) { ai.categorizer }
    /** Moving a subcategory to another category; deleting subcategories and categories. */
    val categoryEditor = com.publabs.bigspender.domain.categorize.CategoryEditor(
        categories, subcategories, transactions, transactionSplits, merchantMappings, categoryRules, imports, transactionRunner,
    )
    val updater by lazy { com.publabs.bigspender.update.AppUpdater(context.applicationContext, settings) }
    val etransfers = com.publabs.bigspender.domain.etransfer.EtransferLabeler(transactions, categorization)
    val exclusions = com.publabs.bigspender.domain.exclude.ExclusionService(exclusionRules, transactions, transactionRunner)
    val reconciliationService = com.publabs.bigspender.domain.reconcile.ReconciliationService(
        transactions, reconciliation, accounts, categories, settings,
        advisor = { ai.reconciliationAdvisor },
        currentUid = { auth.currentUser.value?.uid },
    )
    val reports = com.publabs.bigspender.domain.report.ReportService(transactions, categories)

    /** The staging pipeline; also the direct "add transaction" path (`addDirect`). */
    val importPipeline = com.publabs.bigspender.ingest.DefaultImportPipeline(
        accounts, transactions, imports, exclusionRules, merchantMappings, categorization, transactionRunner,
        currentUid = { auth.currentUser.value?.uid },
        afterCommit = { from, to -> reconciliationService.runForRange(from, to) },
        removeLinked = { ids, remove -> reconciliationService.removeTransactions(ids, remove) },
    )

    private val importPayloads = com.publabs.bigspender.ingest.ImportPayloads(appContext)

    /** CSV layouts that worked, per account (kept in the household settings). */
    val csvMappings = com.publabs.bigspender.ingest.CsvMappingStore(settings)

    /** Bank CSV exports, read in code; Claude is only asked about a layout that could not be inferred. */
    val csvImporter = com.publabs.bigspender.ingest.CsvImporter(
        importPayloads, importPipeline, imports, accounts, csvMappings, categories,
    ) { ai.csvLayoutAdvisor }

    /** File import from the pickers, "Open with" and the share target: screenshots, PDFs and CSV exports. */
    val documentImporter = com.publabs.bigspender.ingest.DocumentImporter(
        appContext,
        com.publabs.bigspender.ingest.ScreenshotPdfSource({ ai.documentExtractor }, accounts),
        csvImporter,
        importPayloads,
        importPipeline,
        imports,
    )
    val notificationIngestor = com.publabs.bigspender.ingest.notification.NotificationIngestor(
        accounts, notifications, importPipeline,
    )

    // ---- replaceable services ------------------------------------------------------------------
    // Local-only defaults. The sync and AI work swaps these for the Firebase / Claude
    // implementations (they are `var` so that wiring stays in this file).

    /** True when the build carries Firebase settings (see local.properties.example). */
    val firebaseConfigured: Boolean =
        BuildConfig.FIREBASE_PROJECT_ID.isNotEmpty() &&
            BuildConfig.FIREBASE_APP_ID.isNotEmpty() &&
            BuildConfig.FIREBASE_API_KEY.isNotEmpty()

    var auth: AuthRepository = LocalAuthRepository()
    var syncEngine: SyncEngine = NoOpSyncEngine()

    /** Household membership (create / join with code / leave); sync runs while it is Active. */
    var household: HouseholdRepository = LocalHouseholdRepository()
    var ai: AiServices = com.publabs.bigspender.ai.ClaudeAiServices.create(appContext, this)

    init {
        // Swaps in Firebase auth, household and the Firestore sync engine (see sync/FirebaseSync.kt).
        if (firebaseConfigured) FirebaseSync.install(this, appContext)
    }

    private fun loadOrCreateNodeId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_DEVICE, Context.MODE_PRIVATE)
        prefs.getString(KEY_NODE_ID, null)?.let { return it }
        val created = UUID.randomUUID().toString().replace("-", "").take(12)
        prefs.edit().putString(KEY_NODE_ID, created).apply()
        return created
    }

    private companion object {
        const val PREFS_DEVICE = "device"
        const val KEY_NODE_ID = "hlc_node_id"
    }
}
