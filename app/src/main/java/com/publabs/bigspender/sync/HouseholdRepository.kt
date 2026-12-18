package com.publabs.bigspender.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/*
 * Household membership: which Firestore household this user's data syncs into.
 *
 * Flow for two phones: the first person signs in and taps "Create household", which yields an
 * invite code to read out; the second person signs in and taps "Join with code". Sync starts by
 * itself once the state is Active (see FirebaseSync).
 */

/** Members per household. firestore.rules has the same number in `maxMembers()`; change both. */
const val MAX_HOUSEHOLD_MEMBERS = 2

data class HouseholdMember(val uid: String, val name: String)

data class Household(
    val id: String,
    val members: List<HouseholdMember>,
    /** Code a partner can join with, or null when none is active. */
    val inviteCode: String? = null,
    /** Epoch ms after which [inviteCode] stops working. */
    val inviteExpiresAt: Long? = null,
    val createdAt: Long? = null,
) {
    val isFull: Boolean get() = members.size >= MAX_HOUSEHOLD_MEMBERS
}

private val NO_PROBLEM: StateFlow<String?> = kotlinx.coroutines.flow.MutableStateFlow(null)

sealed interface HouseholdState {
    /** The build has no Firebase configuration. */
    data object Unavailable : HouseholdState

    data object SignedOut : HouseholdState

    /**
     * Signed in, membership not known yet. Only seen until the server has answered once for this
     * user on this phone; later launches start from the remembered household, also offline.
     */
    data object Loading : HouseholdState

    /** Signed in, not in a household: offer "Create household" and "Join with code". */
    data object None : HouseholdState

    data class Active(val household: Household) : HouseholdState
}

interface HouseholdRepository {
    val state: StateFlow<HouseholdState>

    /** Why membership cannot be checked right now (the server refuses), for the Settings screen; null when fine. */
    val problem: StateFlow<String?> get() = NO_PROBLEM

    /** Creates a household with the signed-in user as its only member and a fresh invite code. */
    suspend fun create(): Result<Household>

    /** Joins the household an invite code belongs to. Spaces, dashes and case are ignored. */
    suspend fun join(code: String): Result<Household>

    /** Leaves the household. Local data stays on the phone; the household's data stays on the server. */
    suspend fun leave(): Result<Unit>

    /** Replaces the invite code (the old one stops working). Returns the new code. */
    suspend fun newInviteCode(): Result<String>
}

/** Thrown (inside a failed [Result]) with a message fit to show the user. */
class HouseholdException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Local-only default: there is no household without Firebase. */
class LocalHouseholdRepository : HouseholdRepository {
    override val state: StateFlow<HouseholdState> = MutableStateFlow(HouseholdState.Unavailable)

    private fun <T> unavailable(): Result<T> =
        Result.failure(HouseholdException("Sync is not configured in this build."))

    override suspend fun create(): Result<Household> = unavailable()
    override suspend fun join(code: String): Result<Household> = unavailable()
    override suspend fun leave(): Result<Unit> = unavailable()
    override suspend fun newInviteCode(): Result<String> = unavailable()
}

/** Invite codes: short, typed by hand, so no look-alike characters (0/O, 1/I/L). */
object InviteCodes {
    const val LENGTH = 8
    const val ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
    const val VALID_FOR_MS = 7L * 24 * 60 * 60 * 1000

    fun generate(random: java.util.Random = java.security.SecureRandom()): String =
        buildString(LENGTH) { repeat(LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) } }

    /** What the user typed, reduced to the stored form; null when it cannot be a code. */
    fun normalize(input: String): String? {
        val cleaned = input.uppercase().filter { it.isLetterOrDigit() }
        return cleaned.takeIf { it.length == LENGTH && it.all { c -> c in ALPHABET } }
    }

    /** "ABCD-EFGH" for display. */
    fun format(code: String): String = code.chunked(4).joinToString("-")
}
