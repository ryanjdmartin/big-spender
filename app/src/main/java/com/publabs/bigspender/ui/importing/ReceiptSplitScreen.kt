package com.publabs.bigspender.ui.importing

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.ui.components.CategoryPickerSheet
import com.publabs.bigspender.ui.containerViewModel
import com.publabs.bigspender.ui.formatCents
import com.publabs.bigspender.ui.formatDate
import java.io.File
import kotlin.math.abs

/** Authority of the app's FileProvider (AndroidManifest.xml; paths in res/xml/file_paths.xml). */
fun fileProviderAuthority(context: Context): String = context.packageName + ".fileprovider"

private fun newReceiptPhotoUri(context: Context): Uri {
    val directory = File(context.cacheDir, "receipts").apply { mkdirs() }
    // One file, overwritten each time: the photo is only needed until Claude has read it.
    return FileProvider.getUriForFile(context, fileProviderAuthority(context), File(directory, "receipt.jpg"))
}

@Composable
fun ReceiptSplitScreen(transactionId: String?, onBack: () -> Unit, onSettings: () -> Unit) {
    val vm = containerViewModel { ReceiptSplitViewModel(it, transactionId) }
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val resolver = context.applicationContext.contentResolver
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, vm::messageShown)

    var cameraUri by rememberSaveable { mutableStateOf<String?>(null) }
    var cameraError by remember { mutableStateOf<String?>(null) }
    val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        val uri = cameraUri
        if (saved && uri != null) vm.readReceipt(resolver, Uri.parse(uri))
    }
    val pickPhoto = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.readReceipt(resolver, uri)
    }
    val onCamera = {
        cameraError = runCatching {
            val uri = newReceiptPhotoUri(context)
            cameraUri = uri.toString()
            takePhoto.launch(uri)
        }.exceptionOrNull()?.let { "The camera could not be opened. Choose a photo instead." }
    }
    val onGallery = {
        runCatching { pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
        Unit
    }
    var categoryFor by remember { mutableStateOf<Long?>(null) }

    FeatureScaffold(
        title = "Split a receipt",
        onBack = onBack,
        snackbar = snackbar,
        bottomBar = { if (state.step == ReceiptStep.EDIT) SaveBar(state, vm::save) },
    ) { padding ->
        val modifier = Modifier.fillMaxSize().padding(padding)
        when (state.step) {
            ReceiptStep.PICK -> Column(modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                state.transaction?.let { TransactionSummaryCard(it, state.accountNames[it.accountId]) }
                Text(
                    if (state.fixedTransaction) {
                        "Photograph the receipt for this purchase. Claude groups its lines by category and you confirm the split."
                    } else {
                        "Photograph a receipt (a mixed Walmart or Costco run, say). Claude groups its lines by category, " +
                            "Big Spender finds the card transaction it belongs to, and you confirm the split."
                    },
                    style = MaterialTheme.typography.bodyLarge,
                )
                if (!state.hasApiKey) {
                    Text("This needs a Claude API key, and none is saved yet.", color = MaterialTheme.colorScheme.error)
                    OutlinedButton(onClick = onSettings) { Text("Open Settings") }
                }
                Button(onClick = onCamera, modifier = Modifier.fillMaxWidth()) { Text("Take a photo") }
                OutlinedButton(onClick = onGallery, modifier = Modifier.fillMaxWidth()) { Text("Choose a photo") }
                cameraError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }

            ReceiptStep.READING -> Column(modifier.padding(24.dp), verticalArrangement = Arrangement.Center) {
                Text("Claude is reading the receipt", style = MaterialTheme.typography.titleMedium)
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 12.dp))
                Text(
                    "This usually takes 10 to 30 seconds. Stay on this screen until it finishes.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            ReceiptStep.FAILED -> Column(modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("That did not work", style = MaterialTheme.typography.titleMedium)
                Text(state.error.orEmpty(), color = MaterialTheme.colorScheme.error)
                if (!state.hasApiKey) Button(onClick = onSettings) { Text("Open Settings") }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = vm::retry) { Text("Retry") }
                    TextButton(onClick = vm::reset) { Text("Use another photo") }
                }
            }

            ReceiptStep.MATCH -> LazyColumn(modifier, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item(key = "receipt") { ReceiptSummary(state) }
                item(key = "question") {
                    Text(
                        if (state.candidates.isEmpty()) "No matching transaction found" else "Which transaction is this receipt for?",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                if (state.candidates.isEmpty()) {
                    item(key = "none") {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "Nothing with a similar amount around that date is stored yet. Import the screenshot or statement " +
                                    "that shows this purchase first, then split it from here or from the transaction itself.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedButton(onClick = vm::reset) { Text("Use another photo") }
                        }
                    }
                }
                items(state.candidates, key = { it.transaction.id }) { candidate ->
                    CandidateCard(candidate, state.accountNames[candidate.transaction.accountId]) {
                        vm.chooseTransaction(candidate.transaction)
                    }
                }
            }

            ReceiptStep.EDIT -> LazyColumn(
                modifier.keyboardPadding(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "transaction") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        state.transaction?.let { TransactionSummaryCard(it, state.accountNames[it.accountId]) }
                        if (!state.fixedTransaction) TextButton(onClick = vm::backToCandidates) { Text("Pick a different transaction") }
                        if (state.replacesSplit) {
                            Text(
                                "This transaction is already split. Saving replaces that split.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.tertiary,
                            )
                        }
                        val mismatch = state.receiptMismatch
                        val transaction = state.transaction
                        if (mismatch != null && transaction != null) {
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer)) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    val difference = transaction.amountCents - mismatch
                                    Text(
                                        "The receipt totals ${formatCents(mismatch)} but the transaction is ${formatCents(transaction.amountCents)} " +
                                            "(${formatCents(abs(difference))} ${if (difference > 0) "more: a tip?" else "less"}). " +
                                            "Spread the difference across the lines, or edit the amounts.",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    OutlinedButton(onClick = vm::scaleToTransaction) { Text("Scale lines to ${formatCents(transaction.amountCents)}") }
                                }
                            }
                        }
                        state.receipt?.warnings?.forEach {
                            Text("• $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                items(state.lines, key = { it.key }) { line ->
                    SplitLineCard(
                        line = line,
                        category = line.subcategoryId?.let { state.categoryById[it] },
                        canRemove = state.lines.size > 1,
                        onLabel = { vm.setLabel(line.key, it) },
                        onAmount = { vm.setAmount(line.key, it) },
                        onCategory = { categoryFor = line.key },
                        onRemove = { vm.removeLine(line.key) },
                    )
                }
                item(key = "add") { TextButton(onClick = vm::addLine) { Text("Add a line") } }
            }

            ReceiptStep.SAVED -> Column(modifier.padding(24.dp), verticalArrangement = Arrangement.Center) {
                Text("Split saved", style = MaterialTheme.typography.headlineSmall)
                Text(
                    "${state.transaction?.merchant.orEmpty()} now counts towards ${plural(state.lines.size, "category part")} in your reports.",
                    modifier = Modifier.padding(vertical = 8.dp),
                )
                Button(onClick = onBack) { Text("Done") }
            }
        }
    }

    categoryFor?.let { key ->
        CategoryPickerSheet(
            onPick = {
                vm.setCategory(key, it)
                categoryFor = null
            },
            onDismiss = { categoryFor = null },
            allowClear = true,
            initialKind = CategoryKind.EXPENSE,
        )
    }
}

@Composable
private fun TransactionSummaryCard(transaction: Transaction, accountName: String?) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(transaction.merchant.ifBlank { transaction.rawDescription }, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(formatDate(transaction.date), accountName).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(formatCents(transaction.amountCents), style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun ReceiptSummary(state: ReceiptUiState) {
    val receipt = state.receipt ?: return
    Column {
        Text("Receipt", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Text(
            listOfNotNull(
                receipt.merchant,
                receipt.date?.let(::formatDate),
                receipt.totalCents?.let { "total ${formatCents(it)}" },
            ).joinToString(" · ").ifEmpty { "Merchant, date and total could not be read" },
            style = MaterialTheme.typography.bodyLarge,
        )
        Text(
            state.lines.joinToString { "${it.label} ${it.cents?.let(::formatCents).orEmpty()}" },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CandidateCard(candidate: ReceiptCandidate, accountName: String?, onClick: () -> Unit) {
    val t = candidate.transaction
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(t.merchant.ifBlank { t.rawDescription }, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val notes = listOfNotNull(
                    formatDate(t.date),
                    accountName,
                    if (candidate.exactAmount) "same amount" else "different amount",
                    candidate.daysApart?.let { if (it == 0L) "same day" else "${plural(it.toInt(), "day")} apart" },
                )
                Text(notes.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(formatCents(t.amountCents), style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun SplitLineCard(
    line: SplitLine,
    category: SubcategoryLabel?,
    canRemove: Boolean,
    onLabel: (String) -> Unit,
    onAmount: (String) -> Unit,
    onCategory: () -> Unit,
    onRemove: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = line.label,
                    onValueChange = onLabel,
                    label = { Text("What") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = line.amountText,
                    onValueChange = onAmount,
                    label = { Text("Amount") },
                    prefix = { Text("$") },
                    isError = (line.cents ?: 0) <= 0,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.width(120.dp),
                )
                if (canRemove) IconButton(onClick = onRemove) { Icon(Icons.Outlined.Close, contentDescription = "Remove line") }
            }
            AssistChip(onClick = onCategory, label = { Text(category?.path ?: "Choose category") })
            if (line.items.isNotEmpty()) {
                Text(
                    line.items.joinToString(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SaveBar(state: ReceiptUiState, onSave: () -> Unit) {
    Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            val remaining = state.remaining ?: 0
            val uncategorised = state.lines.count { it.subcategoryId == null }
            Column(Modifier.weight(1f)) {
                Text(
                    when {
                        !state.linesValid -> "Every line needs an amount above zero"
                        remaining > 0 -> "${formatCents(remaining)} still to assign"
                        remaining < 0 -> "${formatCents(-remaining)} over the transaction amount"
                        else -> "Adds up to ${formatCents(state.linesTotal)}"
                    },
                    color = if (state.linesValid && remaining == 0L) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (uncategorised > 0) {
                    Text(
                        "${plural(uncategorised, "line")} without a category",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Button(onClick = onSave, enabled = state.canSave) { Text(if (state.saving) "Saving" else "Save split") }
        }
    }
}
