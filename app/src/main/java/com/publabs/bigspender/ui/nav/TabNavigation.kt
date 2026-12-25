package com.publabs.bigspender.ui.nav

import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController

/**
 * Opens the bottom tab [route] on its top screen and closes everything else: a drill-down, the
 * Inbox, the menu's screens. The bottom bar and every jump to a tab from inside the app use this.
 *
 * Nothing is saved or restored. The Inbox can be open over the very tab that something in it leads
 * to, and restoring that tab would bring the Inbox back instead of showing the tab.
 */
fun NavHostController.switchTab(route: String) {
    navigate(route) {
        popUpTo(graph.findStartDestination().id)
        launchSingleTop = true
    }
}
