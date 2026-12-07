package com.publabs.bigspender.ui.transactions

import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.publabs.bigspender.ui.nav.Routes
import com.publabs.bigspender.ui.screens.TransactionsScreen

fun NavGraphBuilder.transactionsGraph(nav: NavHostController) {
    composable(Routes.TRANSACTIONS) { TransactionsScreen() }
}
