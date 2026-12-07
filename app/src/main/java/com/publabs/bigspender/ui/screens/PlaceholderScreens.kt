package com.publabs.bigspender.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.automirrored.outlined.Rule
import androidx.compose.material.icons.outlined.AccountBalance
import androidx.compose.material.icons.outlined.Category
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import com.publabs.bigspender.ui.nav.Routes

/** Top bar + content frame shared by the shell's screens. [onBack] adds a back arrow. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScreenScaffold(
    title: String,
    onBack: (() -> Unit)? = null,
    content: @Composable (Modifier) -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                        }
                    }
                },
            )
        },
    ) { padding ->
        content(Modifier.padding(top = padding.calculateTopPadding()).fillMaxSize())
    }
}

/** Stand-in for a screen that has not been built yet. */
@Composable
fun PlaceholderScreen(title: String, onBack: (() -> Unit)? = null) {
    ScreenScaffold(title, onBack) { modifier ->
        Box(modifier, contentAlignment = Alignment.Center) {
            Text(
                "$title: coming soon",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private data class MoreItem(val route: String, val label: String, val icon: ImageVector)

private val MORE_ITEMS = listOf(
    MoreItem(Routes.CATEGORIES, "Categories & budgets", Icons.Outlined.Category),
    MoreItem(Routes.RULES, "Rules", Icons.AutoMirrored.Outlined.Rule),
    MoreItem(Routes.ACCOUNTS, "Accounts", Icons.Outlined.AccountBalance),
    MoreItem(Routes.CHAT, "Chat", Icons.AutoMirrored.Outlined.Chat),
    MoreItem(Routes.SETTINGS, "Settings", Icons.Outlined.Settings),
)

@Composable
fun MoreScreen(onNavigate: (String) -> Unit) {
    ScreenScaffold("More") { modifier ->
        Column(modifier) {
            MORE_ITEMS.forEach { item ->
                ListItem(
                    headlineContent = { Text(item.label) },
                    leadingContent = { Icon(item.icon, contentDescription = null) },
                    modifier = Modifier.clickable { onNavigate(item.route) },
                )
            }
        }
    }
}
