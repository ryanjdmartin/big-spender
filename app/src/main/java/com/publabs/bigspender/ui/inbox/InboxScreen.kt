package com.publabs.bigspender.ui.inbox

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.publabs.bigspender.data.model.DetectedBy
import com.publabs.bigspender.ui.containerViewModel
import com.publabs.bigspender.ui.importing.DateText
import com.publabs.bigspender.ui.importing.FeatureScaffold
import com.publabs.bigspender.ui.importing.MessageEffect
import com.publabs.bigspender.ui.importing.SectionHeader
import com.publabs.bigspender.ui.importing.plural

@Composable
fun InboxScreen(
    onBack: () -> Unit,
    onOpenUncategorized: () -> Unit,
    onOpenImport: () -> Unit,
    onReviewBatch: (String) -> Unit,
) {
    val vm = containerViewModel { InboxViewModel(it) }
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, vm::messageShown)

    FeatureScaffold(
        title = "Inbox",
        onBack = onBack,
        snackbar = snackbar,
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (!state.loading && state.isEmpty) {
                item(key = "empty") {
                    Column(Modifier.fillMaxWidth().padding(24.dp)) {
                        Text("Nothing needs a decision", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Possible transfers, card payments and reimbursements appear here when Big Spender is not sure enough to link them itself.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            items(state.stagedBatches, key = { "batch-" + it.id }) { batch ->
                val failed = batch.error != null
                Card(
                    onClick = { if (failed) onOpenImport() else onReviewBatch(batch.id) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                ) {
                    ListItem(
                        colors = androidx.compose.material3.ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                        headlineContent = { Text(if (failed) "An import needs a retry" else "An import is waiting for review") },
                        supportingContent = { Text("${batch.sourceLabel.ifBlank { "Import" }} · ${DateText.ago(batch.createdAt)}") },
                        trailingContent = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null) },
                    )
                }
            }
            if (state.uncategorized > 0) {
                item(key = "uncategorized") {
                    Card(onClick = onOpenUncategorized, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                        ListItem(
                            colors = androidx.compose.material3.ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                            headlineContent = { Text("${plural(state.uncategorized, "transaction")} without a category") },
                            supportingContent = { Text("Go through them one merchant at a time.") },
                            trailingContent = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null) },
                        )
                    }
                }
            }

            if (state.suggestions.isNotEmpty()) {
                item(key = "suggestions-header") { SectionHeader("Is this right?") }
                items(state.suggestions, key = { "s-" + it.link.id }) { card ->
                    SuggestionCard(
                        card = card,
                        accounts = state.accountNames,
                        busy = card.link.id in state.busy,
                        onConfirm = { vm.confirm(card.link.id) },
                        onReject = { vm.reject(card.link.id) },
                    )
                }
            }

        }
    }
}

/**
 * Every link made between transactions (transfers, card payments, reimbursements), newest first.
 * Links applied automatically only appear here, not in the Inbox; each can be undone.
 */
@Composable
fun LinksLogScreen(onBack: () -> Unit) {
    val vm = containerViewModel { InboxViewModel(it) }
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, vm::messageShown)

    FeatureScaffold(
        title = "Transfers & payments",
        onBack = onBack,
        snackbar = snackbar,
        actions = {
            TextButton(onClick = vm::rescan, enabled = !state.scanning) { Text(if (state.scanning) "Scanning" else "Re-scan") }
        },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            item(key = "intro") {
                Text(
                    "Money moved between your own accounts, card payments and reimbursements are linked so they do not count as spending or income. Anything linked wrongly can be undone here.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
            if (state.log.isEmpty() && !state.loading) {
                item(key = "log-empty") { Text("No links yet.", modifier = Modifier.padding(horizontal = 16.dp)) }
            }
            items(state.log, key = { "l-" + it.link.id }) { card ->
                LogRow(card, busy = card.link.id in state.busy, onUndo = { vm.undo(card.link.id) })
            }
        }
    }
}

@Composable
private fun SuggestionCard(
    card: LinkCard,
    accounts: Map<String, String>,
    busy: Boolean,
    onConfirm: () -> Unit,
    onReject: () -> Unit,
) {
    val link = card.link
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                InboxText.question(link.type, card.members, link.transactionIdList.size, accounts),
                style = MaterialTheme.typography.bodyLarge,
            )
            if (link.reason.isNotBlank()) {
                Text(
                    (if (link.detectedBy == DetectedBy.AI) "Claude: " else "Why: ") + link.reason,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Text(InboxText.effect(link.type), style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                Button(onClick = onConfirm, enabled = !busy && card.members.isNotEmpty()) { Text("Confirm") }
                OutlinedButton(onClick = onReject, enabled = !busy) { Text("Not related") }
            }
        }
    }
}

@Composable
private fun LogRow(card: LinkCard, busy: Boolean, onUndo: () -> Unit) {
    val link = card.link
    val active = link.status.isActive
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).alpha(if (active) 1f else 0.55f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                "${InboxText.label(link.type)} · ${InboxText.status(link.status)}",
                style = MaterialTheme.typography.labelLarge,
            )
            Text(InboxText.logLine(card.members), style = MaterialTheme.typography.bodyMedium)
            val time = DateText.dateTime(link.resolvedAt ?: link.createdAt)
            Text(
                if (link.reason.isBlank()) time else "$time · ${link.reason}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (active) TextButton(onClick = onUndo, enabled = !busy) { Text("Undo") }
    }
}
