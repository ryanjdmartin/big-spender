package com.publabs.bigspender.domain.etransfer

import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.Direction
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Invented people and amounts. */
class EtransferMatcherTest {
    private fun row(id: String, description: String, cents: Long, date: String, direction: Direction = Direction.EXPENSE, key: String = "") =
        Transaction(
            id = id, accountId = "td", date = LocalDate.parse(date), amountCents = cents, direction = direction,
            rawDescription = description, merchant = description, normalizedMerchant = key,
        )

    private fun sent(person: String, cents: Long, date: String, memo: String? = null) =
        EtransferEntry(LocalDate.parse(date), cents, Direction.EXPENSE, person, memo)

    @Test
    fun `matches on direction, exact amount and a nearby date`() {
        val rows = listOf(
            row("a", "SEND E-TFR ***AbC", 4_500, "2026-03-03"),
            row("b", "E-TRANSFER ***xYz", 4_500, "2026-03-02", Direction.INCOME),
            row("c", "SEND E-TFR ***QrS", 12_000, "2026-03-10"),
            row("shop", "EXAMPLE GROCER", 4_500, "2026-03-02"),
        )
        val matches = EtransferMatcher.match(
            listOf(
                sent("Sam Example", 4_500, "2026-03-02"),
                EtransferEntry(LocalDate.parse("2026-03-02"), 4_500, Direction.INCOME, "Pat Sample"),
                sent("Lee Invented", 12_000, "2026-03-20"),
            ),
            rows,
        )
        assertEquals(listOf("a", "b", null), matches.map { it.transaction?.id })
        assertTrue(matches.none { it.uncertain })
    }

    @Test
    fun `two transfers of one amount take the nearest rows and are flagged when the dates cannot tell them apart`() {
        val rows = listOf(row("a", "SEND E-TFR ***111", 5_000, "2026-03-02"), row("b", "SEND E-TFR ***222", 5_000, "2026-03-05"))
        val apart = EtransferMatcher.match(listOf(sent("Sam Example", 5_000, "2026-03-05"), sent("Pat Sample", 5_000, "2026-03-02")), rows)
        assertEquals(listOf("b", "a"), apart.map { it.transaction?.id })
        assertFalse(apart.first().uncertain)

        val sameDay = listOf(row("a", "SEND E-TFR ***111", 5_000, "2026-03-02"), row("b", "SEND E-TFR ***222", 5_000, "2026-03-02"))
        val tied = EtransferMatcher.match(listOf(sent("Sam Example", 5_000, "2026-03-02"), sent("Pat Sample", 5_000, "2026-03-02")), sameDay)
        assertEquals(setOf("a", "b"), tied.mapNotNull { it.transaction?.id }.toSet())
        assertTrue(tied.first().uncertain)
        // The same person twice is no doubt at all.
        val same = EtransferMatcher.match(listOf(sent("Sam Example", 5_000, "2026-03-02"), sent("Sam Example", 5_000, "2026-03-02")), sameDay)
        assertTrue(same.none { it.uncertain })
    }

    @Test
    fun `a row already named for the person is kept for that person`() {
        val label = EtransferMatcher.label(sent("Pat Sample", 5_000, "2026-03-02"))
        assertEquals("E-transfer to Pat Sample", label.display)
        val rows = listOf(
            row("a", "SEND E-TFR ***111", 5_000, "2026-03-02"),
            row("b", "SEND E-TFR ***222", 5_000, "2026-03-02", key = label.key),
        )
        val matches = EtransferMatcher.match(listOf(sent("Sam Example", 5_000, "2026-03-02"), sent("Pat Sample", 5_000, "2026-03-02")), rows)
        assertEquals(listOf("a", "b"), matches.map { it.transaction?.id })
        assertEquals(listOf(false, true), matches.map { it.alreadyLabelled })
        assertNull(EtransferMatcher.match(listOf(sent("Sam Example", 5_100, "2026-03-02")), rows).single().transaction)
    }
}
