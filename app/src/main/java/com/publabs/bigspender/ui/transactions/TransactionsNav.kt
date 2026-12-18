package com.publabs.bigspender.ui.transactions

import com.publabs.bigspender.ui.importing.ImportRoutes
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.publabs.bigspender.ui.nav.Routes
import java.time.LocalDate

fun NavGraphBuilder.transactionsGraph(nav: NavHostController) {
    val open: (String) -> Unit = { nav.navigate(Routes.transactionDetail(it)) }
    val add: () -> Unit = { nav.navigate(Routes.TRANSACTION_ADD) }
    val triage: () -> Unit = { nav.navigate(Routes.TRIAGE) }
    val back: () -> Unit = { nav.popBackStack() }

    composable(Routes.TRANSACTIONS) {
        TransactionsScreen(onOpen = open, onAdd = add, onTriage = triage)
    }
    composable(
        Routes.TRANSACTIONS_FILTERED,
        arguments = listOf("from", "to", "categoryId", "subcategoryId").map { name ->
            navArgument(name) { type = NavType.StringType; nullable = true }
        } + listOf("uncategorized", "provisional").map { name ->
            navArgument(name) { type = NavType.BoolType; defaultValue = false }
        },
    ) { entry ->
        TransactionsScreen(onOpen = open, onAdd = add, onTriage = triage, initialFilter = filterFrom(entry), onBack = back)
    }
    composable(Routes.TRANSACTION_DETAIL, arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
        val id = entry.arguments?.getString("id").orEmpty()
        TransactionDetailScreen(
            id = id,
            onBack = back,
            onEdit = { nav.navigate(Routes.transactionEdit(id)) },
            onOpenOther = open,
            onReceipt = { nav.navigate(ImportRoutes.receiptSplit(id)) },
        )
    }
    composable(Routes.TRANSACTION_EDIT, arguments = listOf(navArgument("id") { type = NavType.StringType })) { entry ->
        TransactionEditScreen(id = entry.arguments?.getString("id"), onDone = back)
    }
    composable(Routes.TRANSACTION_ADD) { TransactionEditScreen(id = null, onDone = back) }
    composable(Routes.TRIAGE) { TriageScreen(onBack = back, onOpen = open) }
}

private fun filterFrom(entry: NavBackStackEntry): TxFilterState {
    val args = entry.arguments
    fun date(name: String): LocalDate? = args?.getString(name)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    return TxFilterState(
        from = date("from"),
        to = date("to"),
        categoryId = args?.getString("categoryId"),
        subcategoryId = args?.getString("subcategoryId"),
        uncategorizedOnly = args?.getBoolean("uncategorized") ?: false,
        provisionalOnly = args?.getBoolean("provisional") ?: false,
        // A drill-down from a report shows what the report counted; excluded rows stay hidden.
    )
}
