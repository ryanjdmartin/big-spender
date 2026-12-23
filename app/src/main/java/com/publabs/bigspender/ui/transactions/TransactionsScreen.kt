package com.publabs.bigspender.ui.transactions

import androidx.compose.material3.Checkbox
import androidx.compose.foundation.selection.toggleable
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.CompareArrows
import androidx.compose.material.icons.automirrored.outlined.Label
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.automirrored.outlined.CallSplit
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LooksOne
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.ui.components.TabActions
import com.publabs.bigspender.ui.components.AppScreen
import com.publabs.bigspender.ui.components.CategoryLookup
import com.publabs.bigspender.ui.components.CategoryPickerSheet
import com.publabs.bigspender.ui.components.ColorDot
import com.publabs.bigspender.ui.components.DateField
import com.publabs.bigspender.ui.components.EmptyState
import com.publabs.bigspender.ui.components.LoadingBox
import com.publabs.bigspender.ui.components.SnackbarMessages
import com.publabs.bigspender.ui.components.StatusPill
import com.publabs.bigspender.ui.containerViewModel
import com.publabs.bigspender.ui.formatCents
import com.publabs.bigspender.ui.formatDate
import com.publabs.bigspender.ui.formatDateShort
import com.publabs.bigspender.ui.formatDayHeader
import com.publabs.bigspender.ui.formatSignedCents
import java.time.LocalDate
import java.time.YearMonth

/** What the picker sheet is open for. */
private sealed interface PickerTarget {
    /** [income]: every row is money in, so the picker opens on the income categories. */
    data class Rows(val ids: Set<String>, val allowClear: Boolean, val income: Boolean = false) : PickerTarget
    data object Filter : PickerTarget
}

/**
 * The transaction list. [initialFilter] presets the filters (drill-downs from the overview);
 * [onBack] adds a back arrow for those pushed instances.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun TransactionsScreen(
    onOpen: (String) -> Unit,
    onAdd: () -> Unit,
    onTriage: () -> Unit,
    initialFilter: TxFilterState = TxFilterState(),
    onBack: (() -> Unit)? = null,
) {
    val viewModel = containerViewModel { TransactionsViewModel(it, initialFilter) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    SnackbarMessages(viewModel.messages, snackbar)

    var picker by remember { mutableStateOf<PickerTarget?>(null) }
    var linkMenu by remember { mutableStateOf(false) }
    var overflow by remember { mutableStateOf(false) }
    val selecting = state.selection.isNotEmpty()
    BackHandler(enabled = selecting) { viewModel.clearSelection() }

    AppScreen(
        title = "Transactions",
        snackbar = snackbar,
        topBar = {
            if (selecting) {
                TopAppBar(
                    title = { Text("${state.selection.size} selected", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = viewModel::clearSelection) { Icon(Icons.Outlined.Close, contentDescription = "Clear selection") }
                    },
                    actions = {
                        IconButton(onClick = viewModel::selectAllShown, enabled = state.selection.size < state.count) {
                            Icon(Icons.Outlined.SelectAll, contentDescription = "Select all shown")
                        }
                        IconButton(onClick = {
                            val chosen = state.groups.orEmpty().flatMap { it.rows }.filter { it.tx.id in state.selection }
                            val income = chosen.isNotEmpty() && chosen.all { it.tx.direction == Direction.INCOME }
                            picker = PickerTarget.Rows(state.selection, allowClear = true, income = income)
                        }) {
                            Icon(Icons.AutoMirrored.Outlined.Label, contentDescription = "Categorise selected")
                        }
                        IconButton(onClick = { viewModel.setExcluded(state.selection, true) }) {
                            Icon(Icons.Outlined.VisibilityOff, contentDescription = "Exclude selected from totals")
                        }
                        Box {
                            IconButton(onClick = { linkMenu = true }, enabled = state.selection.size >= 2) {
                                Icon(Icons.Outlined.Link, contentDescription = "Link selected")
                            }
                            DropdownMenu(expanded = linkMenu, onDismissRequest = { linkMenu = false }) {
                                DropdownMenuItem(text = { Text("Link as transfer between our accounts") }, onClick = {
                                    linkMenu = false
                                    viewModel.link(state.selection, LinkType.INTERNAL_TRANSFER)
                                })
                                DropdownMenuItem(text = { Text("Link as card payment") }, onClick = {
                                    linkMenu = false
                                    viewModel.link(state.selection, LinkType.CARD_PAYMENT)
                                })
                                DropdownMenuItem(text = { Text("Link as reimbursement of an expense") }, onClick = {
                                    linkMenu = false
                                    viewModel.link(state.selection, LinkType.REIMBURSEMENT)
                                })
                            }
                        }
                        Box {
                            IconButton(onClick = { overflow = true }) { Icon(Icons.Outlined.MoreVert, contentDescription = "More actions") }
                            DropdownMenu(expanded = overflow, onDismissRequest = { overflow = false }) {
                                DropdownMenuItem(text = { Text("Put back in totals") }, onClick = {
                                    overflow = false
                                    viewModel.setExcluded(state.selection, false)
                                })
                            }
                        }
                    },
                )
            } else {
                TopAppBar(
                    title = { Text("Transactions") },
                    navigationIcon = {
                        if (onBack != null) {
                            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back") }
                        }
                    },
                    actions = {
                        if (onBack == null) TabActions()
                    },
                )
            }
        },
        floatingActionButton = {
            if (!selecting) {
                FloatingActionButton(onClick = onAdd) { Icon(Icons.Outlined.Add, contentDescription = "Add a transaction") }
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            OutlinedTextField(
                value = state.filter.text,
                onValueChange = { text -> viewModel.setFilter { it.copy(text = text) } },
                placeholder = { Text("Search name, note or amount", maxLines = 1) },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                trailingIcon = {
                    if (state.filter.text.isNotEmpty()) {
                        IconButton(onClick = { viewModel.setFilter { it.copy(text = "") } }) {
                            Icon(Icons.Outlined.Clear, contentDescription = "Clear search")
                        }
                    }
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            )
            FilterBar(state, viewModel::setFilter, onPickCategory = { picker = PickerTarget.Filter })
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())

            val groups = state.groups
            when {
                groups == null -> LoadingBox()
                groups.isEmpty() -> EmptyState(
                    if (state.filter.activeCount > 0) "Nothing matches these filters" else "No transactions yet",
                    body = if (state.filter.activeCount > 0) "Try clearing a filter." else "Import a screenshot or statement, or tap + to add one by hand.",
                    icon = Icons.AutoMirrored.Outlined.ReceiptLong,
                    action = if (state.filter.activeCount > 0) {
                        { TextButton(onClick = { viewModel.setFilter { TxFilterState() } }) { Text("Clear filters") } }
                    } else null,
                )
                else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 88.dp)) {
                    groups.forEach { group ->
                        stickyHeader(key = "d-" + group.date) { DayHeader(group) }
                        items(group.rows, key = { it.tx.id }) { row ->
                            TransactionRow(
                                row = row,
                                lookup = state.lookup,
                                selected = row.tx.id in state.selection,
                                selecting = selecting,
                                onClick = { if (selecting) viewModel.toggleSelected(row.tx.id) else onOpen(row.tx.id) },
                                onLongClick = { viewModel.toggleSelected(row.tx.id) },
                                onCategory = {
                                    if (row.splitCount > 0) onOpen(row.tx.id)
                                    else picker = PickerTarget.Rows(
                                        setOf(row.tx.id),
                                        allowClear = row.tx.subcategoryId != null,
                                        income = row.tx.direction == Direction.INCOME,
                                    )
                                },
                            )
                        }
                    }
                    if (state.truncated) {
                        item(key = "truncated") {
                            Text(
                                "Showing the newest ${TxFilterState.LIST_LIMIT}. Narrow the dates to see older ones.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    val teach = remember(picker) { mutableStateOf(true) }
    when (val target = picker) {
        is PickerTarget.Rows -> CategoryPickerSheet(
            teach = teach,
            initialKind = if (target.income) CategoryKind.INCOME else CategoryKind.EXPENSE,
            title = if (target.ids.size == 1) "Choose a category" else "Categorise ${target.ids.size} transactions",
            allowClear = target.allowClear,
            onPick = { subcategoryId ->
                picker = null
                viewModel.categorize(target.ids, subcategoryId, teach.value)
            },
            onDismiss = { picker = null },
        )
        PickerTarget.Filter -> CategoryPickerSheet(
            title = "Show one category",
            onPick = { subcategoryId ->
                picker = null
                viewModel.setFilter { it.copy(subcategoryId = subcategoryId, categoryId = null, uncategorizedOnly = false) }
            },
            onPickCategory = { category ->
                picker = null
                viewModel.setFilter { it.copy(categoryId = category.id, subcategoryId = null, uncategorizedOnly = false) }
            },
            onDismiss = { picker = null },
        )
        null -> Unit
    }
}

@Composable
private fun FilterBar(
    state: TransactionsState,
    setFilter: ((TxFilterState) -> TxFilterState) -> Unit,
    onPickCategory: () -> Unit,
) {
    val filter = state.filter
    var customDates by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        // Outside the scrolling part, so it stays in reach however far the chips are scrolled.
        if (filter.canReset) {
            TextButton(onClick = { setFilter { it.cleared() } }, modifier = Modifier.padding(start = 8.dp)) { Text("Reset") }
        }
        Row(
            Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState())
                .padding(start = if (filter.canReset) 4.dp else 16.dp, end = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val today = LocalDate.now()
            val thisMonth = YearMonth.from(today)
            MenuChip(
                label = when {
                    filter.from == null && filter.to == null -> "Any date"
                    filter.from != null && filter.to != null -> "${formatDateShort(filter.from)} – ${formatDate(filter.to)}"
                    filter.from != null -> "From ${formatDate(filter.from)}"
                    else -> "To ${formatDate(filter.to!!)}"
                },
                active = filter.from != null || filter.to != null,
                options = listOf(
                    "Any date" to { setFilter { it.copy(from = null, to = null) } },
                    "This month" to { setFilter { it.copy(from = thisMonth.atDay(1), to = thisMonth.atEndOfMonth()) } },
                    "Last month" to { setFilter { it.copy(from = thisMonth.minusMonths(1).atDay(1), to = thisMonth.minusMonths(1).atEndOfMonth()) } },
                    "Last 90 days" to { setFilter { it.copy(from = today.minusDays(89), to = today) } },
                    "This year" to { setFilter { it.copy(from = today.withDayOfYear(1), to = today) } },
                    "Choose dates…" to { customDates = true },
                ),
            )
            MenuChip(
                label = state.accounts.firstOrNull { it.id == filter.accountId }?.name ?: if (filter.accountId != null) "One account" else "All accounts",
                active = filter.accountId != null,
                options = listOf("All accounts" to { setFilter { it.copy(accountId = null) } }) +
                    state.accounts.map { account -> account.name to { setFilter { it.copy(accountId = account.id) } } },
            )
            val categoryLabel = when {
                filter.subcategoryId != null -> state.lookup.subcategoryName(filter.subcategoryId) ?: "One subcategory"
                filter.categoryId != null -> state.lookup.category(filter.categoryId)?.name ?: "One category"
                else -> null
            }
            FilterChip(
                selected = categoryLabel != null,
                // Tapping a set category filter clears it; tapping the empty one opens the picker.
                onClick = { if (categoryLabel != null) setFilter { it.copy(categoryId = null, subcategoryId = null) } else onPickCategory() },
                label = { Text(categoryLabel ?: "Any category") },
                trailingIcon = {
                    if (categoryLabel != null) {
                        Icon(
                            Icons.Outlined.Clear,
                            contentDescription = "Clear category filter",
                            modifier = Modifier.size(18.dp),
                        )
                    } else Icon(Icons.Outlined.ArrowDropDown, contentDescription = null, modifier = Modifier.size(18.dp))
                },
            )
            // Both ticked (or neither) means no restriction.
            CheckMenuChip(
                label = when (filter.direction) {
                    Direction.EXPENSE -> "Money out"
                    Direction.INCOME -> "Money in"
                    null -> "In and out"
                },
                active = filter.direction != null,
                items = listOf(
                    CheckItem("Money out", filter.direction != Direction.INCOME) {
                        setFilter { it.copy(direction = if (it.direction == null) Direction.INCOME else null) }
                    },
                    CheckItem("Money in", filter.direction != Direction.EXPENSE) {
                        setFilter { it.copy(direction = if (it.direction == null) Direction.EXPENSE else null) }
                    },
                ),
            )
            val status = listOf(
                CheckItem("Uncategorised", filter.uncategorizedOnly) { setFilter { it.copy(uncategorizedOnly = !it.uncategorizedOnly) } },
                CheckItem("Awaiting statement", filter.provisionalOnly) { setFilter { it.copy(provisionalOnly = !it.provisionalOnly) } },
            )
            CheckMenuChip(
                label = status.filter { it.checked }.joinToString(" + ") { it.label }.ifEmpty { "Any status" },
                active = status.any { it.checked },
                items = status,
            )
            HiddenItemsChip(filter, setFilter)
        }
    }
    if (customDates) {
        var from by remember { mutableStateOf(filter.from) }
        var to by remember { mutableStateOf(filter.to) }
        AlertDialog(
            onDismissRequest = { customDates = false },
            title = { Text("Dates") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    DateField("From", from, { from = it }, allowClear = true, placeholder = "Any")
                    DateField("To", to, { to = it }, allowClear = true, placeholder = "Any")
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val a = from
                    val b = to
                    // Dates given backwards are swapped rather than refused.
                    val swap = a != null && b != null && b.isBefore(a)
                    setFilter { it.copy(from = if (swap) b else a, to = if (swap) a else b) }
                    customDates = false
                }) { Text("Apply") }
            },
            dismissButton = { TextButton(onClick = { customDates = false }) { Text("Cancel") } },
        )
    }
}

/** A chip that opens a menu of choices; [active] marks a filter that is narrowing the list. */
@Composable
internal fun MenuChip(label: String, active: Boolean, options: List<Pair<String, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(
            selected = active,
            onClick = { open = true },
            label = { Text(label, maxLines = 1) },
            trailingIcon = { Icon(Icons.Outlined.ArrowDropDown, contentDescription = null, modifier = Modifier.size(18.dp)) },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (text, action) ->
                DropdownMenuItem(text = { Text(text) }, onClick = {
                    open = false
                    action()
                })
            }
        }
    }
}

internal class CheckItem(val label: String, val checked: Boolean, val onToggle: () -> Unit)

/** A chip whose menu is a list of checkboxes; it stays open while boxes are ticked. */
@Composable
internal fun CheckMenuChip(label: String, active: Boolean, items: List<CheckItem>) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(
            selected = active,
            onClick = { open = true },
            label = { Text(label, maxLines = 1) },
            trailingIcon = { Icon(Icons.Outlined.ArrowDropDown, contentDescription = null, modifier = Modifier.size(18.dp)) },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            items.forEach { item ->
                DropdownMenuItem(
                    text = { Text(item.label) },
                    leadingIcon = { Checkbox(checked = item.checked, onCheckedChange = null) },
                    onClick = item.onToggle,
                    modifier = Modifier.toggleable(value = item.checked, role = Role.Checkbox, onValueChange = { item.onToggle() }),
                )
            }
        }
    }
}

/** The kinds of row the list normally leaves out, each with its own hide / show / only choice. */
@Composable
private fun HiddenItemsChip(filter: TxFilterState, setFilter: ((TxFilterState) -> TxFilterState) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val changed = filter.hiddenItemLabels
    Box {
        FilterChip(
            selected = changed.isNotEmpty(),
            onClick = { open = true },
            label = { Text(if (changed.size > 1) "Not listed: ${changed.size} changed" else changed.singleOrNull() ?: "Not listed", maxLines = 1) },
            trailingIcon = { Icon(Icons.Outlined.ArrowDropDown, contentDescription = null, modifier = Modifier.size(18.dp)) },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            HiddenItemChoice(
                title = "Excluded",
                options = listOf("Hide" to ExcludedFilter.HIDE, "Show" to ExcludedFilter.SHOW, "Only" to ExcludedFilter.ONLY),
                selected = filter.excluded,
                onSelect = { choice -> setFilter { it.copy(excluded = choice) } },
            )
            HiddenItemChoice(
                title = "Cancelled out",
                options = listOf("Hide" to false, "Show" to true),
                selected = filter.showCancelledOut,
                onSelect = { choice -> setFilter { it.copy(showCancelledOut = choice) } },
            )
            HiddenItemChoice(
                title = "Hidden",
                options = listOf("Hide" to SecretFilter.HIDE, "Show" to SecretFilter.SHOW, "Only" to SecretFilter.ONLY),
                selected = filter.secret,
                onSelect = { choice -> setFilter { it.copy(secret = choice) } },
            )
        }
    }
}

@Composable
private fun <T> HiddenItemChoice(title: String, options: List<Pair<String, T>>, selected: T, onSelect: (T) -> Unit) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge)
        SingleChoiceSegmentedButtonRow(Modifier.width(240.dp)) {
            options.forEachIndexed { index, (label, value) ->
                SegmentedButton(
                    selected = value == selected,
                    onClick = { onSelect(value) },
                    shape = SegmentedButtonDefaults.itemShape(index, options.size),
                    icon = {},
                    label = { Text(label, maxLines = 1) },
                )
            }
        }
    }
}

@Composable
private fun DayHeader(group: DayGroup) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            formatDayHeader(group.date),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            formatSignedCents(group.netCents),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { contentDescription = "Net for the day ${formatSignedCents(group.netCents)}" },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TransactionRow(
    row: TxRow,
    lookup: CategoryLookup,
    selected: Boolean,
    selecting: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onCategory: () -> Unit,
) {
    val tx = row.tx
    val dim = if (tx.excluded) 0.6f else 1f
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)
            .combinedClickable(
                role = Role.Button,
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = "Select",
            )
            .semantics { if (selecting) stateDescription = if (selected) "Selected" else "Not selected" }
            .padding(start = 16.dp, end = 16.dp, top = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (selecting) {
            Icon(
                if (selected) Icons.Outlined.CheckCircle else Icons.Outlined.RadioButtonUnchecked,
                contentDescription = null,
                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(end = 12.dp, top = 2.dp),
            )
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tx.merchant.ifBlank { tx.rawDescription }.ifBlank { "No description" },
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).alpha(dim),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    (if (tx.direction == Direction.INCOME) "+" else "") + formatCents(tx.amountCents),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    textDecoration = if (tx.excluded) TextDecoration.LineThrough else null,
                    modifier = Modifier.alpha(dim),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val categoryName = when {
                    row.linkIsCategory -> row.linkLabel
                    row.splitCount > 0 -> "Split in ${row.splitCount}"
                    tx.subcategoryId != null -> lookup.subcategoryName(tx.subcategoryId) ?: CategoryLookup.UNKNOWN
                    else -> null
                }
                AssistChip(
                    // A transfer or card payment has no category to pick: the chip opens the row instead.
                    onClick = if (row.linkIsCategory) onClick else onCategory,
                    label = { Text(categoryName ?: "Categorise", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = {
                        when {
                            row.linkIsCategory -> Icon(Icons.AutoMirrored.Outlined.CompareArrows, contentDescription = null, modifier = Modifier.size(16.dp))
                            row.splitCount > 0 -> Icon(Icons.AutoMirrored.Outlined.CallSplit, contentDescription = null, modifier = Modifier.size(16.dp))
                            categoryName != null -> ColorDot(lookup.colorOfSubcategory(tx.subcategoryId))
                            else -> Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                    },
                    trailingIcon = if (row.oneOff && row.splitCount == 0 && !row.linkIsCategory) {
                        { Icon(Icons.Outlined.LooksOne, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    } else {
                        null
                    },
                    modifier = Modifier.semantics {
                        contentDescription = when {
                            row.linkIsCategory -> "$categoryName, not spending or income"
                            categoryName == null -> "Uncategorised, choose a category"
                            row.oneOff -> "Category $categoryName, just this one, change"
                            else -> "Category $categoryName, change"
                        }
                    },
                )
                Spacer(Modifier.width(8.dp))
                Row(
                    Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        row.accountName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                    if (tx.provisional) StatusPill("Awaiting statement", Icons.Outlined.HourglassEmpty)
                    if (tx.excluded) StatusPill("Excluded", Icons.Outlined.VisibilityOff)
                    if (!row.linkIsCategory) row.linkLabel?.let { StatusPill(it, Icons.AutoMirrored.Outlined.CompareArrows) }
                    if (tx.isSecret) StatusPill("Hidden", Icons.Outlined.Lock)
                }
            }
        }
    }
}
