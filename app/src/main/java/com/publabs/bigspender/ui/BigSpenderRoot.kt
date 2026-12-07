package com.publabs.bigspender.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.AddAPhoto
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material.icons.outlined.Insights
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.publabs.bigspender.ui.nav.Routes
import com.publabs.bigspender.ui.screens.MoreScreen
import com.publabs.bigspender.ui.screens.PlaceholderScreen
import com.publabs.bigspender.ui.screens.TransactionsScreen

private data class Tab(val route: String, val label: String, val icon: ImageVector)

private val TABS = listOf(
    Tab(Routes.OVERVIEW, "Overview", Icons.Outlined.Insights),
    Tab(Routes.TRANSACTIONS, "Transactions", Icons.AutoMirrored.Outlined.ReceiptLong),
    Tab(Routes.IMPORT, "Import", Icons.Outlined.AddAPhoto),
    Tab(Routes.INBOX, "Inbox", Icons.Outlined.Inbox),
    Tab(Routes.MORE, "More", Icons.Outlined.MoreHoriz),
)

/** App scaffold: bottom navigation plus the NavHost. Each destination draws its own top bar. */
@Composable
fun BigSpenderRoot() {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination

    Scaffold(
        bottomBar = {
            NavigationBar {
                TABS.forEach { tab ->
                    // "more/..." routes keep the More tab highlighted.
                    val selected = currentDestination?.hierarchy?.any { dest ->
                        dest.route == tab.route || dest.route?.startsWith(tab.route + "/") == true
                    } == true
                    NavigationBarItem(
                        selected = selected,
                        onClick = {
                            navController.navigate(tab.route) {
                                popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                        icon = { Icon(tab.icon, contentDescription = null) },
                        label = { Text(tab.label) },
                    )
                }
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Routes.OVERVIEW,
            modifier = Modifier.padding(bottom = innerPadding.calculateBottomPadding()),
        ) {
            composable(Routes.OVERVIEW) { PlaceholderScreen("Overview") }
            composable(Routes.TRANSACTIONS) { TransactionsScreen() }
            composable(Routes.IMPORT) { PlaceholderScreen("Import") }
            composable(Routes.INBOX) { PlaceholderScreen("Inbox") }
            composable(Routes.MORE) { MoreScreen(onNavigate = { navController.navigate(it) }) }

            val back: () -> Unit = { navController.popBackStack() }
            composable(Routes.CATEGORIES) { PlaceholderScreen("Categories & budgets", onBack = back) }
            composable(Routes.RULES) { PlaceholderScreen("Rules", onBack = back) }
            composable(Routes.ACCOUNTS) { PlaceholderScreen("Accounts", onBack = back) }
            composable(Routes.CHAT) { PlaceholderScreen("Chat", onBack = back) }
            composable(Routes.SETTINGS) { PlaceholderScreen("Settings", onBack = back) }
        }
    }
}
