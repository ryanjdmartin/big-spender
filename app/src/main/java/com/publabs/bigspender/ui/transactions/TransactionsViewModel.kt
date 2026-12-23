package com.publabs.bigspender.ui.transactions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.ui.components.CategoryLookup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class TransactionsState(
    val filter: TxFilterState = TxFilterState(),
    /** Null while the first query runs. */
    val groups: List<DayGroup>? = null,
    val count: Int = 0,
    /** True when the list was cut off at the query limit. */
    val truncated: Boolean = false,
    val accounts: List<Account> = emptyList(),
    val lookup: CategoryLookup = CategoryLookup.EMPTY,
    val selection: Set<String> = emptySet(),
    val busy: Boolean = false,
) {
    val shownIds: Set<String> get() = groups.orEmpty().flatMapTo(HashSet()) { group -> group.rows.map { it.tx.id } }
}

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class TransactionsViewModel(
    private val container: AppContainer,
    initialFilter: TxFilterState = TxFilterState(),
) : ViewModel() {
    private val transactions = container.transactions

    private val filter = MutableStateFlow(initialFilter)
    private val selection = MutableStateFlow<Set<String>>(emptySet())
    private val busy = MutableStateFlow(false)
    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages: Flow<String> = _messages.receiveAsFlow()

    /** [cancelled]: links whose rows cancel out, left out of the list unless the filter asks for them. */
    private data class LinkFacts(val types: Map<String, LinkType>, val cancelled: Set<String>)

    private val linkFacts: Flow<LinkFacts> = container.reconciliation.observeAll().mapLatest { links ->
        val active = links.filter { !it.deleted && it.status.isActive }
        LinkFacts(
            types = active.associate { it.id to it.type },
            cancelled = cancelledOutLinkIds(active, transactions.getByIds(active.flatMap { it.transactionIdList }.distinct())),
        )
    }.distinctUntilChanged()

    private val rows: Flow<List<TxRow>> = combine(
        filter
            .map { Triple(it.toQuery(), it.secret, it.showCancelledOut) }
            // Typing should not run a query per keystroke.
            .debounce(150)
            .distinctUntilChanged()
            .flatMapLatest { (query, secret, showCancelledOut) ->
                combine(transactions.observe(query), linkFacts) { all, links -> all to links }.mapLatest { (all, links) ->
                    val list = all.filter { secret.keeps(it.isSecret) && (showCancelledOut || it.linkGroupId !in links.cancelled) }
                    Triple(list, container.transactionSplits.getForTransactions(list.map { it.id }), links.types)
                }
            },
        container.accounts.observeAll(includeArchived = true),
        container.merchantMappings.observeAll(),
    ) { (list, splits, linkTypes), accounts, mappings ->
        val names = accounts.associate { it.id to it.name }
        val taught = mappings.filter { !it.deleted }.associate { it.normalizedMerchant to it.subcategoryId }
        list.map {
            TxRow(
                tx = it,
                accountName = names[it.accountId] ?: "Unknown account",
                splitCount = splits[it.id]?.size ?: 0,
                oneOff = isOneOff(it, taught[it.normalizedMerchant]),
                linkLabel = it.linkGroupId?.let { id -> linkLabel(linkTypes[id]) },
                linkIsCategory = takesNoCategory(it.linkGroupId?.let(linkTypes::get)),
            )
        }
    }

    val state: StateFlow<TransactionsState> = combine(
        filter,
        rows.map { Triple(groupByDay(it), it.size, it.map { r -> r.tx.id }.toSet()) }.flowOn(Dispatchers.Default),
        container.accounts.observeAll(includeArchived = false),
        container.categories.observeTree(includeArchived = true).map(::CategoryLookup),
        combine(selection, busy, ::Pair),
    ) { f, grouped, accounts, lookup, (selected, isBusy) ->
        TransactionsState(
            filter = f,
            groups = grouped.first,
            count = grouped.second,
            truncated = grouped.second >= TxFilterState.LIST_LIMIT,
            accounts = accounts,
            lookup = lookup,
            // Rows that left the list (filtered out, deleted) drop out of the selection.
            selection = selected intersect grouped.third,
            busy = isBusy,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TransactionsState(filter = initialFilter))

    fun setFilter(transform: (TxFilterState) -> TxFilterState) = filter.update(transform)

    fun toggleSelected(id: String) = selection.update { if (id in it) it - id else it + id }

    /** Selects every row the current filters list. */
    fun selectAllShown() {
        val shown = state.value
        selection.value = shown.shownIds
        if (shown.truncated) say("Selected the ${shown.count} shown. Older ones are not in the list.")
    }

    fun clearSelection() {
        selection.value = emptySet()
    }

    /** The user's pick for [ids] (null clears the category). Reports how far the choice spread. */
    fun categorize(ids: Collection<String>, subcategoryId: String?, teach: Boolean = true) = guarded {
        // Transfers and card payments in the selection are left alone: the link is their category.
        val fixed = transactions.getByIds(ids.toList()).filter { row ->
            val link = row.linkGroupId?.let { container.reconciliation.get(it) }
            link != null && !link.deleted && link.status.isActive && takesNoCategory(link.type)
        }.mapTo(HashSet()) { it.id }
        val idList = ids.filter { it !in fixed }
        if (idList.isEmpty()) {
            if (fixed.isNotEmpty()) say("Transfers and card payments take no category")
            clearSelection()
            return@guarded
        }
        if (idList.size == 1) {
            val result = container.categorization.setManualCategory(idList.single(), subcategoryId, teach = teach)
            val others = result?.alsoCategorized?.size ?: 0
            if (others > 0) say("Also categorised $others ${if (others == 1) "other" else "others"} from ${result!!.transaction.merchant.ifBlank { "this merchant" }}")
        } else if (!teach) {
            val done = idList.mapNotNull { transactions.setCategory(it, subcategoryId, CategorySource.MANUAL, learn = false) }
            say("Categorised ${done.size}, without teaching their merchants")
        } else {
            val done = transactions.setCategoryForAll(idList, subcategoryId, CategorySource.MANUAL)
            var others = 0
            if (subcategoryId != null) {
                done.map { it.normalizedMerchant }.distinct().forEach {
                    others += container.categorization.applyMappingToUncategorized(it, refileAutomatic = true).count { o -> o.id !in idList }
                }
            }
            say(
                "Categorised ${done.size}" + if (others > 0) ", and $others ${if (others == 1) "other" else "others"} from the same merchants" else "",
            )
        }
        clearSelection()
    }

    fun setExcluded(ids: Collection<String>, excluded: Boolean) = guarded {
        var changed = 0
        ids.forEach { if (container.exclusions.setManuallyExcluded(it, excluded) != null) changed++ }
        say(if (excluded) "Excluded $changed from totals" else "$changed back in totals")
        clearSelection()
    }

    fun link(ids: Collection<String>, type: LinkType) = guarded {
        container.reconciliationService.linkManually(type, ids.toList())
        say(
            when (type) {
                LinkType.INTERNAL_TRANSFER -> "Linked as a transfer: left out of spending and income"
                LinkType.CARD_PAYMENT -> "Linked as a card payment: left out of spending and income"
                LinkType.REIMBURSEMENT -> "Linked as a reimbursement: it now reduces the expense"
            },
        )
        clearSelection()
    }

    private fun say(message: String) {
        _messages.trySend(message)
    }

    /** Runs a write, showing progress, and turns the services' documented exceptions into a message. */
    private fun guarded(block: suspend () -> Unit) = viewModelScope.launch {
        busy.value = true
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            say(e.message ?: "That did not work")
        } finally {
            busy.value = false
        }
    }
}
