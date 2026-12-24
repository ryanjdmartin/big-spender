package com.publabs.bigspender.ui.importing

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.BatchStatus
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.domain.ingest.StagedMatchKind
import com.publabs.bigspender.ingest.CommitResult
import com.publabs.bigspender.ingest.StagedReviewRow
import com.publabs.bigspender.ui.centsToInput
import com.publabs.bigspender.ui.components.CategoryPickerSheet
import com.publabs.bigspender.ui.containerViewModel
import com.publabs.bigspender.ui.formatCents
import com.publabs.bigspender.ui.formatDate
import com.publabs.bigspender.ui.parseCents
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

@Composable
fun ReviewScreen(
    batchId: String,
    onBack: () -> Unit,
    onViewTransactions: () -> Unit,
    onSettings: () -> Unit,
    /** Opens the columns screen for a file of a CSV import. */
    onColumns: (Int) -> Unit = {},
) {
    val vm = containerViewModel { ReviewViewModel(it, batchId) }
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, vm::messageShown)

    LaunchedEffect(state.over) { if (state.over) onBack() }

    var menuOpen by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    var categoryFor by remember { mutableStateOf<StagedReviewRow?>(null) }
    var editing by remember { mutableStateOf<StagedReviewRow?>(null) }

    val batch = state.batch
    val result = state.commitResult
    val reviewable = result == null && batch?.status == BatchStatus.STAGED && batch.error == null

    FeatureScaffold(
        title = if (result != null) "Import added" else batch?.sourceLabel?.ifBlank { null } ?: "Review import",
        onBack = onBack,
        snackbar = snackbar,
        actions = {
            if (reviewable) Box {
                IconButton(onClick = { menuOpen = true }) { Icon(Icons.Outlined.MoreVert, contentDescription = "More actions") }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("Suggest categories with AI") },
                        enabled = state.busy == null,
                        onClick = {
                            menuOpen = false
                            vm.suggestWithAi()
                        },
                    )
                    DropdownMenuItem(text = { Text("Tick all new rows") }, onClick = {
                        menuOpen = false
                        vm.setAllIncluded(true)
                    })
                    DropdownMenuItem(text = { Text("Untick everything") }, onClick = {
                        menuOpen = false
                        vm.setAllIncluded(false)
                    })
                    DropdownMenuItem(text = { Text("Discard import") }, onClick = {
                        menuOpen = false
                        confirmDiscard = true
                    })
                }
            }
        },
        bottomBar = {
            if (reviewable && state.rows.isNotEmpty()) {
                SummaryBar(state.summary, state.busy, onCommit = vm::commit)
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                result != null -> CommitResultView(result, onViewTransactions, onBack)
                // Past review without a result to show: being added or discarded right now, or over and closing.
                state.loading || (batch != null && batch.status != BatchStatus.STAGED) ->
                    CircularProgressIndicator(Modifier.align(Alignment.Center))
                batch == null -> Notice("This import no longer exists.", onBack)
                batch.error != null ->
                    Notice("This import could not be read: ${batch.error}\n\nRetry or discard it from the Import tab.", onBack)
                state.rows.isEmpty() -> Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("No transactions were found in this document.", style = MaterialTheme.typography.bodyLarge)
                    state.warnings.forEach { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    if (state.signNotes.isNotEmpty()) {
                        OutlinedButton(onClick = { onColumns(state.signNotes.first().index) }, modifier = Modifier.padding(top = 16.dp)) {
                            Text("Choose columns")
                        }
                    }
                    OutlinedButton(onClick = { confirmDiscard = true }, modifier = Modifier.padding(top = 16.dp)) { Text("Discard import") }
                }
                else -> ReviewList(
                    state = state,
                    onAccount = vm::setBatchAccount,
                    onInclude = vm::setInclude,
                    onCategory = { categoryFor = it },
                    onAcceptGuess = { row -> vm.setCategory(row.staged.id, row.staged.suggestedSubcategoryId) },
                    onEdit = { editing = it },
                    onConfirmMatch = vm::confirmMatch,
                    onClearMatch = vm::clearMatch,
                    onSuggest = vm::suggestWithAi,
                    onFilter = vm::setFilter,
                    onSettings = onSettings,
                    onFlip = vm::flip,
                    onColumns = onColumns,
                )
            }
        }
    }

    categoryFor?.let { row ->
        CategoryPickerSheet(
            onPick = {
                vm.setCategory(row.staged.id, it)
                categoryFor = null
            },
            onDismiss = { categoryFor = null },
            title = row.staged.merchant.ifBlank { row.staged.rawDescription },
            allowClear = row.staged.suggestedSubcategoryId != null,
            initialKind = if (row.staged.direction == Direction.INCOME) CategoryKind.INCOME else CategoryKind.EXPENSE,
        )
    }
    editing?.let { row ->
        EditRowDialog(
            row = row,
            onSave = { date, cents, direction, description ->
                vm.edit(row, date, cents, direction, description)
                editing = null
            },
            onDismiss = { editing = null },
        )
    }
    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("Discard this import?") },
            text = { Text("Its ${plural(state.rows.size, "row")} will be removed. Nothing has been added to your transactions.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDiscard = false
                    vm.discard()
                }) { Text("Discard") }
            },
            dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("Keep reviewing") } },
        )
    }
}

@Composable
private fun Notice(text: String, onBack: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text, style = MaterialTheme.typography.bodyLarge)
        TextButton(onClick = onBack, modifier = Modifier.padding(top = 12.dp)) { Text("Back") }
    }
}

@Composable
private fun CommitResultView(result: CommitResult, onViewTransactions: () -> Unit, onDone: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text("Done", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.padding(4.dp))
        Text("${plural(result.insertedIds.size, "transaction")} added.", style = MaterialTheme.typography.bodyLarge)
        if (result.mergedProvisionalIds.isNotEmpty()) {
            Text(
                "${plural(result.mergedProvisionalIds.size, "alert-captured transaction")} completed with the statement's details.",
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        if (result.skipped > 0) {
            Text(
                "${plural(result.skipped, "row")} skipped (duplicates or unticked).",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            "Transfers, card payments and reimbursements among them are matched up automatically; anything unsure appears in the Inbox.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 12.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(top = 20.dp)) {
            Button(onClick = onViewTransactions) { Text("View transactions") }
            OutlinedButton(onClick = onDone) { Text("Done") }
        }
    }
}

@Composable
private fun SummaryBar(summary: ReviewSummary, busy: String?, onCommit: () -> Unit) {
    Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            if (busy != null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 6.dp))
            val parts = buildList {
                add("${summary.newCount} new")
                if (summary.mergeCount > 0) add("${summary.mergeCount} completing alerts")
                add("${plural(summary.duplicatesSkipped, "duplicate")} skipped")
                if (summary.uncheckedCount > 0) add("${summary.uncheckedCount} unticked")
            }
            Text(parts.joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
            val totals = buildList {
                if (summary.expenseCents > 0 || summary.incomeCents == 0L) add("Total spent ${formatCents(summary.expenseCents)}")
                if (summary.incomeCents > 0) add("received ${formatCents(summary.incomeCents)}")
                if (summary.uncategorized > 0) add("${summary.uncategorized} uncategorised")
            }
            Text(totals.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
                val hint = when {
                    busy != null -> busy
                    summary.missingAccount > 0 -> "Pick the account first"
                    summary.writeCount == 0 -> "Nothing is ticked"
                    summary.possibleMatches > 0 -> "${plural(summary.possibleMatches, "possible match", "possible matches")} unanswered: added as new"
                    else -> ""
                }
                Text(
                    hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (summary.missingAccount > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = onCommit, enabled = busy == null && summary.canCommit) {
                    Text(if (summary.writeCount > 0) "Add ${summary.writeCount}" else "Add")
                }
            }
        }
    }
}

@Composable
private fun ReviewList(
    state: ReviewUiState,
    onAccount: (String) -> Unit,
    onInclude: (String, Boolean) -> Unit,
    onCategory: (StagedReviewRow) -> Unit,
    onAcceptGuess: (StagedReviewRow) -> Unit,
    onEdit: (StagedReviewRow) -> Unit,
    onConfirmMatch: (String) -> Unit,
    onClearMatch: (String) -> Unit,
    onSuggest: () -> Unit,
    onFilter: (ReviewFilter) -> Unit,
    onSettings: () -> Unit,
    onFlip: (Int) -> Unit,
    onColumns: (Int) -> Unit,
) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item(key = "account") {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text("Account", style = MaterialTheme.typography.titleSmall)
                val note = when {
                    state.mixedAccounts -> "Rows are on different accounts. Tap one to put every row on it."
                    state.batchAccountId == null ->
                        "Which account is this from?" + (state.accountHint?.let { " The document says \"$it\"." } ?: "")
                    else -> null
                }
                if (note != null) {
                    Text(
                        note,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.batchAccountId == null && !state.mixedAccounts) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.accounts.forEach { account ->
                        FilterChip(
                            selected = state.batchAccountId == account.id,
                            onClick = { onAccount(account.id) },
                            label = { Text(account.name) },
                        )
                    }
                }
                if (state.accounts.isEmpty()) {
                    Text("No accounts exist yet. Add one under More > Accounts.", color = MaterialTheme.colorScheme.error)
                }
            }
        }
        if (state.signNotes.isNotEmpty()) {
            item(key = "signs") {
                val several = state.signNotes.size > 1
                Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 4.dp)) {
                        state.signNotes.forEach { note ->
                            Text(
                                if (several) "${note.fileName}: ${note.text}" else note.text,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = { onFlip(note.index) }, enabled = state.busy == null) {
                                    Text("Flip in/out for all rows")
                                }
                                TextButton(onClick = { onColumns(note.index) }, enabled = state.busy == null) { Text("Columns") }
                            }
                        }
                    }
                }
            }
        }
        if (state.warnings.isNotEmpty()) {
            item(key = "warnings") {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text("Check these", style = MaterialTheme.typography.titleSmall)
                        state.warnings.forEach { Text("• $it", style = MaterialTheme.typography.bodyMedium) }
                    }
                }
            }
        }
        if (state.summary.uncategorized > 0) {
            item(key = "suggest") {
                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${plural(state.summary.uncategorized, "row")} without a category.",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    if (state.hasApiKey) {
                        TextButton(onClick = onSuggest, enabled = state.busy == null) { Text("Suggest with AI") }
                    } else {
                        TextButton(onClick = onSettings) { Text("Add API key") }
                    }
                }
            }
        }
        // Only worth offering when it would narrow the list.
        val views = ReviewFilter.entries.filter { it == ReviewFilter.ALL || state.filterCounts.getValue(it) in 1 until state.rows.size }
        if (views.size > 1) {
            item(key = "filter") {
                Row(
                    Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    views.forEach { view ->
                        FilterChip(
                            selected = state.filter == view,
                            onClick = { onFilter(view) },
                            label = { Text("${view.label} (${state.filterCounts.getValue(view)})") },
                        )
                    }
                }
            }
        }
        items(state.shownRows, key = { it.staged.id }) { row ->
            ReviewRowCard(
                row = row,
                state = state,
                onInclude = { onInclude(row.staged.id, it) },
                onCategory = { onCategory(row) },
                onAcceptGuess = { onAcceptGuess(row) },
                onEdit = { onEdit(row) },
                onConfirmMatch = { onConfirmMatch(row.staged.id) },
                onClearMatch = { onClearMatch(row.staged.id) },
            )
        }
    }
}

private fun describe(t: Transaction): String =
    if (t.isSecret) "a hidden transaction" else "${t.merchant.ifBlank { t.rawDescription }}, ${formatCents(t.amountCents)} on ${formatDate(t.date)}"

@Composable
private fun ReviewRowCard(
    row: StagedReviewRow,
    state: ReviewUiState,
    onInclude: (Boolean) -> Unit,
    onCategory: () -> Unit,
    onAcceptGuess: () -> Unit,
    onEdit: () -> Unit,
    onConfirmMatch: () -> Unit,
    onClearMatch: () -> Unit,
) {
    val staged = row.staged
    val muted = !staged.include
    val textColor = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (muted) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Column(Modifier.padding(start = 4.dp, end = 8.dp, top = 4.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = staged.include, onCheckedChange = onInclude)
                Column(Modifier.weight(1f)) {
                    Text(
                        staged.merchant.ifBlank { staged.rawDescription },
                        style = MaterialTheme.typography.bodyLarge,
                        color = textColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val details = buildList {
                        add(formatDate(staged.date))
                        if (state.mixedAccounts) add(staged.accountId?.let { state.accountById[it]?.name } ?: "no account")
                        if (staged.provisional) add("pending")
                        if (!staged.merchant.equals(staged.rawDescription, ignoreCase = true) && staged.merchant.isNotBlank()) add(staged.rawDescription)
                    }
                    Text(
                        details.joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    val income = staged.direction == Direction.INCOME
                    Text(
                        (if (income) "+" else "") + formatCents(staged.amountCents),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = if (income && !muted) MaterialTheme.colorScheme.primary else textColor,
                    )
                    Text(
                        if (income) "money in" else "spent",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onEdit) { Icon(Icons.Outlined.Edit, contentDescription = "Edit row") }
            }

            Column(Modifier.padding(start = 48.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                when (row.kind) {
                    StagedMatchKind.NEW -> Unit
                    StagedMatchKind.DUPLICATE -> KindLabel(
                        "Duplicate",
                        "Already in your transactions" + (row.matched?.let { ": ${describe(it)}" } ?: "") +
                            ". Tick it only if it really is a separate purchase.",
                    )
                    StagedMatchKind.IN_BATCH_DUPLICATE -> KindLabel(
                        "Repeated",
                        "The same row appears in another screenshot of this import. Tick it if it is a separate purchase.",
                    )
                    StagedMatchKind.PROVISIONAL_MERGE -> KindLabel(
                        "Completes an alert",
                        "Will complete the alert-captured transaction" + (row.matched?.let { " (${describe(it)})" } ?: "") +
                            " instead of adding a second one.",
                        action = "Different transaction" to onClearMatch,
                    )
                    StagedMatchKind.POSSIBLE_PROVISIONAL_MATCH -> {
                        KindLabel(
                            "Possible match",
                            "Might be the final version of an alert-captured transaction" +
                                (row.matched?.let { ": ${describe(it)}" } ?: "") + ". Is it the same purchase?",
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = onConfirmMatch) { Text("Same transaction") }
                            TextButton(onClick = onClearMatch) { Text("Different") }
                        }
                    }
                }
                row.excludedByRule?.let { rule ->
                    KindLabel(
                        "Excluded",
                        "Will be left out of totals by the exclusion rule \"${rule.pattern}\".",
                    )
                }
                val label = staged.suggestedSubcategoryId?.let { state.categoryById[it] }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistChip(
                        onClick = onCategory,
                        label = {
                            Text(
                                when {
                                    label == null -> "Choose category"
                                    !row.categoryWillApply -> "AI guess: ${label.name}?"
                                    else -> label.path
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                    )
                    if (label != null && !row.categoryWillApply) {
                        TextButton(onClick = onAcceptGuess) { Text("Use it") }
                    } else if (label != null) {
                        val source = when (staged.suggestionSource) {
                            CategorySource.MANUAL -> "your pick"
                            CategorySource.FILE -> "from the file"
                            CategorySource.INDEX -> "learned"
                            CategorySource.RULE -> "rule"
                            CategorySource.AI -> "AI"
                            CategorySource.NONE -> ""
                        }
                        Text(source, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (label != null && !row.categoryWillApply) {
                    Text(
                        "Claude was not sure, so this guess is not applied unless you use it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun KindLabel(tag: String, text: String, action: Pair<String, () -> Unit>? = null) {
    Column {
        Row(verticalAlignment = Alignment.Top) {
            Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.extraSmall) {
                Text(
                    tag.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (action != null) TextButton(onClick = action.second) { Text(action.first) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditRowDialog(
    row: StagedReviewRow,
    onSave: (LocalDate, Long, Direction, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val staged = row.staged
    var description by remember { mutableStateOf(staged.rawDescription) }
    var amount by remember { mutableStateOf(centsToInput(staged.amountCents)) }
    var direction by remember { mutableStateOf(staged.direction) }
    var date by remember { mutableStateOf(staged.date) }
    var pickingDate by remember { mutableStateOf(false) }
    val cents = parseCents(amount)
    val valid = cents != null && cents > 0 && description.isNotBlank()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Fix this row") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Description") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = amount,
                    onValueChange = { amount = it },
                    label = { Text("Amount") },
                    prefix = { Text("$") },
                    isError = cents == null || cents <= 0,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = direction == Direction.EXPENSE, onClick = { direction = Direction.EXPENSE }, label = { Text("Spent") })
                    FilterChip(selected = direction == Direction.INCOME, onClick = { direction = Direction.INCOME }, label = { Text("Money in") })
                }
                OutlinedButton(onClick = { pickingDate = true }) { Text("Date: ${formatDate(date)}") }
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = { onSave(date, cents ?: 0, direction, description) }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )

    if (pickingDate) {
        val pickerState = rememberDatePickerState(
            initialSelectedDateMillis = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
        )
        DatePickerDialog(
            onDismissRequest = { pickingDate = false },
            confirmButton = {
                TextButton(onClick = {
                    pickerState.selectedDateMillis?.let { date = Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate() }
                    pickingDate = false
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { pickingDate = false }) { Text("Cancel") } },
        ) {
            DatePicker(state = pickerState)
        }
    }
}
