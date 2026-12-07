package com.publabs.bigspender.domain.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Result of merging one row's local and remote versions field by field. */
data class MergeResult(
    /** Winning value of every data field. */
    val fields: Map<String, JsonElement>,
    /** Winning clock of every field that has one. */
    val clocks: Map<String, Hlc>,
    /** True when at least one local value was replaced (the local row must be rewritten). */
    val localChanged: Boolean,
    /** True when local holds at least one value newer than remote (the row must be pushed). */
    val remoteNeedsUpdate: Boolean,
) {
    /** Newest clock in the merged row, or null when no field has ever been stamped. */
    val maxClock: Hlc? get() = clocks.values.maxOrNull()
}

/**
 * Per-field last-writer-wins merge.
 *
 * For each field the side with the greater [Hlc] wins; a missing clock is older than any clock.
 * When neither side has a clock, or the clocks are equal, the local value is kept and nothing is
 * flagged (this is the case for seed rows that two phones created independently with identical
 * deterministic ids and values). A field one side does not know about (older app version) is kept
 * from the side that has it.
 */
fun mergeFields(
    localFields: Map<String, JsonElement>,
    localClocks: Map<String, Hlc>,
    remoteFields: Map<String, JsonElement>,
    remoteClocks: Map<String, Hlc>,
): MergeResult {
    val fields = LinkedHashMap<String, JsonElement>()
    val clocks = LinkedHashMap<String, Hlc>()
    var localChanged = false
    var remoteNeedsUpdate = false

    val names = LinkedHashSet<String>().apply {
        addAll(localFields.keys)
        addAll(remoteFields.keys)
    }
    for (name in names) {
        val lc = localClocks[name]
        val rc = remoteClocks[name]
        val local = localFields[name]
        val remote = remoteFields[name]
        when {
            local == null && remote != null -> {
                // Field this side has never stored: adopt it.
                fields[name] = remote
                rc?.let { clocks[name] = it }
                localChanged = true
            }
            remote == null && local != null -> {
                // Remote document predates this field; only push it if it was actually edited here.
                fields[name] = local
                lc?.let { clocks[name] = it }
                if (lc != null) remoteNeedsUpdate = true
            }
            local != null && remote != null -> {
                val order = when {
                    lc == null && rc == null -> 0
                    lc == null -> -1
                    rc == null -> 1
                    else -> lc.compareTo(rc)
                }
                if (order < 0) {
                    fields[name] = remote
                    clocks[name] = rc!!
                    localChanged = true
                } else {
                    fields[name] = local
                    lc?.let { clocks[name] = it }
                    if (order > 0) remoteNeedsUpdate = true
                }
            }
        }
    }
    return MergeResult(fields, clocks, localChanged, remoteNeedsUpdate)
}

/** Convenience overload working on the JSON `fieldClocks` strings stored on the rows. */
fun mergeFields(
    localFields: Map<String, JsonElement>,
    localClocksJson: String,
    remoteFields: Map<String, JsonElement>,
    remoteClocksJson: String,
): MergeResult = mergeFields(
    localFields,
    FieldClocks.parse(localClocksJson),
    remoteFields,
    FieldClocks.parse(remoteClocksJson),
)

/** (De)serialisation and stamping helpers for the `fieldClocks` JSON column. */
object FieldClocks {
    const val EMPTY = "{}"

    fun parse(json: String?): Map<String, Hlc> {
        if (json.isNullOrBlank() || json == EMPTY) return emptyMap()
        val obj = try {
            Json.parseToJsonElement(json).jsonObject
        } catch (e: Exception) {
            return emptyMap()
        }
        val out = LinkedHashMap<String, Hlc>(obj.size)
        for ((name, value) in obj) {
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
            Hlc.parseOrNull(text)?.let { out[name] = it }
        }
        return out
    }

    fun toJson(clocks: Map<String, Hlc>): String {
        if (clocks.isEmpty()) return EMPTY
        return JsonObject(clocks.toSortedMap().mapValues { JsonPrimitive(it.value.toString()) }).toString()
    }

    /** Names of the data fields whose value differs between [old] and [new] (all of them when [old] is null). */
    fun changedFields(old: Map<String, JsonElement>?, new: Map<String, JsonElement>): Set<String> =
        if (old == null) new.keys.toSet() else new.filterTo(LinkedHashMap()) { (k, v) -> old[k] != v }.keys

    /** [existingJson] with every name in [changed] stamped with [stamp]. */
    fun stamp(existingJson: String?, changed: Set<String>, stamp: Hlc): String {
        if (changed.isEmpty()) return existingJson ?: EMPTY
        val clocks = LinkedHashMap(parse(existingJson))
        for (name in changed) clocks[name] = stamp
        return toJson(clocks)
    }

    fun max(json: String?): Hlc? = parse(json).values.maxOrNull()
}
