package com.publabs.bigspender.ui.manage

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.data.entity.MerchantMapping
import com.publabs.bigspender.data.model.MappingSource
import com.publabs.bigspender.data.repo.CategoryRepository
import com.publabs.bigspender.data.repo.MerchantMappingRepository
import com.publabs.bigspender.ui.components.AppScreen
import com.publabs.bigspender.ui.components.CategoryLookup
import com.publabs.bigspender.ui.components.CategoryPickerSheet
import com.publabs.bigspender.ui.components.ColorDot
import com.publabs.bigspender.ui.components.ConfirmDialog
import com.publabs.bigspender.ui.components.EmptyState
import com.publabs.bigspender.ui.components.LoadingBox
import com.publabs.bigspender.ui.components.SnackbarMessages
import com.publabs.bigspender.ui.components.StatusPill
import com.publabs.bigspender.ui.containerViewModel
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

enum class MerchantSourceFilter { ALL, AI, MANUAL }

data class MerchantsUiState(
    val shown: List<MerchantMapping>,
    val total: Int,
    val aiCount: Int,
    val lookup: CategoryLookup,
)

/** The learned merchants matching [query] and [filter], AI guesses with the lowest confidence first, then by name. */
fun filterMerchants(
    all: List<MerchantMapping>,
    query: String,
    filter: MerchantSourceFilter,
    categoryName: (String) -> String?,
): List<MerchantMapping> {
    val needle = query.trim()
    return all.filter { m ->
        when (filter) {
            MerchantSourceFilter.ALL -> true
            MerchantSourceFilter.AI -> m.source == MappingSource.AI
            MerchantSourceFilter.MANUAL -> m.source == MappingSource.MANUAL
        } && (
            needle.isEmpty() || m.normalizedMerchant.contains(needle, ignoreCase = true) ||
                categoryName(m.subcategoryId).orEmpty().contains(needle, ignoreCase = true)
            )
    }.sortedWith(
        if (filter == MerchantSourceFilter.AI) compareBy<MerchantMapping> { it.confidence ?: 0f }.thenBy { it.normalizedMerchant }
        else compareBy { it.normalizedMerchant },
    )
}

class MerchantsViewModel(
    private val mappings: MerchantMappingRepository,
    categories: CategoryRepository,
) : ManageViewModel() {
    val query = MutableStateFlow("")
    val filter = MutableStateFlow(MerchantSourceFilter.ALL)

    val state: StateFlow<MerchantsUiState?> = combine(
        mappings.observeAll(),
        categories.observeTree(includeArchived = true),
        query,
        filter,
    ) { all, tree, q, f ->
        val lookup = CategoryLookup(tree)
        MerchantsUiState(
            shown = filterMerchants(all, q, f, lookup::fullName),
            total = all.size,
            aiCount = all.count { it.source == MappingSource.AI },
            lookup = lookup,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** A person's choice: replaces whatever was there, and is how an AI guess gets confirmed. */
    fun setCategory(mapping: MerchantMapping, subcategoryId: String) = guarded {
        mappings.learn(mapping.normalizedMerchant, subcategoryId, MappingSource.MANUAL)
        say(
            if (subcategoryId == mapping.subcategoryId) "Confirmed “${mapping.normalizedMerchant}”"
            else "Updated “${mapping.normalizedMerchant}”. Already categorised transactions keep their category.",
        )
    }

    fun forget(mapping: MerchantMapping) = guarded {
        mappings.forget(mapping.normalizedMerchant)
        say("Forgot “${mapping.normalizedMerchant}”")
    }
}

@Composable
fun MerchantsScreen(onBack: () -> Unit) {
    val viewModel = containerViewModel { MerchantsViewModel(it.merchantMappings, it.categories) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val query by viewModel.query.collectAsStateWithLifecycle()
    val filter by viewModel.filter.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    SnackbarMessages(viewModel.messages, snackbar)

    var recategorising by remember { mutableStateOf<MerchantMapping?>(null) }
    var forgetting by remember { mutableStateOf<MerchantMapping?>(null) }

    AppScreen(title = "Learned merchants", onBack = onBack, snackbar = snackbar) { padding ->
        val loaded = state
        if (loaded == null) {
            LoadingBox(Modifier.padding(padding))
            return@AppScreen
        }
        Column(Modifier.padding(padding).fillMaxSize()) {
            RuleSearchField(query, { viewModel.query.value = it }, "Search merchants or categories")
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = filter == MerchantSourceFilter.ALL,
                    onClick = { viewModel.filter.value = MerchantSourceFilter.ALL },
                    label = { Text("All (${loaded.total})") },
                )
                FilterChip(
                    selected = filter == MerchantSourceFilter.AI,
                    onClick = { viewModel.filter.value = MerchantSourceFilter.AI },
                    label = { Text("AI-assigned (${loaded.aiCount})") },
                    leadingIcon = { Icon(Icons.Outlined.AutoAwesome, contentDescription = null) },
                )
                FilterChip(
                    selected = filter == MerchantSourceFilter.MANUAL,
                    onClick = { viewModel.filter.value = MerchantSourceFilter.MANUAL },
                    label = { Text("Yours") },
                )
            }
            if (loaded.shown.isEmpty()) {
                EmptyState(
                    title = if (loaded.total == 0) "Nothing learned yet" else "No merchant matches",
                    body = if (loaded.total == 0) "Each time you categorise a transaction, its merchant is remembered here and used for the next one." else null,
                )
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(loaded.shown, key = { it.id }) { mapping ->
                        MerchantRow(
                            mapping = mapping,
                            lookup = loaded.lookup,
                            onChange = { recategorising = mapping },
                            onConfirm = { viewModel.setCategory(mapping, mapping.subcategoryId) },
                            onForget = { forgetting = mapping },
                        )
                        HorizontalDivider()
                    }
                }
            }
        }
    }

    recategorising?.let { mapping ->
        CategoryPickerSheet(
            title = "Category for ${mapping.normalizedMerchant}",
            onPick = { id ->
                if (id != null) viewModel.setCategory(mapping, id)
                recategorising = null
            },
            onDismiss = { recategorising = null },
        )
    }
    forgetting?.let { mapping ->
        ConfirmDialog(
            title = "Forget this merchant?",
            text = "New transactions from “${mapping.normalizedMerchant}” will no longer be categorised automatically. " +
                "Existing transactions keep their category.",
            confirmLabel = "Forget",
            onConfirm = { viewModel.forget(mapping); forgetting = null },
            onDismiss = { forgetting = null },
        )
    }
}

@Composable
private fun MerchantRow(
    mapping: MerchantMapping,
    lookup: CategoryLookup,
    onChange: () -> Unit,
    onConfirm: () -> Unit,
    onForget: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val isAi = mapping.source == MappingSource.AI
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(mapping.normalizedMerchant, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                ColorDot(lookup.colorOfSubcategory(mapping.subcategoryId))
                Spacer(Modifier.width(6.dp))
                Text(
                    lookup.fullName(mapping.subcategoryId) ?: CategoryLookup.UNKNOWN,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isAi) {
                    val confidence = mapping.confidence?.let { " ${(it * 100).roundToInt()}%" }.orEmpty()
                    StatusPill("AI$confidence", Icons.Outlined.AutoAwesome)
                } else {
                    StatusPill("Manual", Icons.Outlined.Person)
                }
                Text(
                    if (mapping.hitCount == 1) "used once" else "used ${mapping.hitCount} times",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Box {
            IconButton(onClick = { menu = true }) {
                Icon(Icons.Outlined.MoreVert, contentDescription = "Actions for ${mapping.normalizedMerchant}")
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (isAi) DropdownMenuItem(text = { Text("Confirm (it is right)") }, onClick = { menu = false; onConfirm() })
                DropdownMenuItem(text = { Text("Change category") }, onClick = { menu = false; onChange() })
                DropdownMenuItem(text = { Text("Forget") }, onClick = { menu = false; onForget() })
            }
        }
    }
}
