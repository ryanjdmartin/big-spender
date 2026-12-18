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
            container.syncEngine.start()
        }
        // Daily: reveal secret gifts whose date has come, even if the app is never opened.
        com.publabs.bigspender.sync.SecretRevealWorker.schedule(this)
    }

    private companion object {
        const val TAG = "BigSpender"
    }
}
