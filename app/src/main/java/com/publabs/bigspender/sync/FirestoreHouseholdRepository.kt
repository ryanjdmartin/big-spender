package com.publabs.bigspender.sync

import android.util.Log
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import java.util.Date
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout

/**
 * Household membership in Firestore. Layout (firestore.rules guards every path):
 *
 *   users/{uid}            { householdId }
 *   households/{hid}       { members: [uid], memberNames: {uid: name}, createdAt,
 *                            inviteCode, inviteExpiresAt, lastJoin: {uid, code} }
 *   invites/{code}         { householdId, createdBy, expiresAt }
 *
 * Joining: the newcomer cannot read the household (not a member yet). They read `invites/{code}`
 * to learn the household id, then add themselves with a blind update that quotes the code in
 * `lastJoin`. The rules accept that update only if it appends exactly the caller's own uid, the
 * household is below [MAX_HOUSEHOLD_MEMBERS], the quoted code is the household's current
 * `inviteCode`, and the invite document exists and has not expired.
 *
 * Offline. The listeners only report what the server said: a "no such document" answer made up
 * from the empty local cache is ignored, and the membership search fails rather than guessing.
 * Until the server answers, [state] is the household remembered in [cache] (so a launch without
 * network is `Active` at once and sync resumes by itself when the network returns), or `Loading`
 * when this user has never been seen in a household on this phone.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FirestoreHouseholdRepository(
    private val db: FirebaseFirestore,
    private val auth: AuthRepository,
    scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    private val cache: HouseholdCache = HouseholdCache.Disabled,
) : HouseholdRepository {

    override val problem = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    override val state: StateFlow<HouseholdState> = auth.currentUser
        .map { it?.uid }
        .distinctUntilChanged()
        .flatMapLatest { uid ->
            if (uid == null) {
                flowOf(HouseholdState.SignedOut)
            } else {
                HouseholdCaching.startingFromCache(
                    live = householdIdOf(uid)
                        .distinctUntilChanged()
                        .flatMapLatest { hid -> if (hid == null) flowOf(HouseholdState.None) else householdState(hid, uid) },
                    uid = uid,
                    cache = cache,
                )
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, initialState())

    /** Known synchronously at construction, so the first value a collector sees is already right. */
    private fun initialState(): HouseholdState {
        val uid = auth.currentUser.value?.uid ?: return HouseholdState.SignedOut
        return cache.load(uid)?.let { HouseholdState.Active(it) } ?: HouseholdState.Loading
    }

    // ---- observing -----------------------------------------------------------------------------

    /** `users/{uid}.householdId`, with a one-off search by membership when it is missing. */
    private fun householdIdOf(uid: String): Flow<String?> = snapshots(users().document(uid))
        .map {
            problem.value = null
            it.getString(FIELD_HOUSEHOLD_ID)
        }
        .distinctUntilChanged()
        .flatMapLatest { hid ->
            if (hid != null) flowOf(hid) else flow<String?> {
                // A join or create that was cut off half-way can leave the household knowing the
                // user while users/{uid} does not point at it; repair that instead of showing "None".
                val found = try {
                    // From the server only: the local cache is empty after a restart and would say "none".
                    households().whereArrayContains(FIELD_MEMBERS, uid).limit(1).get(Source.SERVER).await()
                        .documents.firstOrNull()?.id
                } catch (e: CancellationException) {
                    throw e
                } catch (e: FirebaseFirestoreException) {
                    // Offline is not an answer: fail, and retryWhen below asks again.
                    if (e.code == FirebaseFirestoreException.Code.UNAVAILABLE) throw e
                    null
                } catch (e: Exception) {
                    null
                }
                if (found != null) {
                    users().document(uid).set(mapOf(FIELD_HOUSEHOLD_ID to found), SetOptions.merge())
                }
                emit(found)
            }
        }
        .retryWhen { cause, _ ->
            Log.w(TAG, "users/$uid listener failed", cause)
            // A signed-in user may always read their own users/{uid}; a refusal means the database
            // has no rules (or other rules) published. Keeps retrying, so publishing them fixes it.
            if ((cause as? FirebaseFirestoreException)?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                problem.value = "The sync database is refusing this phone. Its security rules are probably not published yet: " +
                    "paste firestore.rules into Firebase console > Firestore Database > Rules and publish. This retries by itself."
            }
            delay(RETRY_MS)
            true
        }

    private fun householdState(hid: String, uid: String): Flow<HouseholdState> = snapshots(households().document(hid))
        .map { snapshot ->
            val household = if (snapshot.exists()) parse(snapshot) else null
            if (household != null && household.members.any { it.uid == uid }) {
                HouseholdState.Active(household)
            } else {
                HouseholdState.None
            }
        }
        .catch { cause ->
            // Permission denied = no longer a member (the rules hide the household from outsiders).
            Log.w(TAG, "households/$hid listener failed", cause)
            emit(HouseholdState.None)
        }

    private fun snapshots(ref: DocumentReference): Flow<DocumentSnapshot> = callbackFlow {
        val registration = ref.addSnapshotListener { snapshot, error ->
            when {
                error != null -> close(error)
                snapshot == null -> Unit
                // Offline with nothing cached, Firestore reports "does not exist" from its (empty)
                // cache. That is not the server's answer; the real snapshot follows once online.
                !snapshot.exists() && snapshot.metadata.isFromCache -> Unit
                else -> trySend(snapshot)
            }
        }
        awaitClose { registration.remove() }
    }

    private fun parse(snapshot: DocumentSnapshot): Household {
        val uids = (snapshot.get(FIELD_MEMBERS) as? List<*>).orEmpty().filterIsInstance<String>()
        val names = (snapshot.get(FIELD_MEMBER_NAMES) as? Map<*, *>).orEmpty()
        return Household(
            id = snapshot.id,
            members = uids.map { HouseholdMember(it, names[it] as? String ?: "") },
            inviteCode = snapshot.getString(FIELD_INVITE_CODE),
            inviteExpiresAt = snapshot.getTimestamp(FIELD_INVITE_EXPIRES_AT)?.toDate()?.time,
            createdAt = snapshot.getTimestamp(FIELD_CREATED_AT)?.toDate()?.time,
        )
    }

    // ---- actions -------------------------------------------------------------------------------

    override suspend fun create(): Result<Household> = action {
        val user = requireUser()
        if (state.value is HouseholdState.Active) throw HouseholdException("You are already in a household.")
        val household = households().document()
        val code = InviteCodes.generate()
        val expiresAt = now() + InviteCodes.VALID_FOR_MS
        val name = displayName(user)
        db.batch()
            .set(
                household,
                mapOf(
                    FIELD_MEMBERS to listOf(user.uid),
                    FIELD_MEMBER_NAMES to mapOf(user.uid to name),
                    FIELD_CREATED_AT to FieldValue.serverTimestamp(),
                    FIELD_INVITE_CODE to code,
                    FIELD_INVITE_EXPIRES_AT to Timestamp(Date(expiresAt)),
                ),
            )
            .set(invites().document(code), inviteData(household.id, user.uid, expiresAt))
            .set(users().document(user.uid), mapOf(FIELD_HOUSEHOLD_ID to household.id), SetOptions.merge())
            .commit().await()
        Household(household.id, listOf(HouseholdMember(user.uid, name)), code, expiresAt, now())
    }

    override suspend fun join(code: String): Result<Household> = action {
        val user = requireUser()
        if (state.value is HouseholdState.Active) throw HouseholdException("Leave your current household first.")
        val normalized = InviteCodes.normalize(code)
            ?: throw HouseholdException("That is not a valid code (${InviteCodes.LENGTH} letters and digits).")
        val invite = invites().document(normalized).get(Source.SERVER).await()
        val householdId = invite.getString(FIELD_HOUSEHOLD_ID)
        if (!invite.exists() || householdId == null) throw HouseholdException("No household has that code.")
        val expiresAt = invite.getTimestamp(FIELD_EXPIRES_AT)?.toDate()?.time ?: 0
        if (expiresAt <= now()) throw HouseholdException("That code has expired. Ask for a new one.")

        val household = households().document(householdId)
        val name = displayName(user)
        try {
            db.batch()
                .update(
                    household,
                    FieldPath.of(FIELD_MEMBERS), FieldValue.arrayUnion(user.uid),
                    FieldPath.of(FIELD_MEMBER_NAMES, user.uid), name,
                    FieldPath.of(FIELD_LAST_JOIN), mapOf("uid" to user.uid, "code" to normalized),
                )
                .set(users().document(user.uid), mapOf(FIELD_HOUSEHOLD_ID to householdId), SetOptions.merge())
                .commit().await()
        } catch (e: FirebaseFirestoreException) {
            if (e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                throw HouseholdException(
                    "Could not join: the household is full (it holds $MAX_HOUSEHOLD_MEMBERS people) " +
                        "or the code was replaced.",
                    e,
                )
            }
            throw e
        }

        // The code has done its job. Best effort: with the household full it is useless anyway.
        try {
            db.batch()
                .delete(invites().document(normalized))
                .update(household, mapOf(FIELD_INVITE_CODE to null, FIELD_INVITE_EXPIRES_AT to null))
                .commit().await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not retire invite", e)
        }
        parse(household.get(Source.SERVER).await())
    }

    override suspend fun leave(): Result<Unit> = action {
        val user = requireUser()
        val current = (state.value as? HouseholdState.Active)?.household
            ?: throw HouseholdException("You are not in a household.")
        db.batch()
            .update(
                households().document(current.id),
                FieldPath.of(FIELD_MEMBERS), FieldValue.arrayRemove(user.uid),
                FieldPath.of(FIELD_MEMBER_NAMES, user.uid), FieldValue.delete(),
            )
            .set(users().document(user.uid), mapOf(FIELD_HOUSEHOLD_ID to FieldValue.delete()), SetOptions.merge())
            .commit().await()
    }

    override suspend fun newInviteCode(): Result<String> = action {
        val user = requireUser()
        val current = (state.value as? HouseholdState.Active)?.household
            ?: throw HouseholdException("You are not in a household.")
        if (current.isFull) throw HouseholdException("The household is full.")
        val code = InviteCodes.generate()
        val expiresAt = now() + InviteCodes.VALID_FOR_MS
        val batch = db.batch()
            .set(invites().document(code), inviteData(current.id, user.uid, expiresAt))
            .update(
                households().document(current.id),
                mapOf(FIELD_INVITE_CODE to code, FIELD_INVITE_EXPIRES_AT to Timestamp(Date(expiresAt))),
            )
        current.inviteCode?.let { batch.delete(invites().document(it)) }
        batch.commit().await()
        code
    }

    // ---- helpers -------------------------------------------------------------------------------

    /** Writes only resolve once the server has answered, so offline they would wait forever. */
    private suspend fun <T> action(block: suspend () -> T): Result<T> = try {
        Result.success(withTimeout(ACTION_TIMEOUT_MS) { block() })
    } catch (e: TimeoutCancellationException) {
        Result.failure(HouseholdException("No answer from the server. Check the connection and try again.", e))
    } catch (e: CancellationException) {
        throw e
    } catch (e: HouseholdException) {
        Result.failure(e)
    } catch (e: Exception) {
        Log.w(TAG, "Household action failed", e)
        Result.failure(HouseholdException(e.message ?: "Something went wrong.", e))
    }

    private fun requireUser(): User = auth.currentUser.value ?: throw HouseholdException("Sign in first.")

    private fun displayName(user: User): String =
        user.displayName?.takeIf { it.isNotBlank() } ?: user.email?.substringBefore('@') ?: "Member"

    private fun inviteData(householdId: String, createdBy: String, expiresAt: Long) = mapOf(
        FIELD_HOUSEHOLD_ID to householdId,
        "createdBy" to createdBy,
        FIELD_EXPIRES_AT to Timestamp(Date(expiresAt)),
    )

    private fun users() = db.collection("users")
    private fun households() = db.collection(FirestoreRemoteStore.HOUSEHOLDS)
    private fun invites() = db.collection("invites")

    private companion object {
        const val TAG = "Household"
        const val FIELD_HOUSEHOLD_ID = "householdId"
        const val FIELD_MEMBERS = "members"
        const val FIELD_MEMBER_NAMES = "memberNames"
        const val FIELD_CREATED_AT = "createdAt"
        const val FIELD_INVITE_CODE = "inviteCode"
        const val FIELD_INVITE_EXPIRES_AT = "inviteExpiresAt"
        const val FIELD_EXPIRES_AT = "expiresAt"
        const val FIELD_LAST_JOIN = "lastJoin"
        const val ACTION_TIMEOUT_MS = 20_000L
        const val RETRY_MS = 10_000L
    }
}
