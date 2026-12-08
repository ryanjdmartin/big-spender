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
import kotlinx.coroutines.flow.getAndUpdate

/** Routes of the Import tab. All start with "import/" so the tab stays highlighted. */
object ImportRoutes {
    const val HOME = Routes.IMPORT

    const val REVIEW = "import/review/{batchId}"
    fun review(batchId: String) = "import/review/${Uri.encode(batchId)}"

    /** Paste (or receive shared) text copied from a bank's website. */
    const val PASTE = "import/paste"

    /** Bank alert capture: access status and the captured-alerts list. */
    const val ALERTS = "import/alerts"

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
            onPaste = { nav.navigate(ImportRoutes.PASTE) { launchSingleTop = true } },
            onReceipt = { nav.navigate(ImportRoutes.receiptSplit()) },
            onAlerts = { nav.navigate(ImportRoutes.ALERTS) },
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
        )
    }
    composable(ImportRoutes.PASTE) {
        PasteTextScreen(onBack = { nav.popBackStack() }, onStarted = { nav.popBackStack(ImportRoutes.HOME, inclusive = false) })
    }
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

    /** A destination inside the pending tab to open once the tab is showing (the paste screen for shared text). */
    val pendingRoute = MutableStateFlow<String?>(null)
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
            AppNavRequests.pendingRoute.getAndUpdate { null }?.let { inner ->
                runCatching { nav.navigate(inner) { launchSingleTop = true } }
            }
        }
    }
}

/** Entry point for the share target: starts the import and brings the Import tab forward. */
object ShareImport {
    fun handle(container: AppContainer, shared: SharedContent?) {
        val coordinator = ImportCoordinator.of(container)
        if (shared == null) {
            coordinator.reportFailure("Shared files", "Nothing usable was shared. Big Spender reads images and PDFs.")
        } else {
            val pdfs = shared.mimeTypes.count { it == "application/pdf" }
            val label = when {
                shared.documents.size == 1 && pdfs == 1 -> "Shared PDF"
                pdfs == 0 -> plural(shared.documents.size, "shared screenshot")
                else -> plural(shared.documents.size, "shared file")
            }
            coordinator.start(shared.uris, shared.mimeTypes, label)
        }
        AppNavRequests.pendingTab.value = Routes.IMPORT
    }

    /**
     * Text shared from a browser. It is not imported straight away: the paste screen opens with
     * it filled in, because a selection says less about its account than a screenshot does and
     * a year of rows is worth a look (and an account choice) before it is sent to Claude.
     */
    fun handleText(text: String) {
        PasteInbox.shared.value = text
        AppNavRequests.pendingRoute.value = ImportRoutes.PASTE
        AppNavRequests.pendingTab.value = Routes.IMPORT
    }
}

/**
 * Text handed over by the share target for the paste screen to show. Too big for nav arguments.
 * The paste screen empties it when the user edits, clears or imports the text.
 */
object PasteInbox {
    val shared = MutableStateFlow<String?>(null)
}
