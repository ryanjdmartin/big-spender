package com.publabs.bigspender.ui.chat

import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import com.publabs.bigspender.ui.nav.Routes

/** Registers "Ask your data"; called once from BigSpenderRoot's NavHost. */
fun NavGraphBuilder.chatGraph(nav: NavHostController) {
    composable(Routes.CHAT) {
        ChatScreen(onBack = { nav.popBackStack() }, onSettings = { nav.navigate(Routes.SETTINGS) })
    }
}
