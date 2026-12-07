package com.publabs.bigspender.ui.manage

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.publabs.bigspender.data.entity.CategoryRule
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.domain.categorize.CategoryRuleMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/** Base for the manage screens' ViewModels: one-shot snackbar messages and guarded launches. */
abstract class ManageViewModel : ViewModel() {
    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages: Flow<String> = _messages.receiveAsFlow()

    protected fun say(message: String) {
        _messages.trySend(message)
    }

    /** Runs [block]; a failure becomes a snackbar message instead of a crash. */
    protected fun guarded(block: suspend () -> Unit): Job = viewModelScope.launch {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            say(e.message ?: "Something went wrong")
        }
    }
}

/**
 * [items] with the element at [index] moved by [delta] places (-1 = up), or null when that is
 * not possible (already first / last, or a bad index).
 */
fun <T> moved(items: List<T>, index: Int, delta: Int): List<T>? {
    val target = index + delta
    if (index !in items.indices || target !in items.indices || delta == 0) return null
    val out = items.toMutableList()
    out.add(target, out.removeAt(index))
    return out
}

/**
 * The (item, newSortOrder) pairs that must be written so [ordered] is stored in this order:
 * positions 0..n-1, skipping items whose sortOrder is already right.
 */
fun <T> sortOrderChanges(ordered: List<T>, currentOrder: (T) -> Int): List<Pair<T, Int>> =
    ordered.mapIndexedNotNull { index, item -> if (currentOrder(item) == index) null else item to index }

/** How many of [transactions] a category rule with these settings would match (enabled or not). */
fun countRuleMatches(
    pattern: String,
    isRegex: Boolean,
    direction: Direction?,
    accountId: String?,
    transactions: List<Transaction>,
): Int {
    val probe = CategoryRule(
        pattern = pattern, isRegex = isRegex, subcategoryId = "preview",
        direction = direction, accountId = accountId, enabled = true,
    )
    return transactions.count { CategoryRuleMatcher.applies(probe, it.rawDescription, it.direction, it.accountId) }
}

/** "CREDIT_CARD" -> "Credit card". */
fun enumLabel(value: Enum<*>): String =
    value.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }
