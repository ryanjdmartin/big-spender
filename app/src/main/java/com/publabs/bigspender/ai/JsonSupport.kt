package com.publabs.bigspender.ai

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.time.LocalDate
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/* Small helpers shared by the Claude features: lenient JSON reads, JSON Schema building, money. */

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
internal fun JsonObject.num(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
internal fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
internal fun JsonObject.arr(key: String): JsonArray = this[key] as? JsonArray ?: JsonArray(emptyList())
internal fun JsonObject.objects(key: String): List<JsonObject> = arr(key).filterIsInstance<JsonObject>()
internal fun JsonObject.strings(key: String): List<String> =
    arr(key).mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }

/**
 * JSON Schema for structured outputs (`output_config.format`). The API requires every object to
 * list all its properties as required and to forbid additional ones, and has no numeric or string
 * length constraints, so optional values are expressed with [nullable].
 */
internal object Schema {
    fun obj(vararg properties: Pair<String, JsonObject>): JsonObject = buildJsonObject {
        put("type", "object")
        put("properties", JsonObject(properties.toMap()))
        put("required", buildJsonArray { properties.forEach { add(it.first) } })
        put("additionalProperties", false)
    }

    fun string(description: String? = null): JsonObject = primitive("string", description)
    fun boolean(description: String? = null): JsonObject = primitive("boolean", description)
    fun number(description: String? = null): JsonObject = primitive("number", description)
    fun integer(description: String? = null): JsonObject = primitive("integer", description)

    fun enumOf(description: String?, vararg values: String): JsonObject = buildJsonObject {
        put("type", "string")
        put("enum", buildJsonArray { values.forEach { add(it) } })
        if (description != null) put("description", description)
    }

    fun array(items: JsonObject, description: String? = null): JsonObject = buildJsonObject {
        put("type", "array")
        put("items", items)
        if (description != null) put("description", description)
    }

    fun nullable(inner: JsonObject): JsonObject = buildJsonObject {
        put("anyOf", buildJsonArray { add(inner); add(buildJsonObject { put("type", "null") }) })
    }

    private fun primitive(type: String, description: String?): JsonObject = buildJsonObject {
        put("type", type)
        if (description != null) put("description", description)
    }
}

internal object Money {
    /** 123456 -> "$1,234.56"; negative values get a leading minus. */
    fun format(cents: Long): String = NumberFormat.getCurrencyInstance(Locale.CANADA).format(BigDecimal(cents).movePointLeft(2))

    /**
     * Exact cents from an amount as printed: "1,234.56", "$45", "12.5", "(3.00)", "45.67 CR", "-8.10".
     * The sign is dropped (direction is carried separately). Null when it is not a plain amount or
     * has more than two decimals.
     */
    fun parseCents(printed: String?): Long? {
        if (printed == null) return null
        val cleaned = printed.replace(Regex("(?i)\\b(cad|cr|dr)\\b"), "")
            .filterNot { it == '$' || it == ',' || it.isWhitespace() || it == '(' || it == ')' || it == '+' || it == '-' || it == '−' }
        if (!cleaned.matches(Regex("\\d+(\\.\\d{1,2})?|\\.\\d{1,2}"))) return null
        return runCatching {
            BigDecimal(cleaned).setScale(2, RoundingMode.UNNECESSARY).movePointRight(2).longValueExact()
        }.getOrNull()
    }
}

internal fun parseIsoDate(text: String?): LocalDate? = text?.trim()?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

/**
 * Splits [total] across [weights] in whole cents, in proportion, with the parts adding up to
 * [total] exactly (largest-remainder method; ties go to the earlier part). Weights must not be
 * negative; when they are all zero the whole amount goes to the first part.
 */
internal fun allocateProportionally(total: Long, weights: List<Long>): List<Long> {
    if (weights.isEmpty()) return emptyList()
    require(weights.all { it >= 0 }) { "Negative weight" }
    val weightSum = weights.sum()
    if (weightSum == 0L) return weights.indices.map { if (it == 0) total else 0L }
    val sign = if (total < 0) -1 else 1
    val magnitude = BigDecimal(total).abs()
    val exact = weights.map { magnitude.multiply(BigDecimal(it)).divide(BigDecimal(weightSum), 12, RoundingMode.DOWN) }
    val floors = exact.map { it.setScale(0, RoundingMode.DOWN).longValueExact() }
    var leftover = magnitude.longValueExact() - floors.sum()
    val result = floors.toMutableList()
    val byRemainder = weights.indices.sortedWith(
        compareByDescending<Int> { exact[it].subtract(BigDecimal(floors[it])) }.thenBy { it },
    )
    for (index in byRemainder) {
        if (leftover <= 0) break
        result[index] += 1
        leftover--
    }
    return result.map { it * sign }
}
