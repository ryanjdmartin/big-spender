package com.publabs.bigspender.ui.importing

import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.publabs.bigspender.ui.nav.Routes
import com.publabs.bigspender.ui.screens.PlaceholderScreen

/**
 * Registers this feature area's destinations; called once from BigSpenderRoot's NavHost.
 * Add further `composable(...)` destinations here (route constants go in ui/nav/Routes.kt,
 * prefixed with the tab's route, e.g. "import/detail/{id}", so the right bottom tab stays highlighted).
 */
fun NavGraphBuilder.importGraph(nav: NavHostController) {
    composable(Routes.IMPORT) { PlaceholderScreen("Import") }
}
