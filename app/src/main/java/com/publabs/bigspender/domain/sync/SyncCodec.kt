package com.publabs.bigspender.domain.sync

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Converts a synced entity to and from a flat JSON object. Entities are `@Serializable`, so the
 * same code handles every table: repositories use it to find which fields a write changed, and the
 * sync engine uses it as the wire format (one Firestore document per row, one key per property).
 */
class SyncCodec<T : SyncedEntity>(val serializer: KSerializer<T>) {

    /** The whole row as JSON, including id, updatedAt, deleted and fieldClocks, but never `dirty`. */
    fun encode(entity: T): JsonObject =
        JsonObject(JSON.encodeToJsonElement(serializer, entity).let { it as JsonObject } - SyncMeta.DIRTY)

    /** Only the mergeable data fields (everything except id, updatedAt, fieldClocks, dirty). */
    fun dataFields(entity: T): Map<String, JsonElement> = dataFields(encode(entity))

    fun dataFields(json: JsonObject): Map<String, JsonElement> = json.filterKeys { it !in SyncMeta.NON_DATA_FIELDS }

    /**
     * Builds an entity from JSON. Unknown keys are ignored, missing keys fall back to the entity's
     * defaults and unknown enum constants are replaced (see [withKnownEnums]), so documents written
     * by a newer or older app version still decode.
     */
    fun decode(json: JsonObject, dirty: Boolean = false): T =
        JSON.decodeFromJsonElement(serializer, JsonObject(withKnownEnums(json) + (SyncMeta.DIRTY to JsonPrimitive(dirty))))

    /**
     * An enum constant this build does not know (written by a newer build) must not make the whole
     * row undecodable, or the row would never arrive on this phone. Such a value falls back to the
     * property's default, else to null for a nullable property, else to the enum's `OTHER` constant
     * or, failing that, its first one.
     */
    private fun withKnownEnums(json: JsonObject): Map<String, JsonElement> {
        val descriptor = serializer.descriptor
        var fixed: MutableMap<String, JsonElement>? = null
        for (i in 0 until descriptor.elementsCount) {
            val element = descriptor.getElementDescriptor(i)
            if (element.kind != SerialKind.ENUM) continue
            val name = descriptor.getElementName(i)
            val value = json[name] as? JsonPrimitive ?: continue
            if (value is JsonNull) continue
            val constants = (0 until element.elementsCount).map(element::getElementName)
            if (value.isString && value.content in constants) continue
            val target = fixed ?: json.toMutableMap().also { fixed = it }
            when {
                descriptor.isElementOptional(i) -> target.remove(name)
                element.isNullable -> target[name] = JsonNull
                else -> target[name] = JsonPrimitive(constants.firstOrNull { it == "OTHER" } ?: constants.first())
            }
        }
        return fixed ?: json
    }

    /** Rebuilds an entity from merged data fields plus the bookkeeping columns. */
    fun assemble(
        id: String,
        fields: Map<String, JsonElement>,
        clocks: Map<String, Hlc>,
        updatedAt: Long,
        dirty: Boolean,
    ): T = decode(
        JsonObject(
            fields + mapOf(
                SyncMeta.ID to JsonPrimitive(id),
                SyncMeta.UPDATED_AT to JsonPrimitive(updatedAt),
                SyncMeta.FIELD_CLOCKS to JsonPrimitive(FieldClocks.toJson(clocks)),
            ),
        ),
        dirty,
    )

    companion object {
        val JSON: Json = Json {
            encodeDefaults = true
            explicitNulls = true
            ignoreUnknownKeys = true
        }
    }
}
