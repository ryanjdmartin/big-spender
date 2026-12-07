package com.publabs.bigspender.ui.inbox

import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.data.model.BatchStatus
import com.publabs.bigspender.ui.importing.ImportRoutes
import com.publabs.bigspender.ui.importing.switchTab
import com.publabs.bigspender.ui.nav.Routes
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** Registers the Inbox tab's destinations; called once from BigSpenderRoot's NavHost. */
fun NavGraphBuilder.inboxGraph(nav: NavHostController) {
    composable(Routes.INBOX) {
        InboxScreen(
            onOpenTransactions = { nav.switchTab(Routes.TRANSACTIONS) },
            onOpenImport = { nav.switchTab(Routes.IMPORT) },
            onReviewBatch = { nav.navigate(ImportRoutes.review(it)) },
        )
    }
}

/**
 * The number shown as a badge on the Inbox bottom tab; BigSpenderRoot collects it.
 * Decisions waiting: suggested reconciliation links plus import batches not yet reviewed.
 * (Uncategorised transactions are shown in the Inbox but not counted: there can be hundreds.)
 */
fun inboxBadgeCount(container: AppContainer): Flow<Int> =
    combine(
        container.reconciliation.observeSuggestedCount(),
        container.imports.observeBatches(BatchStatus.STAGED),
    ) { suggested, staged -> suggested + staged.size }.distinctUntilChanged()
