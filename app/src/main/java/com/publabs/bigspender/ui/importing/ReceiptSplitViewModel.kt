package com.publabs.bigspender.ui.importing

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.ai.AiNotConfiguredException
import com.publabs.bigspender.ai.DocumentInput
import com.publabs.bigspender.ai.ReceiptSplitResult
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.data.repo.SplitPart
import com.publabs.bigspender.ui.centsToInput
import com.publabs.bigspender.ui.formatCents
import com.publabs.bigspender.ui.parseCents
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ReceiptStep { PICK, READING, FAILED, MATCH, EDIT, SAVED }

/** One editable part of the split. */
data class SplitLine(
    val key: Long,
    val label: String,
    val amountText: String,
    val subcategoryId: String?,
    val items: List<String> = emptyList(),
) {
    val cents: Long? get() = parseCents(amountText)
}

data class ReceiptUiState(
    val step: ReceiptStep = ReceiptStep.PICK,
    /** True when the screen was opened for a particular transaction (no matching step). */
    val fixedTransaction: Boolean = false,
    val transaction: Transaction? = null,
    val accountNames: Map<String, String> = emptyMap(),
    val categories: List<SubcategoryLabel> = emptyList(),
    val receipt: ReceiptSplitResult? = null,
    val candidates: List<ReceiptCandidate> = emptyList(),
    val lines: List<SplitLine> = emptyList(),
    val hasApiKey: Boolean = true,
    val error: String? = null,
    val message: String? = null,
    val saving: Boolean = false,
    /** The transaction already has a split that saving replaces. */
    val replacesSplit: Boolean = false,
) {
    val categoryById: Map<String, SubcategoryLabel> = categories.associateBy { it.id }
    val linesTotal: Long = lines.sumOf { it.cents ?: 0 }

    /** Transaction amount minus the lines; saving needs exactly zero. */
    val remaining: Long? = transaction?.let { it.amountCents - linesTotal }
    val linesValid: Boolean = lines.isNotEmpty() && lines.all { (it.cents ?: 0) > 0 }
    val canSave: Boolean = linesValid && remaining == 0L && !saving

    /** Receipt total when it differs from the transaction amount (a tip, or a misread). */
    val receiptMismatch: Long? = receipt?.totalCents?.takeIf { transaction != null && it != transaction.amountCents }
}

class ReceiptSplitViewModel(private val container: AppContainer, private val transactionId: String?) : ViewModel() {
    private val _state = MutableStateFlow(ReceiptUiState(fixedTransaction = transactionId != null))
    val state: StateFlow<ReceiptUiState> = _state.asStateFlow()

    private var lastReceipt: DocumentInput? = null
    private var nextKey = 1L

    init {
        viewModelScope.launch {
            container.categories.observeTree().collect { tree -> _state.update { it.copy(categories = tree.toLabels()) } }
        }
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
        if (transactionId != null) {
            viewModelScope.launch {
                val transaction = container.transactions.get(transactionId)
                if (transaction == null) {
                    _state.update { it.copy(step = ReceiptStep.FAILED, error = "That transaction no longer exists.") }
                } else {
                    val hasSplits = container.transactions.getSplits(transaction.id).isNotEmpty()
                    _state.update { it.copy(transaction = transaction, replacesSplit = hasSplits) }
                }
            }
        }
    }

    /** Reads the photo at [uri] and sends it to Claude. */
    fun readReceipt(resolver: ContentResolver, uri: Uri) {
        viewModelScope.launch {
            _state.update { it.copy(step = ReceiptStep.READING, error = null) }
            val document = try {
                withContext(Dispatchers.IO) {
                    val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
                    val mime = resolver.getType(uri)?.takeIf { it.startsWith("image/") } ?: "image/jpeg"
                    bytes?.takeIf { it.isNotEmpty() }?.let { DocumentInput(it, mime) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (document == null) {
                _state.update { it.copy(step = ReceiptStep.FAILED, error = "The photo could not be opened.") }
                return@launch
            }
            lastReceipt = document
            split(document)
        }
    }

    fun retry() {
        val document = lastReceipt ?: return reset()
        viewModelScope.launch {
            _state.update { it.copy(step = ReceiptStep.READING, error = null) }
            split(document)
        }
    }

    /** Back to the start, keeping a fixed transaction. */
    fun reset() {
        lastReceipt = null
        _state.update {
            it.copy(
                step = ReceiptStep.PICK, error = null, receipt = null, candidates = emptyList(), lines = emptyList(),
                transaction = if (it.fixedTransaction) it.transaction else null,
            )
        }
    }

    private suspend fun split(document: DocumentInput) {
        val result = try {
            container.ai.receiptSplitter.split(document, container.categorization.categoryOptions())
        } catch (e: CancellationException) {
            throw e
        } catch (e: AiNotConfiguredException) {
            _state.update { it.copy(step = ReceiptStep.FAILED, error = e.message ?: "Add a Claude API key in Settings.") }
            return
        } catch (e: Exception) {
            // AiException messages are written for the user.
            _state.update { it.copy(step = ReceiptStep.FAILED, error = e.message ?: "The receipt could not be read.") }
            return
        }
        val total = result.totalCents ?: result.groups.sumOf { it.amountCents }.takeIf { it > 0 }
        if (result.groups.isEmpty() && total == null) {
            _state.update {
                it.copy(step = ReceiptStep.FAILED, error = "No lines or total could be read from that photo. Try a sharper, flatter picture.")
            }
            return
        }
        val known = _state.value.categoryById
        val lines = if (result.groups.isEmpty()) {
            listOf(SplitLine(nextKey++, result.merchant ?: "Receipt", centsToInput(total ?: 0), null))
        } else {
            result.groups.map { group ->
                SplitLine(
                    key = nextKey++,
                    label = group.label,
                    amountText = centsToInput(group.amountCents),
                    subcategoryId = group.suggestedSubcategoryId?.takeIf { it in known || known.isEmpty() },
                    items = group.items,
                )
            }
        }
        val receipt = result.copy(totalCents = total)
        if (_state.value.fixedTransaction && _state.value.transaction != null) {
            _state.update { it.copy(step = ReceiptStep.EDIT, receipt = receipt, lines = lines) }
        } else {
            val candidates = findCandidates(receipt)
            _state.update { it.copy(step = ReceiptStep.MATCH, receipt = receipt, lines = lines, candidates = candidates) }
        }
    }

    private suspend fun findCandidates(receipt: ReceiptSplitResult): List<ReceiptCandidate> {
        val today = LocalDate.now()
        suspend fun load(date: LocalDate?): List<Transaction> {
            val (from, to) = ReceiptMatcher.searchWindow(date, today)
            return container.transactions.query(
                TransactionFilter(from = from, to = to, direction = Direction.EXPENSE, limit = Int.MAX_VALUE),
            ).filter { !it.isSecret }
        }
        val dated = ReceiptMatcher.rank(receipt.totalCents, receipt.date, receipt.merchant, load(receipt.date))
        if (dated.isNotEmpty() || receipt.date == null) return dated
        // The printed date may have been misread: fall back to recent transactions by amount and name.
        return ReceiptMatcher.rank(receipt.totalCents, null, receipt.merchant, load(null))
    }

    fun chooseTransaction(transaction: Transaction) {
        viewModelScope.launch {
            val hasSplits = container.transactions.getSplits(transaction.id).isNotEmpty()
            _state.update { it.copy(step = ReceiptStep.EDIT, transaction = transaction, replacesSplit = hasSplits) }
        }
    }

    fun backToCandidates() = _state.update { it.copy(step = ReceiptStep.MATCH, transaction = null) }

    fun setLabel(key: Long, label: String) = updateLine(key) { it.copy(label = label) }
    fun setAmount(key: Long, text: String) = updateLine(key) { it.copy(amountText = text) }
    fun setCategory(key: Long, subcategoryId: String?) = updateLine(key) { it.copy(subcategoryId = subcategoryId) }
    fun removeLine(key: Long) = _state.update { s -> s.copy(lines = s.lines.filterNot { it.key == key }) }

    /** Adds a line holding whatever is still unassigned. */
    fun addLine() = _state.update { s ->
        val rest = s.remaining?.takeIf { it > 0 }
        s.copy(lines = s.lines + SplitLine(nextKey++, "", rest?.let(::centsToInput).orEmpty(), null))
    }

    /** Scales every line so they add up to the transaction amount (tax and tip spread evenly). */
    fun scaleToTransaction() = _state.update { s ->
        val target = s.transaction?.amountCents ?: return@update s
        val amounts = s.lines.map { it.cents ?: 0 }
        val scaled = SplitMath.scaleToTotal(amounts, target)
            ?: return@update s.copy(message = "The lines cannot be scaled to ${formatCents(target)}; edit the amounts instead.")
        s.copy(lines = s.lines.mapIndexed { i, line -> line.copy(amountText = centsToInput(scaled[i])) })
    }

    fun save() {
        val s = _state.value
        val transaction = s.transaction ?: return
        if (!s.canSave) return
        _state.update { it.copy(saving = true) }
        viewModelScope.launch {
            try {
                val parts = s.lines.map { SplitPart(it.subcategoryId, it.cents ?: 0, it.label.trim().takeIf(String::isNotEmpty)) }
                container.transactions.setSplits(transaction.id, parts)
                _state.update { it.copy(saving = false, step = ReceiptStep.SAVED) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(saving = false, message = e.message ?: "The split could not be saved.") }
            }
        }
    }

    fun messageShown() = _state.update { it.copy(message = null) }

    private fun updateLine(key: Long, change: (SplitLine) -> SplitLine) =
        _state.update { s -> s.copy(lines = s.lines.map { if (it.key == key) change(it) else it }) }
}
