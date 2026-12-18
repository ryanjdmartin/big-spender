package com.publabs.bigspender.ui.manage

import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.publabs.bigspender.ui.nav.Routes

/** The Categories tab and the management screens reached from the top-right menu. */
fun NavGraphBuilder.manageGraph(nav: NavHostController) {
    val back: () -> Unit = { nav.popBackStack() }
    composable(Routes.CATEGORIES) { CategoriesScreen() }
    composable(Routes.RULES) { CategoryRulesScreen(onBack = back) }
    composable(Routes.EXCLUSIONS) { ExclusionRulesScreen(onBack = back) }
    composable(Routes.MERCHANTS) { MerchantsScreen(onBack = back) }
    composable(Routes.ACCOUNTS) { AccountsScreen(onBack = back) }
}
