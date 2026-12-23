package com.publabs.bigspender.ui.importing

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.ai.DocumentInput
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.domain.etransfer.EtransferMatch
import com.publabs.bigspender.domain.etransfer.EtransferMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class EtransferStep { PICK, READING, FAILED, REVIEW, SAVED }

data class EtransferUiState(
    val step: EtransferStep = EtransferStep.PICK,
    val hasApiKey: Boolean = true,
    val accountNames: Map<String, String> = emptyMap(),
    val matches: List<EtransferMatch> = emptyList(),
    /** Indexes into [matches] that Save will label. */
    val chosen: Set<Int> = emptySet(),
    val warnings: List<String> = emptyList(),
    val error: String? = null,
    val saving: Boolean = false,
    val labelled: Int = 0,
) {
    val unmatched: Int get() = matches.count { it.transaction == null }
}

class EtransferViewModel(private val container: AppContainer) : ViewModel() {
    private val _state = MutableStateFlow(EtransferUiState())
    val state: StateFlow<EtransferUiState> = _state.asStateFlow()
    private var last: List<DocumentInput> = emptyList()

    init {
        viewModelScope.launch {
            container.accounts.observeAll(includeArchived = true).collect { accounts ->
                _state.update { s -> s.copy(accountNames = accounts.associate { it.id to it.name }) }
            }
        }
        viewModelScope.launch {
            container.settings.observe().collect { settings ->
                _state.update { it.copy(hasApiKey = !settings.claudeApiKey.isNullOrBlank()) }
            }
        }
    }

    fun read(resolver: ContentResolver, uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _state.update { it.copy(step = EtransferStep.READING, error = null) }
            val documents = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri ->
                    runCatching {
                        val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
                        val mime = resolver.getType(uri)?.takeIf { it.startsWith("image/") } ?: "image/jpeg"
                        bytes?.takeIf { it.isNotEmpty() }?.let { DocumentInput(it, mime) }
                    }.getOrNull()
                }
            }
            if (documents.isEmpty()) {
                _state.update { it.copy(step = EtransferStep.FAILED, error = "The screenshots could not be opened.") }
                return@launch
            }
            last = documents
            run(documents)
        }
    }

    fun retry() {
        if (last.isEmpty()) return reset()
        viewModelScope.launch {
            _state.update { it.copy(step = EtransferStep.READING, error = null) }
            run(last)
        }
    }

    fun reset() {
        last = emptyList()
        _state.update { it.copy(step = EtransferStep.PICK, matches = emptyList(), chosen = emptySet(), warnings = emptyList(), error = null) }
    }

    fun toggle(index: Int) = _state.update { s ->
        if (s.matches.getOrNull(index)?.transaction == null) s
        else s.copy(chosen = if (index in s.chosen) s.chosen - index else s.chosen + index)
    }

    fun save() {
        val current = _state.value
        if (current.saving || current.chosen.isEmpty()) return
        viewModelScope.launch {
            _state.update { it.copy(saving = true) }
            val done = container.etransfers.apply(current.matches.filterIndexed { i, _ -> i in current.chosen })
            _state.update { it.copy(saving = false, step = EtransferStep.SAVED, labelled = done) }
        }
    }

    private suspend fun run(documents: List<DocumentInput>) {
        val result = try {
            container.ai.etransferReader.read(documents)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // AiException messages are written for the user.
            _state.update { it.copy(step = EtransferStep.FAILED, error = e.message ?: "The screenshots could not be read.") }
            return
        }
        if (result.entries.isEmpty()) {
            val why = result.warnings.firstOrNull() ?: "No transfers could be read from those screenshots."
            _state.update { it.copy(step = EtransferStep.FAILED, error = why) }
            return
        }
        val from = result.entries.minOf { it.date }.minusDays(EtransferMatcher.WINDOW_DAYS)
        val to = result.entries.maxOf { it.date }.plusDays(EtransferMatcher.WINDOW_DAYS)
        val rows = container.transactions.query(TransactionFilter(from = from, to = to, limit = 5000)).filter { !it.isSecret }
        val matches = EtransferMatcher.match(result.entries, rows)
            .sortedWith(compareByDescending<EtransferMatch> { it.entry.date }.thenBy { it.entry.person })
        val chosen = matches.indices.filter { i -> matches[i].let { it.transaction != null && !it.uncertain && !it.alreadyLabelled } }.toSet()
        _state.update { it.copy(step = EtransferStep.REVIEW, matches = matches, chosen = chosen, warnings = result.warnings) }
    }
}
