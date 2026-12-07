package com.publabs.bigspender.data.model

import java.time.LocalDate
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json

/** ISO-8601 (`2026-03-14`) string form, the same text Room stores, so dates sort as strings. */
object LocalDateSerializer : KSerializer<LocalDate> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("LocalDate", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: LocalDate) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): LocalDate = LocalDate.parse(decoder.decodeString())
}

/** Helpers for the small JSON-in-a-column values (e.g. `ReconciliationLink.transactionIds`). */
object JsonLists {
    private val serializer = ListSerializer(String.serializer())

    fun encode(values: List<String>): String = Json.encodeToString(serializer, values)

    fun decode(json: String?): List<String> =
        if (json.isNullOrBlank()) emptyList() else runCatching { Json.decodeFromString(serializer, json) }.getOrDefault(emptyList())
}
