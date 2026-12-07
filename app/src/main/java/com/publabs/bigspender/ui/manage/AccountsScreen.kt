package com.publabs.bigspender.ui.manage

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.model.AccountType
import com.publabs.bigspender.data.model.Institution
import com.publabs.bigspender.data.repo.AccountRepository
import com.publabs.bigspender.ui.components.AppScreen
import com.publabs.bigspender.ui.components.DropdownField
import com.publabs.bigspender.ui.components.EmptyState
import com.publabs.bigspender.ui.components.LoadingBox
import com.publabs.bigspender.ui.components.SnackbarMessages
import com.publabs.bigspender.ui.components.StatusPill
import com.publabs.bigspender.ui.containerViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/** The editable fields of an account. */
data class AccountDraft(
    val id: String? = null,
    val name: String = "",
    val ownerLabel: String = "",
    val last4: String = "",
    val institution: Institution = Institution.OTHER,
    val type: AccountType = AccountType.OTHER,
    val notificationPackage: String = "",
    val archived: Boolean = false,
)

class AccountsViewModel(private val accounts: AccountRepository) : ManageViewModel() {
    /** Active accounts first, then archived; null while loading. */
    val accountList: StateFlow<List<Account>?> = accounts.observeAll(includeArchived = true)
        .map<List<Account>, List<Account>?> { list -> list.sortedBy { it.archived } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun save(draft: AccountDraft) = guarded {
        val name = draft.name.trim()
        require(name.isNotEmpty()) { "Give the account a name" }
        val last4 = draft.last4.filter(Char::isDigit).take(4).ifEmpty { null }
        val pkg = draft.notificationPackage.trim().ifEmpty { null }
        if (draft.id == null) {
            val last = accounts.getAll(includeArchived = true).maxOfOrNull { it.sortOrder } ?: -1
            accounts.upsert(
                Account(
                    name = name, institution = draft.institution, type = draft.type, ownerLabel = draft.ownerLabel.trim(),
                    last4 = last4, notificationPackage = pkg, sortOrder = last + 1, archived = draft.archived,
                ),
            )
        } else {
            accounts.update(draft.id) {
                it.copy(
                    name = name, institution = draft.institution, type = draft.type, ownerLabel = draft.ownerLabel.trim(),
                    last4 = last4, notificationPackage = pkg, archived = draft.archived,
                )
            }
        }
        say("Account saved")
    }
}

@Composable
fun AccountsScreen(onBack: () -> Unit) {
    val viewModel = containerViewModel { AccountsViewModel(it.accounts) }
    val list by viewModel.accountList.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    SnackbarMessages(viewModel.messages, snackbar)
    var editing by remember { mutableStateOf<AccountDraft?>(null) }

    AppScreen(
        title = "Accounts",
        onBack = onBack,
        snackbar = snackbar,
        floatingActionButton = {
            FloatingActionButton(onClick = { editing = AccountDraft() }) { Icon(Icons.Outlined.Add, contentDescription = "Add account") }
        },
    ) { padding ->
        val loaded = list
        when {
            loaded == null -> LoadingBox(Modifier.padding(padding))
            loaded.isEmpty() -> EmptyState("No accounts", Modifier.padding(padding), body = "Add the cards and bank accounts you want to track.")
            else -> LazyColumn(Modifier.padding(padding).fillMaxSize()) {
                items(loaded, key = { it.id }) { account ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 64.dp)
                            .clickable(role = Role.Button, onClickLabel = "Edit ${account.name}") {
                                editing = AccountDraft(
                                    id = account.id, name = account.name, ownerLabel = account.ownerLabel,
                                    last4 = account.last4.orEmpty(), institution = account.institution, type = account.type,
                                    notificationPackage = account.notificationPackage.orEmpty(), archived = account.archived,
                                )
                            }
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f).alpha(if (account.archived) 0.6f else 1f)) {
                            Text(account.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val details = listOfNotNull(
                                enumLabel(account.type),
                                account.ownerLabel.takeIf { it.isNotBlank() },
                                account.last4?.let { "•••• $it" },
                            )
                            Text(
                                details.joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (account.notificationPackage != null) StatusPill("Alerts", Icons.Outlined.NotificationsActive)
                            if (account.archived) StatusPill("Archived", Icons.Outlined.Archive)
                        }
                    }
                    HorizontalDivider()
                }
                item(key = "fab-space") { Spacer(Modifier.heightIn(min = 88.dp).fillMaxWidth()) }
            }
        }
    }

    editing?.let { draft ->
        AccountEditDialog(
            initial = draft,
            onSave = { viewModel.save(it); editing = null },
            onDismiss = { editing = null },
        )
    }
}

@Composable
private fun AccountEditDialog(initial: AccountDraft, onSave: (AccountDraft) -> Unit, onDismiss: () -> Unit) {
    var draft by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial.id == null) "New account" else "Edit account") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = draft.name, onValueChange = { draft = draft.copy(name = it) }, label = { Text("Name") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = draft.ownerLabel, onValueChange = { draft = draft.copy(ownerLabel = it) }, label = { Text("Owner") },
                    placeholder = { Text("Ryan, Julie or Shared") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                DropdownField(
                    label = "Institution", options = Institution.entries.toList(), selected = draft.institution,
                    optionLabel = { if (it == Institution.OTHER) "Other" else if (it == Institution.SCOTIABANK) "Scotiabank" else it.name },
                    onSelect = { if (it != null) draft = draft.copy(institution = it) }, modifier = Modifier.fillMaxWidth(),
                )
                DropdownField(
                    label = "Type", options = AccountType.entries.toList(), selected = draft.type, optionLabel = ::enumLabel,
                    onSelect = { if (it != null) draft = draft.copy(type = it) }, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = draft.last4,
                    onValueChange = { text -> draft = draft.copy(last4 = text.filter(Char::isDigit).take(4)) },
                    label = { Text("Last 4 digits") },
                    supportingText = { Text("Helps match statements and screenshots to this account") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = draft.notificationPackage,
                    onValueChange = { draft = draft.copy(notificationPackage = it.trim()) },
                    label = { Text("Notification package") },
                    placeholder = { Text("com.example.bank") },
                    supportingText = { Text("The bank app's Android package name; its purchase notifications are captured for this account") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                SwitchRow("Archived", "Hidden from pickers; its transactions stay", draft.archived) { draft = draft.copy(archived = it) }
            }
        },
        confirmButton = { TextButton(enabled = draft.name.isNotBlank(), onClick = { onSave(draft) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
