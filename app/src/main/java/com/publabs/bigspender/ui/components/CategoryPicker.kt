package com.publabs.bigspender.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.foundation.selection.toggleable
import androidx.compose.runtime.MutableState
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.data.entity.Category
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.data.repo.CategoryRepository
import com.publabs.bigspender.data.repo.CategoryWithSubcategories
import com.publabs.bigspender.data.repo.TransactionRepository
import com.publabs.bigspender.ui.containerViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** The category tree (archived left out) and the subcategories picked by hand most recently. */
class CategoryPickerViewModel(
    categories: CategoryRepository,
    transactions: TransactionRepository,
) : ViewModel() {
    val tree: StateFlow<List<CategoryWithSubcategories>> = categories.observeTree()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val recent: StateFlow<List<String>> = transactions.observe(TransactionFilter(limit = RECENT_SCAN))
        .map { rows -> recentSubcategories(rows.map { Triple(it.subcategoryId, it.categorySource, it.updatedAt) }) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    companion object {
        const val RECENT_SCAN = 400
        const val RECENT_COUNT = 6

        /** Distinct manually chosen subcategories, most recently edited first. */
        fun recentSubcategories(rows: List<Triple<String?, CategorySource, Long>>): List<String> =
            rows.filter { it.first != null && it.second == CategorySource.MANUAL }
                .sortedByDescending { it.third }
                .mapNotNull { it.first }
                .distinct()
                .take(RECENT_COUNT)
    }
}

/**
 * Bottom sheet for choosing a subcategory: recently used ones as chips, a search box, and the
 * two-level list, chosen by [initialKind] (see [filterTree]). [onPick] gets the subcategory id, or null from "Remove
 * category" (shown with [allowClear]). With [onPickCategory] each category header is selectable
 * too (used by filters). With [teach] a switch chooses between teaching the merchant (on) and
 * filing just this one; the caller reads it in [onPick]. The sheet does not close itself: close it from the callbacks.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun CategoryPickerSheet(
    onPick: (String?) -> Unit,
    onDismiss: () -> Unit,
    title: String = "Choose a category",
    allowClear: Boolean = false,
    initialKind: CategoryKind? = null,
    onPickCategory: ((Category) -> Unit)? = null,
    teach: MutableState<Boolean>? = null,
) {
    val viewModel = containerViewModel { CategoryPickerViewModel(it.categories, it.transactions) }
    val tree by viewModel.tree.collectAsStateWithLifecycle()
    val recent by viewModel.recent.collectAsStateWithLifecycle()
    val lookup = remember(tree) { CategoryLookup(tree) }
    var query by rememberSaveable { mutableStateOf("") }
    val kind = initialKind

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        // The app is edge to edge, so a fully expanded sheet would otherwise slide up under the
        // status bar: the inset caps how far up it can reach.
        modifier = Modifier.statusBarsPadding(),
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (allowClear) TextButton(onClick = { onPick(null) }) { Text("Remove category") }
            }
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("Search categories") },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { query = "" }) { Icon(Icons.Outlined.Clear, contentDescription = "Clear search") }
                    }
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
            if (teach != null) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 8.dp),
                ) {
                    Row(
                        Modifier
                            .toggleable(value = teach.value, role = Role.Switch, onValueChange = { teach.value = it })
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Switch(checked = teach.value, onCheckedChange = null)
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(if (teach.value) "Teach this merchant" else "Just this one", style = MaterialTheme.typography.titleSmall)
                            Text(
                                if (teach.value) "Its other and future purchases get this category, except ones you filed by hand."
                                else "Only this purchase is filed. If you had taught the merchant this category, that is undone.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
            val needle = query.trim()
            val shown = remember(tree, needle, kind) { filterTree(tree, needle, kind) }
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                if (needle.isEmpty()) {
                    val recentKnown = recent.filter { lookup.subcategory(it) != null }
                    if (recentKnown.isNotEmpty()) {
                        item(key = "recent") {
                            Column(Modifier.padding(horizontal = 16.dp)) {
                                Text("Recently used", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    recentKnown.forEach { id ->
                                        AssistChip(
                                            onClick = { onPick(id) },
                                            label = { Text(lookup.subcategoryName(id).orEmpty()) },
                                            leadingIcon = { ColorDot(lookup.colorOfSubcategory(id)) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (shown.isEmpty()) {
                    item(key = "empty") {
                        Text(
                            if (needle.isEmpty()) "No categories yet. Add some under More > Categories & budgets."
                            else "No category matches “$needle”",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
                shown.forEachIndexed { index, node ->
                    // Both kinds can be listed (see filterTree): say where the second one starts.
                    val kindHere = node.category.kind
                    if (index > 0 && shown[index - 1].category.kind != kindHere) {
                        item(key = "kind-$kindHere") {
                            Text(
                                when {
                                    kindHere == CategoryKind.INCOME -> "Income"
                                    kind == CategoryKind.INCOME -> "Expenses, for a refund"
                                    else -> "Expenses"
                                },
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
                            )
                        }
                    }
                    item(key = "c-" + node.category.id) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .then(
                                    if (onPickCategory != null) {
                                        Modifier.clickable(role = Role.Button, onClickLabel = "All of ${node.category.name}") { onPickCategory(node.category) }
                                    } else Modifier,
                                )
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ColorDot(lookup.colorOfCategory(node.category.id))
                            Spacer(Modifier.width(8.dp))
                            Text(node.category.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            if (onPickCategory != null) {
                                Text("All", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                    items(node.subcategories, key = { "s-" + it.id }) { sub ->
                        Text(
                            sub.name,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable(role = Role.Button) { onPick(sub.id) }
                                .padding(start = 34.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * What the picker lists. With a search text: matching subcategories (or whole matching categories)
 * of both kinds. Otherwise by the direction of what is being filed, with no switch to flip:
 * money out ([kind] EXPENSE) gets the expense categories; money in gets the income categories and
 * then the expense ones, because a refund belongs under the expense it reverses; with no
 * direction (a rule, a filter) everything is listed, expenses first.
 */
internal fun filterTree(tree: List<CategoryWithSubcategories>, needle: String, kind: CategoryKind?): List<CategoryWithSubcategories> {
    if (needle.isEmpty()) {
        val expenses = tree.filter { it.category.kind == CategoryKind.EXPENSE }
        val income = tree.filter { it.category.kind == CategoryKind.INCOME }
        return when (kind) {
            CategoryKind.EXPENSE -> expenses
            CategoryKind.INCOME -> income + expenses
            null -> expenses + income
        }
    }
    return tree.mapNotNull { node ->
        if (node.category.name.contains(needle, ignoreCase = true)) return@mapNotNull node
        val subs = node.subcategories.filter { it.name.contains(needle, ignoreCase = true) }
        if (subs.isEmpty()) null else node.copy(subcategories = subs)
    }
}
