package com.publabs.bigspender.ui.overview

import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.publabs.bigspender.domain.report.DateRange
import com.publabs.bigspender.ui.formatDate
import com.publabs.bigspender.ui.formatDateShort
import com.publabs.bigspender.ui.nav.Routes
import java.time.LocalDate

fun NavGraphBuilder.overviewGraph(nav: NavHostController) {
    composable(Routes.OVERVIEW) {
        OverviewScreen(
            OverviewActions(
                openCategory = { categoryId, range, income ->
                    if (categoryId == null) {
                        nav.navigate(Routes.transactionsFiltered(range.from, range.to, uncategorized = true))
                    } else {
                        nav.navigate(Routes.overviewCategory(categoryId, range.from, range.to, income))
                    }
                },
                openUncategorized = { nav.navigate(Routes.TRIAGE) },
                openProvisional = { nav.navigate(Routes.transactionsFiltered(provisional = true)) },
                openSubcategoryTransactions = { subcategoryId, range ->
                    nav.navigate(Routes.transactionsFiltered(range.from, range.to, subcategoryId = subcategoryId))
                },
            ),
        )
    }
    composable(
        Routes.OVERVIEW_CATEGORY,
        arguments = listOf(
            navArgument("categoryId") { type = NavType.StringType },
            navArgument("from") { type = NavType.StringType; nullable = true },
            navArgument("to") { type = NavType.StringType; nullable = true },
            navArgument("kind") { type = NavType.StringType; nullable = true },
        ),
    ) { entry ->
        val args = entry.arguments
        val categoryId = args?.getString("categoryId").orEmpty()
        val today = LocalDate.now()
        val from = args?.getString("from")?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: today.withDayOfMonth(1)
        val to = args?.getString("to")?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.takeIf { !it.isBefore(from) } ?: from
        val range = DateRange(from, to)
        CategoryDrillScreen(
            categoryId = categoryId,
            range = range,
            income = args?.getString("kind") == "income",
            periodLabel = "${formatDateShort(from)} – ${formatDate(to)}",
            onBack = { nav.popBackStack() },
            onOpenSubcategory = { subcategoryId ->
                nav.navigate(
                    if (subcategoryId == null) Routes.transactionsFiltered(from, to, categoryId = categoryId)
                    else Routes.transactionsFiltered(from, to, subcategoryId = subcategoryId),
                )
            },
            onOpenAll = { nav.navigate(Routes.transactionsFiltered(from, to, categoryId = categoryId)) },
        )
    }
}
