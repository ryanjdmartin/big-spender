package com.publabs.bigspender.sync

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.BigSpenderApp
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Reveals secret gifts whose reveal date has arrived even when nobody opens the app.
 *
 * A running sync engine already does this hourly, but only while the owner's app process is
 * alive, and the partner's phone can only show the gift once the owner's phone has moved it out
 * of the private collection. This is the same step, once a day, from WorkManager.
 */
object SecretReveal {

    /**
     * Reveals this user's due secrets locally, then pushes them when signed in (one full sync).
     * Returns how many transactions were revealed. Offline, the rows stay revealed and dirty and
     * go out with the next sync.
     */
    suspend fun run(
        container: AppContainer,
        today: LocalDate = LocalDate.now(),
        /** How long to wait for a cold-started engine to pick up its session before syncing. */
        sessionWaitMs: Long = 20_000,
    ): Int {
        val uid = container.auth.currentUser.value?.uid
        // Signed out there is nobody to hide anything from; signed in, only this user's own secrets.
        val due = container.transactions.secretsDue(today).filter { uid == null || it.secretOwnerUid == uid }
        due.forEach { container.transactions.reveal(it.id) }
        if (uid != null) {
            withTimeoutOrNull(sessionWaitMs) { container.syncEngine.state.first { it !is SyncState.Disabled } }
            container.syncEngine.syncNow()
        }
        return due.size
    }
}

class SecretRevealWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? BigSpenderApp ?: return Result.success()
        return try {
            val revealed = SecretReveal.run(app.container)
            if (revealed > 0) Log.i(TAG, "Revealed $revealed secret transaction(s)")
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Reveal check failed", e)
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "SecretReveal"
        const val WORK_NAME = "secret-reveal-daily"

        /** Idempotent: keeps the existing schedule when there is one. Call at app start. */
        fun schedule(context: Context) {
            try {
                WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    PeriodicWorkRequestBuilder<SecretRevealWorker>(1, TimeUnit.DAYS).build(),
                )
            } catch (e: Exception) {
                Log.w(TAG, "Could not schedule the daily reveal check", e)
            }
        }
    }
}
