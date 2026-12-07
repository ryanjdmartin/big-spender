package com.publabs.bigspender.ui.settings

import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.publabs.bigspender.ui.nav.Routes

/** Registers Settings; called once from BigSpenderRoot's NavHost. */
fun NavGraphBuilder.settingsGraph(nav: NavHostController) {
    composable(Routes.SETTINGS) { SettingsScreen(onBack = { nav.popBackStack() }) }
}
