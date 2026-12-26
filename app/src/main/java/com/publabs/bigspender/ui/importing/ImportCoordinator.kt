package com.publabs.bigspender.ui.importing

import android.net.Uri
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.domain.csv.CsvMapping
import com.publabs.bigspender.ingest.ImportOutcome
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface ImportJobState {
    /** Files are being read (and, for screenshots and PDFs, sent to Claude). */
    data object Running : ImportJobState

    /** A CSV file's columns could not be worked out: the batch waits for the user to choose them. */
    data class NeedsColumns(val batchId: String) : ImportJobState

    /** Nothing could be imported and no batch exists to retry from (unreadable or unsupported file). */
    data class Failed(val message: String) : ImportJobState

    /** A staged batch is ready for review. */
    data class Done(val batchId: String, val rowCount: Int) : ImportJobState
}

data class ImportJob(
    val id: String,
    /** "3 screenshots", "PDF statement". */
    val label: String,
    val startedAt: Long,
    val state: ImportJobState,
    /** The failed batch a retry is re-reading, so its card can show progress. */
    val retryOfBatchId: String? = null,
    /** True for CSV files, which the app reads itself, false for what Claude reads. Null until the files are here: only their content tells. */
    val csv: Boolean? = null,
    /** True once the review screen was opened for a finished job (it is opened automatically once). */
    val opened: Boolean = false,
    /** For an import of several CSV files: how many have been read, of how many. */
    val progress: ImportProgress? = null,
)

data class ImportProgress(val done: Int, val total: Int) {
    /** "Reading file 2 of 5", or null when there is only one. */
    val text: String? get() = if (total > 1) "Reading file ${minOf(done + 1, total)} of $total" else null
}

/**
 * Runs file imports in the app scope, so an extraction (10-60 s for a screenshot or PDF; a CSV
 * file is read at once, but category suggestions for a year of rows take a while) continues when
 * the user leaves the Import screen or rotates the phone. One per process (see [ImportCoordinator.of]).
 *
 * A failed extraction leaves a STAGED batch with `error` set (the importer saved the files); the
 * job is then dropped and the batch itself is what the Import screen shows with Retry / Discard.
 */
class ImportCoordinator(private val container: AppContainer) {
    private val _jobs = MutableStateFlow<List<ImportJob>>(emptyList())
    val jobs: StateFlow<List<ImportJob>> = _jobs.asStateFlow()

    private val _warnings = MutableStateFlow<Map<String, List<String>>>(emptyMap())

    /** Extraction warnings by batch id. Kept in memory only: they are gone after the process dies. */
    val warnings: StateFlow<Map<String, List<String>>> = _warnings.asStateFlow()

    fun start(uris: List<Uri>, mimeTypes: List<String?> = emptyList(), label: String): String =
        launchJob(label, retryOf = null, csv = null) { loaded, progress ->
            container.documentImporter.importUris(uris, mimeTypes, onLoaded = loaded, onProgress = progress)
        }

    fun retry(batchId: String, csv: Boolean, label: String = "Retrying"): String {
        _jobs.value.firstOrNull { it.retryOfBatchId == batchId && it.state == ImportJobState.Running }?.let { return it.id }
        return launchJob(label, retryOf = batchId, csv) { _, progress -> container.documentImporter.retry(batchId, onProgress = progress) }
    }

    /** Stages a CSV batch again with the columns (and account) the user chose for file [index]. */
    fun applyColumns(batchId: String, index: Int, mapping: CsvMapping, accountId: String?, label: String): String {
        forgetBatch(batchId)
        return launchJob(label, retryOf = batchId, csv = true) { _, _ -> container.csvImporter.applyMapping(batchId, index, mapping, accountId) }
    }

    /** Shows a failure that happened before any import could start (e.g. a share with nothing usable). */
    fun reportFailure(label: String, message: String) {
        _jobs.update { it + ImportJob(UUID.randomUUID().toString(), label, System.currentTimeMillis(), ImportJobState.Failed(message)) }
    }

    fun dismiss(jobId: String) = _jobs.update { jobs -> jobs.filterNot { it.id == jobId } }

    fun markOpened(jobId: String) = change(jobId) { it.copy(opened = true) }

    /** Forgets finished jobs for a batch that was committed or discarded. */
    fun forgetBatch(batchId: String) {
        _jobs.update { jobs ->
            jobs.filterNot { job ->
                (job.state as? ImportJobState.Done)?.batchId == batchId || (job.state as? ImportJobState.NeedsColumns)?.batchId == batchId
            }
        }
        _warnings.update { it - batchId }
    }

    private fun launchJob(
        label: String,
        retryOf: String?,
        csv: Boolean?,
        block: suspend (loaded: (csv: Boolean) -> Unit, progress: (done: Int, total: Int) -> Unit) -> ImportOutcome,
    ): String {
        val job = ImportJob(UUID.randomUUID().toString(), label, System.currentTimeMillis(), ImportJobState.Running, retryOf, csv)
        _jobs.update { it + job }
        container.appScope.launch {
            try {
                val outcome = block(
                    { isCsv -> change(job.id) { it.copy(csv = isCsv) } },
                    { done, total -> change(job.id) { it.copy(progress = ImportProgress(done, total)) } },
                )
                if (outcome.succeeded) {
                    if (outcome.warnings.isNotEmpty()) _warnings.update { it + (outcome.batchId to outcome.warnings) }
                    setState(job.id, ImportJobState.Done(outcome.batchId, outcome.rowCount))
                } else if (outcome.needsColumns) {
                    // The parked batch is listed by the Import screen, which opens the columns screen once.
                    setState(job.id, ImportJobState.NeedsColumns(outcome.batchId))
                } else {
                    // The failed batch (with its message) is listed by the Import screen.
                    dismiss(job.id)
                }
            } catch (e: CancellationException) {
                dismiss(job.id)
                throw e
            } catch (e: Exception) {
                // IllegalArgumentException / IllegalStateException carry messages written for the user.
                setState(job.id, ImportJobState.Failed(e.message ?: "The import failed."))
            }
        }
        return job.id
    }

    private fun setState(jobId: String, state: ImportJobState) = change(jobId) { it.copy(state = state) }

    private fun change(jobId: String, change: (ImportJob) -> ImportJob) =
        _jobs.update { jobs -> jobs.map { if (it.id == jobId) change(it) else it } }

    companion object {
        private val instances = PerContainer(::ImportCoordinator)
        fun of(container: AppContainer): ImportCoordinator = instances.of(container)
    }
}
