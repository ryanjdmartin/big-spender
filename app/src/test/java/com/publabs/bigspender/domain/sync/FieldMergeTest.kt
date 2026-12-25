package com.publabs.bigspender.domain.sync

import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.model.AccountType
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.SourceType
import java.time.LocalDate
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FieldMergeTest {

    private fun t(wall: Long, node: String = "a") = Hlc(wall, 0, node)
    private fun s(value: String): JsonElement = JsonPrimitive(value)

    @Test
    fun `edits to different fields on two phones both survive`() {
        val result = mergeFields(
            localFields = mapOf("note" to s("local note"), "merchant" to s("Old")),
            localClocks = mapOf("note" to t(200), "merchant" to t(100)),
            remoteFields = mapOf("note" to s(""), "merchant" to s("New")),
            remoteClocks = mapOf("note" to t(100), "merchant" to t(300, "b")),
        )
        assertEquals(s("local note"), result.fields["note"])
        assertEquals(s("New"), result.fields["merchant"])
        assertEquals(t(200), result.clocks["note"])
        assertEquals(t(300, "b"), result.clocks["merchant"])
        assertTrue(result.localChanged)
        assertTrue(result.remoteNeedsUpdate)
        assertEquals(t(300, "b"), result.maxClock)
    }

    @Test
    fun `identical rows need nothing`() {
        val fields = mapOf("a" to s("1"), "b" to JsonNull)
        val clocks = mapOf("a" to t(5))
        val result = mergeFields(fields, clocks, fields, clocks)
        assertFalse(result.localChanged)
        assertFalse(result.remoteNeedsUpdate)
        assertEquals(fields, result.fields)
    }

    @Test
    fun `remote newer everywhere replaces local without a push`() {
        val result = mergeFields(
            mapOf("a" to s("old")), mapOf("a" to t(1)),
            mapOf("a" to s("new")), mapOf("a" to t(2)),
        )
        assertEquals(s("new"), result.fields["a"])
        assertTrue(result.localChanged)
        assertFalse(result.remoteNeedsUpdate)
    }

    @Test
    fun `local newer everywhere keeps local and asks for a push`() {
        val result = mergeFields(
            mapOf("a" to s("mine")), mapOf("a" to t(9)),
            mapOf("a" to s("theirs")), mapOf("a" to t(2)),
        )
        assertEquals(s("mine"), result.fields["a"])
        assertFalse(result.localChanged)
        assertTrue(result.remoteNeedsUpdate)
    }

    @Test
    fun `a clock beats no clock in either direction`() {
        val remoteWins = mergeFields(
            mapOf("a" to s("seed")), emptyMap(),
            mapOf("a" to s("edited")), mapOf("a" to t(1)),
        )
        assertEquals(s("edited"), remoteWins.fields["a"])
        assertTrue(remoteWins.localChanged)
        assertFalse(remoteWins.remoteNeedsUpdate)

        val localWins = mergeFields(
            mapOf("a" to s("edited")), mapOf("a" to t(1)),
            mapOf("a" to s("seed")), emptyMap(),
        )
        assertEquals(s("edited"), localWins.fields["a"])
        assertFalse(localWins.localChanged)
        assertTrue(localWins.remoteNeedsUpdate)
    }

    @Test
    fun `unclocked seed rows from two phones merge silently`() {
        val fields = mapOf("name" to s("Food"), "sortOrder" to JsonPrimitive(0))
        val result = mergeFields(fields, emptyMap(), fields, emptyMap())
        assertFalse(result.localChanged)
        assertFalse(result.remoteNeedsUpdate)
        assertNull(result.maxClock)
    }

    @Test
    fun `same wall time is broken by counter then node id`() {
        val result = mergeFields(
            mapOf("a" to s("from-a")), mapOf("a" to Hlc(100, 0, "a")),
            mapOf("a" to s("from-b")), mapOf("a" to Hlc(100, 0, "b")),
        )
        assertEquals(s("from-b"), result.fields["a"])
    }

    @Test
    fun `merge is symmetric - both phones converge on the same row`() {
        val aFields = mapOf("x" to s("ax"), "y" to s("ay"), "deleted" to JsonPrimitive(false))
        val aClocks = mapOf("x" to t(10, "a"), "y" to t(40, "a"))
        val bFields = mapOf("x" to s("bx"), "y" to s("by"), "deleted" to JsonPrimitive(true))
        val bClocks = mapOf("x" to t(20, "b"), "y" to t(30, "b"), "deleted" to t(50, "b"))

        val onA = mergeFields(aFields, aClocks, bFields, bClocks)
        val onB = mergeFields(bFields, bClocks, aFields, aClocks)
        assertEquals(onA.fields, onB.fields)
        assertEquals(onA.clocks, onB.clocks)
        assertEquals(JsonPrimitive(true), onA.fields["deleted"])
        assertEquals(s("bx"), onA.fields["x"])
        assertEquals(s("ay"), onA.fields["y"])
    }

    @Test
    fun `field unknown to one side is adopted or kept`() {
        val adopted = mergeFields(
            mapOf("a" to s("1")), emptyMap(),
            mapOf("a" to s("1"), "newField" to s("x")), mapOf("newField" to t(3)),
        )
        assertEquals(s("x"), adopted.fields["newField"])
        assertTrue(adopted.localChanged)

        val keptUnedited = mergeFields(
            mapOf("a" to s("1"), "newField" to s("default")), emptyMap(),
            mapOf("a" to s("1")), emptyMap(),
        )
        assertEquals(s("default"), keptUnedited.fields["newField"])
        assertFalse(keptUnedited.remoteNeedsUpdate)

        val keptEdited = mergeFields(
            mapOf("a" to s("1"), "newField" to s("edited")), mapOf("newField" to t(4)),
            mapOf("a" to s("1")), emptyMap(),
        )
        assertTrue(keptEdited.remoteNeedsUpdate)
    }

    @Test
    fun `field clocks JSON round-trips and tolerates junk`() {
        val clocks = mapOf("b" to t(2), "a" to t(1))
        val json = FieldClocks.toJson(clocks)
        assertEquals(clocks, FieldClocks.parse(json))
        assertEquals("{}", FieldClocks.toJson(emptyMap()))
        assertTrue(FieldClocks.parse("{}").isEmpty())
        assertTrue(FieldClocks.parse(null).isEmpty())
        assertTrue(FieldClocks.parse("not json").isEmpty())
        assertEquals(mapOf("ok" to t(1)), FieldClocks.parse("""{"ok":"${t(1)}","bad":"nope","num":3}"""))
    }

    @Test
    fun `stamp only touches changed fields`() {
        val before = FieldClocks.toJson(mapOf("a" to t(1), "b" to t(1)))
        val after = FieldClocks.parse(FieldClocks.stamp(before, setOf("b", "c"), t(9)))
        assertEquals(mapOf("a" to t(1), "b" to t(9), "c" to t(9)), after)
        assertEquals(before, FieldClocks.stamp(before, emptySet(), t(9)))
        assertEquals(t(9), FieldClocks.max(FieldClocks.toJson(after)))
    }

    @Test
    fun `changedFields compares values`() {
        val old = mapOf("a" to s("1"), "b" to JsonNull)
        assertEquals(setOf("b"), FieldClocks.changedFields(old, mapOf("a" to s("1"), "b" to s("x"))))
        assertEquals(setOf("a", "b"), FieldClocks.changedFields(null, old))
        assertTrue(FieldClocks.changedFields(old, old).isEmpty())
    }

    // ---- settings kept together in one field -------------------------------------------------------

    private class Row(val fields: Map<String, JsonElement>, val clocks: Map<String, Hlc>)

    private fun extras(vararg entries: Pair<String, String>) =
        mapOf("extras" to s(JsonObject(entries.associate { (key, value) -> key to s(value) }).toString()))

    private fun Row.write(at: Hlc, vararg entries: Pair<String, String>): Row =
        stampWrite(fields, clocks, extras(*entries)) { at }!!.let { Row(it.fields, it.clocks) }

    /** The merge, which must come out the same on both phones. */
    private fun merged(x: Row, y: Row): Row {
        val one = mergeFields(x.fields, x.clocks, y.fields, y.clocks)
        val two = mergeFields(y.fields, y.clocks, x.fields, x.clocks)
        assertEquals(one.fields, two.fields)
        assertEquals(one.clocks, two.clocks)
        return Row(one.fields, one.clocks)
    }

    private val unset = Row(extras(), emptyMap())

    @Test
    fun `settings in one object that two phones change at once all survive`() {
        val shared = unset.write(t(1), "token" to "T1")
        val a = shared.write(t(2, "a"), "token" to "T1", "layout" to "A")
        val b = shared.write(t(3, "b"), "token" to "T2")

        val both = merged(a, b)
        assertEquals(extras("layout" to "A", "token" to "T2"), both.fields)
        assertEquals(mapOf("extras" to t(3, "b"), "extras.layout" to t(2, "a"), "extras.token" to t(3, "b")), both.clocks)
        assertTrue(mergeFields(a.fields, a.clocks, b.fields, b.clocks).run { localChanged && remoteNeedsUpdate })
        // Merging again changes nothing, so the phones do not keep sending it back and forth.
        assertFalse(mergeFields(both.fields, both.clocks, both.fields, both.clocks).run { localChanged || remoteNeedsUpdate })
    }

    @Test
    fun `a setting that was taken out stays out until it is set again`() {
        val shared = unset.write(t(1), "token" to "T1", "layout" to "A")
        val without = shared.write(t(5), "layout" to "A")
        assertEquals(extras("layout" to "A"), merged(without, shared).fields)
        assertEquals(extras("layout" to "A"), merged(without, shared.write(t(4, "b"), "token" to "T4", "layout" to "A")).fields)
        val again = shared.write(t(6, "b"), "token" to "T6", "layout" to "A")
        assertEquals(extras("layout" to "A", "token" to "T6"), merged(without, again).fields)
    }

    @Test
    fun `an object an older build wrote as one value is as new as that write`() {
        // It never heard of clocks for single settings...
        val old = Row(extras("token" to "T5"), mapOf("extras" to t(5)))
        val new = unset.write(t(4, "b"), "token" to "T4").write(t(6, "b"), "token" to "T4", "layout" to "B")
        assertEquals(extras("layout" to "B", "token" to "T5"), merged(old, new).fields)
        // ... or carried them along without keeping them up. What is missing, it took out.
        val shared = unset.write(t(2), "token" to "T2", "layout" to "A")
        val later = Row(extras("token" to "T5"), shared.clocks + ("extras" to t(5)))
        assertEquals(extras("token" to "T5"), merged(later, shared).fields)
    }

    @Test
    fun `the clock an older build gave an empty object does not go back and forth`() {
        val old = Row(extras(), mapOf("extras" to t(5)))
        val new = unset.write(t(4, "b"), "token" to "T4")
        val both = merged(old, new)
        assertEquals(extras("token" to "T4"), both.fields)
        // The older build compares only this clock. Were it older than its own, it would send its row again.
        assertEquals(t(5), both.clocks["extras"])
        assertFalse(mergeFields(both.fields, both.clocks, both.fields, both.clocks).run { localChanged || remoteNeedsUpdate })
    }

    @Test
    fun `a write that changes nothing is none, and one over nothing stamps every field`() {
        val row = unset.write(t(1), "token" to "T1")
        assertNull(stampWrite(row.fields, row.clocks, extras("token" to "T1")) { error("no clock needed") })
        val first = stampWrite(null, emptyMap(), mapOf("a" to s("1"), "b" to JsonNull)) { t(7) }!!
        assertEquals(mapOf("a" to t(7), "b" to t(7)), first.clocks)
        assertEquals(t(7), first.stamp)
    }

    @Test
    fun `codec round-trips an entity and separates data fields from bookkeeping`() {
        val codec = SyncCodec(Transaction.serializer())
        val tx = Transaction(
            id = "t1",
            accountId = "acct",
            date = LocalDate.of(2026, 3, 14),
            amountCents = 1234,
            direction = Direction.INCOME,
            rawDescription = "EXAMPLE SHOP #12",
            categoryConfidence = 0.5f,
            updatedAt = 77,
            fieldClocks = FieldClocks.toJson(mapOf("note" to t(5))),
            dirty = true,
        )
        val json = codec.encode(tx)
        assertFalse("dirty" in json)
        assertEquals(JsonPrimitive("2026-03-14"), json["date"])
        assertEquals(JsonPrimitive("INCOME"), json["direction"])
        assertEquals(JsonNull, json["note"])

        val fields = codec.dataFields(tx)
        assertFalse(fields.keys.any { it in SyncMeta.NON_DATA_FIELDS })
        assertTrue("deleted" in fields)

        assertEquals(tx.copy(dirty = false), codec.decode(json))
        assertEquals(tx, codec.assemble("t1", fields, FieldClocks.parse(tx.fieldClocks), 77, dirty = true))
    }

    @Test
    fun `codec ignores unknown keys and defaults missing ones`() {
        val codec = SyncCodec(Transaction.serializer())
        val json = kotlinx.serialization.json.JsonObject(
            mapOf("id" to s("t2"), "amountCents" to JsonPrimitive(5), "fromTheFuture" to s("?")),
        )
        val decoded = codec.decode(json)
        assertEquals("t2", decoded.id)
        assertEquals(5L, decoded.amountCents)
        assertEquals(Direction.EXPENSE, decoded.direction)
        assertFalse(decoded.dirty)
    }

    @Test
    fun `an enum value this build does not know falls back instead of losing the row`() {
        val codec = SyncCodec(Transaction.serializer())
        val written = codec.encode(
            Transaction(id = "t3", accountId = "acct", date = LocalDate.of(2026, 3, 14), amountCents = 999, rawDescription = "EXAMPLE SHOP",
                sourceType = SourceType.CSV, categorySource = CategorySource.RULE),
        )
        // As a newer build would have written it: a source type and a direction that do not exist here.
        val fromTheFuture = kotlinx.serialization.json.JsonObject(
            written + mapOf("sourceType" to s("CARRIER_PIGEON"), "direction" to s("TRANSFER"), "categorySource" to JsonPrimitive(7)),
        )
        val decoded = codec.decode(fromTheFuture)
        assertEquals("t3", decoded.id)
        assertEquals(999L, decoded.amountCents)
        assertEquals("EXAMPLE SHOP", decoded.rawDescription)
        // Each falls back to the property's default; everything else is kept.
        assertEquals(Transaction().sourceType, decoded.sourceType)
        assertEquals(Transaction().direction, decoded.direction)
        assertEquals(Transaction().categorySource, decoded.categorySource)
        // Known values are untouched.
        assertEquals(SourceType.CSV, codec.decode(written).sourceType)
        assertEquals(CategorySource.RULE, codec.decode(written).categorySource)

        val accounts = SyncCodec(Account.serializer())
        val account = accounts.decode(
            kotlinx.serialization.json.JsonObject(accounts.encode(Account(id = "a1", name = "Somewhere")) + ("type" to s("LINE_OF_CREDIT"))),
        )
        assertEquals("Somewhere", account.name)
        assertEquals(AccountType.OTHER, account.type)
    }
}
