package com.publabs.bigspender.sync

import android.content.SharedPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The last household the server confirmed for a user, kept on the phone. Membership normally
 * comes from Firestore listeners, which say nothing while the phone is offline; with this, a
 * launch without network starts as `HouseholdState.Active` straight away, so the sync session
 * exists and the engine pushes as soon as the network is back.
 *
 * Only id, members and creation time are kept. An invite code is not: it may have been replaced.
 */
interface HouseholdCache {
    fun load(uid: String): Household?
    fun save(uid: String, household: Household)
    fun clear(uid: String)

    /** Remembers nothing. */
    object Disabled : HouseholdCache {
        override fun load(uid: String): Household? = null
        override fun save(uid: String, household: Household) = Unit
        override fun clear(uid: String) = Unit
    }
}

class SharedPrefsHouseholdCache(private val prefs: SharedPreferences) : HouseholdCache {
    override fun load(uid: String): Household? = prefs.getString(key(uid), null)?.let(HouseholdCaching::decode)

    override fun save(uid: String, household: Household) {
        val encoded = HouseholdCaching.encode(household)
        if (prefs.getString(key(uid), null) != encoded) prefs.edit().putString(key(uid), encoded).apply()
    }

    override fun clear(uid: String) {
        if (prefs.contains(key(uid))) prefs.edit().remove(key(uid)).apply()
    }

    private fun key(uid: String) = "household/$uid"
}

object HouseholdCaching {

    fun encode(household: Household): String = buildJsonObject {
        put("id", household.id)
        put(
            "members",
            buildJsonArray {
                household.members.forEach { member ->
                    add(buildJsonObject { put("uid", member.uid); put("name", member.name) })
                }
            },
        )
        household.createdAt?.let { put("createdAt", it) }
    }.toString()

    /** Null for anything that is not a household written by [encode]. */
    fun decode(text: String): Household? = try {
        val json = Json.parseToJsonElement(text).jsonObject
        val id = json.string("id")?.takeIf { it.isNotEmpty() }
        val members = json.getValue("members").jsonArray.map { it.jsonObject }.mapNotNull { member ->
            member.string("uid")?.let { HouseholdMember(it, member.string("name").orEmpty()) }
        }
        if (id == null) null else Household(id, members, createdAt = (json["createdAt"] as? JsonPrimitive)?.longOrNull)
    } catch (e: Exception) {
        null
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    /**
     * [live] (what the server listeners report for [uid]) preceded by what the phone remembers:
     * the cached household as `Active`, or `Loading` when there is none. Every answer from the
     * server replaces the cache: `Active` is stored, `None` (left, removed) forgets it.
     *
     * [live] must only emit what the server said; an offline guess of `None` would wipe the cache.
     */
    fun startingFromCache(live: Flow<HouseholdState>, uid: String, cache: HouseholdCache): Flow<HouseholdState> = flow {
        emit(cache.load(uid)?.let { HouseholdState.Active(it) } ?: HouseholdState.Loading)
        live.collect { state ->
            when (state) {
                is HouseholdState.Active -> cache.save(uid, state.household)
                HouseholdState.None -> cache.clear(uid)
                else -> Unit
            }
            emit(state)
        }
    }
}
