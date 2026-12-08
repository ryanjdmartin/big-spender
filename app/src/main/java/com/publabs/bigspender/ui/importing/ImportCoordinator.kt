package com.publabs.bigspender.ui.importing

import android.net.Uri
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.ingest.ImportOutcome
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface ImportJobState {
    /** Files are being read and sent to Claude. */
    data object Running : ImportJobState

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
    /** True once the review screen was opened for a finished job (it is opened automatically once). */
    val opened: Boolean = false,
    /** For a long pasted text read in parts: how many are done, of how many. */
    val progress: ImportProgress? = null,
)

data class ImportProgress(val done: Int, val total: Int) {
    /** "Reading part 2 of 5", or null when there is only one part. */
    val text: String? get() = if (total > 1) "Reading part ${minOf(done + 1, total)} of $total" else null
}

/**
 * Runs screenshot / PDF / pasted-text imports in the app scope, so an extraction (10-60 s, minutes
 * for a year of pasted history) continues when the
 * user leaves the Import screen or rotates the phone. One per process (see [ImportCoordinator.of]).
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
        launchJob(label, retryOf = null) { container.documentImporter.importUris(uris, mimeTypes) }

    /** Text copied from a bank's website; [accountId] null means "detect automatically". */
    fun startText(text: String, accountId: String?, label: String = "Pasted text"): String =
        launchJob(label, retryOf = null) { progress ->
            container.documentImporter.importText(text, accountId, onProgress = progress)
        }

    fun retry(batchId: String, label: String = "Retrying"): String {
        _jobs.value.firstOrNull { it.retryOfBatchId == batchId && it.state == ImportJobState.Running }?.let { return it.id }
        return launchJob(label, retryOf = batchId) { progress -> container.documentImporter.retry(batchId, onProgress = progress) }
    }

    /** Shows a failure that happened before any import could start (e.g. a share with nothing usable). */
    fun reportFailure(label: String, message: String) {
        _jobs.update { it + ImportJob(UUID.randomUUID().toString(), label, System.currentTimeMillis(), ImportJobState.Failed(message)) }
    }

    fun dismiss(jobId: String) = _jobs.update { jobs -> jobs.filterNot { it.id == jobId } }

    fun markOpened(jobId: String) = _jobs.update { jobs -> jobs.map { if (it.id == jobId) it.copy(opened = true) else it } }

    /** Forgets finished jobs for a batch that was committed or discarded. */
    fun forgetBatch(batchId: String) {
        _jobs.update { jobs -> jobs.filterNot { (it.state as? ImportJobState.Done)?.batchId == batchId } }
        _warnings.update { it - batchId }
    }

    private fun launchJob(
        label: String,
        retryOf: String?,
        block: suspend (progress: (done: Int, total: Int) -> Unit) -> ImportOutcome,
    ): String {
        val job = ImportJob(UUID.randomUUID().toString(), label, System.currentTimeMillis(), ImportJobState.Running, retryOf)
        _jobs.update { it + job }
        container.appScope.launch {
            try {
                val outcome = block { done, total ->
                    _jobs.update { jobs -> jobs.map { if (it.id == job.id) it.copy(progress = ImportProgress(done, total)) else it } }
                }
                if (outcome.succeeded) {
                    if (outcome.warnings.isNotEmpty()) _warnings.update { it + (outcome.batchId to outcome.warnings) }
                    setState(job.id, ImportJobState.Done(outcome.batchId, outcome.rowCount))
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

    private fun setState(jobId: String, state: ImportJobState) =
        _jobs.update { jobs -> jobs.map { if (it.id == jobId) it.copy(state = state) else it } }

    companion object {
        private val instances = PerContainer(::ImportCoordinator)
        fun of(container: AppContainer): ImportCoordinator = instances.of(container)
    }
}
