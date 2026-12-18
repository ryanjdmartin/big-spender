package com.publabs.bigspender.domain.categorize

import org.junit.Assert.assertEquals
import org.junit.Test

class MerchantNormalizerTest {

    private fun check(raw: String, display: String, key: String) {
        assertEquals("for '$raw'", NormalizedMerchant(display, key), MerchantNormalizer.normalize(raw))
    }

    @Test
    fun `store number and everything after it is dropped`() {
        check("BULK BARN #497 GUELPH GUELPH ON", "Bulk Barn", "bulk barn")
        check("FARM BOY #36 GUELPH ON", "Farm Boy", "farm boy")
        check("EXAMPLE DONUTS #1234", "Example Donuts", "example donuts")
        check("mortgage payment #5467252", "Mortgage Payment", "mortgage payment")
    }

    @Test
    fun `city and province suffix is dropped`() {
        check("MANULIFE INDIVIDUAL HE TORONTO ON", "Manulife Individual He", "manulife individual he")
        check("EXAMPLE HARDWARE GUELPH GUELPH ON", "Example Hardware", "example hardware")
        check("EXAMPLE BAKERY NORTH YORK ON", "Example Bakery", "example bakery")
        check("EXAMPLE CAFE VANCOUVER BC", "Example Cafe", "example cafe")
    }

    @Test
    fun `province-looking words are left alone when not upper case or too short`() {
        check("Carry on luggage co", "Carry on luggage co", "carry on luggage co")
        check("HAMILTON ON", "Hamilton On", "hamilton on")
    }

    @Test
    fun `amazon marketplace order suffixes collapse to one merchant`() {
        check("AMZN Mktp CA*BB49U8SB1", "Amzn Mktp", "amzn mktp")
        check("Amzn Mktp Cabb49U8Sb1", "Amzn Mktp", "amzn mktp")
        check("AMZN MKTP CA*ZZ11YY22X", "Amzn Mktp", "amzn mktp")
    }

    @Test
    fun `processor prefixes are stripped`() {
        check("SP FRESH BOX MARKET", "Fresh Box Market", "fresh box market")
        check("SQ *JOE'S COFFEE", "Joe's Coffee", "joes coffee")
        // Only a code after the processor: it is the processor's name for the merchant, so it stays.
        check("PAYPAL * ABCD1234", "PayPal ABCD1234", "paypal abcd1234")
        check("PAYPAL *abcd1234", "PayPal ABCD1234", "paypal abcd1234")
        check("SQ *X9Y8Z7", "Square X9Y8Z7", "square x9y8z7")
        check("PAYPAL *EXAMPLESHOP", "Exampleshop", "exampleshop")
        check("SQ*CORNER STAND", "Corner Stand", "corner stand")
        check("TST* EXAMPLE DINER", "Example Diner", "example diner")
    }

    @Test
    fun `asterisk references are removed`() {
        check("E-TRANSFER ***UGk", "E-Transfer", "e transfer")
        check("SEND E-TFR ***gjY", "Send E-Tfr", "send e tfr")
        check("EXAMPLE.COM*AB12CD34", "Example.com", "example com")
    }

    @Test
    fun `bank suffixes and reference codes are removed`() {
        check("Enbridge Gas BPY", "Enbridge Gas", "enbridge gas")
        check("INMOBI INC. PAY", "Inmobi Inc.", "inmobi inc")
        check("BMO MC Z7J2Q5", "BMO MC", "bmo mc")
        check("APPLE PAY", "Apple Pay", "apple pay")
    }

    @Test
    fun `generic payment prefix is removed`() {
        check("miscellaneous payment guelph hydro", "Guelph Hydro", "guelph hydro")
    }

    @Test
    fun `punctuation survives in the display name but not the key`() {
        check("CITY OF GUELPH- TAX", "City Of Guelph- Tax", "city of guelph tax")
        check("M&M FOOD MARKET", "M&M Food Market", "m&m food market")
    }

    @Test
    fun `mixed-case names keep their casing and whitespace is collapsed`() {
        check("  Royal City   Brewing  ", "Royal City Brewing", "royal city brewing")
    }

    @Test
    fun `degenerate input`() {
        check("", "", "")
        check("   ", "", "")
        check("#123", "#123", "123")
        check("***abc", "***Abc", "abc")
    }

    @Test
    fun `same merchant at different stores gets the same key`() {
        val keys = listOf(
            "FARM BOY #36 GUELPH ON",
            "FARM BOY #12 KITCHENER ON",
            "Farm Boy",
        ).map { MerchantNormalizer.normalize(it).key }.toSet()
        assertEquals(setOf("farm boy"), keys)
    }

    @Test
    fun `keyOf normalises a typed name`() {
        assertEquals("len s yarn", MerchantNormalizer.keyOf("Len S  Yarn"))
        assertEquals("lens", MerchantNormalizer.keyOf("Len's"))
    }
}
