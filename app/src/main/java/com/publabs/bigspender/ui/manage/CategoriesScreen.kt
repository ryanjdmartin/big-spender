package com.publabs.bigspender.ui.manage

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.FloatingActionButton
import com.publabs.bigspender.ui.components.TabActions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.data.entity.Category
import com.publabs.bigspender.data.entity.Subcategory
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.repo.CategoryRepository
import com.publabs.bigspender.data.repo.CategoryWithSubcategories
import com.publabs.bigspender.data.repo.SubcategoryRepository
import com.publabs.bigspender.domain.categorize.CategoryEditor
import com.publabs.bigspender.domain.categorize.SubcategoryUsage
import com.publabs.bigspender.ui.centsToInput
import com.publabs.bigspender.ui.components.AmountField
import com.publabs.bigspender.ui.components.AppScreen
import com.publabs.bigspender.ui.components.CATEGORY_SWATCHES
import com.publabs.bigspender.ui.components.CategoryLookup
import com.publabs.bigspender.ui.components.ColorDot
import com.publabs.bigspender.ui.components.DropdownField
import com.publabs.bigspender.ui.components.EmptyState
import com.publabs.bigspender.ui.components.LoadingBox
import com.publabs.bigspender.ui.components.SnackbarMessages
import com.publabs.bigspender.ui.components.StatusPill
import com.publabs.bigspender.ui.containerViewModel
import com.publabs.bigspender.ui.formatCents
import com.publabs.bigspender.ui.parseCents
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** What the user is asked to confirm deleting: one subcategory, or a category with all of its subcategories. */
data class DeleteRequest(
    val categoryId: String?,
    val subcategoryId: String?,
    val name: String,
    /** The subcategories that would go. */
    val subcategoryIds: List<String>,
    val usage: SubcategoryUsage,
)

/** The delete dialog's account of what is filed under the thing being deleted. */
internal fun usageText(name: String, usage: SubcategoryUsage): String {
    if (usage.isEmpty) return "Nothing is filed under $name."
    fun count(n: Int, one: String) = "$n ${if (n == 1) one else one + "s"}"
    val filers = listOfNotNull(
        count(usage.merchants, "merchant").takeIf { usage.merchants > 0 },
        count(usage.rules, "rule").takeIf { usage.rules > 0 },
    ).joinToString(" and ")
    return listOfNotNull(
        "${count(usage.transactions, "transaction")} ${if (usage.transactions == 1) "is" else "are"} filed under $name.".takeIf { usage.transactions > 0 },
        "$filers file${if (usage.merchants + usage.rules == 1) "s" else ""} new ones there.".takeIf { filers.isNotEmpty() },
    ).joinToString(" ")
}

class CategoriesViewModel(
    private val categories: CategoryRepository,
    private val subcategories: SubcategoryRepository,
    private val editor: CategoryEditor,
) : ManageViewModel() {
    private val _deleting = MutableStateFlow<DeleteRequest?>(null)
    val deleting: StateFlow<DeleteRequest?> = _deleting

    fun askDeleteSubcategory(sub: Subcategory) = guarded {
        _deleting.value = DeleteRequest(null, sub.id, sub.name, listOf(sub.id), editor.usage(listOf(sub.id)))
    }

    fun askDeleteCategory(category: Category) = guarded {
        val ids = editor.subcategoryIdsOf(category.id)
        _deleting.value = DeleteRequest(category.id, null, category.name, ids, editor.usage(ids))
    }

    fun cancelDelete() {
        _deleting.value = null
    }

    /** [moveTo]: the subcategory that takes over what was filed under the deleted ones, with its name; null leaves it uncategorised. */
    fun delete(request: DeleteRequest, moveTo: Subcategory?) = guarded {
        _deleting.value = null
        val done = if (request.categoryId != null) editor.deleteCategory(request.categoryId, moveTo?.id)
        else editor.deleteSubcategory(request.subcategoryId!!, moveTo?.id)
        val n = done.transactions
        say(
            "Deleted ${request.name}." + when {
                n == 0 -> ""
                moveTo != null -> " $n transaction${if (n == 1) "" else "s"} moved to ${moveTo.name}."
                else -> " $n transaction${if (n == 1) " is" else "s are"} now uncategorised."
            },
        )
    }

    /** The whole tree including archived rows; null while loading. */
    val tree: StateFlow<List<CategoryWithSubcategories>?> = categories.observeTree(includeArchived = true)
        .map<List<CategoryWithSubcategories>, List<CategoryWithSubcategories>?> { it }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun saveCategory(id: String?, name: String, kind: CategoryKind, color: Long?) = guarded {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "Give the category a name" }
        if (id == null) {
            val last = categories.getAll(includeArchived = true).filter { it.kind == kind }.maxOfOrNull { it.sortOrder } ?: -1
            categories.upsert(Category(name = clean, kind = kind, color = color, sortOrder = last + 1))
        } else {
            categories.update(id) { it.copy(name = clean, kind = kind, color = color) }
        }
    }

    fun setCategoryArchived(id: String, archived: Boolean) = guarded {
        categories.update(id) { it.copy(archived = archived) }
    }

    /** Moves a category among the active categories of its kind. */
    fun moveCategory(id: String, delta: Int) = guarded {
        val all = categories.getAll(includeArchived = true)
        val kind = all.firstOrNull { it.id == id }?.kind ?: return@guarded
        val sameKind = all.filter { it.kind == kind }
        val active = sameKind.filter { !it.archived }
        val reordered = moved(active, active.indexOfFirst { it.id == id }, delta) ?: return@guarded
        sortOrderChanges(reordered + sameKind.filter { it.archived }) { it.sortOrder }
            .forEach { (item, order) -> categories.update(item.id) { it.copy(sortOrder = order) } }
    }

    fun saveSubcategory(id: String?, categoryId: String, name: String, budgetText: String) = guarded {
        val clean = name.trim()
        require(clean.isNotEmpty()) { "Give the subcategory a name" }
        val budget = if (budgetText.isBlank()) null else requireNotNull(parseCents(budgetText)) { "That budget is not an amount" }
        if (id == null) {
            val last = subcategories.getByCategory(categoryId).maxOfOrNull { it.sortOrder } ?: -1
            subcategories.upsert(
                Subcategory(categoryId = categoryId, name = clean, monthlyBudgetCents = budget?.takeIf { it > 0 }, sortOrder = last + 1),
            )
        } else {
            subcategories.update(id) { it.copy(name = clean) }
            subcategories.setBudget(id, budget?.takeIf { it > 0 })
            // A different category chosen in the dialog moves it there, last in the list.
            editor.moveSubcategory(id, categoryId)
        }
    }

    fun setSubcategoryArchived(id: String, archived: Boolean) = guarded {
        subcategories.update(id) { it.copy(archived = archived) }
    }

    fun moveSubcategory(id: String, delta: Int) = guarded {
        val sub = subcategories.get(id) ?: return@guarded
        val siblings = subcategories.getAll(includeArchived = true).filter { it.categoryId == sub.categoryId }.sortedBy { it.sortOrder }
        val active = siblings.filter { !it.archived }
        val reordered = moved(active, active.indexOfFirst { it.id == id }, delta) ?: return@guarded
        sortOrderChanges(reordered + siblings.filter { it.archived }) { it.sortOrder }
            .forEach { (item, order) -> subcategories.update(item.id) { it.copy(sortOrder = order) } }
    }
}

private sealed interface CategoryDialog {
    data class EditCategory(val category: Category?, val kind: CategoryKind) : CategoryDialog
    data class EditSubcategory(val subcategory: Subcategory?, val categoryId: String) : CategoryDialog
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CategoriesScreen() {
    val viewModel = containerViewModel { CategoriesViewModel(it.categories, it.subcategories, it.categoryEditor) }
    val tree by viewModel.tree.collectAsStateWithLifecycle()
    val deleting by viewModel.deleting.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    SnackbarMessages(viewModel.messages, snackbar)

    var tab by rememberSaveable { mutableStateOf(CategoryKind.EXPENSE) }
    var showArchived by rememberSaveable { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<CategoryDialog?>(null) }

    AppScreen(
        title = "Categories & budgets",
        snackbar = snackbar,
        actions = { TabActions() },
        floatingActionButton = {
            FloatingActionButton(onClick = { dialog = CategoryDialog.EditCategory(null, tab) }) {
                Icon(Icons.Outlined.Add, contentDescription = "Add category")
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            PrimaryTabRow(selectedTabIndex = if (tab == CategoryKind.EXPENSE) 0 else 1) {
                Tab(selected = tab == CategoryKind.EXPENSE, onClick = { tab = CategoryKind.EXPENSE }, text = { Text("Expenses") })
                Tab(selected = tab == CategoryKind.INCOME, onClick = { tab = CategoryKind.INCOME }, text = { Text("Income") })
            }
            val all = tree
            if (all == null) {
                LoadingBox()
                return@Column
            }
            val lookup = remember(all) { CategoryLookup(all) }
            val ofKind = all.filter { it.category.kind == tab }
            val active = ofKind.filter { !it.category.archived }
            val archived = ofKind.filter { it.category.archived }
            val archivedCount = archived.size + active.sumOf { node -> node.subcategories.count { it.archived } }

            LazyColumn(Modifier.fillMaxSize()) {
                if (active.isEmpty()) {
                    item(key = "empty") {
                        EmptyState(
                            title = "No ${if (tab == CategoryKind.EXPENSE) "expense" else "income"} categories",
                            body = "Add one with the + button above.",
                        )
                    }
                }
                active.forEachIndexed { index, node ->
                    item(key = "c-" + node.category.id) {
                        CategoryHeader(
                            node = node,
                            color = lookup.colorOfCategory(node.category.id),
                            canMoveUp = index > 0,
                            canMoveDown = index < active.lastIndex,
                            onEdit = { dialog = CategoryDialog.EditCategory(node.category, tab) },
                            onAddSub = { dialog = CategoryDialog.EditSubcategory(null, node.category.id) },
                            onMove = { viewModel.moveCategory(node.category.id, it) },
                            onArchive = { viewModel.setCategoryArchived(node.category.id, true) },
                            onDelete = { viewModel.askDeleteCategory(node.category) },
                        )
                    }
                    val activeSubs = node.subcategories.filter { !it.archived }
                    val shownSubs = if (showArchived) node.subcategories.sortedBy { it.archived } else activeSubs
                    items(shownSubs, key = { "s-" + it.id }) { sub ->
                        val position = activeSubs.indexOf(sub)
                        SubcategoryRow(
                            sub = sub,
                            canMoveUp = position > 0,
                            canMoveDown = position in 0 until activeSubs.lastIndex,
                            onEdit = { dialog = CategoryDialog.EditSubcategory(sub, node.category.id) },
                            onMove = { viewModel.moveSubcategory(sub.id, it) },
                            onArchive = { viewModel.setSubcategoryArchived(sub.id, !sub.archived) },
                            onDelete = { viewModel.askDeleteSubcategory(sub) },
                        )
                    }
                    item(key = "d-" + node.category.id) { HorizontalDivider() }
                }
                if (archivedCount > 0) {
                    item(key = "archived-toggle") {
                        TextButton(onClick = { showArchived = !showArchived }, modifier = Modifier.padding(horizontal = 8.dp)) {
                            Icon(Icons.Outlined.Archive, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(if (showArchived) "Hide archived" else "Show archived ($archivedCount)")
                        }
                    }
                }
                if (showArchived) {
                    items(archived, key = { "a-" + it.category.id }) { node ->
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f).alpha(0.6f)) {
                                Text(node.category.name, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    "${node.subcategories.size} subcategories",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            StatusPill("Archived", Icons.Outlined.Archive)
                            TextButton(onClick = { viewModel.setCategoryArchived(node.category.id, false) }) { Text("Restore") }
                            TextButton(onClick = { viewModel.askDeleteCategory(node.category) }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                        }
                    }
                }
                item(key = "note") {
                    Text(
                        "Archiving hides a category from pickers; its past transactions keep it and still count in reports. " +
                            "Deleting removes it: its transactions become uncategorised or move to a category you pick. " +
                            "To put a subcategory under another category, edit it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }
    }

    when (val d = dialog) {
        is CategoryDialog.EditCategory -> CategoryEditDialog(
            category = d.category,
            defaultKind = d.kind,
            onSave = { name, kind, color ->
                viewModel.saveCategory(d.category?.id, name, kind, color)
                dialog = null
            },
            onDismiss = { dialog = null },
        )
        is CategoryDialog.EditSubcategory -> {
            val parent = tree.orEmpty().firstOrNull { it.category.id == d.categoryId }?.category
            SubcategoryEditDialog(
                subcategory = d.subcategory,
                categoryId = d.categoryId,
                // Where it can live: the active categories of its kind, and where it is now.
                categories = tree.orEmpty().map { it.category }
                    .filter { it.id == d.categoryId || (it.kind == parent?.kind && !it.archived) },
                onSave = { categoryId, name, budget ->
                    viewModel.saveSubcategory(d.subcategory?.id, categoryId, name, budget)
                    dialog = null
                },
                onDismiss = { dialog = null },
            )
        }
        null -> Unit
    }

    deleting?.let { request ->
        val all = tree.orEmpty()
        val kind = all.firstOrNull { node ->
            node.category.id == request.categoryId || node.subcategories.any { it.id == request.subcategoryId }
        }?.category?.kind
        DeleteDialog(
            request = request,
            // Somewhere else of the same kind that is still in use.
            targets = all.filter { it.category.kind == kind && !it.category.archived }.flatMap { node ->
                node.subcategories.filter { !it.archived && it.id !in request.subcategoryIds }.map { MoveTarget(it, "${node.category.name} › ${it.name}") }
            },
            onDelete = { viewModel.delete(request, it) },
            onDismiss = viewModel::cancelDelete,
        )
    }
}

@Composable
private fun CategoryHeader(
    node: CategoryWithSubcategories,
    color: Color,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onEdit: () -> Unit,
    onAddSub: () -> Unit,
    onMove: (Int) -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
) {
    val budget = node.subcategories.filter { !it.archived }.sumOf { it.monthlyBudgetCents ?: 0L }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClickLabel = "Edit ${node.category.name}", onClick = onEdit)
            .padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ColorDot(color)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(node.category.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (node.category.kind == CategoryKind.EXPENSE) {
                Text(
                    if (budget > 0) "Budget ${formatCents(budget)} a month" else "No budget",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        IconButton(onClick = onAddSub) { Icon(Icons.Outlined.Add, contentDescription = "Add subcategory to ${node.category.name}") }
        RowMenu(
            label = node.category.name,
            canMoveUp = canMoveUp,
            canMoveDown = canMoveDown,
            archiveLabel = "Archive",
            onEdit = onEdit,
            onMove = onMove,
            onArchive = onArchive,
            onDelete = onDelete,
        )
    }
}

@Composable
private fun SubcategoryRow(
    sub: Subcategory,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onEdit: () -> Unit,
    onMove: (Int) -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClickLabel = "Edit ${sub.name}", onClick = onEdit)
            .padding(start = 36.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            sub.name,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).alpha(if (sub.archived) 0.6f else 1f),
        )
        if (sub.archived) {
            StatusPill("Archived", Icons.Outlined.Archive)
        } else {
            Text(
                sub.monthlyBudgetCents?.let { formatCents(it) + "/mo" } ?: "No budget",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        RowMenu(
            label = sub.name,
            canMoveUp = canMoveUp && !sub.archived,
            canMoveDown = canMoveDown && !sub.archived,
            archiveLabel = if (sub.archived) "Restore" else "Archive",
            onEdit = onEdit,
            onMove = onMove,
            onArchive = onArchive,
            onDelete = onDelete,
        )
    }
}

@Composable
private fun RowMenu(
    label: String,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    archiveLabel: String,
    onEdit: () -> Unit,
    onMove: (Int) -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Outlined.MoreVert, contentDescription = "More actions for $label") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Edit") }, onClick = { open = false; onEdit() })
            // The menu stays open after a move so an item can be moved several places quickly.
            DropdownMenuItem(text = { Text("Move up") }, enabled = canMoveUp, onClick = { onMove(-1) })
            DropdownMenuItem(text = { Text("Move down") }, enabled = canMoveDown, onClick = { onMove(1) })
            DropdownMenuItem(text = { Text(archiveLabel) }, onClick = { open = false; onArchive() })
            DropdownMenuItem(text = { Text("Delete…", color = MaterialTheme.colorScheme.error) }, onClick = { open = false; onDelete() })
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CategoryEditDialog(
    category: Category?,
    defaultKind: CategoryKind,
    onSave: (String, CategoryKind, Long?) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(category?.name.orEmpty()) }
    var kind by remember { mutableStateOf(category?.kind ?: defaultKind) }
    var color by remember { mutableStateOf(category?.color) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (category == null) "New category" else "Edit category") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                DropdownField(
                    label = "Kind",
                    options = CategoryKind.entries.toList(),
                    selected = kind,
                    optionLabel = { if (it == CategoryKind.EXPENSE) "Expense" else "Income" },
                    onSelect = { if (it != null) kind = it },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("Colour", style = MaterialTheme.typography.labelLarge)
                FlowRow {
                    CATEGORY_SWATCHES.forEachIndexed { index, argb ->
                        val selected = color == argb
                        Box(
                            Modifier
                                .size(48.dp)
                                .clickable(role = Role.RadioButton) { color = if (selected) null else argb }
                                .semantics { contentDescription = "Colour ${index + 1}" + if (selected) ", selected" else "" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(Modifier.size(36.dp).clip(CircleShape).background(Color(argb.toInt())), contentAlignment = Alignment.Center) {
                                if (selected) Icon(Icons.Outlined.Check, contentDescription = null, tint = Color.White)
                            }
                        }
                    }
                }
                if (color == null) {
                    Text("No colour chosen: one is picked automatically.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { onSave(name, kind, color) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun SubcategoryEditDialog(
    subcategory: Subcategory?,
    categoryId: String,
    categories: List<Category>,
    onSave: (categoryId: String, name: String, budget: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var parent by remember { mutableStateOf(categories.firstOrNull { it.id == categoryId }) }
    var name by remember { mutableStateOf(subcategory?.name.orEmpty()) }
    var budget by remember { mutableStateOf(subcategory?.monthlyBudgetCents?.let(::centsToInput).orEmpty()) }
    val budgetValid = budget.isBlank() || parseCents(budget) != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (subcategory == null) "New subcategory" else "Edit subcategory") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                DropdownField(
                    label = "Category",
                    options = categories,
                    selected = parent,
                    optionLabel = { it.name },
                    onSelect = { if (it != null) parent = it },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (subcategory != null && parent?.id != categoryId) {
                    Text(
                        "It moves under ${parent?.name}, with its transactions and budget.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                AmountField(
                    value = budget,
                    onValueChange = { budget = it },
                    label = "Monthly budget",
                    isError = !budgetValid,
                    supportingText = if (budgetValid) "Leave empty for no budget" else "Not an amount",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = { TextButton(enabled = name.isNotBlank() && budgetValid, onClick = { onSave(parent?.id ?: categoryId, name, budget) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

private class MoveTarget(val subcategory: Subcategory, val label: String)

@Composable
private fun DeleteDialog(request: DeleteRequest, targets: List<MoveTarget>, onDelete: (Subcategory?) -> Unit, onDismiss: () -> Unit) {
    var moveTo by remember { mutableStateOf<MoveTarget?>(null) }
    val usage = request.usage
    val others = request.subcategoryIds.size
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete ${request.name}?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (request.categoryId != null && others > 0) {
                    Text("Its $others ${if (others == 1) "subcategory is" else "subcategories are"} deleted with it.")
                }
                Text(usageText(request.name, usage))
                if (!usage.isEmpty) {
                    DropdownField(
                        label = "Move them to",
                        options = targets,
                        selected = moveTo,
                        optionLabel = { it.label },
                        onSelect = { moveTo = it },
                        modifier = Modifier.fillMaxWidth(),
                        nullLabel = "Nowhere: leave uncategorised",
                    )
                    val target = moveTo
                    Text(
                        when {
                            target != null -> "Everything filed under ${request.name} will be filed under ${target.subcategory.name}."
                            usage.merchants + usage.rules > 0 ->
                                "The transactions become uncategorised, and the merchants and rules are removed so nothing is filed there again."
                            else -> "The transactions become uncategorised."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    "This happens on both phones and cannot be undone.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = { TextButton(onClick = { onDelete(moveTo?.subcategory) }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
