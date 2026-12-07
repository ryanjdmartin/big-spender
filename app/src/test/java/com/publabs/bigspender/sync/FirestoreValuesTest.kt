package com.publabs.bigspender.sync

import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.domain.sync.SyncCodec
import java.time.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FirestoreValuesTest {

    private val codec = SyncCodec(Transaction.serializer())

    private val transaction = Transaction(
        id = "t1",
        accountId = "a1",
        date = LocalDate.parse("2026-02-14"),
        postedDate = null,
        amountCents = 12_345_678_901L,
        rawDescription = "FLOWER SHOP #12 \"ROSES\"",
        merchant = "Flower Shop",
        normalizedMerchant = "FLOWER SHOP",
        subcategoryId = "sub",
        categoryConfidence = 1.0f,
        note = null,
        excluded = true,
        updatedAt = 1_765_000_000_123L,
        fieldClocks = """{"note":"000001765000000000:00000:nodeA"}""",
    )

    @Test
    fun `row becomes plain Firestore values`() {
        val map = FirestoreValues.toMap(codec.encode(transaction))
        assertEquals(12_345_678_901L, map["amountCents"])
        assertEquals("2026-02-14", map["date"])
        assertEquals(true, map["excluded"])
        assertEquals(1.0, map["categoryConfidence"])
        assertEquals(1_765_000_000_123L, map["updatedAt"])
        assertEquals("""{"note":"000001765000000000:00000:nodeA"}""", map["fieldClocks"])
        assertTrue("null is stored explicitly", map.containsKey("note"))
        assertNull(map["note"])
        assertTrue("dirty never leaves the phone", !map.containsKey("dirty"))
    }

    @Test
    fun `round trip gives back the same document and entity`() {
        val json = codec.encode(transaction)
        val back = FirestoreValues.toJson(FirestoreValues.toMap(json))
        assertEquals(json, back)
        assertEquals(transaction.copy(dirty = false), codec.decode(back))
    }

    @Test
    fun `fractional floats survive as written`() {
        val row = transaction.copy(categoryConfidence = 0.1f + 0.2f)
        val back = FirestoreValues.toJson(FirestoreValues.toMap(codec.encode(row)))
        assertEquals(codec.encode(row), back)
        assertEquals(row.categoryConfidence, codec.decode(back).categoryConfidence)
    }

    @Test
    fun `values as the Firestore SDK returns them`() {
        val fromSdk = mapOf(
            "long" to 5L,
            "int" to 7,
            "double" to 2.5,
            "wholeDouble" to 3.0,
            "text" to "12",
            "flag" to false,
            "nothing" to null,
            "list" to listOf(1L, "a", null),
            "map" to mapOf("k" to 1.5),
        )
        val json = FirestoreValues.toJson(fromSdk)
        assertEquals(JsonPrimitive(5L), json["long"])
        assertEquals(JsonPrimitive(7L), json["int"])
        assertEquals(JsonPrimitive(2.5), json["double"])
        assertEquals("3.0", json.getValue("wholeDouble").toString())
        assertTrue((json["text"] as JsonPrimitive).isString)
        assertEquals(JsonPrimitive(false), json["flag"])
        assertEquals(JsonNull, json["nothing"])
        assertEquals("""[1,"a",null]""", json.getValue("list").toString())
        assertEquals(JsonPrimitive(1.5), json.getValue("map").jsonObject["k"])
        // and back again without drift
        assertEquals(json, FirestoreValues.toJson(FirestoreValues.toMap(json)))
    }

    @Test
    fun `number text maps to Long or Double`() {
        val json = Json.parseToJsonElement("""{"a":1,"b":-2,"c":1.0,"d":1.5E-5,"e":"1"}""") as JsonObject
        val map = FirestoreValues.toMap(json)
        assertEquals(1L, map["a"])
        assertEquals(-2L, map["b"])
        assertEquals(1.0, map["c"])
        assertEquals(1.5E-5, map["d"])
        assertEquals("1", map["e"])
    }
}
