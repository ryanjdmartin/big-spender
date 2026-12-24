package com.publabs.bigspender.ui.importing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.entity.ImportBatch
import com.publabs.bigspender.data.model.BatchStatus
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.ingest.CommitResult
import com.publabs.bigspender.ingest.CsvSignNote
import com.publabs.bigspender.ingest.StagedReviewRow
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ReviewUiState(
    val loading: Boolean = true,
    val batch: ImportBatch? = null,
    val rows: List<StagedReviewRow> = emptyList(),
    val accounts: List<Account> = emptyList(),
    val categories: List<SubcategoryLabel> = emptyList(),
    val warnings: List<String> = emptyList(),
    val summary: ReviewSummary = ReviewSummary(),
    val hasApiKey: Boolean = true,
    /** What is running ("Adding transactions"), or null. Actions are disabled meanwhile. */
    val busy: String? = null,
    val message: String? = null,
    val commitResult: CommitResult? = null,
    val discarded: Boolean = false,
    /** For a CSV import: how money in and out were told apart, one line per file. */
    val signNotes: List<CsvSignNote> = emptyList(),
    /** What the user asked to see; [filter] is what is shown. */
    val requestedFilter: ReviewFilter = ReviewFilter.ALL,
) {
    val filterCounts: Map<ReviewFilter, Int> = ReviewFilter.entries.associateWith { f -> rows.count(f::keeps) }

    /** Falls back to everything once the last row of a narrower view has been dealt with. */
    val filter: ReviewFilter = requestedFilter.takeIf { filterCounts.getValue(it) > 0 } ?: ReviewFilter.ALL
    val shownRows: List<StagedReviewRow> = if (filter == ReviewFilter.ALL) rows else rows.filter(filter::keeps)
    val categoryById: Map<String, SubcategoryLabel> = categories.associateBy { it.id }
    val accountById: Map<String, Account> = accounts.associateBy { it.id }

    /** The one account every row has, or null when rows have none or differ. */
    val batchAccountId: String? = rows.map { it.staged.accountId }.distinct().singleOrNull()
    val mixedAccounts: Boolean = rows.mapNotNull { it.staged.accountId }.distinct().size > 1

    /** What the document said about its account, when nothing was resolved from it. */
    val accountHint: String? = rows.firstNotNullOfOrNull { it.staged.accountHint }

    /**
     * Nothing is left to review, so the screen closes: the import was discarded here, or it was dealt
     * with before this screen opened (Android restores the screen after ending the app in the
     * background). While it is being added or discarded here it has left STAGED too, but is still [busy].
     */
    val over: Boolean = discarded ||
        (busy == null && commitResult == null && batch != null && batch.status != BatchStatus.STAGED)
}

class ReviewViewModel(private val container: AppContainer, private val batchId: String) : ViewModel() {
    private val pipeline = container.importPipeline
    private val coordinator = ImportCoordinator.of(container)

    private data class Local(
        val busy: String? = null,
        val message: String? = null,
        val commitResult: CommitResult? = null,
        val discarded: Boolean = false,
        val signNotes: List<CsvSignNote> = emptyList(),
        val filter: ReviewFilter = ReviewFilter.ALL,
    )

    private val local = MutableStateFlow(Local())

    init {
        viewModelScope.launch { loadSignNotes() }
    }

    private suspend fun loadSignNotes() {
        val notes = runCatching { container.csvImporter.signNotes(batchId) }.getOrDefault(emptyList())
        local.update { it.copy(signNotes = notes) }
    }

    /** Swaps money in and money out for every row of CSV file [index]. */
    fun flip(index: Int) = act(busy = "Flipping in and out") {
        container.csvImporter.flip(batchId, index)
        loadSignNotes()
    }

    private val reference = combine(
        container.accounts.observeAll(),
        container.categories.observeTree(),
        container.settings.observe(),
        coordinator.warnings,
    ) { accounts, tree, settings, warnings ->
        Reference(accounts, tree.toLabels(), !settings.claudeApiKey.isNullOrBlank(), warnings[batchId].orEmpty())
    }

    private class Reference(
        val accounts: List<Account>,
        val categories: List<SubcategoryLabel>,
        val hasApiKey: Boolean,
        val warnings: List<String>,
    )

    val state: StateFlow<ReviewUiState> = combine(
        container.imports.observeBatch(batchId),
        pipeline.observeReviewRows(batchId),
        reference,
        local,
    ) { batch, rows, ref, l ->
        ReviewUiState(
            loading = false,
            batch = batch,
            rows = rows,
            accounts = ref.accounts,
            categories = ref.categories,
            warnings = ref.warnings,
            summary = ReviewSummary.of(rows),
            hasApiKey = ref.hasApiKey,
            busy = l.busy,
            message = l.message,
            commitResult = l.commitResult,
            discarded = l.discarded,
            signNotes = l.signNotes,
            requestedFilter = l.filter,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ReviewUiState())

    fun setBatchAccount(accountId: String) = act { pipeline.setBatchAccount(batchId, accountId) }
    fun setInclude(stagedId: String, include: Boolean) = act { pipeline.setStagedInclude(stagedId, include) }
    fun setAllIncluded(include: Boolean) = act { pipeline.setAllIncluded(batchId, include) }
    fun setCategory(stagedId: String, subcategoryId: String?) = act { pipeline.setStagedCategory(stagedId, subcategoryId) }
    fun confirmMatch(stagedId: String) = act { pipeline.confirmProvisionalMatch(stagedId) }
    fun clearMatch(stagedId: String) = act { pipeline.clearMatch(stagedId) }

    /** Saves a row edit; only values that differ from [row] are written. */
    fun edit(row: StagedReviewRow, date: LocalDate, amountCents: Long, direction: Direction, description: String) {
        val staged = row.staged
        val newDescription = description.trim()
        if (amountCents <= 0) {
            local.update { it.copy(message = "The amount must be more than zero.") }
            return
        }
        if (newDescription.isEmpty()) {
            local.update { it.copy(message = "The description cannot be empty.") }
            return
        }
        act {
            pipeline.editStaged(
                staged.id,
                date = date.takeIf { it != staged.date },
                amountCents = amountCents.takeIf { it != staged.amountCents },
                direction = direction.takeIf { it != staged.direction },
                rawDescription = newDescription.takeIf { it != staged.rawDescription },
            )
        }
    }

    fun setFilter(filter: ReviewFilter) = local.update { it.copy(filter = filter) }

    fun suggestWithAi() = act(busy = "Asking Claude for categories") {
        val changed = pipeline.suggestWithAi(batchId)
        // The new suggestions are scattered through the import: show just those.
        if (changed > 0) setFilter(ReviewFilter.AI)
        val message = when {
            changed > 0 -> "${plural(changed, "row")} got a suggestion. Showing the AI suggestions."
            // The pipeline swallows AI failures (suggestions are optional), so explain the likely cause.
            !state.value.hasApiKey -> "Add a Claude API key in Settings to get suggestions."
            state.value.rows.none { it.staged.suggestedSubcategoryId == null } -> "Every row already has a suggestion."
            else -> "No new suggestions. Claude had nothing to add, or could not be reached."
        }
        local.update { it.copy(message = message) }
    }

    fun commit() {
        if (local.value.busy != null) return
        local.update { it.copy(busy = "Adding transactions") }
        // In the app scope: leaving the screen must not interrupt a commit half-way through its follow-ups.
        container.appScope.launch {
            try {
                // For a CSV import this also remembers the file's column layout for next time.
                container.csvImporter.commitRemembering(batchId) {
                    pipeline.commit(batchId) { stored -> local.update { it.copy(busy = null, commitResult = stored) } }
                }
                coordinator.forgetBatch(batchId)
            } catch (e: CancellationException) {
                local.update { it.copy(busy = null) }
                throw e
            } catch (e: Exception) {
                local.update { it.copy(busy = null, message = e.message ?: "Could not add the transactions.") }
            }
        }
    }

    fun discard() = act(busy = "Discarding") {
        pipeline.discard(batchId)
        coordinator.forgetBatch(batchId)
        local.update { it.copy(discarded = true) }
    }

    fun messageShown() = local.update { it.copy(message = null) }

    private fun act(busy: String? = null, block: suspend () -> Unit) {
        if (busy != null && local.value.busy != null) return
        viewModelScope.launch {
            if (busy != null) local.update { it.copy(busy = busy) }
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                local.update { it.copy(message = e.message ?: "That did not work.") }
            } finally {
                if (busy != null) local.update { it.copy(busy = null) }
            }
        }
    }
}
