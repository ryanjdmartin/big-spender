package com.publabs.bigspender.domain.sync

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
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
     * Builds an entity from JSON. Unknown keys are ignored and missing keys fall back to the
     * entity's defaults, so documents written by a newer or older app version still decode.
     */
    fun decode(json: JsonObject, dirty: Boolean = false): T =
        JSON.decodeFromJsonElement(serializer, JsonObject(json + (SyncMeta.DIRTY to JsonPrimitive(dirty))))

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
