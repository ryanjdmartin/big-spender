package com.publabs.bigspender.domain.ingest

import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.entity.StagedTransaction
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.AccountType
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.Institution
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DuplicateDetectionTest {

    private var seq = 0

    private fun item(
        description: String,
        cents: Long,
        date: String,
        account: String? = "visa",
        direction: Direction = Direction.EXPENSE,
        posted: String? = null,
        key: String = "k${seq++}",
    ) = DedupeItem(key, account, LocalDate.parse(date), posted?.let(LocalDate::parse), cents, direction, description)

    private fun isDuplicate(a: DedupeItem, b: DedupeItem) = DuplicateScorer.score(a, b) >= DuplicateScorer.DUPLICATE_THRESHOLD

    @Test
    fun `same account, amount and merchant within the date window is a duplicate`() {
        val stored = item("EXAMPLE GROCER #12 GUELPH ON", 4_210, "2026-03-02")
        assertTrue(isDuplicate(item("EXAMPLE GROCER #12 GUELPH ON", 4_210, "2026-03-02"), stored))
        // A statement shows the posted date a few days later, and a shorter descriptor.
        assertTrue(isDuplicate(item("EXAMPLE GROCER", 4_210, "2026-03-05"), stored))
        assertTrue(isDuplicate(item("Example Grocer #12", 4_210, "2026-03-07"), stored))
        assertFalse(isDuplicate(item("EXAMPLE GROCER #12", 4_210, "2026-03-08"), stored))
    }

    @Test
    fun `account, amount, direction and description must all agree`() {
        val stored = item("EXAMPLE GROCER #12", 4_210, "2026-03-02")
        assertEquals(0f, DuplicateScorer.score(item("EXAMPLE GROCER #12", 4_210, "2026-03-02", account = "mc"), stored))
        assertEquals(0f, DuplicateScorer.score(item("EXAMPLE GROCER #12", 4_211, "2026-03-02"), stored))
        assertEquals(0f, DuplicateScorer.score(item("EXAMPLE GROCER #12", 4_210, "2026-03-02", direction = Direction.INCOME), stored))
        assertEquals(0f, DuplicateScorer.score(item("EXAMPLE GROCER #12", 4_210, "2026-03-02", account = null), stored))
        // Same day and amount at a different merchant is a different purchase.
        assertFalse(isDuplicate(item("CORNER HARDWARE", 4_210, "2026-03-02"), stored))
    }

    @Test
    fun `posted dates count when comparing dates`() {
        val stored = item("EXAMPLE GROCER", 4_210, "2026-03-01", posted = "2026-03-09")
        val candidate = item("EXAMPLE GROCER", 4_210, "2026-03-10")
        assertEquals(1, DuplicateScorer.daysApart(candidate, stored))
        assertTrue(isDuplicate(candidate, stored))
    }

    @Test
    fun `truncated descriptors still look alike`() {
        val a = item("SHOPPERS DRUG MA", 1_999, "2026-03-02")
        val b = item("SHOPPERS DRUG MART #1234 GUELPH ON", 1_999, "2026-03-02")
        assertTrue(DuplicateScorer.descriptionSimilarity(a, b) >= 0.8f)
        assertEquals(0f, DuplicateScorer.descriptionSimilarity(a, item("PETRO CANADA", 1_999, "2026-03-02")))
    }

    @Test
    fun `three identical charges against two stored leaves exactly one new`() {
        // Legitimate repeats: the same insurer charge three times on one date.
        val document = List(3) { item("EXAMPLE INSURANCE CO", 8_450, "2026-03-15") }
        val stored = List(2) { item("EXAMPLE INSURANCE CO", 8_450, "2026-03-15") }
        val matches = DuplicateMatcher.matchOneToOne(document, stored)
        assertEquals(2, matches.size)
        assertEquals(2, matches.values.map { it.matchedKey }.distinct().size)
        assertEquals(1, document.count { it.key !in matches })
        // Nothing stored: nothing is a duplicate, however alike the rows are to each other.
        assertTrue(DuplicateMatcher.matchOneToOne(document, emptyList()).isEmpty())
    }

    @Test
    fun `each stored row is claimed by its best candidate`() {
        val stored = listOf(item("CORNER CAFE", 450, "2026-03-03", key = "s1"))
        val far = item("CORNER CAFE", 450, "2026-03-06", key = "far")
        val near = item("CORNER CAFE", 450, "2026-03-03", key = "near")
        val matches = DuplicateMatcher.matchOneToOne(listOf(far, near), stored)
        assertEquals(setOf("near"), matches.keys)
    }

    @Test
    fun `overlapping screenshots dedupe cleanly and keep real repeats`() {
        // Screenshot A shows rows 1-4, screenshot B rows 3-6 of the same list. Rows 3 and 4 are two
        // coffees on the same day, both visible in both screenshots.
        fun coffee() = item("CORNER CAFE", 450, "2026-03-03")
        val a = listOf(item("EXAMPLE GROCER", 4_210, "2026-03-01"), item("PETRO STATION", 6_000, "2026-03-02"), coffee(), coffee())
        val b = listOf(coffee(), coffee(), item("BOOK SHOP", 2_500, "2026-03-04"), item("EXAMPLE GROCER", 3_100, "2026-03-05"))
        val repeats = DuplicateMatcher.acrossDocuments(listOf(a, b))
        assertEquals(setOf(b[0].key, b[1].key), repeats.keys)
        assertEquals(setOf(a[2].key, a[3].key), repeats.values.map { it.matchedKey }.toSet())

        // B shows one more coffee than A did: the extra one is new.
        val b2 = listOf(coffee(), coffee(), coffee())
        assertEquals(2, DuplicateMatcher.acrossDocuments(listOf(a, b2)).size)

        // Three screenshots: C overlaps B, not A.
        val c = listOf(item("BOOK SHOP", 2_500, "2026-03-04"), item("EXAMPLE GROCER", 3_100, "2026-03-05"), item("BAKERY", 900, "2026-03-06"))
        val three = DuplicateMatcher.acrossDocuments(listOf(a, b, c))
        assertEquals(setOf(b[0].key, b[1].key, c[0].key, c[1].key), three.keys)
    }

    @Test
    fun `a statement row merges with its notification capture`() {
        val provisional = item("FARM STAND #36", 4_567, "2026-03-02")
        val statement = item("FARM STAND #36 GUELPH ON", 4_567, "2026-03-04")
        assertTrue(ProvisionalMatcher.score(statement, provisional) >= ProvisionalMatcher.MERGE_THRESHOLD)
        // Exact amount two days apart under an unrecognisable name: only a possible match.
        val renamed = ProvisionalMatcher.score(item("9876543 CANADA INC", 4_567, "2026-03-03"), provisional)
        assertTrue(renamed > 0f && renamed < ProvisionalMatcher.MERGE_THRESHOLD)
        assertEquals(0f, ProvisionalMatcher.score(item("9876543 CANADA INC", 4_567, "2026-03-06"), provisional))
        assertEquals(0f, ProvisionalMatcher.score(item("FARM STAND #36", 4_567, "2026-03-04", account = "mc"), provisional))
    }

    @Test
    fun `tips and pre-authorisations are possible matches, never automatic merges`() {
        val preAuth = item("BISTRO EXAMPLE", 5_000, "2026-03-02")
        val withTip = ProvisionalMatcher.score(item("BISTRO EXAMPLE GUELPH ON", 5_900, "2026-03-03"), preAuth)
        assertTrue(withTip > 0f && withTip < ProvisionalMatcher.MERGE_THRESHOLD)
        val gasPreAuth = item("PETRO STATION", 12_500, "2026-03-02")
        assertTrue(ProvisionalMatcher.score(item("PETRO STATION", 9_600, "2026-03-02"), gasPreAuth) > 0f)
        // More than 25% apart, more than 3 days apart, or another merchant: unrelated.
        assertEquals(0f, ProvisionalMatcher.score(item("BISTRO EXAMPLE", 7_000, "2026-03-03"), preAuth))
        assertEquals(0f, ProvisionalMatcher.score(item("BISTRO EXAMPLE", 5_900, "2026-03-06"), preAuth))
        assertEquals(0f, ProvisionalMatcher.score(item("OTHER PLACE", 5_900, "2026-03-03"), preAuth))
    }

    @Test
    fun `staged match kinds decode from the duplicate columns`() {
        fun staged(dupOf: String?, score: Float?) = StagedTransaction(
            batchId = "b", date = LocalDate.parse("2026-03-02"), amountCents = 100, direction = Direction.EXPENSE,
            rawDescription = "X", duplicateOfTransactionId = dupOf, duplicateScore = score,
        )
        val settled = Transaction(id = "t1")
        val pending = Transaction(id = "t2", provisional = true)
        assertEquals(StagedMatchKind.NEW, StagedMatch.kindOf(staged(null, null), null))
        assertEquals(StagedMatchKind.IN_BATCH_DUPLICATE, StagedMatch.kindOf(staged(null, 0.9f), null))
        assertEquals(StagedMatchKind.DUPLICATE, StagedMatch.kindOf(staged("t1", 0.9f), settled))
        assertEquals(StagedMatchKind.PROVISIONAL_MERGE, StagedMatch.kindOf(staged("t2", 0.8f), pending))
        assertEquals(StagedMatchKind.POSSIBLE_PROVISIONAL_MATCH, StagedMatch.kindOf(staged("t2", 0.3f), pending))
        assertEquals(StagedMatchKind.PROVISIONAL_MERGE, StagedMatch.kindOf(staged("t2", ProvisionalMatcher.CONFIRMED_SCORE), pending))
        // The matched transaction was deleted meanwhile.
        assertEquals(StagedMatchKind.NEW, StagedMatch.kindOf(staged("t1", 0.9f), null))
        assertFalse(StagedMatch.defaultInclude(StagedMatchKind.DUPLICATE))
        assertTrue(StagedMatch.defaultInclude(StagedMatchKind.POSSIBLE_PROVISIONAL_MATCH))
    }

    private val accounts = listOf(
        Account(id = "visa", name = "CIBC Visa", institution = Institution.CIBC, type = AccountType.CREDIT_CARD, last4 = "1234"),
        Account(id = "mc", name = "BMO Mastercard", institution = Institution.BMO, type = AccountType.CREDIT_CARD),
        Account(id = "td", name = "TD Chequing", institution = Institution.TD, type = AccountType.CHEQUING),
        Account(id = "scotia", name = "Scotiabank Chequing", institution = Institution.SCOTIABANK, type = AccountType.CHEQUING),
    )

    @Test
    fun `account hints resolve by last four digits, institution, type and name`() {
        fun resolve(hint: String?) = AccountResolver.resolve(hint, accounts)?.id
        assertEquals("visa", resolve("Card ending 1234"))
        assertEquals("visa", resolve("CIBC Visa"))
        assertEquals("visa", resolve("Visa"))
        assertEquals("mc", resolve("BMO Mastercard ending in 9911"))
        assertEquals("mc", resolve("bmo mc"))
        assertEquals("td", resolve("TD Canada Trust chequing account"))
        assertEquals("scotia", resolve("Scotia everyday chequing"))
    }

    @Test
    fun `ambiguous or unknown hints are left for the user`() {
        fun resolve(hint: String?) = AccountResolver.resolve(hint, accounts)?.id
        assertNull(resolve(null))
        assertNull(resolve("  "))
        assertNull(resolve("chequing"))
        assertNull(resolve("credit card"))
        assertNull(resolve("RBC Visa"))
        assertNull(resolve("statement of account 12345"))
        // An archived account is never picked.
        assertNull(AccountResolver.resolve("CIBC Visa", accounts.map { if (it.id == "visa") it.copy(archived = true) else it }))
    }
}
