package com.publabs.bigspender.ui.manage

import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.publabs.bigspender.ui.nav.Routes
import com.publabs.bigspender.ui.screens.MoreScreen
import com.publabs.bigspender.ui.screens.PlaceholderScreen

fun NavGraphBuilder.manageGraph(nav: NavHostController) {
    val back: () -> Unit = { nav.popBackStack() }
    composable(Routes.MORE) { MoreScreen(onNavigate = { nav.navigate(it) }) }
    composable(Routes.CATEGORIES) { PlaceholderScreen("Categories & budgets", onBack = back) }
    composable(Routes.RULES) { PlaceholderScreen("Rules", onBack = back) }
    composable(Routes.EXCLUSIONS) { PlaceholderScreen("Exclusions", onBack = back) }
    composable(Routes.MERCHANTS) { PlaceholderScreen("Learned merchants", onBack = back) }
    composable(Routes.ACCOUNTS) { PlaceholderScreen("Accounts", onBack = back) }
}
