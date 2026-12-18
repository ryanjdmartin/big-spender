package com.publabs.bigspender.domain.notification

import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.Institution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Invented wordings: no real bank alert texts were available when these parsers were written. */
class NotificationParserTest {

    private fun parse(text: String, title: String = "Example Bank") = NotificationParsers.generic.parse(title, text)

    private fun assertParsed(text: String, cents: Long, direction: Direction, merchant: String?, title: String = "Example Bank") {
        val parsed = parse(text, title)
        assertNotNull("not parsed: $text", parsed)
        assertEquals(text, cents, parsed!!.amountCents)
        assertEquals(text, direction, parsed.direction)
        assertEquals(text, merchant, parsed.merchant)
    }

    @Test
    fun `purchase alerts`() {
        assertParsed("A purchase of $45.67 was made at FARM BOY #36 on your card ending in 1234", 4_567, Direction.EXPENSE, "FARM BOY #36")
        assertParsed("Purchase of $12.50 at TIM HORTONS #1234.", 1_250, Direction.EXPENSE, "TIM HORTONS #1234")
        assertParsed("You spent $8.25 at Corner Cafe with your Visa ending 4321", 825, Direction.EXPENSE, "Corner Cafe")
        assertParsed("$103.40 was charged at EXAMPLE GAS BAR on Mar 3", 10_340, Direction.EXPENSE, "EXAMPLE GAS BAR")
        assertParsed("A transaction of CA$19.99 was made at AMAZON.CA using your credit card.", 1_999, Direction.EXPENSE, "AMAZON.CA")
        assertParsed("Pre-authorized payment of $80.00 to CITY HYDRO has been processed", 8_000, Direction.EXPENSE, "CITY HYDRO")
        assertParsed("Purchase: $23.10 - BOOK SHOP", 2_310, Direction.EXPENSE, "BOOK SHOP")
    }

    @Test
    fun `amounts with thousands separators, no cents and odd spacing`() {
        assertParsed("A purchase of $1,234.56 was made at EXAMPLE FURNITURE", 123_456, Direction.EXPENSE, "EXAMPLE FURNITURE")
        assertParsed("You spent $20 at Bakery", 2_000, Direction.EXPENSE, "Bakery")
        assertParsed("A purchase of $ 7.5 was made at KIOSK", 750, Direction.EXPENSE, "KIOSK")
    }

    @Test
    fun `withdrawals`() {
        assertParsed("A withdrawal of $200.00 was made at ATM MAIN ST on your account ending 9876", 20_000, Direction.EXPENSE, "ATM MAIN ST")
        assertParsed("$60.00 was withdrawn from your chequing account", 6_000, Direction.EXPENSE, null)
    }

    @Test
    fun `deposits, credits and refunds are income`() {
        assertParsed("A deposit of $2,500.00 from EXAMPLE CORP was made to your account", 250_000, Direction.INCOME, "EXAMPLE CORP")
        assertParsed("A refund of $20.00 from EXAMPLE OUTFITTERS was credited to your credit card", 2_000, Direction.INCOME, "EXAMPLE OUTFITTERS")
        assertParsed("$75.00 was deposited to your account ending in 9876.", 7_500, Direction.INCOME, null)
        assertParsed("You received $50.00 from JANE DOE.", 5_000, Direction.INCOME, "JANE DOE")
        assertParsed("You've received an e-Transfer of $40.00 from Sam Example", 4_000, Direction.INCOME, "Sam Example")
        assertParsed("A credit of $15.00 was applied to your credit card", 1_500, Direction.INCOME, null)
    }

    @Test
    fun `the title can carry the wording`() {
        assertParsed("$31.20 at EXAMPLE GROCER #12", 3_120, Direction.EXPENSE, "EXAMPLE GROCER #12", title = "Purchase alert")
        assertParsed("$31.20 from EXAMPLE OUTFITTERS", 3_120, Direction.INCOME, "EXAMPLE OUTFITTERS", title = "Refund received")
    }

    @Test
    fun `last four digits are picked up`() {
        assertEquals("1234", parse("A purchase of $45.67 was made at FARM BOY #36 on your card ending in 1234")?.last4)
        assertEquals("4321", parse("You spent $8.25 at Corner Cafe (card ****4321)")?.last4)
        assertNull(parse("You spent $8.25 at Corner Cafe")?.last4)
    }

    @Test
    fun `one-time codes are never transactions`() {
        assertNull(parse("Your verification code is 482913. Do not share it with anyone."))
        assertNull(parse("Use one-time passcode 113355 to approve a purchase of $45.67 at FARM BOY"))
        assertNull(parse("Security code: 991122 for your transaction of $10.00"))
    }

    @Test
    fun `balance, statement, due-date and marketing alerts are ignored`() {
        assertNull(parse("Your account balance is below $100.00."))
        assertNull(parse("Your available credit is now $2,340.11"))
        assertNull(parse("Your statement is ready. Minimum payment of $10.00 is due Apr 2."))
        assertNull(parse("Your credit card payment of $250.00 is due in 3 days"))
        assertNull(parse("Limited time offer: earn $300 cash back when you apply today!"))
        assertNull(parse("You're pre-approved for a credit limit increase to $10,000"))
        assertNull(parse("New sign-in to your account from a new device"))
        assertNull(parse("Good morning! Here is your weekly summary."))
    }

    @Test
    fun `declined attempts moved no money`() {
        assertNull(parse("A purchase of $45.67 at FARM BOY #36 was declined."))
        assertNull(parse("Your transaction of $12.00 at KIOSK was not approved"))
    }

    @Test
    fun `text without an amount or without a direction is not parsed`() {
        assertNull(parse("A purchase was made at FARM BOY #36"))
        assertNull(parse("$45.67 FARM BOY #36"))
        assertNull(parse("", title = ""))
    }

    @Test
    fun `every institution falls back to the generic wordings`() {
        for (institution in Institution.values()) {
            val parsed = NotificationParsers.parse(institution, "Alert", "A purchase of $45.67 was made at FARM BOY #36 on your card ending in 1234")
            assertEquals(4_567L, parsed?.amountCents)
            assertEquals("FARM BOY #36", parsed?.merchant)
        }
        assertEquals(4_567L, NotificationParsers.parse(null, "Alert", "You spent $45.67 at FARM BOY")?.amountCents)
    }

    @Test
    fun `institution patterns are tried before the generic ones`() {
        val own = NotificationPattern.of("example-bank", Direction.EXPENSE, "^Txn {amount} // {merchant}")
        val parser = PatternNotificationParser(listOf(own) + PatternNotificationParser.GENERIC_PATTERNS)
        val parsed = parser.parse("Example Bank", "Txn $9.99 // STREAMING CO")!!
        assertEquals("example-bank", parsed.matchedBy)
        assertEquals(999L, parsed.amountCents)
        assertEquals("STREAMING CO", parsed.merchant)
    }

    @Test
    fun `CIBC card alert with no verb is a purchase`() {
        val parsed = NotificationParsers.parse(Institution.CIBC, "", "CIBC Dividend Visa Card, 1234 PAYPAL * ABCD1234 $35.12")!!
        assertEquals(3512L, parsed.amountCents)
        assertEquals(Direction.EXPENSE, parsed.direction)
        assertEquals("PAYPAL * ABCD1234", parsed.merchant)
        assertEquals("1234", parsed.last4)
        assertEquals("cibc-card-purchase", parsed.matchedBy)

        val big = NotificationParsers.parse(Institution.CIBC, "", "CIBC Dividend Visa Card, 1234 FARM BOY #36 $1,204.50")!!
        assertEquals(120450L, big.amountCents)
        assertEquals("FARM BOY #36", big.merchant)

        // A refund or released hold: the same line ending in "credit".
        val released = NotificationParsers.parse(Institution.CIBC, "", "CIBC Dividend Visa Card, 1234 SOME GAS BAR $250.00 credit")!!
        assertEquals(25000L, released.amountCents)
        assertEquals(Direction.INCOME, released.direction)
        assertEquals("SOME GAS BAR", released.merchant)
        assertEquals("1234", released.last4)
        assertEquals("cibc-card-credit", released.matchedBy)

        val credit = NotificationParsers.parse(Institution.CIBC, "", "CIBC Dividend Visa Card, 1234 SOME SHOP -$20.00")!!
        assertEquals(Direction.INCOME, credit.direction)
        assertEquals("SOME SHOP", credit.merchant)
    }
}
