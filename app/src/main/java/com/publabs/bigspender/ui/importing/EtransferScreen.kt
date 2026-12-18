package com.publabs.bigspender.ui.importing

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.domain.etransfer.EtransferMatch
import com.publabs.bigspender.ui.containerViewModel
import com.publabs.bigspender.ui.formatCents
import com.publabs.bigspender.ui.formatDate

/** Screenshots of the bank's e-Transfer history put names on the coded e-transfer rows. */
@Composable
fun EtransferScreen(onBack: () -> Unit, onSettings: () -> Unit) {
    val vm = containerViewModel { EtransferViewModel(it) }
    val state by vm.state.collectAsStateWithLifecycle()
    val resolver = LocalContext.current.applicationContext.contentResolver
    val snackbar = remember { SnackbarHostState() }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(8)) { uris -> vm.read(resolver, uris) }
    val onPick = {
        runCatching { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
        Unit
    }

    FeatureScaffold(
        title = "Name e-transfers",
        onBack = onBack,
        snackbar = snackbar,
        bottomBar = {
            if (state.step == EtransferStep.REVIEW) {
                Surface(tonalElevation = 3.dp) {
                    Button(
                        onClick = vm::save,
                        enabled = state.chosen.isNotEmpty() && !state.saving,
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                    ) { Text(if (state.chosen.isEmpty()) "Nothing ticked" else "Name ${state.chosen.size} transfer" + if (state.chosen.size == 1) "" else "s") }
                }
            }
        },
    ) { padding ->
        val modifier = Modifier.fillMaxSize().padding(padding)
        when (state.step) {
            EtransferStep.PICK -> Column(modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "A bank statement shows an e-transfer only as a code, with no name. The bank's Interac e-Transfer history " +
                        "does list who each one went to or came from.",
                    style = MaterialTheme.typography.bodyLarge,
                )
                Text(
                    "Open that history in the bank's app or website, take screenshots (scroll and take several if needed), then " +
                        "choose them here. Claude reads the names, Big Spender matches them to the bank rows by date and amount, " +
                        "and you confirm.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!state.hasApiKey) {
                    Text("This needs a Claude API key, and none is saved yet.", color = MaterialTheme.colorScheme.error)
                    OutlinedButton(onClick = onSettings) { Text("Open Settings") }
                }
                Button(onClick = onPick, modifier = Modifier.fillMaxWidth()) { Text("Choose screenshots") }
            }

            EtransferStep.READING -> Column(modifier.padding(24.dp), verticalArrangement = Arrangement.Center) {
                Text("Claude is reading the transfers", style = MaterialTheme.typography.titleMedium)
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 12.dp))
                Text("This usually takes 10 to 30 seconds. Stay on this screen until it finishes.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            EtransferStep.FAILED -> Column(modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("That did not work", style = MaterialTheme.typography.titleMedium)
                Text(state.error.orEmpty(), color = MaterialTheme.colorScheme.error)
                if (!state.hasApiKey) Button(onClick = onSettings) { Text("Open Settings") }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = vm::retry) { Text("Retry") }
                    TextButton(onClick = vm::reset) { Text("Use other screenshots") }
                }
            }

            EtransferStep.REVIEW -> LazyColumn(modifier, contentPadding = PaddingValues(vertical = 8.dp)) {
                item(key = "summary") {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "${state.matches.size} transfers read, ${state.matches.size - state.unmatched} found among the bank rows.",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        if (state.unmatched > 0) {
                            Text(
                                "Those not found may not be imported yet; import that account's CSV and run this again.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        state.warnings.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary) }
                    }
                }
                itemsIndexed(state.matches) { index, match ->
                    MatchRow(match, index in state.chosen, state.accountNames) { vm.toggle(index) }
                    HorizontalDivider()
                }
            }

            EtransferStep.SAVED -> Column(modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("${state.labelled} transfer" + (if (state.labelled == 1) "" else "s") + " named", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Each row now shows the person. Categorise one and the rest for that person follow, unless you pick " +
                        "\"just this one\".",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = onBack) { Text("Done") }
                TextButton(onClick = vm::reset) { Text("Read more screenshots") }
            }
        }
    }
}

@Composable
private fun MatchRow(match: EtransferMatch, checked: Boolean, accountNames: Map<String, String>, onToggle: () -> Unit) {
    val entry = match.entry
    val row = match.transaction
    Row(
        Modifier.fillMaxWidth()
            .then(if (row != null) Modifier.clickable(role = Role.Checkbox, onClick = onToggle) else Modifier)
            .padding(start = 4.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = row != null, modifier = Modifier.padding(12.dp))
        Column(Modifier.weight(1f)) {
            Text((if (entry.direction == Direction.INCOME) "From " else "To ") + entry.person, style = MaterialTheme.typography.bodyLarge)
            entry.memo?.let { Text("\"$it\"", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            val small = MaterialTheme.typography.bodySmall
            when {
                row == null -> Text("${formatDate(entry.date)} · no bank row found", style = small, color = MaterialTheme.colorScheme.error)
                else -> {
                    Text(
                        "${formatDate(row.date)} · ${accountNames[row.accountId] ?: "Unknown account"} · ${row.rawDescription}",
                        style = small,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (match.alreadyLabelled) Text("Already named", style = small, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (match.uncertain) {
                        Text(
                            "Another transfer of the same amount went to someone else around then, so check this is the right row.",
                            style = small,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                }
            }
        }
        Text((if (entry.direction == Direction.INCOME) "+" else "") + formatCents(entry.amountCents), style = MaterialTheme.typography.bodyLarge)
    }
}
