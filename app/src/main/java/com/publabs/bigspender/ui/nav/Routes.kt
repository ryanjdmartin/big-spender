package com.publabs.bigspender.ui.nav

import java.time.LocalDate

/**
 * Navigation route names. Screens that take arguments add a builder function here
 * (e.g. `fun transactionDetail(id: String) = "transactions/detail/$id"`) next to the pattern constant.
 *
 * Convention: a tab's own screens start with the tab's route ("transactions/...") so the tab stays
 * highlighted, and each feature area registers its destinations from its own file through a
 * `NavGraphBuilder.xxxGraph(nav)` extension that BigSpenderRoot calls.
 */
object Routes {
    // Bottom navigation tabs.
    const val OVERVIEW = "overview"
    const val TRANSACTIONS = "transactions"
    const val IMPORT = "import"
    const val CATEGORIES = "categories"

    /** Opened from the envelope at the top right of the tab screens. */
    const val INBOX = "inbox"

    // Reached from the three-dot menu at the top right of the tab screens.
    const val RULES = "more/rules"
    const val EXCLUSIONS = "more/exclusions"
    const val MERCHANTS = "more/merchants"
    const val ACCOUNTS = "more/accounts"
    const val CHAT = "more/chat"
    const val SETTINGS = "more/settings"
    /** The log of linked transfers, card payments and reimbursements, each with an Undo. */
    const val LINKS = "more/links"

    /**
     * Screens that open over whichever tab is showing. Tapping a tab closes them first, so they
     * never become part of a tab's remembered state.
     */
    val OVERLAYS: List<String> = listOf(INBOX, RULES, EXCLUSIONS, MERCHANTS, ACCOUNTS, CHAT, SETTINGS, LINKS)

    // Overview drill-down: one category's subcategories for a date range.
    const val OVERVIEW_CATEGORY = "overview/category/{categoryId}?from={from}&to={to}&kind={kind}"
    fun overviewCategory(categoryId: String, from: LocalDate, to: LocalDate, income: Boolean = false): String =
        "overview/category/$categoryId?from=$from&to=$to&kind=${if (income) "income" else "expense"}"

    // Transactions.
    /** The list with a preset filter and a back arrow (drill-downs and "N uncategorised" links). */
    const val TRANSACTIONS_FILTERED = "transactions/list?from={from}&to={to}&categoryId={categoryId}" +
        "&subcategoryId={subcategoryId}&uncategorized={uncategorized}&provisional={provisional}"
    fun transactionsFiltered(
        from: LocalDate? = null,
        to: LocalDate? = null,
        categoryId: String? = null,
        subcategoryId: String? = null,
        uncategorized: Boolean = false,
        provisional: Boolean = false,
    ): String = buildString {
        append("transactions/list?uncategorized=").append(uncategorized).append("&provisional=").append(provisional)
        if (from != null) append("&from=").append(from)
        if (to != null) append("&to=").append(to)
        if (categoryId != null) append("&categoryId=").append(categoryId)
        if (subcategoryId != null) append("&subcategoryId=").append(subcategoryId)
    }

    const val TRANSACTION_DETAIL = "transactions/detail/{id}"
    fun transactionDetail(id: String): String = "transactions/detail/$id"
    const val TRANSACTION_EDIT = "transactions/edit/{id}"
    fun transactionEdit(id: String): String = "transactions/edit/$id"
    const val TRANSACTION_ADD = "transactions/add"
    /** Walks through uncategorised merchants one at a time. */
    const val TRIAGE = "transactions/triage"

    /** Tabs in display order. */
    val TOP_LEVEL: List<String> = listOf(OVERVIEW, TRANSACTIONS, IMPORT, CATEGORIES)
}
