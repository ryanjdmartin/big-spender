package com.publabs.bigspender.ui.transactions

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CallSplit
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.automirrored.outlined.CompareArrows
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkStatus
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.data.model.SourceType
import com.publabs.bigspender.data.repo.SplitPart
import com.publabs.bigspender.ui.components.AmountField
import com.publabs.bigspender.ui.components.AppScreen
import com.publabs.bigspender.ui.components.CategoryLookup
import com.publabs.bigspender.ui.components.CategoryPickerSheet
import com.publabs.bigspender.ui.components.ColorDot
import com.publabs.bigspender.ui.components.ConfirmDialog
import com.publabs.bigspender.ui.components.DateField
import com.publabs.bigspender.ui.components.EmptyState
import com.publabs.bigspender.ui.components.LoadingBox
import com.publabs.bigspender.ui.components.SnackbarMessages
import com.publabs.bigspender.ui.components.StatusPill
import com.publabs.bigspender.ui.containerViewModel
import com.publabs.bigspender.ui.formatCents
import com.publabs.bigspender.ui.formatDate
import java.time.LocalDate
import kotlin.math.roundToInt

@Composable
fun TransactionDetailScreen(
    id: String,
    onBack: () -> Unit,
    onEdit: () -> Unit,
    onOpenOther: (String) -> Unit,
    onReceipt: () -> Unit = {},
) {
    val viewModel = containerViewModel { TransactionDetailViewModel(it, id) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    SnackbarMessages(viewModel.messages, snackbar)
    LaunchedEffect(viewModel) { viewModel.closed.collect { onBack() } }

    var pickCategory by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var editingSplit by remember { mutableStateOf(false) }
    var secretDialog by remember { mutableStateOf(false) }
    val tx = state.tx

    if (editingSplit && tx != null) {
        BackHandler { editingSplit = false }
        SplitEditor(
            tx = tx,
            initial = remember(tx.id) { SplitDraft.of(tx.amountCents, state.splits, tx.subcategoryId) },
            hadSplits = state.splits.isNotEmpty(),
            lookup = state.lookup,
            onCancel = { editingSplit = false },
            onSave = { parts ->
                editingSplit = false
                viewModel.saveSplits(parts)
            },
        )
        return
    }

    AppScreen(
        title = "Transaction",
        onBack = onBack,
        snackbar = snackbar,
        actions = {
            if (tx != null) {
                IconButton(onClick = onEdit) { Icon(Icons.Outlined.Edit, contentDescription = "Edit") }
                IconButton(onClick = { confirmDelete = true }) { Icon(Icons.Outlined.Delete, contentDescription = "Delete") }
            }
        },
    ) { padding ->
        when {
            state.loading -> LoadingBox(Modifier.padding(padding))
            tx == null -> EmptyState(
                "This transaction is gone",
                Modifier.padding(padding),
                body = "It was deleted, here or on the other phone.",
                action = { TextButton(onClick = onBack) { Text("Back") } },
            )
            else -> Column(Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState())) {
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                Header(tx, state.account?.name, state.link?.link?.type)
                HorizontalDivider()
                CategorySection(tx, state, onPick = { pickCategory = true }, onSplit = { editingSplit = true }, onReceipt = onReceipt)
                HorizontalDivider()
                TotalsSection(tx, viewModel)
                if (state.currentUid != null || tx.isSecret) {
                    HorizontalDivider()
                    SecretSection(tx, state.currentUid, onMark = { secretDialog = true }, onReveal = viewModel::reveal)
                }
                state.link?.let { info ->
                    HorizontalDivider()
                    LinkSection(info, state, onOpenOther, viewModel::undoLink)
                }
                HorizontalDivider()
                FactsSection(tx)
            }
        }
    }

    if (pickCategory && tx != null) {
        val teach = remember { mutableStateOf(true) }
        CategoryPickerSheet(
            teach = teach,
            allowClear = tx.subcategoryId != null,
            initialKind = if (tx.direction == Direction.INCOME) com.publabs.bigspender.data.model.CategoryKind.INCOME else com.publabs.bigspender.data.model.CategoryKind.EXPENSE,
            onPick = {
                pickCategory = false
                viewModel.setCategory(it, teach.value)
            },
            onDismiss = { pickCategory = false },
        )
    }
    if (confirmDelete) {
        ConfirmDialog(
            title = "Delete this transaction?",
            text = "It is removed from both phones. If it comes from a statement, importing that statement again will bring it back.",
            confirmLabel = "Delete",
            onConfirm = {
                confirmDelete = false
                viewModel.delete()
            },
            onDismiss = { confirmDelete = false },
        )
    }
    if (secretDialog) {
        var revealDate by remember { mutableStateOf<LocalDate?>(tx?.secretRevealDate) }
        AlertDialog(
            onDismissRequest = { secretDialog = false },
            title = { Text("Hide from your partner") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("It disappears from your partner's phone and their totals until you reveal it.")
                    DateField("Reveal automatically on", revealDate, { revealDate = it }, allowClear = true, placeholder = "Only when I say")
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    secretDialog = false
                    viewModel.markSecret(revealDate)
                }) { Text(if (tx?.isSecret == true) "Save" else "Hide") }
            },
            dismissButton = { TextButton(onClick = { secretDialog = false }) { Text("Cancel") } },
        )
    }
    state.proposal?.let { proposal ->
        AlertDialog(
            onDismissRequest = viewModel::dismissProposal,
            title = { Text("Exclude all like this?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("New rule: description contains “${proposal.rule.pattern}”" + if (proposal.rule.accountId != null) ", this account only." else ", any account.")
                    Text(
                        when (proposal.matchCount) {
                            0 -> "No other transactions match right now; future ones will be excluded as they arrive."
                            1 -> "1 existing transaction would leave the totals."
                            else -> "${proposal.matchCount} existing transactions would leave the totals."
                        },
                    )
                    proposal.matches.take(4).forEach {
                        Text(
                            "${formatDate(it.date)} · ${it.merchant.ifBlank { it.rawDescription }} · ${formatCents(it.amountCents)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (proposal.rule.accountId == null) {
                        TextButton(onClick = { viewModel.proposeExclusion(thisAccountOnly = true) }) { Text("Only for this account") }
                    } else {
                        TextButton(onClick = { viewModel.proposeExclusion(thisAccountOnly = false) }) { Text("For every account") }
                    }
                }
            },
            confirmButton = { TextButton(onClick = viewModel::confirmProposal) { Text("Save rule") } },
            dismissButton = { TextButton(onClick = viewModel::dismissProposal) { Text("Cancel") } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Header(tx: Transaction, accountName: String?, linkType: LinkType?) {
    Column(Modifier.padding(16.dp)) {
        Text(tx.merchant.ifBlank { tx.rawDescription }.ifBlank { "No description" }, style = MaterialTheme.typography.titleLarge)
        Text(
            (if (tx.direction == Direction.INCOME) "+" else "") + formatCents(tx.amountCents),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            "${if (tx.direction == Direction.INCOME) "Money in" else "Money out"} · ${formatDate(tx.date)} · ${accountName ?: "Unknown account"}",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (tx.provisional) StatusPill("Awaiting statement", Icons.Outlined.HourglassEmpty)
            if (tx.excluded) StatusPill("Excluded from totals", Icons.Outlined.VisibilityOff)
            if (tx.linkGroupId != null) StatusPill(linkLabel(linkType), Icons.AutoMirrored.Outlined.CompareArrows)
            if (tx.isSecret) StatusPill("Hidden", Icons.Outlined.Lock)
        }
        if (!tx.note.isNullOrBlank()) {
            Text(tx.note, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(bottom = 4.dp))
}

@Composable
private fun CategorySection(tx: Transaction, state: DetailState, onPick: () -> Unit, onSplit: () -> Unit, onReceipt: () -> Unit) {
    Column(Modifier.padding(16.dp)) {
        SectionTitle("Category")
        val link = state.link?.link?.takeIf { it.status.isActive && takesNoCategory(it.type) }
        if (link != null) {
            val what = linkLabel(link.type)
            Text(what, style = MaterialTheme.typography.bodyLarge)
            Text(
                "Money moved between your own accounts is not spending or income, so it has no category. " +
                    "If this is not a ${what.lowercase()}, undo that below and it can be categorised.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (state.splits.isEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AssistChip(
                    onClick = onPick,
                    label = { Text(state.lookup.fullName(tx.subcategoryId) ?: "Choose a category") },
                    leadingIcon = {
                        if (tx.subcategoryId != null) ColorDot(state.lookup.colorOfSubcategory(tx.subcategoryId))
                        else Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    },
                )
                OutlinedButton(onClick = onSplit) {
                    Icon(Icons.AutoMirrored.Outlined.CallSplit, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Split")
                }
            }
            if (tx.direction == Direction.EXPENSE) ReceiptButton(onReceipt)
            val how = when (tx.categorySource) {
                CategorySource.MANUAL, CategorySource.FILE -> "Chosen by hand"
                CategorySource.INDEX -> "From a merchant you categorised before"
                CategorySource.RULE -> "From a category rule"
                CategorySource.AI -> "Suggested by Claude" + (tx.categoryConfidence?.let { " (${(it * 100).roundToInt()}% sure)" } ?: "")
                CategorySource.NONE -> null
            }
            if (how != null && tx.subcategoryId != null) {
                Text(how, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            state.splits.forEach { split ->
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    ColorDot(state.lookup.colorOfSubcategory(split.subcategoryId))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(state.lookup.fullName(split.subcategoryId) ?: "Uncategorised", style = MaterialTheme.typography.bodyMedium)
                        if (!split.label.isNullOrBlank()) {
                            Text(split.label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Text(formatCents(split.amountCents), style = MaterialTheme.typography.bodyMedium)
                }
            }
            OutlinedButton(onClick = onSplit, modifier = Modifier.padding(top = 4.dp)) { Text("Edit split") }
            if (tx.direction == Direction.EXPENSE) ReceiptButton(onReceipt)
        }
    }
}

@Composable
private fun TotalsSection(tx: Transaction, viewModel: TransactionDetailViewModel) {
    Column(Modifier.padding(16.dp)) {
        SectionTitle("Totals")
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Switch) { viewModel.setExcluded(!tx.excluded) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Count in totals", style = MaterialTheme.typography.bodyLarge)
                Text(
                    when {
                        tx.excluded && tx.excludedByRuleId != null -> "Left out by an exclusion rule"
                        tx.excluded -> "Left out by hand"
                        tx.exclusionOverridden -> "Kept in by hand although a rule would exclude it"
                        else -> "Included in spending and income"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = !tx.excluded, onCheckedChange = null)
        }
        if (tx.exclusionOverridden) {
            TextButton(onClick = viewModel::followRules) { Text("Let the rules decide again") }
        }
        OutlinedButton(onClick = { viewModel.proposeExclusion(thisAccountOnly = false) }, modifier = Modifier.padding(top = 4.dp)) {
            Text("Exclude all like this…")
        }
    }
}

@Composable
private fun SecretSection(tx: Transaction, currentUid: String?, onMark: () -> Unit, onReveal: () -> Unit) {
    Column(Modifier.padding(16.dp)) {
        SectionTitle("Hidden")
        Text(
            "For surprises like gifts: a hidden transaction disappears from your partner's phone and their totals until you reveal it.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        when {
            !tx.isSecret -> OutlinedButton(onClick = onMark, modifier = Modifier.padding(top = 8.dp)) {
                Icon(Icons.Outlined.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Hide from your partner")
            }
            tx.secretOwnerUid == currentUid -> {
                Text(
                    tx.secretRevealDate?.let { "Hidden until ${formatDate(it)}" } ?: "Hidden until you reveal it",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 8.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                    Button(onClick = onReveal) { Text("Reveal now") }
                    OutlinedButton(onClick = onMark) { Text("Change reveal date") }
                }
            }
            else -> Text(
                "Hidden by another sign-in. Sign in as that person to reveal it.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}

@Composable
private fun LinkSection(info: LinkInfo, state: DetailState, onOpenOther: (String) -> Unit, onUndo: () -> Unit) {
    val accountNames = state.accounts.associate { it.id to it.name }
    Column(Modifier.padding(16.dp)) {
        // With the other side missing nothing is linked yet: the row was recognised on its own.
        val alone = info.others.isEmpty()
        SectionTitle(if (alone) linkLabel(info.link.type) else "Linked")
        Text(
            when (info.link.type) {
                LinkType.INTERNAL_TRANSFER -> "Transfer between your accounts: not counted as spending or income."
                LinkType.CARD_PAYMENT -> "Credit card payment: not counted as spending or income."
                LinkType.REIMBURSEMENT -> "Reimbursement: the money back reduces the expense it repays."
            },
            style = MaterialTheme.typography.bodyMedium,
        )
        val how = when {
            info.link.status != LinkStatus.AUTO_APPLIED -> "Confirmed by hand"
            alone -> "Recognised from its description"
            else -> "Linked automatically"
        }
        Text(
            if (info.link.reason.isBlank()) how else "$how · ${info.link.reason}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (alone) {
            Text(
                "The other side has not been imported yet. It will be linked when it is.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        info.others.forEach { other ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = "Open") { onOpenOther(other.id) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(other.merchant.ifBlank { other.rawDescription }, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${formatDate(other.date)} · ${accountNames[other.accountId] ?: "Unknown account"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text((if (other.direction == Direction.INCOME) "+" else "") + formatCents(other.amountCents), style = MaterialTheme.typography.bodyMedium)
            }
        }
        OutlinedButton(onClick = onUndo, modifier = Modifier.padding(top = 4.dp)) { Text(if (alone) "Not a ${linkLabel(info.link.type).lowercase()}" else "Undo this link") }
    }
}

/** Opens the receipt reader for this transaction: Claude sorts the receipt's lines into a split. */
@Composable
private fun ReceiptButton(onReceipt: () -> Unit) {
    TextButton(onClick = onReceipt) {
        Icon(Icons.Outlined.PhotoCamera, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text("Split from a receipt photo")
    }
}

@Composable
private fun FactsSection(tx: Transaction) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionTitle("Details")
        Fact("Bank description", tx.rawDescription.ifBlank { "–" })
        tx.postedDate?.let { Fact("Posted", formatDate(it)) }
        Fact(
            "Came from",
            when (tx.sourceType) {
                SourceType.SCREENSHOT -> "Screenshot"
                SourceType.PDF -> "Statement PDF"
                SourceType.NOTIFICATION -> "Bank notification"
                SourceType.MANUAL -> "Typed in"
                SourceType.RECEIPT -> "Receipt"
                SourceType.OPEN_BANKING -> "Bank connection"
                SourceType.CSV -> "Bank CSV export"
            },
        )
    }
}

@Composable
private fun Fact(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Full-screen split editor: parts with a category, an amount and an optional label; the remainder is shown live. */
@Composable
private fun SplitEditor(
    tx: Transaction,
    initial: SplitDraft,
    hadSplits: Boolean,
    lookup: CategoryLookup,
    onCancel: () -> Unit,
    onSave: (List<SplitPart>) -> Unit,
) {
    var draft by remember { mutableStateOf(initial) }
    var pickFor by remember { mutableStateOf<Int?>(null) }
    AppScreen(
        title = "Split ${formatCents(tx.amountCents)}",
        onBack = onCancel,
        actions = {
            TextButton(onClick = { onSave(draft.toParts()) }, enabled = draft.isValid) { Text("Save") }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val remainder = draft.remainderCents
            Text(
                when {
                    remainder == 0L -> "The parts add up to ${formatCents(tx.amountCents)}."
                    remainder > 0 -> "${formatCents(remainder)} still to assign."
                    else -> "${formatCents(-remainder)} too much: the parts must add up to ${formatCents(tx.amountCents)}."
                },
                style = MaterialTheme.typography.titleSmall,
                color = if (remainder == 0L) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
            )
            draft.lines.forEachIndexed { index, line ->
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AssistChip(
                            onClick = { pickFor = index },
                            label = { Text(lookup.subcategoryName(line.subcategoryId) ?: "Category", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            leadingIcon = { if (line.subcategoryId != null) ColorDot(lookup.colorOfSubcategory(line.subcategoryId)) },
                            modifier = Modifier.weight(1f),
                        )
                        AmountField(
                            value = line.amountText,
                            onValueChange = { text -> draft = draft.update(index) { it.copy(amountText = text) } },
                            isError = (line.amountCents ?: 0L) <= 0L,
                            label = "Part ${index + 1}",
                            modifier = Modifier.width(132.dp),
                        )
                        IconButton(onClick = { draft = draft.remove(index) }, enabled = draft.lines.size > 2) {
                            Icon(Icons.Outlined.Delete, contentDescription = "Remove part ${index + 1}")
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = line.label,
                            onValueChange = { text -> draft = draft.update(index) { it.copy(label = text) } },
                            label = { Text("Label (optional)") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        if (remainder != 0L) {
                            TextButton(onClick = { draft = draft.absorbRemainder(index) }) { Text(if (remainder > 0) "Add the rest" else "Take off the excess") }
                        }
                    }
                }
                HorizontalDivider()
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { draft = draft.add() }) { Text("Add a part") }
                if (hadSplits) TextButton(onClick = { onSave(emptyList()) }) { Text("Remove the split") }
            }
        }
    }
    pickFor?.let { index ->
        CategoryPickerSheet(
            allowClear = true,
            onPick = { subcategoryId ->
                pickFor = null
                draft = draft.update(index) { it.copy(subcategoryId = subcategoryId) }
            },
            onDismiss = { pickFor = null },
        )
    }
}
