package com.publabs.bigspender.ingest.notification

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.publabs.bigspender.BigSpenderApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Receives every notification once the user grants notification access (see [NotificationAccess]),
 * and passes on only those from the bank apps configured on the accounts. Notifications from any
 * other app are dropped right here, before anything is read from them.
 */
class BankNotificationListenerService : NotificationListenerService() {

    private var scope: CoroutineScope? = null

    @Volatile
    private var bankPackages: Set<String> = emptySet()

    override fun onListenerConnected() {
        super.onListenerConnected()
        val container = (application as? BigSpenderApp)?.container ?: return
        scope?.cancel()
        val created = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = created
        // Keep the allow-list current while the user edits accounts.
        created.launch {
            container.accounts.observeAll().collect { accounts ->
                bankPackages = accounts.mapNotNullTo(HashSet()) { it.notificationPackage?.takeIf(String::isNotBlank) }
            }
        }
    }

    override fun onListenerDisconnected() {
        scope?.cancel()
        scope = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        scope?.cancel()
        scope = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val posted = sbn ?: return
        val packageName = posted.packageName ?: return
        if (packageName !in bankPackages) return
        val notification = posted.notification ?: return
        // Group summaries repeat their children; ongoing ones are progress / service indicators.
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (notification.flags and Notification.FLAG_ONGOING_EVENT != 0) return
        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))
            ?.toString().orEmpty()
        val postedAt = posted.postTime
        val container = (application as? BigSpenderApp)?.container ?: return
        // The app scope, not the service's: the write must finish even if the listener is unbound.
        container.appScope.launch(Dispatchers.IO) {
            try {
                container.notificationIngestor.onNotification(packageName, title, text, postedAt)
            } catch (e: Exception) {
                Log.w(TAG, "Could not store a bank notification", e)
            }
        }
    }

    private companion object {
        const val TAG = "BankNotifications"
    }
}
