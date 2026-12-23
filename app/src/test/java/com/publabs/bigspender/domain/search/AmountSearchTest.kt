package com.publabs.bigspender.domain.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AmountSearchTest {
    @Test
    fun `search text that is an amount is read as cents`() {
        assertEquals(4567L..4567L, AmountSearch.cents("45.67"))
        assertEquals(4500L..4599L, AmountSearch.cents("45"))
        assertEquals(4560L..4569L, AmountSearch.cents(" 45.6 "))
        assertEquals(4500L..4599L, AmountSearch.cents("45."))
        assertEquals(123456L..123456L, AmountSearch.cents("-$1,234.56"))
        assertNull(AmountSearch.cents("7 eleven"))
        assertNull(AmountSearch.cents("45.678"))
        assertNull(AmountSearch.cents(""))
        assertNull(AmountSearch.cents(null))
    }
}
