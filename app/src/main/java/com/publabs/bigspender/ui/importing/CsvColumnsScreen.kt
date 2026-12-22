package com.publabs.bigspender.ui.importing

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.domain.csv.CsvDateFormat
import com.publabs.bigspender.domain.csv.CsvMapping
import com.publabs.bigspender.domain.csv.CsvParseResult
import com.publabs.bigspender.domain.csv.CsvRows
import com.publabs.bigspender.domain.csv.CsvTable
import com.publabs.bigspender.ingest.CsvFileDraft
import com.publabs.bigspender.ui.containerViewModel
import com.publabs.bigspender.ui.formatCents
import com.publabs.bigspender.ui.formatDate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * What the user has picked on the columns screen. Columns are 0-based. [base] is the layout the
 * screen started from; the columns it has no picker for (posted date, balance, card number,
 * status, debit / credit words) are kept from it.
 */
data class ColumnChoices(
    val date: Int? = null,
    val format: CsvDateFormat? = null,
    /** In the order they were picked. */
    val description: List<Int> = emptyList(),
    /** True for a money-out / money-in pair of columns, false for one amount column. */
    val pair: Boolean = false,
    val amount: Int? = null,
    val out: Int? = null,
    val into: Int? = null,
    /** For one amount column: swap what its sign (or its debit / credit word) means. */
    val swapped: Boolean = false,
    val base: CsvMapping? = null,
) {
    /** The layout these choices describe, or null while something is still missing. */
    fun toMapping(): CsvMapping? {
        val dateColumn = date ?: return null
        val dateFormat = format ?: return null
        if (description.isEmpty()) return null
        if (pair) {
            if (out == null || into == null || out == into) return null
        } else if (amount == null) {
            return null
        }
        val money = if (pair) setOf(out, into) else setOf(amount)
        if (dateColumn in money || description.any { it in money }) return null
        val used = money + dateColumn + description
        fun kept(column: Int?) = column?.takeIf { it !in used }
        return CsvMapping(
            dateColumn = dateColumn,
            dateFormat = dateFormat,
            postedDateColumn = kept(base?.postedDateColumn),
            descriptionColumns = description,
            amountColumn = amount.takeIf { !pair },
            outColumn = out.takeIf { pair },
            inColumn = into.takeIf { pair },
            typeColumn = kept(base?.typeColumn).takeIf { !pair && amount == base?.amountColumn },
            balanceColumn = kept(base?.balanceColumn),
            cardColumn = kept(base?.cardColumn),
            statusColumn = kept(base?.statusColumn),
            categoryColumn = kept(base?.categoryColumn),
            subcategoryColumn = kept(base?.subcategoryColumn),
            flipped = !pair && swapped,
        )
    }

    companion object {
        fun of(mapping: CsvMapping?): ColumnChoices = if (mapping == null) {
            ColumnChoices()
        } else {
            ColumnChoices(
                date = mapping.dateColumn,
                format = mapping.dateFormat,
                description = mapping.descriptionColumns,
                pair = mapping.isPair,
                amount = mapping.amountColumn,
                // A flipped pair is shown the way it is read.
                out = if (mapping.flipped) mapping.inColumn else mapping.outColumn,
                into = if (mapping.flipped) mapping.outColumn else mapping.inColumn,
                swapped = mapping.flipped && !mapping.isPair,
                base = mapping,
            )
        }

        /** The date format most cells of [column] are written in, or null when none reads as a date. */
        fun dateFormatOf(table: CsvTable, column: Int): CsvDateFormat? {
            val hits = IntArray(CsvDateFormat.entries.size)
            table.records.forEach { record -> CsvDateFormat.matching(record.cell(column)).forEach { hits[it.ordinal]++ } }
            return CsvDateFormat.entries.filter { hits[it.ordinal] > 0 }.maxByOrNull { hits[it.ordinal] }
        }
    }
}

data class CsvColumnsState(
    val loading: Boolean = true,
    val draft: CsvFileDraft? = null,
    val choices: ColumnChoices = ColumnChoices(),
    val accounts: List<Account> = emptyList(),
    /** Null for "detect automatically". */
    val accountId: String? = null,
    /** What the file reads as with the current choices; null while they are incomplete. */
    val result: CsvParseResult? = null,
    val mapping: CsvMapping? = null,
)

class CsvColumnsViewModel(private val container: AppContainer, private val batchId: String, private val file: Int?) : ViewModel() {
    private val _state = MutableStateFlow(CsvColumnsState())
    val state: StateFlow<CsvColumnsState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            val draft = runCatching { container.csvImporter.draft(batchId, file) }.getOrNull()
            val accounts = container.accounts.observeAll().first().filter { !it.archived }
            _state.value = withResult(
                CsvColumnsState(
                    loading = false,
                    draft = draft,
                    choices = ColumnChoices.of(draft?.mapping),
                    accounts = accounts,
                    accountId = draft?.meta?.accountId?.takeIf { draft.meta.accountChosen },
                ),
            )
        }
    }

    fun change(transform: (ColumnChoices) -> ColumnChoices) = _state.update { withResult(it.copy(choices = transform(it.choices))) }

    fun pickDate(column: Int) {
        val table = _state.value.draft?.table ?: return
        change { it.copy(date = column, format = ColumnChoices.dateFormatOf(table, column) ?: it.format) }
    }

    fun toggleDescription(column: Int) =
        change { it.copy(description = if (column in it.description) it.description - column else it.description + column) }

    fun pickAccount(accountId: String?) = _state.update { it.copy(accountId = accountId) }

    /** Starts the import again with the chosen columns. False when the choices are not usable yet. */
    fun import(): Boolean {
        val s = _state.value
        val draft = s.draft ?: return false
        val mapping = s.mapping ?: return false
        if (s.result?.rows.isNullOrEmpty()) return false
        ImportCoordinator.of(container).applyColumns(batchId, draft.index, mapping, s.accountId, label = draft.meta.name)
        return true
    }

    private fun withResult(state: CsvColumnsState): CsvColumnsState {
        val mapping = state.choices.toMapping()
        val table = state.draft?.table
        return state.copy(mapping = mapping, result = if (mapping != null && table != null) CsvRows.parse(table, mapping) else null)
    }
}

private const val PREVIEW_RECORDS = 6
private const val PREVIEW_RESULTS = 4

/** Lets the user say which column of a CSV file is which, when the app (and Claude) could not tell. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CsvColumnsScreen(batchId: String, file: Int?, onBack: () -> Unit, onStarted: () -> Unit) {
    val vm = containerViewModel { CsvColumnsViewModel(it, batchId, file) }
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val draft = state.draft
    val ready = state.mapping != null && !state.result?.rows.isNullOrEmpty()

    FeatureScaffold(
        title = draft?.meta?.name ?: "Choose columns",
        onBack = onBack,
        snackbar = snackbar,
        bottomBar = {
            if (draft != null) {
                Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(resultLine(state), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f).padding(end = 12.dp))
                        Button(onClick = { if (vm.import()) onStarted() }, enabled = ready) { Text("Import") }
                    }
                }
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when {
                state.loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                draft == null -> Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("This file is no longer available. Import it again from the Import tab.", style = MaterialTheme.typography.bodyLarge)
                    TextButton(onClick = onBack) { Text("Back") }
                }
                else -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
                    val table = draft.table
                    val choices = state.choices
                    val titles = (0 until table.width).map { i ->
                        val name = draft.meta.header?.getOrNull(i)?.trim().orEmpty()
                        if (name.isEmpty()) "${i + 1}" else "${i + 1} $name"
                    }
                    Gutter {
                        Text(
                            (if (draft.fileCount > 1) "File ${draft.index + 1} of ${draft.fileCount}. " else "") +
                                "Say which column holds what. The columns are numbered as in the first lines of the file below.",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    }
                    FilePreview(table)

                    Picker("Date", titles, selected = { it == choices.date }, onPick = vm::pickDate)
                    if (choices.date != null) {
                        Gutter {
                            Text("Dates are written like", style = MaterialTheme.typography.bodySmall)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CsvDateFormat.entries.forEach { format ->
                                    FilterChip(
                                        selected = choices.format == format,
                                        onClick = { vm.change { it.copy(format = format) } },
                                        label = { Text(format.example) },
                                    )
                                }
                            }
                        }
                    }
                    Picker("Description (one or more)", titles, selected = { it in choices.description }, onPick = vm::toggleDescription)

                    SectionHeader("Amount")
                    Gutter {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = !choices.pair, onClick = { vm.change { it.copy(pair = false) } }, label = { Text("One amount column") })
                            FilterChip(
                                selected = choices.pair,
                                onClick = { vm.change { it.copy(pair = true) } },
                                label = { Text("Separate money out / money in columns") },
                            )
                        }
                    }
                    if (choices.pair) {
                        Picker("Money out (withdrawals, purchases)", titles, selected = { it == choices.out }) { c -> vm.change { it.copy(out = c) } }
                        Picker("Money in (deposits, payments)", titles, selected = { it == choices.into }) { c -> vm.change { it.copy(into = c) } }
                    } else {
                        Picker("Amount column", titles, selected = { it == choices.amount }) { c -> vm.change { it.copy(amount = c) } }
                        Gutter {
                            FilterChip(
                                selected = choices.swapped,
                                onClick = { vm.change { it.copy(swapped = !it.swapped) } },
                                label = { Text("Swap money in and money out") },
                            )
                        }
                    }
                    state.mapping?.let { mapping ->
                        Gutter { Text(mapping.signNote(draft.meta.header), style = MaterialTheme.typography.bodySmall) }
                    }

                    SectionHeader("Account")
                    Gutter {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = state.accountId == null, onClick = { vm.pickAccount(null) }, label = { Text("Detect automatically") })
                            state.accounts.forEach { account ->
                                FilterChip(
                                    selected = state.accountId == account.id,
                                    onClick = { vm.pickAccount(account.id) },
                                    label = { Text(account.name) },
                                )
                            }
                        }
                    }

                    state.result?.rows?.takeIf { it.isNotEmpty() }?.let { rows ->
                        SectionHeader("Read like this")
                        Gutter {
                            rows.take(PREVIEW_RESULTS).forEach { row ->
                                Text(
                                    "${formatDate(row.date)} · ${if (row.direction == Direction.EXPENSE) "out" else "in"} " +
                                        "${formatCents(row.amountCents)} · ${row.description}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun resultLine(state: CsvColumnsState): String {
    val result = state.result
    return when {
        state.mapping == null -> "Pick the date, description and amount columns."
        result == null || result.rows.isEmpty() -> "No transactions can be read with these columns."
        else -> "Reads ${plural(result.rows.size, "transaction")}" +
            if (result.skippedLines.isEmpty()) "." else "; ${plural(result.skippedLines.size, "line")} skipped."
    }
}

/** The first lines of the file, one cell per fixed-width box, scrolling sideways. */
@Composable
private fun FilePreview(table: CsvTable) {
    Column(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row {
            (0 until table.width).forEach { i ->
                Text(
                    "${i + 1}",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.width(CELL_WIDTH),
                )
            }
        }
        table.records.take(PREVIEW_RECORDS).forEach { record ->
            Row {
                (0 until table.width).forEach { i ->
                    Text(
                        record.cell(i),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.width(CELL_WIDTH).padding(end = 8.dp),
                    )
                }
            }
        }
    }
}

private val CELL_WIDTH = 132.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Picker(title: String, columns: List<String>, selected: (Int) -> Boolean, onPick: (Int) -> Unit) {
    SectionHeader(title)
    Gutter {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            columns.forEachIndexed { i, name ->
                FilterChip(
                    selected = selected(i),
                    onClick = { onPick(i) },
                    label = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }
        }
    }
}
