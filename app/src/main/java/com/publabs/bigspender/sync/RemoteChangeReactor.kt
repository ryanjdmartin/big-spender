package com.publabs.bigspender.sync

import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Re-runs the household's rules over stored transactions when the rules themselves arrive from
 * the other phone (a local rule edit already re-runs them through its service):
 *
 *  - an exclusion rule changed remotely -> [reapplyExclusions] (`ExclusionService.reapplyAll`);
 *  - a merchant mapping or category rule changed remotely -> [categorize], the index + rules pass
 *    over uncategorised transactions (`CategorizationService.categorizeAll(useAi = false)`).
 *
 * The sync engine reports changes through [onRemoteChange] (`FirestoreSyncEngine.onRemoteChange`);
 * a burst of them is one run, [debounceMs] after the last.
 *
 * Why this cannot loop. A run only writes transactions (and bumps `hitCount` on a mapping it
 * used). Transactions arriving on the other phone trigger nothing: only the three rule tables
 * do. A bumped mapping does trigger the partner's categorisation pass, but a pass only ever fills
 * in rows that have no category, so it writes (and bumps again) only while it still finds such
 * rows; with both phones holding the same transactions, the second pass finds none and the
 * exchange stops. Exclusion runs are a pure function of rules and transactions, so both phones
 * plan the same changes and a second run plans nothing.
 */
class RemoteChangeReactor(
    private val reapplyExclusions: suspend () -> Unit,
    private val categorize: suspend () -> Unit,
    private val debounceMs: Long = 2_000,
) {
    private val exclusionsPending = AtomicBoolean(false)
    private val categoriesPending = AtomicBoolean(false)
    private val signal = Channel<Unit>(Channel.CONFLATED)
    private val running = Mutex()

    /** Rows of [collection] were changed by a merge with the server. Cheap; safe from any thread. */
    fun onRemoteChange(collection: String) {
        when (collection) {
            EXCLUSION_RULES -> exclusionsPending.set(true)
            SyncDocs.MERCHANT_MAPPINGS, CATEGORY_RULES -> categoriesPending.set(true)
            else -> return
        }
        signal.trySend(Unit)
    }

    /** Runs pending work [debounceMs] after the last change, for as long as [scope] lives. */
    fun start(scope: CoroutineScope): Job = scope.launch {
        for (ping in signal) {
            // Wait until the changes stop arriving (a first sync delivers every rule at once).
            do delay(debounceMs) while (signal.tryReceive().isSuccess)
            try {
                runPending()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Re-running rules after a remote change failed", e)
            }
        }
    }

    /**
     * Does what is pending now, without the debounce. Returns false when there was nothing to do.
     * A pass that fails stays pending and is tried again with the next remote change.
     */
    suspend fun runPending(): Boolean = running.withLock {
        var ran = false
        if (exclusionsPending.getAndSet(false)) {
            ran = true
            retryLater(exclusionsPending) { reapplyExclusions() }
        }
        if (categoriesPending.getAndSet(false)) {
            ran = true
            retryLater(categoriesPending) { categorize() }
        }
        ran
    }

    private suspend fun retryLater(flag: AtomicBoolean, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            flag.set(true)
            throw e
        }
    }

    companion object {
        private const val TAG = "RemoteChangeReactor"
        const val EXCLUSION_RULES = "exclusion_rules"
        const val CATEGORY_RULES = "category_rules"
    }
}
