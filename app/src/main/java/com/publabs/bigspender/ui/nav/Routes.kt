package com.publabs.bigspender.ui.nav

/**
 * Navigation route names. Screens that take arguments add a builder function here
 * (e.g. `fun transactionDetail(id: String) = "transaction/$id"`) next to the pattern constant.
 */
object Routes {
    // Bottom navigation tabs.
    const val OVERVIEW = "overview"
    const val TRANSACTIONS = "transactions"
    const val IMPORT = "import"
    const val INBOX = "inbox"
    const val MORE = "more"

    // Reached from More.
    const val CATEGORIES = "more/categories"
    const val RULES = "more/rules"
    const val ACCOUNTS = "more/accounts"
    const val CHAT = "more/chat"
    const val SETTINGS = "more/settings"

    /** Tabs in display order. */
    val TOP_LEVEL: List<String> = listOf(OVERVIEW, TRANSACTIONS, IMPORT, INBOX, MORE)
}
