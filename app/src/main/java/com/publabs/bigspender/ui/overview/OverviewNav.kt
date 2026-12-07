package com.publabs.bigspender.ui.overview

import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.publabs.bigspender.ui.nav.Routes
import com.publabs.bigspender.ui.screens.PlaceholderScreen

fun NavGraphBuilder.overviewGraph(nav: NavHostController) {
    composable(Routes.OVERVIEW) { PlaceholderScreen("Overview") }
}
