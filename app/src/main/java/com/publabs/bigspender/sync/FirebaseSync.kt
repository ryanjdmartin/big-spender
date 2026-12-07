package com.publabs.bigspender.sync

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreSettings
import com.google.firebase.firestore.MemoryCacheSettings
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.BuildConfig
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Turns Firebase on for a build that has the `firebase.*` values in local.properties.
 *
 * The google-services Gradle plugin is deliberately not used: [FirebaseOptions] are built from
 * BuildConfig, so a checkout without a Firebase project still builds and runs local-only. Nothing
 * in this file runs in that case (`AppContainer` only calls [install] when `firebaseConfigured`).
 */
object FirebaseSync {
    private const val TAG = "FirebaseSync"
    private const val PREFS = "sync"
    private const val PREFS_HOUSEHOLD = "household"

    /**
     * Replaces the container's local-only `auth`, `household` and `syncEngine` with the Firebase
     * ones. The engine is only created here; `BigSpenderApp` starts it, and from then on it runs
     * whenever a user is signed in and belongs to a household, and idles otherwise.
     * If Firebase cannot be initialised the local-only defaults stay in place.
     */
    fun install(container: AppContainer, appContext: Context) {
        try {
            val app = initialise(appContext)
            val firestore = FirebaseFirestore.getInstance(app)
            // Room is the offline store and the engine keeps its own cursors, so Firestore's disk
            // cache would only duplicate the data.
            firestore.firestoreSettings = FirebaseFirestoreSettings.Builder()
                .setLocalCacheSettings(MemoryCacheSettings.newBuilder().build())
                .build()

            val auth = FirebaseAuthRepository(FirebaseAuth.getInstance(app), BuildConfig.GOOGLE_WEB_CLIENT_ID, appContext)
            val household = FirestoreHouseholdRepository(
                firestore, auth, container.appScope,
                cache = SharedPrefsHouseholdCache(appContext.getSharedPreferences(PREFS_HOUSEHOLD, Context.MODE_PRIVATE)),
            )

            val session = combine(auth.currentUser, household.state) { user, state ->
                val active = state as? HouseholdState.Active
                if (user == null || active == null) null else user.uid to active.household.id
            }
                .distinctUntilChanged()
                .map { pair ->
                    pair?.let { (uid, hid) ->
                        SyncSession(uid, hid, FirestoreRemoteStore(firestore, hid, uid, container.nodeId))
                    }
                }
                .stateIn(container.appScope, SharingStarted.Eagerly, null)

            // Rules arriving from the other phone are re-run over this phone's transactions.
            val reactor = RemoteChangeReactor(
                reapplyExclusions = { container.exclusions.reapplyAll() },
                categorize = { container.categorization.categorizeAll(useAi = false) },
            )
            reactor.start(container.appScope)

            val tables = container.syncStores.map { it.collection }.toTypedArray()
            val engine = FirestoreSyncEngine(
                stores = container.syncStores,
                transactions = container.transactions,
                localDao = container.database.syncMaintenanceDao(),
                nodeId = container.nodeId,
                session = session,
                prefs = SharedPrefsSyncPrefs(appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)),
                scope = container.appScope,
                localChanges = container.database.invalidationTracker
                    .createFlow(*tables, emitInitialState = false)
                    .map { }
                    .conflate(),
                online = connectivity(appContext),
                onRemoteChange = reactor::onRemoteChange,
            )

            container.auth = auth
            container.household = household
            container.syncEngine = engine
        } catch (e: Exception) {
            Log.e(TAG, "Firebase could not be initialised; staying local-only", e)
        }
    }

    private fun initialise(appContext: Context): FirebaseApp {
        FirebaseApp.getApps(appContext).firstOrNull { it.name == FirebaseApp.DEFAULT_APP_NAME }?.let { return it }
        val options = FirebaseOptions.Builder()
            .setProjectId(BuildConfig.FIREBASE_PROJECT_ID)
            .setApplicationId(BuildConfig.FIREBASE_APP_ID)
            .setApiKey(BuildConfig.FIREBASE_API_KEY)
            .build()
        return FirebaseApp.initializeApp(appContext, options)
    }

    /** True while the phone has a default network. Needs ACCESS_NETWORK_STATE. */
    private fun connectivity(appContext: Context): Flow<Boolean> = callbackFlow {
        val manager = appContext.getSystemService(ConnectivityManager::class.java)
        if (manager == null) {
            trySend(true)
            awaitClose { }
            return@callbackFlow
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(true)
            }

            override fun onLost(network: Network) {
                trySend(false)
            }
        }
        try {
            manager.registerDefaultNetworkCallback(callback)
        } catch (e: Exception) {
            Log.w(TAG, "No connectivity callback; relying on backoff", e)
            trySend(true)
        }
        awaitClose {
            try {
                manager.unregisterNetworkCallback(callback)
            } catch (e: Exception) {
                // Was never registered.
            }
        }
    }.conflate()
}

class SharedPrefsSyncPrefs(private val prefs: SharedPreferences) : SyncPrefs {
    override fun getLong(key: String): Long? = if (prefs.contains(key)) prefs.getLong(key, 0) else null
    override fun putLong(key: String, value: Long) = prefs.edit().putLong(key, value).apply()
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String) = prefs.edit().putString(key, value).apply()
}
