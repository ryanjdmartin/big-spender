package com.publabs.bigspender.domain.search

/** Reads search text as an amount, so "45.67" finds the transaction of that amount as well as text. */
object AmountSearch {
    private val AMOUNT = Regex("""(\d+)(?:\.(\d{0,2}))?""")

    /**
     * The cents that [text] may mean, or null when it is not an amount. "45.67" is exact; "45" is
     * any amount of 45 dollars and "45.6" any from 45.60 to 45.69, so typing narrows the list.
     * A dollar sign, thousands commas and a leading sign are ignored (amounts are stored unsigned).
     */
    fun cents(text: String?): LongRange? {
        val cleaned = text.orEmpty().trim().removePrefix("-").removePrefix("+").replace("$", "").replace(",", "").trim()
        val match = AMOUNT.matchEntire(cleaned) ?: return null
        val dollars = match.groupValues[1].toLongOrNull()?.takeIf { it <= 1_000_000_000 } ?: return null
        val decimals = match.groupValues[2]
        val low = dollars * 100 + decimals.padEnd(2, '0').toLong()
        val high = dollars * 100 + decimals.padEnd(2, '9').toLong()
        return low..high
    }
}
