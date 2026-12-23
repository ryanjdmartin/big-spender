package com.publabs.bigspender.ui.transactions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.entity.ReconciliationLink
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.entity.TransactionSplit
import com.publabs.bigspender.data.repo.SplitPart
import com.publabs.bigspender.domain.exclude.ExclusionProposal
import com.publabs.bigspender.ui.components.CategoryLookup
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class LinkInfo(val link: ReconciliationLink, val others: List<Transaction>)

data class DetailState(
    val loading: Boolean = true,
    /** Null once loaded means the transaction is gone (deleted here or on the other phone). */
    val tx: Transaction? = null,
    val splits: List<TransactionSplit> = emptyList(),
    val accounts: List<Account> = emptyList(),
    val lookup: CategoryLookup = CategoryLookup.EMPTY,
    val link: LinkInfo? = null,
    /** Signed-in user's id, or null when not signed in (secret gifts need it). */
    val currentUid: String? = null,
    val busy: Boolean = false,
    /** "Exclude all like this" preview waiting for the user's yes or no. */
    val proposal: ExclusionProposal? = null,
) {
    val account: Account? get() = accounts.firstOrNull { it.id == tx?.accountId }
}

@OptIn(ExperimentalCoroutinesApi::class)
class TransactionDetailViewModel(
    private val container: AppContainer,
    private val id: String,
) : ViewModel() {
    private val busy = MutableStateFlow(false)
    private val proposal = MutableStateFlow<ExclusionProposal?>(null)
    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages: Flow<String> = _messages.receiveAsFlow()
    private val _closed = Channel<Unit>(Channel.BUFFERED)

    /** Fires once after a delete, so the screen can leave. */
    val closed: Flow<Unit> = _closed.receiveAsFlow()

    private val linked: Flow<Pair<Transaction?, LinkInfo?>> = container.transactions.observeById(id).mapLatest { tx ->
        val linkId = tx?.takeUnless { it.deleted }?.linkGroupId
        val link = linkId?.let { container.reconciliation.get(it) }?.takeUnless { it.deleted }
        tx?.takeUnless { it.deleted } to link?.let { l ->
            LinkInfo(l, container.reconciliationService.membersOf(l).filter { it.id != id && !it.deleted })
        }
    }

    val state: StateFlow<DetailState> = combine(
        linked,
        container.transactions.observeSplits(id),
        container.accounts.observeAll(includeArchived = true),
        container.categories.observeTree(includeArchived = true).map(::CategoryLookup),
        combine(container.auth.currentUser, busy, proposal, ::Triple),
    ) { (tx, link), splits, accounts, lookup, (user, isBusy, pending) ->
        DetailState(false, tx, splits.sortedBy { it.sortOrder }, accounts, lookup, link, user?.uid, isBusy, pending)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DetailState())

    fun setCategory(subcategoryId: String?, teach: Boolean = true) = guarded {
        val result = container.categorization.setManualCategory(id, subcategoryId, teach = teach)
        val others = result?.alsoCategorized?.size ?: 0
        if (others > 0) say("Also categorised $others ${if (others == 1) "other" else "others"} from this merchant")
    }

    fun setExcluded(excluded: Boolean) = guarded { container.exclusions.setManuallyExcluded(id, excluded) }

    /** Hands the decision back to the exclusion rules after a manual "keep in totals". */
    fun followRules() = guarded {
        val after = container.exclusions.followRules(id)
        say(if (after?.excluded == true) "A rule excludes this one again" else "No rule matches: it stays in totals")
    }

    fun proposeExclusion(thisAccountOnly: Boolean) = guarded {
        proposal.value = container.exclusions.proposeFor(id, thisAccountOnly)
    }

    fun dismissProposal() {
        proposal.value = null
    }

    fun confirmProposal() = guarded {
        val pending = proposal.value ?: return@guarded
        proposal.value = null
        val result = container.exclusions.saveRule(pending.rule)
        say("Rule saved: ${result.excluded} excluded" + if (result.reincluded > 0) ", ${result.reincluded} back in totals" else "")
    }

    fun saveSplits(parts: List<SplitPart>) = guarded {
        container.transactions.setSplits(id, parts)
        say(if (parts.isEmpty()) "Split removed" else "Split into ${parts.size} parts")
    }

    fun markSecret(revealDate: LocalDate?) = guarded {
        val uid = container.auth.currentUser.value?.uid
        if (uid == null) {
            say("Sign in first: a hidden transaction is kept in your own private space")
            return@guarded
        }
        container.transactions.markSecret(id, uid, revealDate)
        say("Hidden from your partner")
    }

    fun reveal() = guarded {
        container.transactions.reveal(id)
        say("Revealed: it is shared again")
    }

    fun undoLink() = guarded {
        val linkId = state.value.link?.link?.id ?: return@guarded
        container.reconciliationService.undo(linkId)
        say("Link undone")
    }

    fun delete() = guarded {
        container.transactions.delete(id)
        _closed.trySend(Unit)
    }

    private fun say(message: String) {
        _messages.trySend(message)
    }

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
