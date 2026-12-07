package com.publabs.bigspender.ui.manage

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.entity.CategoryRule
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.ui.components.AppScreen
import com.publabs.bigspender.ui.components.CategoryPickerSheet
import com.publabs.bigspender.ui.components.ConfirmDialog
import com.publabs.bigspender.ui.components.DropdownField

/** A category or exclusion rule being edited (exclusion rules ignore category, direction and priority). */
data class RuleDraft(
    val id: String? = null,
    val pattern: String = "",
    val isRegex: Boolean = false,
    val subcategoryId: String? = null,
    val direction: Direction? = null,
    val accountId: String? = null,
    val priority: String = CategoryRule.DEFAULT_PRIORITY.toString(),
    val enabled: Boolean = true,
    val note: String = "",
)

/** Live feedback for a [RuleDraft]: is the pattern usable, and how many stored transactions it hits. */
data class RulePreview(val valid: Boolean, val matches: Int)

/** Full-screen editor shared by category rules ([withCategory]) and exclusion rules. */
@Composable
fun RuleEditor(
    title: String,
    draft: RuleDraft,
    onChange: (RuleDraft) -> Unit,
    preview: RulePreview?,
    /** Completes "Matches N ...", e.g. "existing transactions". */
    previewNoun: String,
    accounts: List<Account>,
    withCategory: Boolean,
    categoryName: String?,
    snackbar: SnackbarHostState,
    busy: Boolean,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    BackHandler(onBack = onCancel)
    var pickingCategory by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    AppScreen(
        title = title,
        onBack = onCancel,
        snackbar = snackbar,
        actions = {
            if (onDelete != null) {
                IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Outlined.Delete, contentDescription = "Delete rule") }
            }
        },
    ) { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val patternInvalid = preview != null && !preview.valid && draft.pattern.isNotBlank()
            OutlinedTextField(
                value = draft.pattern,
                onValueChange = { onChange(draft.copy(pattern = it)) },
                label = { Text(if (draft.isRegex) "Regular expression" else "Text to look for") },
                supportingText = {
                    Text(
                        when {
                            patternInvalid -> "That is not a valid regular expression"
                            else -> "Matched against the bank's description, ignoring upper / lower case"
                        },
                    )
                },
                isError = patternInvalid,
                singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )
            SwitchRow("Regular expression", "For patterns plain text cannot express", draft.isRegex) { onChange(draft.copy(isRegex = it)) }

            // Live preview.
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 32.dp)) {
                val (icon, text) = when {
                    draft.pattern.isBlank() -> Icons.Outlined.Search to "Type a pattern to see what it matches"
                    preview == null -> Icons.Outlined.Search to "Checking…"
                    !preview.valid -> Icons.Outlined.ErrorOutline to "Pattern cannot be used yet"
                    else -> Icons.Outlined.Search to "Matches ${preview.matches} $previewNoun"
                }
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(8.dp))
                Text(text, style = MaterialTheme.typography.bodyMedium)
            }

            if (withCategory) {
                Box {
                    OutlinedTextField(
                        value = categoryName ?: "",
                        onValueChange = {},
                        readOnly = true,
                        singleLine = true,
                        label = { Text("Category") },
                        placeholder = { Text("Choose a category") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Box(Modifier.matchParentSize().clickable(role = Role.Button, onClickLabel = "Choose category") { pickingCategory = true })
                }
                DropdownField(
                    label = "Applies to",
                    options = Direction.entries.toList(),
                    selected = draft.direction,
                    optionLabel = { if (it == Direction.EXPENSE) "Money out only" else "Money in only" },
                    onSelect = { onChange(draft.copy(direction = it)) },
                    nullLabel = "Money in and out",
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            DropdownField(
                label = "Account",
                options = accounts,
                selected = accounts.firstOrNull { it.id == draft.accountId },
                optionLabel = { it.name },
                onSelect = { onChange(draft.copy(accountId = it?.id)) },
                nullLabel = "All accounts",
                modifier = Modifier.fillMaxWidth(),
            )
            if (withCategory) {
                OutlinedTextField(
                    value = draft.priority,
                    onValueChange = { text -> onChange(draft.copy(priority = text.filter(Char::isDigit).take(4))) },
                    label = { Text("Priority") },
                    supportingText = { Text("When several rules match, the highest priority wins, then the longest pattern") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            OutlinedTextField(
                value = draft.note,
                onValueChange = { onChange(draft.copy(note = it)) },
                label = { Text("Note (optional)") },
                modifier = Modifier.fillMaxWidth(),
            )
            SwitchRow("Enabled", null, draft.enabled) { onChange(draft.copy(enabled = it)) }

            val canSave = preview?.valid == true && (!withCategory || draft.subcategoryId != null) && !busy
            Button(onClick = onSave, enabled = canSave, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (busy) "Saving…" else "Save rule")
            }
            if (withCategory && draft.subcategoryId == null) {
                Text("Choose a category to save.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    if (pickingCategory) {
        CategoryPickerSheet(
            onPick = { id ->
                if (id != null) onChange(draft.copy(subcategoryId = id))
                pickingCategory = false
            },
            onDismiss = { pickingCategory = false },
        )
    }
    if (confirmDelete && onDelete != null) {
        ConfirmDialog(
            title = "Delete this rule?",
            text = "“${draft.pattern}” will stop applying.",
            confirmLabel = "Delete",
            onConfirm = { confirmDelete = false; onDelete() },
            onDismiss = { confirmDelete = false },
        )
    }
}

@Composable
fun SwitchRow(label: String, detail: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Switch) { onChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) {
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        // The row is the control; the switch itself is not separately focusable.
        Switch(checked = checked, onCheckedChange = null)
    }
}
