package com.publabs.bigspender.ui.transactions

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.TaskAlt
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.domain.categorize.AiSuggestion
import com.publabs.bigspender.domain.categorize.CategorizeAllResult
import com.publabs.bigspender.ui.components.AppScreen
import com.publabs.bigspender.ui.components.CategoryLookup
import com.publabs.bigspender.ui.components.CategoryPickerSheet
import com.publabs.bigspender.ui.components.CategoryPickerViewModel
import com.publabs.bigspender.ui.components.ColorDot
import com.publabs.bigspender.ui.components.EmptyState
import com.publabs.bigspender.ui.components.LoadingBox
import com.publabs.bigspender.ui.components.SnackbarMessages
import com.publabs.bigspender.ui.containerViewModel
import com.publabs.bigspender.ui.formatCents
import com.publabs.bigspender.ui.formatDate
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Uncategorised transactions of one merchant (and direction), to be categorised in one go. */
data class TriageGroup(
    val key: String,
    val title: String,
    val direction: Direction,
    val totalCents: Long,
    /** Newest first. */
    val rows: List<Transaction>,
)

/** Groups uncategorised rows by merchant and direction, the largest total first. */
fun triageGroups(rows: List<Transaction>): List<TriageGroup> =
    rows.groupBy { "${it.normalizedMerchant.ifBlank { it.rawDescription.trim().lowercase() }}|${it.direction}" }
        .map { (key, members) ->
            val sorted = members.sortedByDescending { it.date }
            val first = sorted.first()
            TriageGroup(
                key = key,
                title = first.merchant.ifBlank { first.rawDescription }.ifBlank { "No description" },
                direction = first.direction,
                totalCents = members.sumOf { it.amountCents },
                rows = sorted,
            )
        }
        .sortedWith(compareByDescending<TriageGroup> { it.totalCents }.thenBy { it.title })

/** A low-confidence Claude answer, with what the user needs to judge it. */
data class SuggestionRow(val suggestion: AiSuggestion, val merchant: String, val count: Int, val totalCents: Long)

data class TriageState(
    val loading: Boolean = true,
    /** Groups not skipped, biggest first; the first one is on screen. */
    val groups: List<TriageGroup> = emptyList(),
    val skipped: Int = 0,
    val lookup: CategoryLookup = CategoryLookup.EMPTY,
    val running: Boolean = false,
    val result: CategorizeAllResult? = null,
    val suggestions: List<SuggestionRow> = emptyList(),
) {
    val current: TriageGroup? get() = groups.firstOrNull()
    val transactionsLeft: Int get() = groups.sumOf { it.rows.size }
}

class TriageViewModel(private val container: AppContainer) : ViewModel() {
    private val skipped = MutableStateFlow<Set<String>>(emptySet())
    private val running = MutableStateFlow(false)
    private val result = MutableStateFlow<CategorizeAllResult?>(null)
    private val suggestions = MutableStateFlow<List<SuggestionRow>>(emptyList())
    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages: Flow<String> = _messages.receiveAsFlow()

    private val groups = combine(
        container.transactions.observe(TransactionFilter(uncategorizedOnly = true, excluded = false, limit = 5000)),
        container.reconciliation.observeAll(),
    ) { allRows, links ->
        val rows = allRows.filter { !it.isSecret }
        // Transfers and card payments are not spending, so they need no category.
        val moved = links.filter { it.status.isActive && it.type != LinkType.REIMBURSEMENT }.mapTo(HashSet()) { it.id }
        triageGroups(rows.filter { it.linkGroupId !in moved })
    }
        .flowOn(Dispatchers.Default)

    val state: StateFlow<TriageState> = combine(
        groups, skipped,
        container.categories.observeTree(includeArchived = true).map(::CategoryLookup),
        combine(running, result, suggestions, ::Triple),
    ) { all, skip, lookup, (isRunning, lastResult, pending) ->
        val open = all.filter { it.key !in skip }
        TriageState(false, open, all.size - open.size, lookup, isRunning, lastResult, pending)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TriageState())

    fun skip(group: TriageGroup) = skipped.update { it + group.key }
    fun revisitSkipped() {
        skipped.value = emptySet()
    }

    fun categorize(group: TriageGroup, subcategoryId: String) = guarded {
        val done = container.transactions.setCategoryForAll(group.rows.map { it.id }, subcategoryId, CategorySource.MANUAL)
        say("${group.title}: ${done.size} categorised as ${state.value.lookup.subcategoryName(subcategoryId) ?: "that category"}")
    }

    fun exclude(group: TriageGroup) = guarded {
        group.rows.forEach { container.exclusions.setManuallyExcluded(it.id, true) }
        say("${group.title}: ${group.rows.size} excluded from totals")
    }

    /** Learned merchants, then rules, then Claude for whatever is left. */
    fun categorizeAll() {
        if (running.value) return
        running.value = true
        viewModelScope.launch {
            try {
                val outcome = container.categorization.categorizeAll()
                result.value = outcome
                suggestions.value = outcome.lowConfidence.mapNotNull { suggestion ->
                    val members = container.transactions.getByIds(suggestion.itemIds).filter { it.subcategoryId == null }
                    val first = members.firstOrNull() ?: return@mapNotNull null
                    SuggestionRow(
                        suggestion.copy(itemIds = members.map { it.id }),
                        first.merchant.ifBlank { first.rawDescription },
                        members.size,
                        members.sumOf { it.amountCents },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say(e.message ?: "Categorising failed")
            } finally {
                running.value = false
            }
        }
    }

    fun dismissResult() {
        result.value = null
    }

    /** One-tap accept of a low-confidence suggestion: from here on it is the user's own choice. */
    fun accept(row: SuggestionRow, subcategoryId: String = row.suggestion.subcategoryId) = guarded {
        container.transactions.setCategoryForAll(row.suggestion.itemIds, subcategoryId, CategorySource.MANUAL)
        suggestions.update { list -> list - row }
    }

    fun dismiss(row: SuggestionRow) = suggestions.update { it - row }

    private fun say(message: String) {
        _messages.trySend(message)
    }

    private fun guarded(block: suspend () -> Unit) = viewModelScope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            say(e.message ?: "That did not work")
        }
    }
}

/** Human summary of a "categorise everything" run. */
fun describeCategorizeAll(result: CategorizeAllResult): List<String> = buildList {
    if (result.examined == 0) {
        add("Nothing was uncategorised.")
        return@buildList
    }
    add("Looked at ${result.examined} uncategorised.")
    if (result.byIndex > 0) add("${result.byIndex} from merchants you categorised before")
    if (result.byRule > 0) add("${result.byRule} from category rules")
    if (result.byAi > 0) add("${result.byAi} by Claude")
    add(if (result.stillUncategorized == 0) "Everything is categorised now." else "${result.stillUncategorized} still need you.")
    if (result.lowConfidence.isNotEmpty()) add("Claude was unsure about ${result.lowConfidence.size}: see its guesses below.")
    when {
        result.aiError != null -> add("Claude could not be reached: ${result.aiError}")
        !result.aiUsed && result.stillUncategorized > 0 -> add("Claude was not asked (add an API key in Settings to use it).")
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TriageScreen(onBack: () -> Unit, onOpen: (String) -> Unit) {
    val viewModel = containerViewModel { TriageViewModel(it) }
    val pickerModel = containerViewModel { CategoryPickerViewModel(it.categories, it.transactions) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val recent by pickerModel.recent.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    SnackbarMessages(viewModel.messages, snackbar)
    var pickFor by remember { mutableStateOf<TriageGroup?>(null) }
    var pickForSuggestion by remember { mutableStateOf<SuggestionRow?>(null) }

    AppScreen(title = "Uncategorised", onBack = onBack, snackbar = snackbar) { padding ->
        if (state.loading) {
            LoadingBox(Modifier.padding(padding))
            return@AppScreen
        }
        Column(
            Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val current = state.current
            Card {
                Text(
                    if (state.groups.isEmpty() && state.skipped == 0) "Nothing left to categorise"
                    else "${state.groups.size} ${if (state.groups.size == 1) "merchant" else "merchants"} · ${state.transactionsLeft} transactions to go" +
                        if (state.skipped > 0) " · ${state.skipped} skipped" else "",
                    style = MaterialTheme.typography.titleSmall,
                )
                if (state.running) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("Categorising… this can take a minute when Claude is asked.", style = MaterialTheme.typography.bodySmall)
                } else if (state.groups.isNotEmpty() || state.skipped > 0) {
                    OutlinedButton(onClick = viewModel::categorizeAll) {
                        Icon(Icons.Outlined.AutoAwesome, contentDescription = null)
                        Text("  Auto-categorise what it can")
                    }
                    Text(
                        "Uses merchants you have categorised before, your rules, then Claude for the rest.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            state.result?.let { result ->
                Card {
                    Text("Auto-categorise result", style = MaterialTheme.typography.titleSmall)
                    describeCategorizeAll(result).forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    TextButton(onClick = viewModel::dismissResult) { Text("OK") }
                }
            }

            if (state.suggestions.isNotEmpty()) {
                Text("Claude's unsure guesses", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                state.suggestions.forEach { row ->
                    Card {
                        Text(
                            "${row.merchant} · ${row.count} · ${formatCents(row.totalCents)}",
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            ColorDot(state.lookup.colorOfSubcategory(row.suggestion.subcategoryId))
                            Text(
                                "${state.lookup.fullName(row.suggestion.subcategoryId)} (${(row.suggestion.confidence * 100).roundToInt()}% sure)",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        row.suggestion.reason?.takeIf { it.isNotBlank() }?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { viewModel.accept(row) }) { Text("Accept") }
                            OutlinedButton(onClick = { pickForSuggestion = row }) { Text("Other…") }
                            TextButton(onClick = { viewModel.dismiss(row) }) { Text("Dismiss") }
                        }
                    }
                }
            }

            when {
                current != null -> {
                    Card {
                        Text(current.title, style = MaterialTheme.typography.titleLarge)
                        Text(
                            "${current.rows.size} ${if (current.rows.size == 1) "transaction" else "transactions"} · " +
                                "${formatCents(current.totalCents)} ${if (current.direction == Direction.INCOME) "in" else "out"}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        current.rows.take(SAMPLE_ROWS).forEach { tx ->
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = "Open") { onOpen(tx.id) },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(tx.rawDescription.ifBlank { tx.merchant }, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(formatDate(tx.date), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Text(formatCents(tx.amountCents), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        if (current.rows.size > SAMPLE_ROWS) {
                            Text(
                                "and ${current.rows.size - SAMPLE_ROWS} more",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    val wantedKind = if (current.direction == Direction.INCOME) CategoryKind.INCOME else CategoryKind.EXPENSE
                    val quick = recent.filter { state.lookup.kindOf(it) == wantedKind }
                    if (quick.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            quick.forEach { id ->
                                AssistChip(
                                    onClick = { viewModel.categorize(current, id) },
                                    label = { Text(state.lookup.subcategoryName(id).orEmpty()) },
                                    leadingIcon = { ColorDot(state.lookup.colorOfSubcategory(id)) },
                                )
                            }
                        }
                    }
                    Button(onClick = { pickFor = current }, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                        Text("Choose a category")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { viewModel.skip(current) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Skip for now") }
                        OutlinedButton(onClick = { viewModel.exclude(current) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("Exclude these") }
                    }
                }
                state.skipped > 0 -> EmptyState(
                    "Only skipped ones are left",
                    body = "${state.skipped} ${if (state.skipped == 1) "merchant" else "merchants"} you skipped.",
                    action = { Button(onClick = viewModel::revisitSkipped) { Text("Go through them") } },
                )
                else -> EmptyState(
                    "All categorised",
                    body = "New imports that the rules cannot place will show up here.",
                    icon = Icons.Outlined.TaskAlt,
                )
            }
        }
    }

    pickFor?.let { group ->
        CategoryPickerSheet(
            title = "Category for ${group.title}",
            initialKind = if (group.direction == Direction.INCOME) CategoryKind.INCOME else CategoryKind.EXPENSE,
            onPick = { subcategoryId ->
                pickFor = null
                if (subcategoryId != null) viewModel.categorize(group, subcategoryId)
            },
            onDismiss = { pickFor = null },
        )
    }
    pickForSuggestion?.let { row ->
        CategoryPickerSheet(
            title = "Category for ${row.merchant}",
            onPick = { subcategoryId ->
                pickForSuggestion = null
                if (subcategoryId != null) viewModel.accept(row, subcategoryId)
            },
            onDismiss = { pickForSuggestion = null },
        )
    }
}

private const val SAMPLE_ROWS = 5

@Composable
private fun Card(content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}
