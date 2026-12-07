package com.publabs.bigspender.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.data.repo.TransactionRepository
import com.publabs.bigspender.ui.containerViewModel
import com.publabs.bigspender.ui.formatCents
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

class TransactionsViewModel(transactions: TransactionRepository) : ViewModel() {
    /** Null while the first query is running. */
    val rows: StateFlow<List<Transaction>?> = transactions.observe(TransactionFilter(limit = 500))
        .map<List<Transaction>, List<Transaction>?> { it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
}

/** Placeholder list that proves the database wiring; the real screen replaces it. */
@Composable
fun TransactionsScreen() {
    val viewModel = containerViewModel { TransactionsViewModel(it.transactions) }
    val rows by viewModel.rows.collectAsStateWithLifecycle()

    ScreenScaffold("Transactions") { modifier ->
        val list = rows
        when {
            list == null -> Box(modifier)
            list.isEmpty() -> Box(modifier, contentAlignment = Alignment.Center) {
                Text(
                    "No transactions yet.\nImport a screenshot or statement to get started.",
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(24.dp),
                )
            }
            else -> LazyColumn(modifier) {
                items(list, key = { it.id }) { row ->
                    ListItem(
                        headlineContent = { Text(row.merchant.ifBlank { row.rawDescription }) },
                        supportingContent = { Text(row.date.toString()) },
                        trailingContent = {
                            val sign = if (row.direction == Direction.INCOME) "+" else ""
                            Text(sign + formatCents(row.amountCents), style = MaterialTheme.typography.bodyLarge)
                        },
                    )
                    HorizontalDivider()
                }
            }
        }
    }
}
