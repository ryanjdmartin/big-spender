package com.publabs.bigspender.domain.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HlcTest {

    @Test
    fun `string form round-trips`() {
        val hlc = Hlc(1_765_000_000_123, 42, "abc123")
        assertEquals(hlc, Hlc.parse(hlc.toString()))
        assertEquals("000001765000000123:00042:abc123", hlc.toString())
    }

    @Test
    fun `parseOrNull rejects malformed text`() {
        assertNull(Hlc.parseOrNull(""))
        assertNull(Hlc.parseOrNull("123"))
        assertNull(Hlc.parseOrNull("123:1"))
        assertNull(Hlc.parseOrNull("123:1:"))
        assertNull(Hlc.parseOrNull("x:1:node"))
        assertNull(Hlc.parseOrNull("1:1:a:b"))
    }

    @Test
    fun `ordering is wall then counter then node`() {
        val a = Hlc(100, 5, "b")
        assertTrue(a < Hlc(101, 0, "a"))
        assertTrue(a < Hlc(100, 6, "a"))
        assertTrue(a < Hlc(100, 5, "c"))
        assertEquals(0, a.compareTo(Hlc(100, 5, "b")))
    }

    @Test
    fun `string order matches compareTo`() {
        val values = listOf(
            Hlc(9, 0, "z"), Hlc(10, 0, "a"), Hlc(10, 2, "a"), Hlc(10, 10, "a"),
            Hlc(1_765_000_000_000, 0, "n1"), Hlc(1_765_000_000_000, 0, "n2"), Hlc(99_999_999_999_999, 99_999, "n"),
        )
        assertEquals(values.sorted().map { it.toString() }, values.map { it.toString() }.sorted())
    }

    @Test
    fun `now is strictly increasing when the wall clock stands still or goes back`() {
        var wall = 1_000L
        val clock = HlcClock("n1", { wall })
        val first = clock.now()
        val second = clock.now()
        wall = 500L
        val third = clock.now()
        wall = 2_000L
        val fourth = clock.now()

        assertEquals(Hlc(1_000, 0, "n1"), first)
        assertEquals(Hlc(1_000, 1, "n1"), second)
        assertEquals(Hlc(1_000, 2, "n1"), third)
        assertEquals(Hlc(2_000, 0, "n1"), fourth)
    }

    @Test
    fun `observe moves the clock past a remote timestamp from the future`() {
        val clock = HlcClock("local", { 1_000L })
        val remote = Hlc(5_000, 7, "remote")
        val observed = clock.observe(remote)
        assertTrue(observed > remote)
        assertEquals(Hlc(5_000, 8, "local"), observed)
        assertTrue(clock.now() > observed)
    }

    @Test
    fun `observe of an old remote timestamp still advances`() {
        var wall = 1_000L
        val clock = HlcClock("local", { wall })
        val before = clock.now()
        val observed = clock.observe(Hlc(10, 0, "remote"))
        assertTrue(observed > before)
        wall = 3_000L
        assertEquals(Hlc(3_000, 0, "local"), clock.observe(Hlc(2_000, 9, "remote")))
    }

    @Test
    fun `counter overflow rolls into the wall component`() {
        val clock = HlcClock("n", { 1_000L }, initial = Hlc(1_000, Hlc.MAX_COUNTER, "n"))
        assertEquals(Hlc(1_001, 0, "n"), clock.now())
    }

    @Test
    fun `initial timestamp is respected after restart with a slow wall clock`() {
        val clock = HlcClock("n", { 100L }, initial = Hlc(9_000, 3, "n"))
        assertEquals(Hlc(9_000, 4, "n"), clock.now())
    }
}
