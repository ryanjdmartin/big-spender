package com.publabs.bigspender.ui.settings

import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.publabs.bigspender.BuildConfig
import com.publabs.bigspender.ai.AiFeature
import com.publabs.bigspender.ai.AiFeatureUsage
import com.publabs.bigspender.data.entity.HouseholdSettings
import com.publabs.bigspender.sync.Household
import com.publabs.bigspender.sync.HouseholdState
import com.publabs.bigspender.sync.InviteCodes
import com.publabs.bigspender.sync.SyncState
import com.publabs.bigspender.ui.containerViewModel
import com.publabs.bigspender.ui.importing.DateText
import com.publabs.bigspender.ui.importing.FeatureScaffold
import com.publabs.bigspender.ui.importing.MessageEffect
import com.publabs.bigspender.ui.importing.fileProviderAuthority
import com.publabs.bigspender.ui.importing.keyboardPadding
import java.io.File
import java.text.NumberFormat
import java.util.Locale

@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val vm = containerViewModel { SettingsViewModel(it) }
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, vm::messageShown)

    LaunchedEffect(state.exportFile) {
        val file = state.exportFile ?: return@LaunchedEffect
        vm.exportHandled()
        runCatching { shareCsv(context, file) }.onFailure { vm.say("No app on this phone can receive the file.") }
    }

    FeatureScaffold(title = "Settings", onBack = onBack, snackbar = snackbar) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).keyboardPadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SyncSection(state, vm, context)
            ClaudeSection(state, vm)
            KeywordsSection(state, vm)
            DataSection(state, vm, exportDir = File(context.cacheDir, EXPORT_DIR))
        }
    }
}

/** Sub-directory of the cache shared through the FileProvider (res/xml/file_paths.xml). */
private const val EXPORT_DIR = "exports"

private fun shareCsv(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, fileProviderAuthority(context), file)
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/csv")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .putExtra(Intent.EXTRA_SUBJECT, file.name)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    // The chooser's preview reads the stream through the clip data grant.
    send.clipData = ClipData.newRawUri(file.name, uri)
    context.startActivity(Intent.createChooser(send, "Export transactions"))
}

private fun Context.findActivity(): ComponentActivity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is ComponentActivity) return current
        current = current.baseContext
    }
    return null
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Busy() {
    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
}

// ---- Sync ------------------------------------------------------------------------------------------

@Composable
private fun SyncSection(state: SettingsUiState, vm: SettingsViewModel, context: Context) {
    Section("Sync between phones") {
        if (!state.syncConfigured) {
            Text("Sync is not set up in this build.", style = MaterialTheme.typography.bodyMedium)
            Note(
                "Everything else works: your data is stored on this phone. To sync two phones, follow \"Firebase setup\" " +
                    "in the project README, rebuild, and install the new build on both.",
            )
            return@Section
        }
        val user = state.user
        val signingIn = SettingsOp.SIGN_IN in state.running
        if (user == null) {
            Text("Sign in with Google on both phones to share one set of data.", style = MaterialTheme.typography.bodyMedium)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    enabled = !signingIn,
                    onClick = {
                        val activity = context.findActivity()
                        if (activity == null) vm.say("Sign-in is not available from here.") else vm.signIn(activity)
                    },
                ) { Text("Sign in with Google") }
                if (signingIn) Busy()
            }
            return@Section
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(user.displayName ?: user.email ?: "Signed in", style = MaterialTheme.typography.bodyLarge)
                if (user.displayName != null && user.email != null) Note(user.email)
            }
            TextButton(onClick = vm::signOut, enabled = !signingIn) { Text("Sign out") }
        }
        HouseholdBlock(state, vm, context)
        SyncStatus(state, vm)
    }
}

@Composable
private fun HouseholdBlock(state: SettingsUiState, vm: SettingsViewModel, context: Context) {
    val busy = SettingsOp.HOUSEHOLD in state.running
    var confirmLeave by remember { mutableStateOf(false) }
    when (val household = state.household) {
        HouseholdState.Unavailable, HouseholdState.SignedOut -> Unit
        HouseholdState.Loading -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Busy()
            Text("Checking your household")
        }.also { state.householdProblem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) } }
        HouseholdState.None -> {
            var code by rememberSaveable { mutableStateOf("") }
            Text("Household", style = MaterialTheme.typography.titleSmall)
            Note("The first phone creates the household and gets an invite code; the second phone joins with that code.")
            Button(onClick = vm::createHousehold, enabled = !busy) { Text("Create household") }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it.uppercase().take(InviteCodes.LENGTH + 3) },
                    label = { Text("Invite code") },
                    placeholder = { Text("ABCD-EFGH") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false),
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(onClick = { vm.joinHousehold(code) }, enabled = !busy && code.isNotBlank()) { Text("Join") }
            }
            if (busy) Busy()
        }
        is HouseholdState.Active -> ActiveHousehold(household.household, state, busy, vm, context) { confirmLeave = true }
    }
    if (confirmLeave) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text("Leave the household?") },
            text = {
                Text(
                    "This phone stops syncing. The data already on this phone stays, and the household's data stays " +
                        "on the server for your partner. To sync again you need a new invite code.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmLeave = false
                    vm.leaveHousehold()
                }) { Text("Leave") }
            },
            dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text("Stay") } },
        )
    }
}

@Composable
private fun ActiveHousehold(
    household: Household,
    state: SettingsUiState,
    busy: Boolean,
    vm: SettingsViewModel,
    context: Context,
    onLeave: () -> Unit,
) {
    Text("Household", style = MaterialTheme.typography.titleSmall)
    household.members.forEach { member ->
        Text(
            "• " + member.name.ifBlank { "Member" } + if (member.uid == state.user?.uid) " (you)" else "",
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    val code = household.inviteCode
    val expired = household.inviteExpiresAt?.let { it < System.currentTimeMillis() } == true
    when {
        household.isFull -> Note("Both phones are connected.")
        code != null && !expired -> {
            val formatted = InviteCodes.format(code)
            Text("Invite code", style = MaterialTheme.typography.labelLarge)
            Text(formatted, style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Monospace)
            household.inviteExpiresAt?.let { Note("Works until ${DateText.dateTime(it)}. On the other phone: Settings > Join with code.") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, "Join our Big Spender household with this code: $formatted")
                    runCatching { context.startActivity(Intent.createChooser(send, "Share invite code")) }
                        .onFailure { vm.say("No app can share text on this phone.") }
                }) { Text("Share code") }
                TextButton(onClick = vm::newInviteCode, enabled = !busy) { Text("New code") }
            }
        }
        else -> {
            Note(if (expired) "The invite code has expired." else "No invite code is active.")
            OutlinedButton(onClick = vm::newInviteCode, enabled = !busy) { Text("Create invite code") }
        }
    }
    TextButton(onClick = onLeave, enabled = !busy) { Text("Leave household", color = MaterialTheme.colorScheme.error) }
}

@Composable
private fun SyncStatus(state: SettingsUiState, vm: SettingsViewModel) {
    val syncing = SettingsOp.SYNC in state.running || state.sync == SyncState.Syncing
    val (headline, detail) = when (val sync = state.sync) {
        SyncState.Disabled -> "Sync is off" to "It starts once this phone is in a household."
        SyncState.Syncing -> "Syncing" to null
        is SyncState.Idle -> "Up to date" to (sync.lastSyncAt?.let { "Last synced ${DateText.ago(it)}" } ?: "Not synced yet")
        is SyncState.Error -> "Sync problem" to listOfNotNull(sync.message, sync.lastSyncAt?.let { "Last synced ${DateText.ago(it)}" }).joinToString(". ")
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                headline,
                style = MaterialTheme.typography.bodyLarge,
                color = if (state.sync is SyncState.Error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
            if (detail != null) Note(detail)
        }
        if (syncing) Busy()
        if (state.sync != SyncState.Disabled) {
            TextButton(onClick = vm::syncNow, enabled = !syncing) { Text("Sync now") }
        }
    }
}

// ---- Claude ----------------------------------------------------------------------------------------

@Composable
private fun ClaudeSection(state: SettingsUiState, vm: SettingsViewModel) {
    Section("Claude") {
        // Deliberately `remember`, not `rememberSaveable`: the typed key is not written to saved state.
        var key by remember { mutableStateOf("") }
        var showKey by remember { mutableStateOf(false) }
        var confirmRemove by remember { mutableStateOf(false) }
        val saving = SettingsOp.SAVE_KEY in state.running

        Text(
            if (state.keyHint != null) "An API key is saved (ends in ${state.keyHint})." else "No API key is saved yet.",
            style = MaterialTheme.typography.bodyMedium,
        )
        OutlinedTextField(
            value = key,
            onValueChange = { key = it.trim() },
            label = { Text(if (state.keyHint != null) "Replace API key" else "API key") },
            placeholder = { Text("sk-ant-...") },
            singleLine = true,
            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
            trailingIcon = {
                IconButton(onClick = { showKey = !showKey }) {
                    Icon(
                        if (showKey) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                        contentDescription = if (showKey) "Hide key" else "Show key",
                    )
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(
                enabled = key.isNotBlank() && !saving,
                onClick = {
                    vm.saveApiKey(key)
                    key = ""
                    showKey = false
                },
            ) { Text("Save key") }
            if (state.keyHint != null) TextButton(onClick = { confirmRemove = true }, enabled = !saving) { Text("Remove") }
        }
        Note(
            "Create a key at console.anthropic.com and paste it here. It is stored in the household's settings, so with sync " +
                "on it is copied to your partner's phone too and you only enter it once.",
        )

        ModelFields(state, vm)

        val testing = SettingsOp.TEST in state.running
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = vm::testConnection, enabled = !testing) { Text("Test connection") }
            if (testing) Busy()
        }
        state.connection?.let { (ok, line) ->
            Text(
                line,
                style = MaterialTheme.typography.bodyMedium,
                color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }

        UsageBlock(state, vm)

        if (confirmRemove) {
            AlertDialog(
                onDismissRequest = { confirmRemove = false },
                title = { Text("Remove the API key?") },
                text = { Text("Screenshot reading, receipts, AI categories and chat stop working on both phones until a key is saved again.") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmRemove = false
                        vm.saveApiKey("")
                    }) { Text("Remove") }
                },
                dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Keep") } },
            )
        }
    }
}

@Composable
private fun ModelFields(state: SettingsUiState, vm: SettingsViewModel) {
    val saved = state.settings
    var fast by remember(saved.claudeModelFast) { mutableStateOf(saved.claudeModelFast) }
    var smart by remember(saved.claudeModelSmart) { mutableStateOf(saved.claudeModelSmart) }
    val changed = fast.trim() != saved.claudeModelFast || smart.trim() != saved.claudeModelSmart
    val isDefault = saved.claudeModelFast == HouseholdSettings.DEFAULT_MODEL_FAST && saved.claudeModelSmart == HouseholdSettings.DEFAULT_MODEL_SMART

    Text("Models", style = MaterialTheme.typography.titleSmall)
    OutlinedTextField(
        value = fast,
        onValueChange = { fast = it },
        label = { Text("Fast model (categorising)") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, capitalization = KeyboardCapitalization.None),
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = smart,
        onValueChange = { smart = it },
        label = { Text("Smart model (screenshots, receipts, chat)") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, capitalization = KeyboardCapitalization.None),
        modifier = Modifier.fillMaxWidth(),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { vm.saveModels(fast, smart) }, enabled = changed && SettingsOp.SAVE_MODELS !in state.running) {
            Text("Save models")
        }
        if (!isDefault) {
            TextButton(onClick = { vm.saveModels(HouseholdSettings.DEFAULT_MODEL_FAST, HouseholdSettings.DEFAULT_MODEL_SMART) }) {
                Text("Use defaults")
            }
        }
    }
    Note("Defaults: ${HouseholdSettings.DEFAULT_MODEL_FAST} and ${HouseholdSettings.DEFAULT_MODEL_SMART}. \"Test connection\" checks the names.")
}

private val FEATURE_NAMES = mapOf(
    AiFeature.EXTRACT to "Screenshots and PDFs",
    AiFeature.CATEGORIZE to "Categorising",
    AiFeature.RECEIPT to "Receipts",
    AiFeature.RECONCILE to "Reconciliation",
    AiFeature.CHAT to "Chat",
    AiFeature.CSV_LAYOUT to "CSV column layouts",
)

private fun count(value: Long): String = NumberFormat.getIntegerInstance(Locale.CANADA).format(value)

@Composable
private fun UsageBlock(state: SettingsUiState, vm: SettingsViewModel) {
    val usage = state.usage
    Text("Usage on this phone", style = MaterialTheme.typography.titleSmall)
    if (usage.total.requests == 0L) {
        Note("Nothing has been sent to Claude from this phone yet.")
        return
    }
    usage.sinceMs?.let { Note("Since ${DateText.dateTime(it)}. Tokens in / out; cached input is billed at a fraction.") }
    AiFeature.entries.forEach { feature ->
        val used = usage.byFeature[feature] ?: return@forEach
        if (used.requests > 0) UsageRow(FEATURE_NAMES[feature] ?: feature.name, used)
    }
    UsageRow("Total", usage.total)
    TextButton(onClick = vm::resetUsage) { Text("Reset counters") }
}

@Composable
private fun UsageRow(name: String, used: AiFeatureUsage) {
    Column {
        Text("$name · ${count(used.requests)} request${if (used.requests == 1L) "" else "s"}", style = MaterialTheme.typography.bodyMedium)
        Note(
            "${count(used.totalInputTokens)} in (${count(used.cacheReadTokens)} from cache) · ${count(used.outputTokens)} out",
        )
    }
}

// ---- Reconciliation --------------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KeywordsSection(state: SettingsUiState, vm: SettingsViewModel) {
    Section("Reimbursement keywords") {
        var draft by rememberSaveable { mutableStateOf("") }
        val busy = SettingsOp.KEYWORDS in state.running
        val add = {
            val word = draft.trim().lowercase()
            if (word.isNotEmpty() && word !in state.keywords) vm.setKeywords(state.keywords + word)
            draft = ""
        }
        Note(
            "A deposit whose description contains one of these is treated as coming from an insurer or benefits plan, " +
                "and matched against an earlier health expense. Shared with the other phone.",
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            state.keywords.forEach { word ->
                InputChip(
                    selected = false,
                    onClick = { },
                    label = { Text(word) },
                    trailingIcon = {
                        IconButton(onClick = { vm.setKeywords(state.keywords - word) }, enabled = !busy, modifier = Modifier.size(20.dp)) {
                            Icon(Icons.Outlined.Close, contentDescription = "Remove $word", modifier = Modifier.size(16.dp))
                        }
                    },
                )
            }
        }
        if (state.keywords.isEmpty()) Note("No keywords: reimbursements will not be detected.")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                label = { Text("Add a keyword") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done, capitalization = KeyboardCapitalization.None),
                keyboardActions = KeyboardActions(onDone = { add() }),
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = add, enabled = draft.isNotBlank() && !busy) { Text("Add") }
        }
        if (state.keywordsCustom) TextButton(onClick = { vm.setKeywords(null) }, enabled = !busy) { Text("Restore defaults") }
    }
}

// ---- Data ------------------------------------------------------------------------------------------

@Composable
private fun DataSection(state: SettingsUiState, vm: SettingsViewModel, exportDir: File) {
    Section("App updates") { UpdateSettings() }
    Section("Data") {
        DataAction(
            label = "Re-run categorisation",
            note = "Applies learned merchants, rules and Claude to every uncategorised transaction. Categories you chose are never changed.",
            running = SettingsOp.CATEGORIZE in state.running,
            onClick = vm::recategorize,
        )
        DataAction(
            label = "Re-apply exclusion rules",
            note = "Re-checks every transaction against the exclusion rules. Transactions excluded by hand are left alone.",
            running = SettingsOp.EXCLUSIONS in state.running,
            onClick = vm::reapplyExclusions,
        )
        DataAction(
            label = "Export all transactions (CSV)",
            note = "A spreadsheet-readable copy of everything on this phone, sent through the share sheet: a backup and a way out.",
            running = SettingsOp.EXPORT in state.running,
            onClick = { vm.exportCsv(exportDir) },
        )
        Note("Big Spender ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})")
    }
}

@Composable
private fun DataAction(label: String, note: String, running: Boolean, onClick: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onClick, enabled = !running) { Text(label) }
            if (running) Busy()
        }
        Note(note)
    }
}
