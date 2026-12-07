package com.publabs.bigspender.ui.inbox

import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.publabs.bigspender.ui.nav.Routes
import com.publabs.bigspender.ui.screens.PlaceholderScreen

/**
 * Registers this feature area's destinations; called once from BigSpenderRoot's NavHost.
 * Add further `composable(...)` destinations here (route constants go in ui/nav/Routes.kt,
 * prefixed with the tab's route, e.g. "inbox/detail/{id}", so the right bottom tab stays highlighted).
 */
fun NavGraphBuilder.inboxGraph(nav: NavHostController) {
    composable(Routes.INBOX) { PlaceholderScreen("Inbox") }
}

/**
 * The number shown as a badge on the Inbox bottom tab; BigSpenderRoot collects it.
 * Starts as the count of suggested reconciliation links: combine further flows here
 * (e.g. import batches awaiting review) to add to it.
 */
fun inboxBadgeCount(container: com.publabs.bigspender.AppContainer): kotlinx.coroutines.flow.Flow<Int> =
    container.reconciliation.observeSuggestedCount()
