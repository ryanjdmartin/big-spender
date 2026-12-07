package com.publabs.bigspender.ui.transactions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.ingest.CandidateTransaction
import com.publabs.bigspender.ui.centsToInput
import com.publabs.bigspender.ui.components.AmountField
import com.publabs.bigspender.ui.components.AppScreen
import com.publabs.bigspender.ui.components.CategoryLookup
import com.publabs.bigspender.ui.components.CategoryPickerSheet
import com.publabs.bigspender.ui.components.ColorDot
import com.publabs.bigspender.ui.components.DateField
import com.publabs.bigspender.ui.components.DropdownField
import com.publabs.bigspender.ui.components.LoadingBox
import com.publabs.bigspender.ui.components.SnackbarMessages
import com.publabs.bigspender.ui.containerViewModel
import com.publabs.bigspender.ui.parseCents
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The editable fields of a transaction, as text where the user types. */
data class TxForm(
    val description: String = "",
    val amountText: String = "",
    val direction: Direction = Direction.EXPENSE,
    val date: LocalDate = LocalDate.now(),
    val accountId: String? = null,
    /** Only used when adding; an existing transaction's category is changed on its detail screen. */
    val subcategoryId: String? = null,
    val note: String = "",
) {
    val amountCents: Long? get() = parseCents(amountText)

    /** What stops the form from being saved, or null when it is complete. */
    fun problem(): String? = when {
        description.isBlank() -> "Say what it was (merchant or description)"
        (amountCents ?: 0L) <= 0L -> "Enter an amount above zero"
        accountId == null -> "Pick an account"
        else -> null
    }
}

data class TxEditState(
    val loading: Boolean = true,
    val isNew: Boolean = true,
    val form: TxForm = TxForm(),
    val accounts: List<Account> = emptyList(),
    val lookup: CategoryLookup = CategoryLookup.EMPTY,
    val saving: Boolean = false,
)

/** Adds a transaction by hand (through the import pipeline's direct path) or edits an existing one. */
class TransactionEditViewModel(
    private val container: AppContainer,
    private val id: String?,
) : ViewModel() {
    private val form = MutableStateFlow(TxForm())
    private val loading = MutableStateFlow(true)
    private val saving = MutableStateFlow(false)
    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages: Flow<String> = _messages.receiveAsFlow()
    private val _saved = Channel<Unit>(Channel.BUFFERED)
    val saved: Flow<Unit> = _saved.receiveAsFlow()

    val state: StateFlow<TxEditState> = combine(
        form, loading, saving,
        container.accounts.observeAll(includeArchived = false),
        container.categories.observeTree(includeArchived = true).map(::CategoryLookup),
    ) { f, isLoading, isSaving, accounts, lookup ->
        TxEditState(isLoading, id == null, f, accounts, lookup, isSaving)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TxEditState(isNew = id == null))

    init {
        viewModelScope.launch {
            if (id == null) {
                // Preselect the only account, if there is just one.
                val accounts = container.accounts.getAll()
                if (accounts.size == 1) form.update { it.copy(accountId = accounts.single().id) }
            } else {
                container.transactions.get(id)?.let { tx ->
                    form.value = TxForm(
                        description = tx.merchant.ifBlank { tx.rawDescription },
                        amountText = centsToInput(tx.amountCents),
                        direction = tx.direction,
                        date = tx.date,
                        accountId = tx.accountId,
                        subcategoryId = tx.subcategoryId,
                        note = tx.note.orEmpty(),
                    )
                }
            }
            loading.value = false
        }
    }

    fun edit(transform: (TxForm) -> TxForm) = form.update(transform)

    fun save() {
        val f = form.value
        f.problem()?.let {
            _messages.trySend(it)
            return
        }
        if (saving.value) return
        saving.value = true
        viewModelScope.launch {
            try {
                if (id == null) add(f) else update(id, f)
                _saved.trySend(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _messages.trySend(e.message ?: "Could not save")
            } finally {
                saving.value = false
            }
        }
    }

    private suspend fun add(f: TxForm) {
        container.importPipeline.addDirect(
            CandidateTransaction(
                accountId = f.accountId,
                date = f.date,
                amountCents = f.amountCents!!,
                direction = f.direction,
                rawDescription = f.description.trim(),
            ),
            subcategoryId = f.subcategoryId,
            note = f.note,
        )
    }

    private suspend fun update(id: String, f: TxForm) {
        val before = container.transactions.get(id) ?: throw IllegalStateException("This transaction no longer exists")
        val amount = f.amountCents!!
        // The parts of a split must add up to the amount, so a changed amount cannot keep them.
        val dropSplits = amount != before.amountCents && container.transactions.getSplits(id).isNotEmpty()
        container.transactionRunner.run {
            if (dropSplits) container.transactions.clearSplits(id)
            container.transactions.update(id) {
                it.copy(
                    // Only the display name changes: the bank's text and the merchant key stay, so
                    // rules and the learned merchant keep matching.
                    merchant = f.description.trim(),
                    amountCents = amount,
                    direction = f.direction,
                    date = f.date,
                    accountId = f.accountId ?: it.accountId,
                )
            }
            container.transactions.setNote(id, f.note)
        }
        if (dropSplits) _messages.trySend("The split was removed because the amount changed")
    }
}

@Composable
fun TransactionEditScreen(id: String?, onDone: () -> Unit) {
    val viewModel = containerViewModel { TransactionEditViewModel(it, id) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    SnackbarMessages(viewModel.messages, snackbar)
    LaunchedEffect(viewModel) { viewModel.saved.collect { onDone() } }
    var pickCategory by remember { mutableStateOf(false) }
    val form = state.form

    AppScreen(title = if (state.isNew) "Add a transaction" else "Edit transaction", onBack = onDone, snackbar = snackbar) { padding ->
        if (state.loading) {
            LoadingBox(Modifier.padding(padding))
            return@AppScreen
        }
        Column(
            Modifier.padding(padding).fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(form.direction == Direction.EXPENSE, { viewModel.edit { it.copy(direction = Direction.EXPENSE) } }, { Text("Money out") })
                FilterChip(form.direction == Direction.INCOME, { viewModel.edit { it.copy(direction = Direction.INCOME) } }, { Text("Money in") })
            }
            AmountField(form.amountText, { text -> viewModel.edit { it.copy(amountText = text) } }, Modifier.fillMaxWidth())
            OutlinedTextField(
                value = form.description,
                onValueChange = { text -> viewModel.edit { it.copy(description = text) } },
                label = { Text(if (state.isNew) "Merchant or description" else "Merchant name") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                modifier = Modifier.fillMaxWidth(),
            )
            DateField("Date", form.date, { date -> if (date != null) viewModel.edit { it.copy(date = date) } }, Modifier.fillMaxWidth())
            DropdownField(
                label = "Account",
                options = state.accounts,
                selected = state.accounts.firstOrNull { it.id == form.accountId },
                optionLabel = { it.name },
                onSelect = { account -> viewModel.edit { it.copy(accountId = account?.id) } },
                modifier = Modifier.fillMaxWidth(),
            )
            if (state.isNew) {
                AssistChip(
                    onClick = { pickCategory = true },
                    label = { Text(state.lookup.fullName(form.subcategoryId) ?: "Category (optional: rules can fill it in)") },
                    leadingIcon = {
                        if (form.subcategoryId != null) ColorDot(state.lookup.colorOfSubcategory(form.subcategoryId))
                        else Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    },
                )
            }
            OutlinedTextField(
                value = form.note,
                onValueChange = { text -> viewModel.edit { it.copy(note = text) } },
                label = { Text("Note (optional)") },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                modifier = Modifier.fillMaxWidth(),
            )
            Button(onClick = viewModel::save, enabled = !state.saving, modifier = Modifier.fillMaxWidth()) {
                Text(if (state.isNew) "Add" else "Save")
            }
            if (state.accounts.isEmpty()) {
                Text(
                    "There are no accounts yet. Add one under More > Accounts first.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
    if (pickCategory) {
        CategoryPickerSheet(
            allowClear = form.subcategoryId != null,
            initialKind = if (form.direction == Direction.INCOME) CategoryKind.INCOME else CategoryKind.EXPENSE,
            onPick = { subcategoryId ->
                pickCategory = false
                viewModel.edit { it.copy(subcategoryId = subcategoryId) }
            },
            onDismiss = { pickCategory = false },
        )
    }
}
