package com.publabs.bigspender.ui

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.BigSpenderApp

/** The process-wide [AppContainer], from any Context. */
val Context.appContainer: AppContainer
    get() = (applicationContext as BigSpenderApp).container

/**
 * Creates (or returns the retained) ViewModel of type [VM], built from the [AppContainer]:
 *
 *     val vm = containerViewModel { TransactionsViewModel(it.transactions) }
 */
@Composable
inline fun <reified VM : ViewModel> containerViewModel(crossinline create: (AppContainer) -> VM): VM {
    val container = LocalContext.current.appContainer
    return viewModel(factory = viewModelFactory { initializer { create(container) } })
}
