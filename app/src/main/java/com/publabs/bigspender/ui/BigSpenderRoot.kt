package com.publabs.bigspender.ui

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.AddAPhoto
import androidx.compose.material.icons.outlined.Insights
import androidx.compose.material.icons.outlined.Category
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.publabs.bigspender.ui.chat.chatGraph
import com.publabs.bigspender.ui.components.InboxAccess
import com.publabs.bigspender.ui.components.LocalInboxAccess
import com.publabs.bigspender.ui.importing.PendingNavigationEffect
import com.publabs.bigspender.ui.importing.importGraph
import com.publabs.bigspender.ui.inbox.inboxBadgeCount
import com.publabs.bigspender.ui.inbox.inboxGraph
import com.publabs.bigspender.ui.manage.manageGraph
import com.publabs.bigspender.ui.nav.Routes
import com.publabs.bigspender.ui.overview.overviewGraph
import com.publabs.bigspender.ui.settings.settingsGraph
import com.publabs.bigspender.ui.transactions.transactionsGraph

private data class Tab(val route: String, val label: String, val icon: ImageVector)

private val TABS = listOf(
    Tab(Routes.OVERVIEW, "Overview", Icons.Outlined.Insights),
    Tab(Routes.TRANSACTIONS, "Transactions", Icons.AutoMirrored.Outlined.ReceiptLong),
    Tab(Routes.IMPORT, "Import", Icons.Outlined.AddAPhoto),
    Tab(Routes.CATEGORIES, "Categories", Icons.Outlined.Category),
)

/**
 * App scaffold: bottom navigation plus the NavHost. Each destination draws its own top bar.
 *
 * Each feature area registers its own destinations through a `NavGraphBuilder.xxxGraph(nav)`
 * extension living in its package (ui/overview, ui/transactions, ui/manage, ui/importing, ui/inbox,
 * ui/chat, ui/settings); this file only lists them. The Inbox and the non-tab screens open from the top-right
 * icons of the tab screens (`TabActions`); its dot comes from `ui/inbox/InboxNav.kt: inboxBadgeCount(container)`.
 */
@Composable
fun BigSpenderRoot() {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = backStackEntry?.destination

    val container = LocalContext.current.appContainer
    val inboxFlow = remember(container) { inboxBadgeCount(container) }
    val inboxCount by inboxFlow.collectAsStateWithLifecycle(initialValue = 0)

    val inboxAccess = remember(inboxCount, navController) {
        InboxAccess(
            waiting = inboxCount,
            open = { navController.navigate(Routes.INBOX) { launchSingleTop = true } },
            navigate = { route -> navController.navigate(route) { launchSingleTop = true } },
        )
    }
    CompositionLocalProvider(LocalInboxAccess provides inboxAccess) {
    Scaffold(
        bottomBar = {
            NavigationBar {
                TABS.forEach { tab ->
                    // A tab stays highlighted on its own sub-screens ("transactions/...").
                    val selected = currentDestination?.hierarchy?.any { dest ->
                        dest.route == tab.route || dest.route?.startsWith(tab.route + "/") == true
                    } == true
                    NavigationBarItem(
                        selected = selected,
                        onClick = {
                            // The Inbox and the menu's screens sit on top of a tab; close them.
                            Routes.OVERLAYS.forEach { navController.popBackStack(it, inclusive = true) }
                            // A tab always opens on its top screen, also when it is already showing
                            // (which closes a drill-down), so nothing is saved or restored.
                            navController.navigate(tab.route) {
                                popUpTo(navController.graph.findStartDestination().id)
                                launchSingleTop = true
                            }
                        },
                        icon = { Icon(tab.icon, contentDescription = null) },
                        label = { Text(tab.label, maxLines = 1) },
                    )
                }
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Routes.OVERVIEW,
            // The bottom bar's space is consumed here, so screens' own Scaffolds do not add it again.
            modifier = Modifier
                .padding(bottom = innerPadding.calculateBottomPadding())
                .consumeWindowInsets(PaddingValues(bottom = innerPadding.calculateBottomPadding())),
        ) {
            overviewGraph(navController)
            transactionsGraph(navController)
            importGraph(navController)
            inboxGraph(navController)
            manageGraph(navController)
            chatGraph(navController)
            settingsGraph(navController)
        }
    }
    }
    // Navigation asked for from outside the composition (a share intent opens the Import tab).
    PendingNavigationEffect(navController)
    com.publabs.bigspender.ui.settings.UpdatePrompt()
}
