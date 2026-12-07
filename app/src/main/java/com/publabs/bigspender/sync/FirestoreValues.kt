package com.publabs.bigspender.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * Converts between the JSON wire form of a row (`SyncCodec.encode`) and the plain Java values
 * Firestore stores (`Map<String, Any?>`, `Long`, `Double`, `Boolean`, `String`, `List`, null).
 * Pure Kotlin, no Firebase types, so it is unit-tested on the JVM.
 *
 * - Whole numbers travel as `Long`, everything else as `Double`. Firestore keeps the two apart
 *   and returns them the same way, so `amountCents` stays an integer and a `Float` confidence of
 *   `1.0` stays `1.0`.
 * - `LocalDate` fields and `fieldClocks` are already strings in the wire form and stay strings.
 * - JSON null is stored as an explicit Firestore null (not a missing field), so a field that was
 *   cleared is distinguishable from a field an older app version never wrote.
 */
object FirestoreValues {

    fun toMap(json: JsonObject): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>(json.size)
        for ((key, value) in json) out[key] = toValue(value)
        return out
    }

    fun toValue(element: JsonElement): Any? = when (element) {
        is JsonNull -> null
        is JsonObject -> toMap(element)
        is JsonArray -> element.map(::toValue)
        is JsonPrimitive -> when {
            element.isString -> element.content
            element.booleanOrNull != null -> element.booleanOrNull
            else -> number(element.content)
        }
    }

    fun toJson(map: Map<String, Any?>): JsonObject {
        val out = LinkedHashMap<String, JsonElement>(map.size)
        for ((key, value) in map) out[key] = toElement(value)
        return JsonObject(out)
    }

    fun toElement(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is String -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Long -> JsonPrimitive(value)
        is Int -> JsonPrimitive(value.toLong())
        is Short -> JsonPrimitive(value.toLong())
        is Byte -> JsonPrimitive(value.toLong())
        is Double -> double(value)
        is Float -> double(value.toString().toDouble())
        is Map<*, *> -> {
            val out = LinkedHashMap<String, JsonElement>(value.size)
            for ((k, v) in value) out[k.toString()] = toElement(v)
            JsonObject(out)
        }
        is Iterable<*> -> JsonArray(value.map(::toElement))
        // Timestamps, references, blobs: the app never writes them into a row document.
        else -> JsonPrimitive(value.toString())
    }

    private fun number(text: String): Any {
        val integral = text.none { it == '.' || it == 'e' || it == 'E' }
        if (integral) text.toLongOrNull()?.let { return it }
        return text.toDouble()
    }

    /** NaN and infinities are not valid JSON numbers; they cannot come from an entity anyway. */
    private fun double(value: Double): JsonElement =
        if (value.isNaN() || value.isInfinite()) JsonNull else JsonPrimitive(value)
}
