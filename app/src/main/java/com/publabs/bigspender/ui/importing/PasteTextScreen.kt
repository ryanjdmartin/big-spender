package com.publabs.bigspender.ui.importing

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.ai.TextImportLimits
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.ui.containerViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The text on the paste screen. A text field re-measures its whole content on every change, so a
 * year of rows in one would freeze the screen: beyond [EDITABLE_CHARS] the text is held here and
 * the screen shows [preview], a few lines from its start and end, instead of an editable field.
 */
data class PasteDraft(val text: String = "") {
    val chars: Int = text.length
    val lines: Int = if (text.isEmpty()) 0 else text.count { it == '\n' } + 1
    val isLarge: Boolean = chars > EDITABLE_CHARS

    /** Why this text cannot be imported as it is, or null. */
    val problem: String? = TextImportLimits.problem(chars, lines)
    val canImport: Boolean = text.isNotBlank() && problem == null

    /** "1,234 lines · 56,789 characters". */
    val countText: String
        get() = "%,d %s · %,d %s".format(lines, if (lines == 1) "line" else "lines", chars, if (chars == 1) "character" else "characters")

    /** The first and last lines, each cut to a screen's width. Cheap whatever the size of [text]. */
    val preview: String by lazy {
        if (!isLarge) return@lazy text
        fun clip(line: String) = if (line.length > PREVIEW_LINE_CHARS) line.take(PREVIEW_LINE_CHARS) + "…" else line
        val head = text.lineSequence().take(PREVIEW_HEAD_LINES).map(::clip).toList()
        val tail = text.takeLast(PREVIEW_TAIL_SCAN_CHARS).lines().takeLast(PREVIEW_TAIL_LINES).map(::clip)
        val hidden = lines - head.size - tail.size
        if (hidden <= 0) head.joinToString("\n") else (head + "… %,d more lines …".format(hidden) + tail).joinToString("\n")
    }

    companion object {
        const val EDITABLE_CHARS = 4_000
        const val PREVIEW_HEAD_LINES = 25
        const val PREVIEW_TAIL_LINES = 5
        const val PREVIEW_LINE_CHARS = 160
        private const val PREVIEW_TAIL_SCAN_CHARS = 4_000
    }
}

data class PasteTextState(
    val accounts: List<Account> = emptyList(),
    /** Null: detect automatically. */
    val accountId: String? = null,
    val hasApiKey: Boolean = true,
    val message: String? = null,
)

/**
 * Holds the pasted text in memory only (it can be far too large for saved instance state): it
 * survives rotation, not the process being killed while the screen is open.
 */
class PasteTextViewModel(private val container: AppContainer) : ViewModel() {
    /** Compose state, not a flow: a text field needs its value back in the same frame it reports a change. */
    var draft by mutableStateOf(PasteDraft())
        private set
    private val accountId = MutableStateFlow<String?>(null)
    private val message = MutableStateFlow<String?>(null)

    val state: StateFlow<PasteTextState> = combine(
        container.accounts.observeAll(), accountId, container.settings.observe(), message,
    ) { accounts, accountId, settings, msg ->
        PasteTextState(accounts, accountId?.takeIf { id -> accounts.any { it.id == id } }, !settings.claudeApiKey.isNullOrBlank(), msg)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PasteTextState())

    init {
        // Text shared from a browser, also when it arrives while this screen is open. It stays in
        // the inbox until the user changes, clears or imports it: a share re-creates this screen,
        // and the copy that took the text first must not be the one that is thrown away.
        viewModelScope.launch {
            PasteInbox.shared.collect { shared -> if (shared != null) draft = PasteDraft(shared) }
        }
    }

    fun setText(text: String) {
        PasteInbox.shared.value = null
        draft = PasteDraft(text)
    }

    fun paste(clip: String?) {
        if (clip.isNullOrBlank()) {
            message.value = "The clipboard has no text. Copy the rows from your bank's website first."
        } else {
            // Pasting adds to a short draft that is being typed, and replaces a large one.
            val current = draft
            setText(if (current.text.isBlank() || current.isLarge) clip else current.text.trimEnd('\n') + "\n" + clip)
        }
    }

    fun clear() = setText("")
    fun chooseAccount(id: String?) = accountId.update { id }
    fun messageShown() = message.update { null }

    /** Starts the import in the app scope; false when there is nothing importable. */
    fun import(): Boolean {
        if (!draft.canImport) return false
        ImportCoordinator.of(container).startText(draft.text, state.value.accountId, "Pasted text, ${draft.countText.substringBefore(" ·")}")
        clear()
        return true
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PasteTextScreen(onBack: () -> Unit, onStarted: () -> Unit) {
    val vm = containerViewModel { PasteTextViewModel(it) }
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, vm::messageShown)
    val context = LocalContext.current
    val draft = vm.draft

    FeatureScaffold(title = "Paste text", onBack = onBack, snackbar = snackbar) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .keyboardPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "On your bank's website, select the rows of the transaction list (as many as you like, the dates included), " +
                    "copy them and paste them here. From a phone browser you can also select the text and choose Share, then Big Spender.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { vm.paste(clipboardText(context)) }) {
                    Icon(Icons.Outlined.ContentPaste, contentDescription = null)
                    Text("Paste from clipboard", modifier = Modifier.padding(start = 8.dp))
                }
                if (draft.text.isNotEmpty()) TextButton(onClick = vm::clear) { Text("Clear") }
            }

            if (draft.isLarge) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "All of the text is kept; this is its beginning and end. Clear it to paste something else.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(draft.preview, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                }
            } else {
                OutlinedTextField(
                    value = draft.text,
                    onValueChange = vm::setText,
                    placeholder = { Text("Paste the copied rows here") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 220.dp, max = 360.dp),
                )
            }
            Text(
                draft.problem ?: draft.countText,
                style = MaterialTheme.typography.bodySmall,
                color = if (draft.problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Text("Account", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = state.accountId == null, onClick = { vm.chooseAccount(null) }, label = { Text("Detect automatically") })
                state.accounts.forEach { account ->
                    FilterChip(
                        selected = state.accountId == account.id,
                        onClick = { vm.chooseAccount(account.id) },
                        label = { Text(account.name) },
                    )
                }
            }
            Text(
                "A copied list often does not say which account it is. If it is not recognised you choose the account on the review screen.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!state.hasApiKey) {
                Text(
                    "No Claude API key is saved yet. You can still import: the text is kept and can be retried once the key is in Settings.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Button(
                onClick = { if (vm.import()) onStarted() },
                enabled = draft.canImport,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Import") }
        }
    }
}

/** The clipboard's text, or null. Read only when the button is tapped, while the app is in front. */
private fun clipboardText(context: Context): String? = runCatching {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val clip = clipboard.primaryClip ?: return@runCatching null
    (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).coerceToText(context)?.toString() }
        .joinToString("\n").takeIf { it.isNotBlank() }
}.getOrNull()
