package com.publabs.bigspender

import android.app.Application
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BigSpenderApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.appScope.launch(Dispatchers.IO) {
            try {
                if (container.seeder.seedIfEmpty()) Log.i(TAG, "Seeded accounts, categories and rules")
            } catch (e: Exception) {
                Log.e(TAG, "Seeding failed", e)
            }
            try {
                val renamed = container.categorization.renameProcessorCodeMerchants()
                if (renamed > 0) Log.i(TAG, "Renamed $renamed processor-code merchants")
            } catch (e: Exception) {
                Log.e(TAG, "Renaming merchants failed", e)
            }
            try {
                val repaired = container.notificationIngestor.repairDescriptions(container.transactions)
                if (repaired.isNotEmpty()) {
                    Log.i(TAG, "Re-read ${repaired.size} bank alerts")
                    // A refund or released hold can now be matched with its purchase.
                    container.reconciliationService.runForRange(repaired.minOf { it.date }, repaired.maxOf { it.date }, useAi = false)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Re-reading bank alerts failed", e)
            }
            try {
                // Pairs that a newer build has learned to recognise (a fee and its rebate, say) are
                // linked for rows already imported. Code only: Claude is not asked at startup.
                val result = container.reconciliationService.runAll(useAi = false)
                if (result.autoApplied.isNotEmpty()) Log.i(TAG, "Startup reconciliation linked ${result.autoApplied.size}")
            } catch (e: Exception) {
                Log.e(TAG, "Startup reconciliation failed", e)
            }
            container.syncEngine.start()
        }
        // Daily: reveal secret gifts whose date has come, even if the app is never opened.
        com.publabs.bigspender.sync.SecretRevealWorker.schedule(this)
    }

    private companion object {
        const val TAG = "BigSpender"
    }
}
