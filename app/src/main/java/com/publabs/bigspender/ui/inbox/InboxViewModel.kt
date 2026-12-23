package com.publabs.bigspender.ui.inbox

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.data.entity.ImportBatch
import com.publabs.bigspender.data.entity.ReconciliationLink
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.BatchStatus
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkStatus
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.domain.reconcile.ReconciliationRunResult
import com.publabs.bigspender.ui.formatCents
import com.publabs.bigspender.ui.formatDateShort
import com.publabs.bigspender.ui.importing.plural
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** A reconciliation link with the transactions it joins (those still on this phone). */
data class LinkCard(val link: ReconciliationLink, val members: List<Transaction>)

data class InboxState(
    val loading: Boolean = true,
    val suggestions: List<LinkCard> = emptyList(),
    /** Resolved links, newest first: the activity log. */
    val log: List<LinkCard> = emptyList(),
    val uncategorized: Int = 0,
    val stagedBatches: List<ImportBatch> = emptyList(),
    val accountNames: Map<String, String> = emptyMap(),
    /** Link ids with a confirm / reject / undo in flight. */
    val busy: Set<String> = emptySet(),
    val scanning: Boolean = false,
    val message: String? = null,
) {
    val isEmpty: Boolean get() = suggestions.isEmpty() && uncategorized == 0 && stagedBatches.isEmpty()
}

/** Wording for links. Pure, so the phrasing is unit-testable. */
object InboxText {
    private fun name(t: Transaction) = t.merchant.ifBlank { t.rawDescription }
    private fun account(t: Transaction, accounts: Map<String, String>) = accounts[t.accountId] ?: "another account"

    /** The suggestion as a question, e.g. "Looks like a reimbursement: ... Link them?". */
    fun question(type: LinkType, members: List<Transaction>, expectedMembers: Int, accounts: Map<String, String>): String {
        if (members.isEmpty()) return "${label(type)}: its transactions are not on this phone (yet)."
        val out = members.firstOrNull { it.direction == Direction.EXPENSE }
        val into = members.firstOrNull { it.direction == Direction.INCOME }
        if (members.size == 1 || expectedMembers == 1) {
            val t = members.first()
            val what = "${name(t)} ${formatCents(t.amountCents)} on ${formatDateShort(t.date)} (${account(t, accounts)})"
            return when (type) {
                LinkType.CARD_PAYMENT ->
                    "Looks like a credit-card payment: $what. The other side has not been imported yet. Leave it out of spending?"
                else -> "${label(type)}: $what. The other side is not on this phone. Link it anyway?"
            }
        }
        if (out == null || into == null) {
            val list = members.joinToString(" and ") { "${name(it)} ${formatCents(it.amountCents)} on ${formatDateShort(it.date)}" }
            return "Looks like ${article(type)}: $list. Link them?"
        }
        return when (type) {
            LinkType.REIMBURSEMENT ->
                "Looks like a reimbursement: ${name(into)} deposit ${formatCents(into.amountCents)} on ${formatDateShort(into.date)} " +
                    "for ${name(out)} ${formatCents(out.amountCents)} on ${formatDateShort(out.date)}. Link them?"
            LinkType.INTERNAL_TRANSFER ->
                "Looks like a transfer between your accounts: ${formatCents(out.amountCents)} out of ${account(out, accounts)} " +
                    "on ${formatDateShort(out.date)}, into ${account(into, accounts)} on ${formatDateShort(into.date)}. Link them?"
            LinkType.CARD_PAYMENT ->
                "Looks like a credit-card payment: ${formatCents(out.amountCents)} from ${account(out, accounts)} " +
                    "on ${formatDateShort(out.date)}, received by ${account(into, accounts)} on ${formatDateShort(into.date)}. Link them?"
        }
    }

    /** What linking does to totals. */
    fun effect(type: LinkType): String = when (type) {
        LinkType.REIMBURSEMENT -> "If linked, the deposit reduces that expense instead of counting as income."
        LinkType.INTERNAL_TRANSFER, LinkType.CARD_PAYMENT -> "If linked, neither side counts as spending or income."
    }

    fun label(type: LinkType): String = when (type) {
        LinkType.INTERNAL_TRANSFER -> "Transfer"
        LinkType.CARD_PAYMENT -> "Card payment"
        LinkType.REIMBURSEMENT -> "Reimbursement"
    }

    private fun article(type: LinkType): String = when (type) {
        LinkType.INTERNAL_TRANSFER -> "a transfer"
        LinkType.CARD_PAYMENT -> "a credit-card payment"
        LinkType.REIMBURSEMENT -> "a reimbursement"
    }

    /** One line for the activity log. */
    fun logLine(members: List<Transaction>): String =
        if (members.isEmpty()) {
            "Transactions not on this phone"
        } else {
            members.joinToString("  ↔  ") { "${name(it)} ${formatCents(it.amountCents)}, ${formatDateShort(it.date)}" }
        }

    fun status(status: LinkStatus): String = when (status) {
        LinkStatus.SUGGESTED -> "Suggested"
        LinkStatus.AUTO_APPLIED -> "Linked automatically"
        LinkStatus.CONFIRMED -> "Linked by you"
        LinkStatus.REJECTED -> "Not related"
        LinkStatus.UNDONE -> "Undone"
    }

    fun scanSummary(result: ReconciliationRunResult): String {
        val parts = buildList {
            if (result.autoApplied.isNotEmpty()) add("${result.autoApplied.size} linked automatically")
            if (result.suggested.isNotEmpty()) add("${plural(result.suggested.size, "new suggestion")}")
            if (result.upgraded.isNotEmpty()) add("${plural(result.upgraded.size, "card payment")} completed")
        }
        val found = if (parts.isEmpty()) "Nothing new found." else "Re-scan: ${parts.joinToString(", ")}."
        return if (result.aiError != null) "$found Claude could not be asked: ${result.aiError}" else found
    }
}

class InboxViewModel(private val container: AppContainer) : ViewModel() {
    private data class Local(val busy: Set<String> = emptySet(), val scanning: Boolean = false, val message: String? = null)

    private val local = MutableStateFlow(Local())

    private val cards = container.reconciliation.observeAll().map { links ->
        val (suggested, resolved) = links.filter { !it.deleted }.partition { it.status == LinkStatus.SUGGESTED }
        val shown = suggested + resolved.sortedByDescending { it.resolvedAt ?: it.createdAt }.take(LOG_SHOWN)
        val byId = container.transactions.getByIds(shown.flatMap { it.transactionIdList }).associateBy { it.id }
        shown.map { link -> LinkCard(link, link.transactionIdList.mapNotNull(byId::get).filter { !it.deleted }) }
            // A link with a hidden row would show it; it is listed once the row is revealed.
            .filter { card -> card.members.none { it.isSecret } }
    }

    val state: StateFlow<InboxState> = combine(
        cards,
        container.transactions.observeUncategorizedCount(),
        container.imports.observeBatches(BatchStatus.STAGED),
        container.accounts.observeAll(includeArchived = true),
        local,
    ) { cards, uncategorized, staged, accounts, l ->
        InboxState(
            loading = false,
            suggestions = cards.filter { it.link.status == LinkStatus.SUGGESTED },
            log = cards.filter { it.link.status != LinkStatus.SUGGESTED },
            uncategorized = uncategorized,
            stagedBatches = staged,
            accountNames = accounts.associate { it.id to it.name },
            busy = l.busy,
            scanning = l.scanning,
            message = l.message,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), InboxState())

    fun confirm(linkId: String) = onLink(linkId, "Linked.") { container.reconciliationService.confirm(linkId) }
    fun reject(linkId: String) = onLink(linkId, "Marked as not related; it will not be suggested again.") {
        container.reconciliationService.reject(linkId)
    }
    fun undo(linkId: String) = onLink(linkId, "Link undone.") { container.reconciliationService.undo(linkId) }

    fun rescan() {
        if (local.value.scanning) return
        local.update { it.copy(scanning = true) }
        viewModelScope.launch {
            try {
                val result = container.reconciliationService.runAll()
                local.update { it.copy(message = InboxText.scanSummary(result)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                local.update { it.copy(message = e.message ?: "The re-scan failed.") }
            } finally {
                local.update { it.copy(scanning = false) }
            }
        }
    }

    fun messageShown() = local.update { it.copy(message = null) }

    private fun onLink(linkId: String, done: String, block: suspend () -> ReconciliationLink?) {
        if (linkId in local.value.busy) return
        local.update { it.copy(busy = it.busy + linkId) }
        viewModelScope.launch {
            try {
                val link = block()
                local.update { it.copy(message = if (link == null) "That link no longer exists." else done) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                local.update { it.copy(message = e.message ?: "That did not work.") }
            } finally {
                local.update { it.copy(busy = it.busy - linkId) }
            }
        }
    }

    private companion object {
        const val LOG_SHOWN = 100
    }
}
