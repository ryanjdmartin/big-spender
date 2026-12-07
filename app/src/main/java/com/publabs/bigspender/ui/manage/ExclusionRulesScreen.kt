package com.publabs.bigspender.ui.manage

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.entity.ExclusionRule
import com.publabs.bigspender.data.repo.AccountRepository
import com.publabs.bigspender.data.repo.ExclusionRuleRepository
import com.publabs.bigspender.domain.exclude.ExclusionRunResult
import com.publabs.bigspender.domain.exclude.ExclusionService
import com.publabs.bigspender.domain.match.PatternMatcher
import com.publabs.bigspender.ui.components.AppScreen
import com.publabs.bigspender.ui.components.EmptyState
import com.publabs.bigspender.ui.components.LoadingBox
import com.publabs.bigspender.ui.components.SnackbarMessages
import com.publabs.bigspender.ui.containerViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn

data class ExclusionRulesUiState(val rules: List<ExclusionRule>, val accounts: List<Account>)

/** "12 excluded, 3 back in totals", for the snackbar after the rules were re-applied to history. */
fun describeExclusionRun(result: ExclusionRunResult): String = when {
    result.excluded == 0 && result.reincluded == 0 -> "No existing transactions changed"
    result.reincluded == 0 -> "${result.excluded} excluded from totals"
    result.excluded == 0 -> "${result.reincluded} back in totals"
    else -> "${result.excluded} excluded, ${result.reincluded} back in totals"
}

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
class ExclusionRulesViewModel(
    rules: ExclusionRuleRepository,
    private val exclusions: ExclusionService,
    accounts: AccountRepository,
) : ManageViewModel() {

    val state: StateFlow<ExclusionRulesUiState?> = combine(
        rules.observeAll(),
        accounts.observeAll(includeArchived = true),
    ) { ruleList, accountList ->
        ExclusionRulesUiState(ruleList.sortedBy { it.pattern.lowercase() }, accountList)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val draft = MutableStateFlow<RuleDraft?>(null)

    /** True while the rules are being re-applied to every stored transaction. */
    val busy = MutableStateFlow(false)

    /** Counts the not yet excluded transactions the draft would newly exclude. */
    val preview: StateFlow<RulePreview?> = draft
        .debounce(PREVIEW_DEBOUNCE_MS)
        .mapLatest { d ->
            if (d == null || d.pattern.isBlank()) return@mapLatest null
            if (!PatternMatcher.isValid(d.pattern, d.isRegex)) return@mapLatest RulePreview(valid = false, matches = 0)
            val matches = try {
                exclusions.preview(d.toRule()).size
            } catch (e: IllegalArgumentException) {
                return@mapLatest RulePreview(valid = false, matches = 0)
            }
            RulePreview(valid = true, matches = matches)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private var original: ExclusionRule? = null

    fun startNew() {
        original = null
        draft.value = RuleDraft()
    }

    fun startEdit(rule: ExclusionRule) {
        original = rule
        draft.value = RuleDraft(
            id = rule.id, pattern = rule.pattern, isRegex = rule.isRegex, accountId = rule.accountId,
            enabled = rule.enabled, note = rule.note.orEmpty(),
        )
    }

    fun change(updated: RuleDraft) {
        if (draft.value != null) draft.value = updated
    }

    fun cancel() {
        draft.value = null
    }

    fun save() = working {
        val d = draft.value ?: return@working
        val result = exclusions.saveRule(d.toRule()) // throws IllegalArgumentException for a bad pattern
        draft.value = null
        say("Rule saved. " + describeExclusionRun(result))
    }

    fun setEnabled(id: String, enabled: Boolean) = working {
        say(describeExclusionRun(exclusions.setRuleEnabled(id, enabled)))
    }

    fun delete(id: String) = working {
        val result = exclusions.deleteRule(id)
        draft.value = null
        say("Rule deleted. " + describeExclusionRun(result))
    }

    private fun working(block: suspend () -> Unit) = guarded {
        if (busy.value) return@guarded
        busy.value = true
        try {
            block()
        } finally {
            busy.value = false
        }
    }

    private fun RuleDraft.toRule(): ExclusionRule {
        val base = original?.takeIf { it.id == id } ?: ExclusionRule()
        return base.copy(
            pattern = pattern, isRegex = isRegex, accountId = accountId, enabled = enabled,
            note = note.trim().ifEmpty { null },
        )
    }

    private companion object {
        const val PREVIEW_DEBOUNCE_MS = 250L
    }
}

@Composable
fun ExclusionRulesScreen(onBack: () -> Unit) {
    val viewModel = containerViewModel { ExclusionRulesViewModel(it.exclusionRules, it.exclusions, it.accounts) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val draft by viewModel.draft.collectAsStateWithLifecycle()
    val preview by viewModel.preview.collectAsStateWithLifecycle()
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    SnackbarMessages(viewModel.messages, snackbar)

    val editing = draft
    val loaded = state
    if (editing != null && loaded != null) {
        RuleEditor(
            title = if (editing.id == null) "New exclusion" else "Edit exclusion",
            draft = editing,
            onChange = viewModel::change,
            preview = preview,
            previewNoun = "more transactions that would leave your totals",
            accounts = loaded.accounts.filter { !it.archived || it.id == editing.accountId },
            withCategory = false,
            categoryName = null,
            snackbar = snackbar,
            busy = busy,
            onSave = { viewModel.save() },
            onCancel = viewModel::cancel,
            onDelete = editing.id?.let { id -> { viewModel.delete(id) } },
        )
        return
    }

    AppScreen(
        title = "Exclusions",
        onBack = onBack,
        snackbar = snackbar,
        floatingActionButton = {
            FloatingActionButton(onClick = viewModel::startNew) { Icon(Icons.Outlined.Add, contentDescription = "Add exclusion rule") }
        },
    ) { padding ->
        if (loaded == null) {
            LoadingBox(Modifier.padding(padding))
            return@AppScreen
        }
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(
                "Transactions whose description matches a rule are left out of totals. Changing a rule " +
                    "re-checks your whole history; transactions you excluded by hand are never touched.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            if (loaded.rules.isEmpty()) {
                EmptyState(
                    title = "No exclusion rules",
                    body = "Add one for things like monthly account fees, or use “Exclude all like this” on a transaction.",
                )
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(loaded.rules, key = { it.id }) { rule ->
                        val details = buildList {
                            add(rule.accountId?.let { id -> loaded.accounts.firstOrNull { it.id == id }?.name ?: "One account" } ?: "All accounts")
                            rule.note?.takeIf { it.isNotBlank() }?.let(::add)
                        }
                        RuleRow(
                            pattern = rule.pattern,
                            isRegex = rule.isRegex,
                            detail = details.joinToString(" · "),
                            enabled = rule.enabled,
                            onClick = { viewModel.startEdit(rule) },
                            onToggle = { viewModel.setEnabled(rule.id, it) },
                            toggleEnabled = !busy,
                        )
                        HorizontalDivider()
                    }
                    item(key = "fab-space") { Spacer(Modifier.heightIn(min = 88.dp).fillMaxWidth()) }
                }
            }
        }
    }
}
