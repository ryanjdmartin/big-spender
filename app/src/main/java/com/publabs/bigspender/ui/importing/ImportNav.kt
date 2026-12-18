package com.publabs.bigspender.ui.importing

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.ingest.SharedContent
import com.publabs.bigspender.ui.nav.Routes
import kotlinx.coroutines.flow.MutableStateFlow

/** Routes of the Import tab. All start with "import/" so the tab stays highlighted. */
object ImportRoutes {
    const val HOME = Routes.IMPORT

    const val REVIEW = "import/review/{batchId}"
    fun review(batchId: String) = "import/review/${Uri.encode(batchId)}"

    /** Choosing which column of a CSV file is which, for a batch whose layout could not be worked out. */
    const val COLUMNS = "import/columns/{batchId}?file={file}"
    fun columns(batchId: String, file: Int? = null) =
        "import/columns/${Uri.encode(batchId)}" + if (file == null) "" else "?file=$file"

    /** Bank alert capture: access status and the captured-alerts list. */
    const val ALERTS = "import/alerts"

    /** Naming e-transfer rows from screenshots of the bank's e-Transfer history. */
    const val ETRANSFERS = "import/etransfers"

    /**
     * Receipt splitting. Without the argument the user photographs a receipt and then picks the
     * transaction it belongs to; with it the split is for that transaction (link from its detail screen).
     */
    const val RECEIPT = "import/receipt?transactionId={transactionId}"
    fun receiptSplit(transactionId: String? = null) =
        if (transactionId == null) "import/receipt" else "import/receipt?transactionId=${Uri.encode(transactionId)}"
}

/** Registers the Import tab's destinations; called once from BigSpenderRoot's NavHost. */
fun NavGraphBuilder.importGraph(nav: NavHostController) {
    composable(ImportRoutes.HOME) {
        ImportHomeScreen(
            onReview = { nav.navigate(ImportRoutes.review(it)) },
            onColumns = { nav.navigate(ImportRoutes.columns(it)) { launchSingleTop = true } },
            onReceipt = { nav.navigate(ImportRoutes.receiptSplit()) },
            onAlerts = { nav.navigate(ImportRoutes.ALERTS) },
            onEtransfers = { nav.navigate(ImportRoutes.ETRANSFERS) },
            onSettings = { nav.navigate(Routes.SETTINGS) },
        )
    }
    composable(ImportRoutes.REVIEW, arguments = listOf(navArgument("batchId") { type = NavType.StringType })) { entry ->
        ReviewScreen(
            batchId = entry.arguments?.getString("batchId").orEmpty(),
            onBack = { nav.popBackStack() },
            onViewTransactions = {
                nav.popBackStack()
                nav.switchTab(Routes.TRANSACTIONS)
            },
            onSettings = { nav.navigate(Routes.SETTINGS) },
            onColumns = { file -> nav.navigate(ImportRoutes.columns(entry.arguments?.getString("batchId").orEmpty(), file)) },
        )
    }
    composable(
        ImportRoutes.COLUMNS,
        arguments = listOf(
            navArgument("batchId") { type = NavType.StringType },
            navArgument("file") {
                type = NavType.IntType
                defaultValue = -1
            },
        ),
    ) { entry ->
        CsvColumnsScreen(
            batchId = entry.arguments?.getString("batchId").orEmpty(),
            file = entry.arguments?.getInt("file")?.takeIf { it >= 0 },
            onBack = { nav.popBackStack() },
            // The import is staged again as a new batch; the Import screen opens its review when it is ready.
            onStarted = { nav.popBackStack(ImportRoutes.HOME, inclusive = false) },
        )
    }
    composable(ImportRoutes.ETRANSFERS) { EtransferScreen(onBack = { nav.popBackStack() }, onSettings = { nav.navigate(Routes.SETTINGS) }) }
    composable(ImportRoutes.ALERTS) { BankAlertsScreen(onBack = { nav.popBackStack() }) }
    composable(
        ImportRoutes.RECEIPT,
        arguments = listOf(
            navArgument("transactionId") {
                type = NavType.StringType
                nullable = true
                defaultValue = null
            },
        ),
    ) { entry ->
        ReceiptSplitScreen(
            transactionId = entry.arguments?.getString("transactionId"),
            onBack = { nav.popBackStack() },
            onSettings = { nav.navigate(Routes.SETTINGS) },
        )
    }
}

/** Goes to a bottom tab the way tapping it does. */
fun NavHostController.switchTab(route: String, restore: Boolean = true) {
    navigate(route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        restoreState = restore
    }
}

/**
 * Navigation asked for from outside the composition (MainActivity, when another app shares
 * files). BigSpenderRoot hosts [PendingNavigationEffect], which performs it once.
 */
object AppNavRequests {
    val pendingTab = MutableStateFlow<String?>(null)
}

/** Call once inside BigSpenderRoot with its NavHostController (after the NavHost is set up). */
@Composable
fun PendingNavigationEffect(nav: NavHostController) {
    val pending by AppNavRequests.pendingTab.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
    LaunchedEffect(pending) {
        val route = pending ?: return@LaunchedEffect
        // The graph is set during NavHost's first composition; wait for it on a cold start.
        if (runCatching { nav.graph }.isFailure) {
            kotlinx.coroutines.delay(50)
        }
        if (AppNavRequests.pendingTab.compareAndSet(route, null)) {
            runCatching { nav.switchTab(route, restore = false) }
        }
    }
}

/** Entry point for the share target and "Open with": starts the import and brings the Import tab forward. */
object ShareImport {
    fun handle(container: AppContainer, shared: SharedContent?) {
        val coordinator = ImportCoordinator.of(container)
        if (shared == null) {
            coordinator.reportFailure("Shared files", "Nothing usable was shared. Big Spender reads images, PDFs and CSV files.")
        } else {
            val pdfs = shared.mimeTypes.count { it == "application/pdf" }
            val images = shared.mimeTypes.count { it?.startsWith("image/") == true }
            val label = when {
                shared.documents.size == 1 && pdfs == 1 -> "Shared PDF"
                images == shared.documents.size -> plural(shared.documents.size, "shared screenshot")
                else -> plural(shared.documents.size, "shared file")
            }
            coordinator.start(shared.uris, shared.mimeTypes, label)
        }
        AppNavRequests.pendingTab.value = Routes.IMPORT
    }
}
