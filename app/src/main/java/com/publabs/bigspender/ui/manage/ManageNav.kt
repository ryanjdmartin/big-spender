package com.publabs.bigspender.ui.manage

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Rule
import androidx.compose.material.icons.outlined.AccountBalance
import androidx.compose.material.icons.outlined.Category
import androidx.compose.material.icons.outlined.School
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.publabs.bigspender.ui.components.AppScreen
import com.publabs.bigspender.ui.components.InboxButton
import com.publabs.bigspender.ui.nav.Routes

/** The More tab and the management screens reached from it. */
fun NavGraphBuilder.manageGraph(nav: NavHostController) {
    val back: () -> Unit = { nav.popBackStack() }
    composable(Routes.MORE) { MoreScreen(onNavigate = { nav.navigate(it) { launchSingleTop = true } }) }
    composable(Routes.CATEGORIES) { CategoriesScreen(onBack = back) }
    composable(Routes.RULES) { CategoryRulesScreen(onBack = back) }
    composable(Routes.EXCLUSIONS) { ExclusionRulesScreen(onBack = back) }
    composable(Routes.MERCHANTS) { MerchantsScreen(onBack = back) }
    composable(Routes.ACCOUNTS) { AccountsScreen(onBack = back) }
}

private data class MoreItem(val route: String, val label: String, val detail: String, val icon: ImageVector)

private val MORE_ITEMS = listOf(
    MoreItem(Routes.CATEGORIES, "Categories & budgets", "Categories, subcategories, colours and monthly budgets", Icons.Outlined.Category),
    MoreItem(Routes.RULES, "Rules", "Keywords that categorise transactions automatically", Icons.AutoMirrored.Outlined.Rule),
    MoreItem(Routes.EXCLUSIONS, "Exclusions", "Patterns that keep transactions out of totals", Icons.Outlined.VisibilityOff),
    MoreItem(Routes.MERCHANTS, "Learned merchants", "What the app has learned, including AI guesses to review", Icons.Outlined.School),
    MoreItem(Routes.ACCOUNTS, "Accounts", "Cards and bank accounts", Icons.Outlined.AccountBalance),
    MoreItem(Routes.CHAT, "Ask your data", "Questions about your spending, answered from your numbers", Icons.AutoMirrored.Outlined.Chat),
    MoreItem(Routes.SETTINGS, "Settings", "Sync, household, Claude API key", Icons.Outlined.Settings),
)

@Composable
fun MoreScreen(onNavigate: (String) -> Unit) {
    AppScreen("More", actions = { InboxButton() }) { padding ->
        LazyColumn(Modifier.padding(padding)) {
            items(MORE_ITEMS, key = { it.route }) { item ->
                ListItem(
                    headlineContent = { Text(item.label) },
                    supportingContent = { Text(item.detail) },
                    leadingContent = { Icon(item.icon, contentDescription = null) },
                    trailingContent = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null) },
                    modifier = Modifier.clickable(role = Role.Button) { onNavigate(item.route) },
                )
            }
        }
    }
}
