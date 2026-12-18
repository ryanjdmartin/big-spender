package com.publabs.bigspender.ui.manage

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.TextButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.entity.CategoryRule
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.data.repo.AccountRepository
import com.publabs.bigspender.data.repo.CategoryRepository
import com.publabs.bigspender.data.repo.CategoryRuleRepository
import com.publabs.bigspender.data.repo.TransactionRepository
import com.publabs.bigspender.domain.match.PatternMatcher
import com.publabs.bigspender.ui.components.AppScreen
import com.publabs.bigspender.ui.components.CategoryLookup
import com.publabs.bigspender.ui.components.EmptyState
import com.publabs.bigspender.ui.components.LoadingBox
import com.publabs.bigspender.ui.components.SnackbarMessages
import com.publabs.bigspender.ui.components.StatusPill
import com.publabs.bigspender.ui.containerViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext

/** Seeded from the spreadsheet (SeedData stamps this note) and never edited to say otherwise. */
val CategoryRule.isFromSheet: Boolean get() = note == SHEET_RULE_NOTE
private const val SHEET_RULE_NOTE = "From the spreadsheet's autofill keywords"

data class CategoryRulesUiState(
    val rules: List<CategoryRule>,
    val lookup: CategoryLookup,
    val accounts: List<Account>,
)

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class CategoryRulesViewModel(
    private val rules: CategoryRuleRepository,
    private val transactions: TransactionRepository,
    categories: CategoryRepository,
    accounts: AccountRepository,
) : ManageViewModel() {

    val state: StateFlow<CategoryRulesUiState?> = combine(
        rules.observeAll(),
        categories.observeTree(includeArchived = true),
        accounts.observeAll(includeArchived = true),
    ) { ruleList, tree, accountList ->
        CategoryRulesUiState(
            rules = ruleList.sortedWith(compareByDescending<CategoryRule> { it.priority }.thenBy { it.pattern.lowercase() }),
            lookup = CategoryLookup(tree),
            accounts = accountList,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** The rule being edited, or null when the list is showing. */
    val draft = MutableStateFlow<RuleDraft?>(null)

    /** Loaded once per editing session; the preview counts against it. */
    private var history: List<Transaction>? = null

    val preview: StateFlow<RulePreview?> = draft
        .debounce(PREVIEW_DEBOUNCE_MS)
        .mapLatest { d ->
            if (d == null || d.pattern.isBlank()) return@mapLatest null
            if (!PatternMatcher.isValid(d.pattern, d.isRegex)) return@mapLatest RulePreview(valid = false, matches = 0)
            val rows = history ?: transactions.query(TransactionFilter(limit = Int.MAX_VALUE)).also { history = it }
            withContext(Dispatchers.Default) {
                RulePreview(valid = true, matches = countRuleMatches(d.pattern, d.isRegex, d.direction, d.accountId, rows))
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun startNew() {
        history = null
        draft.value = RuleDraft()
    }

    fun startEdit(rule: CategoryRule) {
        history = null
        draft.value = RuleDraft(
            id = rule.id,
            pattern = rule.pattern,
            isRegex = rule.isRegex,
            subcategoryId = rule.subcategoryId.ifBlank { null },
            direction = rule.direction,
            accountId = rule.accountId,
            priority = rule.priority.toString(),
            enabled = rule.enabled,
            note = rule.note.orEmpty(),
        )
    }

    fun change(updated: RuleDraft) {
        if (draft.value != null) draft.value = updated
    }

    fun cancel() {
        draft.value = null
    }

    fun save() = guarded {
        val d = draft.value ?: return@guarded
        require(PatternMatcher.isValid(d.pattern, d.isRegex)) {
            if (d.isRegex) "That is not a valid regular expression" else "The pattern is empty"
        }
        val subcategoryId = requireNotNull(d.subcategoryId) { "Choose a category" }
        val priority = d.priority.toIntOrNull() ?: CategoryRule.DEFAULT_PRIORITY
        val note = d.note.trim().ifEmpty { null }
        if (d.id == null) {
            rules.upsert(
                CategoryRule(
                    pattern = d.pattern.trim(), isRegex = d.isRegex, subcategoryId = subcategoryId, direction = d.direction,
                    accountId = d.accountId, priority = priority, enabled = d.enabled, note = note,
                ),
            )
        } else {
            rules.update(d.id) {
                it.copy(
                    pattern = d.pattern.trim(), isRegex = d.isRegex, subcategoryId = subcategoryId, direction = d.direction,
                    accountId = d.accountId, priority = priority, enabled = d.enabled, note = note,
                )
            }
        }
        draft.value = null
        say("Rule saved. It applies to uncategorised and new transactions.")
    }

    fun setEnabled(id: String, enabled: Boolean) = guarded {
        rules.update(id) { it.copy(enabled = enabled) }
    }

    fun delete(id: String) = guarded {
        rules.delete(id)
        draft.value = null
        say("Rule deleted")
    }

    /**
     * Deletes the rules seeded from the spreadsheet's autofill keywords, leaving rules made in the
     * app. With [unfile], transactions a rule categorised go back to uncategorised (rules still
     * present file them again on the next categorisation run; hand, learned and AI choices stay).
     */
    fun deleteSheetRules(unfile: Boolean) = guarded {
        val doomed = rules.observeAll().first().filter { it.isFromSheet }
        doomed.forEach { rules.delete(it.id) }
        var unfiled = 0
        if (unfile) {
            val filed = transactions.query(TransactionFilter(limit = Int.MAX_VALUE))
                .filter { it.categorySource == CategorySource.RULE }
            unfiled = transactions.setCategoryForAll(filed.map { it.id }, null, CategorySource.NONE).size
        }
        say(
            "Removed ${doomed.size} spreadsheet rules" +
                if (unfiled > 0) "; $unfiled transactions are uncategorised again." else ".",
        )
    }

    private companion object {
        const val PREVIEW_DEBOUNCE_MS = 250L
    }
}

@Composable
fun CategoryRulesScreen(onBack: () -> Unit) {
    val viewModel = containerViewModel { CategoryRulesViewModel(it.categoryRules, it.transactions, it.categories, it.accounts) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val draft by viewModel.draft.collectAsStateWithLifecycle()
    val preview by viewModel.preview.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    SnackbarMessages(viewModel.messages, snackbar)

    val editing = draft
    val loaded = state
    if (editing != null && loaded != null) {
        RuleEditor(
            title = if (editing.id == null) "New rule" else "Edit rule",
            draft = editing,
            onChange = viewModel::change,
            preview = preview,
            previewNoun = "existing transactions",
            accounts = loaded.accounts.filter { !it.archived || it.id == editing.accountId },
            withCategory = true,
            categoryName = loaded.lookup.fullName(editing.subcategoryId),
            snackbar = snackbar,
            busy = false,
            onSave = { viewModel.save() },
            onCancel = viewModel::cancel,
            onDelete = editing.id?.let { id -> { viewModel.delete(id) } },
        )
        return
    }

    var query by rememberSaveable { mutableStateOf("") }
    var confirmWipe by rememberSaveable { mutableStateOf(false) }
    var unfile by rememberSaveable { mutableStateOf(true) }
    val sheetRules = loaded?.rules?.count { it.isFromSheet } ?: 0
    if (confirmWipe) {
        AlertDialog(
            onDismissRequest = { confirmWipe = false },
            title = { Text("Remove spreadsheet rules?") },
            text = {
                Column {
                    Text("This deletes the $sheetRules rules that came from the spreadsheet's autofill keywords. Rules you made in the app stay. It cannot be undone.")
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 8.dp).clickable(role = Role.Checkbox) { unfile = !unfile },
                    ) {
                        Checkbox(checked = unfile, onCheckedChange = null)
                        Text("Also clear the category on transactions that rules filed", Modifier.padding(start = 12.dp))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { confirmWipe = false; viewModel.deleteSheetRules(unfile) }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { confirmWipe = false }) { Text("Cancel") } },
        )
    }
    AppScreen(
        title = "Rules",
        onBack = onBack,
        snackbar = snackbar,
        actions = {
            if (sheetRules > 0) {
                IconButton(onClick = { confirmWipe = true }) {
                    Icon(Icons.Outlined.DeleteSweep, contentDescription = "Remove spreadsheet rules")
                }
            }
        },
        floatingActionButton = {
            FloatingActionButton(onClick = viewModel::startNew) { Icon(Icons.Outlined.Add, contentDescription = "Add rule") }
        },
    ) { padding ->
        if (loaded == null) {
            LoadingBox(Modifier.padding(padding))
            return@AppScreen
        }
        Column(Modifier.padding(padding).fillMaxSize()) {
            RuleSearchField(query, { query = it }, "Search rules")
            val needle = query.trim()
            val shown = remember(loaded, needle) {
                if (needle.isEmpty()) loaded.rules
                else loaded.rules.filter {
                    it.pattern.contains(needle, ignoreCase = true) ||
                        loaded.lookup.fullName(it.subcategoryId).orEmpty().contains(needle, ignoreCase = true)
                }
            }
            if (shown.isEmpty()) {
                EmptyState(
                    title = if (needle.isEmpty()) "No rules yet" else "No rule matches",
                    body = if (needle.isEmpty()) "A rule files every transaction whose description contains its text under one category." else null,
                )
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    item(key = "count") {
                        Text(
                            "${shown.size} rules, highest priority first",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                    }
                    items(shown, key = { it.id }) { rule ->
                        val details = buildList {
                            add("→ " + (loaded.lookup.fullName(rule.subcategoryId) ?: "No category"))
                            add("priority ${rule.priority}")
                            when (rule.direction) {
                                Direction.EXPENSE -> add("money out only")
                                Direction.INCOME -> add("money in only")
                                null -> Unit
                            }
                            rule.accountId?.let { id -> add(loaded.accounts.firstOrNull { it.id == id }?.name ?: "one account") }
                        }
                        RuleRow(
                            pattern = rule.pattern,
                            isRegex = rule.isRegex,
                            detail = details.joinToString(" · "),
                            enabled = rule.enabled,
                            onClick = { viewModel.startEdit(rule) },
                            onToggle = { viewModel.setEnabled(rule.id, it) },
                        )
                        HorizontalDivider()
                    }
                    item(key = "fab-space") { Spacer(Modifier.heightIn(min = 88.dp).fillMaxWidth()) }
                }
            }
        }
    }
}

@Composable
internal fun RuleSearchField(query: String, onChange: (String) -> Unit, placeholder: String) {
    OutlinedTextField(
        value = query,
        onValueChange = onChange,
        placeholder = { Text(placeholder) },
        leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onChange("") }) { Icon(Icons.Outlined.Clear, contentDescription = "Clear search") }
            }
        },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
internal fun RuleRow(
    pattern: String,
    isRegex: Boolean,
    detail: String,
    enabled: Boolean,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit,
    toggleEnabled: Boolean = true,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clickable(role = Role.Button, onClickLabel = "Edit rule $pattern", onClick = onClick)
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).alpha(if (enabled) 1f else 0.6f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    pattern,
                    style = MaterialTheme.typography.bodyLarge,
                    fontFamily = if (isRegex) FontFamily.Monospace else null,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (isRegex) {
                    Spacer(Modifier.width(8.dp))
                    StatusPill("Regex", Icons.Outlined.Code)
                }
                if (!enabled) {
                    Spacer(Modifier.width(8.dp))
                    StatusPill("Off")
                }
            }
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Switch(
            checked = enabled,
            onCheckedChange = onToggle,
            enabled = toggleEnabled,
            modifier = Modifier.padding(start = 8.dp).semantics { contentDescription = "Rule $pattern enabled" },
        )
    }
}
