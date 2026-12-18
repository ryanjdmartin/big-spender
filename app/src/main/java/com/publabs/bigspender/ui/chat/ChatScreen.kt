package com.publabs.bigspender.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.ai.ChartSpec
import com.publabs.bigspender.data.model.ChatRole
import com.publabs.bigspender.ai.ActionStatus
import com.publabs.bigspender.ai.ProposedAction
import androidx.compose.material3.OutlinedCard
import com.publabs.bigspender.ui.containerViewModel
import com.publabs.bigspender.ui.importing.FeatureScaffold
import com.publabs.bigspender.ui.importing.keyboardPadding
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ChatBubble(
    val id: String,
    val fromUser: Boolean,
    val text: String,
    val chart: ChartSpec? = null,
    val actions: List<ProposedAction> = emptyList(),
)

data class ChatUiState(
    val loading: Boolean = true,
    val messages: List<ChatBubble> = emptyList(),
    val sending: Boolean = false,
    val error: String? = null,
    val hasApiKey: Boolean = true,
    /** "messageId/actionId" of proposals being applied. */
    val deciding: Set<String> = emptySet(),
) {
    /** The last question has no answer and nothing is in flight: offer to ask it again. */
    val unanswered: Boolean get() = !sending && messages.lastOrNull()?.fromUser == true
}

class ChatViewModel(private val container: AppContainer) : ViewModel() {
    private val session = ChatSession.of(container)

    val state: StateFlow<ChatUiState> = combine(
        container.chat.observeAll(),
        session.sending,
        session.error,
        container.settings.observe(),
        session.deciding,
    ) { messages, sending, error, settings, deciding ->
        ChatUiState(
            loading = false,
            messages = messages.map { m ->
                if (m.role == ChatRole.USER) {
                    ChatBubble(m.id, true, m.content)
                } else {
                    val answer = ChatContentCodec.decode(m.content)
                    ChatBubble(m.id, false, answer.text, answer.chart, answer.actions)
                }
            },
            sending = sending,
            error = error,
            hasApiKey = !settings.claudeApiKey.isNullOrBlank(),
            deciding = deciding,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ChatUiState())

    fun send(question: String) = session.send(question)
    fun retry() = session.retry()
    fun decide(messageId: String, actionId: String, confirm: Boolean) = session.decide(messageId, actionId, confirm)

    fun clear() {
        viewModelScope.launch {
            container.chat.clear()
            session.clearError()
        }
    }
}

private val STARTERS = listOf(
    "How much did we spend last month, by category?",
    "Which categories are over budget this month?",
    "What still needs a category? Suggest where each should go.",
    "Are there transfers or card payments still counted as spending?",
    "How has grocery spending changed over the last 6 months?",
)

@Composable
fun ChatScreen(onBack: () -> Unit, onSettings: () -> Unit) {
    val vm = containerViewModel { ChatViewModel(it) }
    val state by vm.state.collectAsStateWithLifecycle()
    var draft by rememberSaveable { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    val send = {
        if (draft.isNotBlank() && !state.sending) {
            vm.send(draft)
            draft = ""
        }
    }

    // Keep the newest message (or the typing indicator) in view.
    val tail = state.messages.size + (if (state.sending || state.unanswered) 1 else 0)
    LaunchedEffect(tail, state.messages.lastOrNull()?.id) {
        if (tail > 0) listState.animateScrollToItem(tail - 1)
    }

    FeatureScaffold(
        title = "Assistant",
        onBack = onBack,
        actions = {
            if (state.messages.isNotEmpty()) {
                IconButton(onClick = { confirmClear = true }, enabled = !state.sending) {
                    Icon(Icons.Outlined.DeleteSweep, contentDescription = "Clear conversation")
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).keyboardPadding()) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (!state.loading && state.messages.isEmpty()) {
                    Starters(state.hasApiKey, onSettings) { vm.send(it) }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(state.messages, key = { it.id }) { Bubble(it, state.deciding, vm::decide) }
                        if (state.sending) {
                            item(key = "typing") { TypingBubble() }
                        } else if (state.unanswered) {
                            item(key = "error") { ErrorBubble(state.error, state.hasApiKey, vm::retry, onSettings) }
                        }
                    }
                }
            }
            Surface(tonalElevation = 2.dp) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.Bottom) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        placeholder = { Text("Ask, or say what to fix") },
                        maxLines = 4,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { send() }),
                        modifier = Modifier.weight(1f),
                    )
                    FilledIconButton(
                        onClick = send,
                        enabled = draft.isNotBlank() && !state.sending,
                        modifier = Modifier.padding(start = 8.dp, bottom = 4.dp),
                    ) { Icon(Icons.AutoMirrored.Outlined.Send, contentDescription = "Send") }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear this conversation?") },
            text = { Text("The conversation on this phone is deleted. Your transactions, and any changes already confirmed, are not affected.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    vm.clear()
                }) { Text("Clear") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Starters(hasApiKey: Boolean, onSettings: () -> Unit, onPick: (String) -> Unit) {
    Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Ask a question, or say what to fix", style = MaterialTheme.typography.titleMedium)
        Text(
            "Claude answers from your transactions, categories and budgets, and can suggest changes: filing, rules, links, exclusions. Nothing changes until you confirm it.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!hasApiKey) {
            Text("This needs a Claude API key, and none is saved yet.", color = MaterialTheme.colorScheme.error)
            Button(onClick = onSettings) { Text("Open Settings") }
        }
        STARTERS.forEach { question ->
            SuggestionChip(onClick = { onPick(question) }, label = { Text(question) })
        }
    }
}

private val BubbleShape = RoundedCornerShape(16.dp)

@Composable
private fun Bubble(bubble: ChatBubble, deciding: Set<String>, onDecide: (String, String, Boolean) -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = if (bubble.fromUser) Alignment.CenterEnd else Alignment.CenterStart) {
        Surface(
            color = if (bubble.fromUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = BubbleShape,
            modifier = if (bubble.fromUser) Modifier.widthIn(max = 320.dp) else Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (bubble.fromUser) {
                    Text(bubble.text)
                } else {
                    SelectionContainer { MarkdownText(bubble.text) }
                    bubble.chart?.let { ChatChart(it, Modifier.padding(top = 6.dp)) }
                    bubble.actions.forEach { action ->
                        ActionCard(
                            action = action,
                            busy = "${bubble.id}/${action.id}" in deciding,
                            onConfirm = { onDecide(bubble.id, action.id, true) },
                            onDismiss = { onDecide(bubble.id, action.id, false) },
                        )
                    }
                }
            }
        }
    }
}

private const val ACTION_LINES_SHOWN = 6

/** A change the assistant proposes: what it would do, the rows involved, and the user's decision. */
@Composable
private fun ActionCard(action: ProposedAction, busy: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    var showAll by rememberSaveable(action.id) { mutableStateOf(false) }
    OutlinedCard(Modifier.fillMaxWidth().padding(top = 4.dp)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(action.title, style = MaterialTheme.typography.titleSmall)
            val lines = if (showAll) action.details else action.details.take(ACTION_LINES_SHOWN)
            lines.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (action.details.size > ACTION_LINES_SHOWN && !showAll) {
                TextButton(onClick = { showAll = true }) { Text("Show all ${action.details.size}") }
            }
            when (action.status) {
                ActionStatus.PENDING -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = onConfirm, enabled = !busy) { Text(if (busy) "Working" else "Confirm") }
                    OutlinedButton(onClick = onDismiss, enabled = !busy) { Text("Dismiss") }
                }
                ActionStatus.DONE -> Text("Done. ${action.outcome.orEmpty()}".trim(), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                ActionStatus.DISMISSED -> Text("Dismissed", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                ActionStatus.FAILED -> Text("Not done: ${action.outcome.orEmpty()}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun MarkdownText(text: String) {
    val blocks = remember(text) { MarkdownLite.parse(text) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        blocks.forEach { block ->
            val content = annotate(block.spans)
            when (block.kind) {
                MdKind.HEADING -> Text(content, style = MaterialTheme.typography.titleSmall)
                MdKind.PARAGRAPH -> Text(content, style = MaterialTheme.typography.bodyMedium)
                MdKind.BULLET, MdKind.NUMBERED -> Row {
                    Text(block.marker, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(start = 4.dp, end = 8.dp))
                    Text(content, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

private fun annotate(spans: List<MdSpan>): AnnotatedString = buildAnnotatedString {
    spans.forEach { span ->
        when {
            span.bold -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(span.text) }
            span.code -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) { append(span.text) }
            else -> append(span.text)
        }
    }
}

@Composable
private fun TypingBubble() {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = BubbleShape) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Text(
                "Working on it",
                modifier = Modifier.padding(start = 10.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ErrorBubble(error: String?, hasApiKey: Boolean, onRetry: () -> Unit, onSettings: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = BubbleShape, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                error ?: "That question did not get an answer.",
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onRetry) { Text("Retry") }
                if (!hasApiKey) TextButton(onClick = onSettings) { Text("Open Settings") }
            }
        }
    }
}
