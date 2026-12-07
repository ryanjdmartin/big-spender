package com.publabs.bigspender.ingest.notification

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.service.notification.NotificationListenerService
import androidx.core.app.NotificationManagerCompat

/** Checking and requesting the "notification access" special permission bank capture needs. */
object NotificationAccess {

    /** True when the user has enabled Big Spender under Settings > Notifications > Notification access. */
    fun isGranted(context: Context): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

    /**
     * The system screen where the user turns the access on (there is no runtime dialog for it).
     * Start it with `context.startActivity(...)`, then re-check [isGranted] in `onResume`.
     */
    fun settingsIntent(): Intent =
        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Asks the system to (re)connect the listener, e.g. right after access was granted. */
    fun requestRebind(context: Context) {
        runCatching {
            NotificationListenerService.requestRebind(
                ComponentName(context, BankNotificationListenerService::class.java),
            )
        }
    }
}
