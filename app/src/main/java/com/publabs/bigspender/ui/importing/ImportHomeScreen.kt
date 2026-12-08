package com.publabs.bigspender.ui.importing

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.data.entity.ImportBatch
import com.publabs.bigspender.data.model.BatchStatus
import com.publabs.bigspender.ui.containerViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ImportHomeState(
    val loading: Boolean = true,
    val jobs: List<ImportJob> = emptyList(),
    /** STAGED batches: waiting for review, or failed and waiting for a retry. */
    val pending: List<ImportBatch> = emptyList(),
    /** Committed and discarded batches, newest first. */
    val recent: List<ImportBatch> = emptyList(),
    val hasApiKey: Boolean = true,
    val alertsCaptured: Int = 0,
    val alertsUnparsed: Int = 0,
    val message: String? = null,
) {
    /** Ids of failed batches a retry is currently re-reading. */
    val retrying: Set<String>
        get() = jobs.filter { it.state == ImportJobState.Running }.mapNotNullTo(HashSet()) { it.retryOfBatchId }
}

class ImportHomeViewModel(private val container: AppContainer) : ViewModel() {
    private val coordinator = ImportCoordinator.of(container)
    private val message = MutableStateFlow<String?>(null)

    val state: StateFlow<ImportHomeState> = combine(
        coordinator.jobs,
        container.imports.observeBatches(),
        container.settings.observe(),
        container.notifications.observeRecent(),
        message,
    ) { jobs, batches, settings, alerts, msg ->
        ImportHomeState(
            loading = false,
            jobs = jobs,
            pending = batches.filter { it.status == BatchStatus.STAGED },
            recent = batches.filter { it.status != BatchStatus.STAGED }.take(RECENT_SHOWN),
            hasApiKey = !settings.claudeApiKey.isNullOrBlank(),
            alertsCaptured = alerts.size,
            alertsUnparsed = alerts.count { !it.parsedOk },
            message = msg,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ImportHomeState())

    fun importImages(uris: List<Uri>) {
        if (uris.isNotEmpty()) coordinator.start(uris, label = plural(uris.size, "screenshot"))
    }

    fun importPdf(uri: Uri) {
        coordinator.start(listOf(uri), listOf("application/pdf"), "PDF statement")
    }

    fun retry(batch: ImportBatch) {
        coordinator.retry(batch.id, "Retrying ${batch.sourceLabel}")
    }

    fun discard(batchId: String) {
        // In the app scope: a discard must finish even if the screen is left straight away.
        container.appScope.launch {
            try {
                container.importPipeline.discard(batchId)
                coordinator.forgetBatch(batchId)
                message.value = "Import discarded."
            } catch (e: Exception) {
                message.value = e.message ?: "Could not discard the import."
            }
        }
    }

    fun dismissJob(jobId: String) = coordinator.dismiss(jobId)
    fun markOpened(jobId: String) = coordinator.markOpened(jobId)
    fun messageShown() {
        message.value = null
    }

    private companion object {
        const val RECENT_SHOWN = 10
    }
}

@Composable
fun ImportHomeScreen(
    onReview: (String) -> Unit,
    onPaste: () -> Unit,
    onReceipt: () -> Unit,
    onAlerts: () -> Unit,
    onSettings: () -> Unit,
) {
    val vm = containerViewModel { ImportHomeViewModel(it) }
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    MessageEffect(state.message, snackbar, vm::messageShown)

    val pickImages = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_IMAGES)) { uris ->
        vm.importImages(uris)
    }
    val pickPdf = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importPdf(uri)
    }
    var discarding by remember { mutableStateOf<ImportBatch?>(null) }

    // A finished extraction opens its review once, so sharing a screenshot leads straight to it.
    val finished = state.jobs.firstOrNull { it.state is ImportJobState.Done && !it.opened }
    LaunchedEffect(finished?.id) {
        val done = finished?.state as? ImportJobState.Done ?: return@LaunchedEffect
        vm.markOpened(finished.id)
        if (done.rowCount > 0) onReview(done.batchId)
    }

    FeatureScaffold(title = "Import", snackbar = snackbar) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            if (!state.loading && !state.hasApiKey) {
                item(key = "key") { ApiKeyCard(onSettings) }
            }
            item(key = "actions") {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        "Share a screenshot of your banking app's transaction list to Big Spender, or pick files here. " +
                            "For older history, select the rows on your bank's website and share or paste the text.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    BigAction(
                        icon = Icons.Outlined.PhotoLibrary,
                        title = "Screenshots / photos",
                        subtitle = "One or more screenshots of a transaction list",
                        onClick = {
                            runCatching {
                                pickImages.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            }
                        },
                    )
                    BigAction(
                        icon = Icons.Outlined.PictureAsPdf,
                        title = "PDF statement",
                        subtitle = "A statement downloaded from your bank",
                        onClick = { runCatching { pickPdf.launch(arrayOf("application/pdf")) } },
                    )
                    BigAction(
                        icon = Icons.Outlined.ContentPaste,
                        title = "Paste text",
                        subtitle = "Rows copied from your bank's website, for older history",
                        onClick = onPaste,
                    )
                }
            }

            val visibleJobs = state.jobs.filter { it.state !is ImportJobState.Done && it.retryOfBatchId == null }
            items(visibleJobs, key = { "job-" + it.id }) { job ->
                JobCard(job, onDismiss = { vm.dismissJob(job.id) })
            }

            if (state.pending.isNotEmpty()) {
                item(key = "pending-header") { SectionHeader("Waiting for you") }
                items(state.pending, key = { "batch-" + it.id }) { batch ->
                    PendingBatchCard(
                        batch = batch,
                        retrying = batch.id in state.retrying,
                        progress = state.jobs.firstOrNull { it.retryOfBatchId == batch.id && it.state == ImportJobState.Running }?.progress,
                        hasApiKey = state.hasApiKey,
                        onReview = { onReview(batch.id) },
                        onRetry = { vm.retry(batch) },
                        onDiscard = { discarding = batch },
                        onSettings = onSettings,
                    )
                }
            }

            item(key = "more-header") { SectionHeader("More ways in") }
            item(key = "receipt") {
                ListItem(
                    headlineContent = { Text("Split a receipt") },
                    supportingContent = { Text("Photograph a receipt to split one purchase across categories") },
                    leadingContent = { Icon(Icons.AutoMirrored.Outlined.ReceiptLong, contentDescription = null) },
                    modifier = Modifier.clickable(onClick = onReceipt),
                )
            }
            item(key = "alerts") {
                ListItem(
                    headlineContent = { Text("Bank alerts") },
                    supportingContent = {
                        Text(
                            when {
                                state.alertsCaptured == 0 -> "Capture purchases from your bank app's notifications"
                                state.alertsUnparsed > 0 ->
                                    "${plural(state.alertsCaptured, "alert")} captured, ${state.alertsUnparsed} not understood"
                                else -> "${plural(state.alertsCaptured, "alert")} captured"
                            },
                        )
                    },
                    leadingContent = { Icon(Icons.Outlined.NotificationsActive, contentDescription = null) },
                    modifier = Modifier.clickable(onClick = onAlerts),
                )
            }

            if (state.recent.isNotEmpty()) {
                item(key = "recent-header") { SectionHeader("Recent imports") }
                items(state.recent, key = { "recent-" + it.id }) { batch ->
                    ListItem(
                        headlineContent = { Text(batch.sourceLabel.ifBlank { "Import" }) },
                        supportingContent = {
                            val status = if (batch.status == BatchStatus.COMMITTED) "Added" else "Discarded"
                            Text("$status · ${DateText.dateTime(batch.createdAt)}")
                        },
                    )
                }
            }
        }
    }

    discarding?.let { batch ->
        AlertDialog(
            onDismissRequest = { discarding = null },
            title = { Text("Discard this import?") },
            text = { Text("\"${batch.sourceLabel}\" and its rows will be removed. Nothing was added to your transactions yet.") },
            confirmButton = {
                TextButton(onClick = {
                    vm.discard(batch.id)
                    discarding = null
                }) { Text("Discard") }
            },
            dismissButton = { TextButton(onClick = { discarding = null }) { Text("Keep") } },
        )
    }
}

private const val MAX_IMAGES = 20

@Composable
private fun ApiKeyCard(onSettings: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Claude API key needed", style = MaterialTheme.typography.titleMedium)
            Text(
                "Reading screenshots, statements and receipts uses Claude. Add the API key in Settings first; " +
                    "it only needs doing once and syncs to the other phone.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(onClick = onSettings) { Text("Open Settings") }
        }
    }
}

@Composable
private fun BigAction(icon: ImageVector, title: String, subtitle: String, onClick: () -> Unit) {
    ElevatedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(36.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(16.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun elapsedText(seconds: Long): String = if (seconds < 60) "${seconds}s" else "${seconds / 60}m ${seconds % 60}s"

/** Seconds since [startedAt], ticking while shown. */
@Composable
private fun elapsedSeconds(startedAt: Long): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(startedAt) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }
    return ((now - startedAt) / 1000).coerceAtLeast(0)
}

@Composable
private fun RunningText(startedAt: Long, progress: ImportProgress? = null) {
    val seconds = elapsedSeconds(startedAt)
    val parts = progress?.text
    val stage = when {
        parts != null -> parts
        seconds < 3 -> "Saving a copy"
        seconds < 45 -> "Claude is reading the transactions"
        else -> "Still working: long statements take a little longer"
    }
    Text("$stage · ${elapsedText(seconds)}", style = MaterialTheme.typography.bodyMedium)
    if (parts != null && progress.total > 0) {
        LinearProgressIndicator(
            progress = { progress.done.toFloat() / progress.total },
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        )
    } else {
        LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
    }
    Text(
        (if (parts != null) "A long text is read in parts, a few at a time, and can take several minutes. " else "This usually takes 10 to 60 seconds. ") +
            "You can leave this screen; the import carries on and waits here for review.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun JobCard(job: ImportJob, onDismiss: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text(job.label.replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            when (val s = job.state) {
                ImportJobState.Running -> RunningText(job.startedAt, job.progress)
                is ImportJobState.Failed -> {
                    Text(s.message, color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) { Text("Dismiss") }
                }
                is ImportJobState.Done -> Unit
            }
        }
    }
}

@Composable
private fun PendingBatchCard(
    batch: ImportBatch,
    retrying: Boolean,
    progress: ImportProgress?,
    hasApiKey: Boolean,
    onReview: () -> Unit,
    onRetry: () -> Unit,
    onDiscard: () -> Unit,
    onSettings: () -> Unit,
) {
    val failed = batch.error != null
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(batch.sourceLabel.ifBlank { "Import" }, style = MaterialTheme.typography.titleMedium)
            Text(
                DateText.dateTime(batch.createdAt),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when {
                retrying -> RunningText(remember(batch.id) { System.currentTimeMillis() }, progress)
                failed -> {
                    Text("Could not be read: ${batch.error}", color = MaterialTheme.colorScheme.error)
                    if (!hasApiKey) {
                        Text(
                            "No Claude API key is saved yet. Add it in Settings, then retry: the files are kept.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                        if (hasApiKey) Button(onClick = onRetry) { Text("Retry") } else Button(onClick = onSettings) { Text("Open Settings") }
                        if (!hasApiKey) OutlinedButton(onClick = onRetry) { Text("Retry") }
                        TextButton(onClick = onDiscard) { Text("Discard") }
                    }
                }
                else -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                    Button(onClick = onReview) { Text("Review") }
                    TextButton(onClick = onDiscard) { Text("Discard") }
                }
            }
        }
    }
}
