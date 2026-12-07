package com.publabs.bigspender.ui.chat

import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.publabs.bigspender.ui.nav.Routes
import com.publabs.bigspender.ui.screens.PlaceholderScreen

/**
 * Registers this feature area's destinations; called once from BigSpenderRoot's NavHost.
 * Add further `composable(...)` destinations here (route constants go in ui/nav/Routes.kt,
 * prefixed with the tab's route, e.g. "more/chat/detail/{id}", so the right bottom tab stays highlighted).
 */
fun NavGraphBuilder.chatGraph(nav: NavHostController) {
    composable(Routes.CHAT) { PlaceholderScreen("Ask your data", onBack = { nav.popBackStack() }) }
}
