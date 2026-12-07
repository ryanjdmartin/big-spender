package com.publabs.bigspender.domain

import com.publabs.bigspender.ai.ReconciliationAdvice
import com.publabs.bigspender.data.entity.ExclusionRule
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.DetectedBy
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkStatus
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.data.model.MappingSource
import com.publabs.bigspender.domain.exclude.ExclusionRunResult
import com.publabs.bigspender.domain.reconcile.ReconciliationConfig
import com.publabs.bigspender.domain.sync.FieldClocks
import com.publabs.bigspender.domain.report.DateRange
import com.publabs.bigspender.domain.report.EntryKind
import com.publabs.bigspender.domain.report.Summary
import com.publabs.bigspender.testutil.FakeAdvisor
import com.publabs.bigspender.testutil.FakeCategorizer
import com.publabs.bigspender.testutil.TestApp
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Categorisation, exclusion, reconciliation and report services on the in-memory database. Invented data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DomainServicesTest {

    private lateinit var t: TestApp
    private val march = DateRange.ofMonth(YearMonth.of(2026, 3))
    private val from = LocalDate.parse("2026-03-01")
    private val to = LocalDate.parse("2026-03-31")

    @Before
    fun setUp() {
        t = TestApp()
    }

    @After
    fun tearDown() = t.close()

    private suspend fun summary(range: DateRange = march): Summary = t.app.reports.load(range).summary()

    // ---- categorisation ----------------------------------------------------------------------

    @Test
    fun `categorise everything uses the index, then rules, then AI above the threshold`() = runBlocking<Unit> {
        t.app.merchantMappings.learn("corner cafe", t.restaurant, MappingSource.MANUAL)
        val byIndex = t.put("CORNER CAFE #2", 450, "2026-03-03")
        val byRule = t.put("FARM BOY #36 GUELPH ON", 4_567, "2026-03-02")
        val sure1 = t.put("SURE THING SHOP #1", 3_000, "2026-03-04")
        val sure2 = t.put("SURE THING SHOP #2", 3_100, "2026-03-05")
        val vague = t.put("VAGUE VENDOR", 1_200, "2026-03-06")
        val unknown = t.put("TOTALLY UNKNOWN", 900, "2026-03-07")
        val manual = t.put("FARM BOY #36", 2_000, "2026-03-08")
        t.app.transactions.setCategory(manual.id, t.treats, CategorySource.MANUAL, learn = false)

        val ai = FakeCategorizer(
            mapOf(
                "sure thing shop" to (t.clothing to 0.85f),
                "vague vendor" to (t.restaurant to 0.3f),
                "totally unknown" to ("not-an-offered-subcategory" to 0.99f),
            ),
        )
        t.useAi(categorizer = ai)
        val result = t.app.categorization.categorizeAll()

        assertEquals(6, result.examined)
        assertEquals(1, result.byIndex)
        assertEquals(1, result.byRule)
        assertEquals(2, result.byAi)
        assertEquals(2, result.stillUncategorized)
        assertTrue(result.aiUsed)
        assertNull(result.aiError)
        // Only what the index and rules could not place was sent, one item per merchant.
        assertEquals(setOf("sure thing shop", "vague vendor", "totally unknown"), ai.asked.map { it.normalizedMerchant }.toSet())
        assertEquals("CIBC Visa", ai.asked.first().accountName)

        suspend fun get(id: String) = t.app.transactions.get(id)!!
        assertEquals(CategorySource.INDEX, get(byIndex.id).categorySource)
        assertEquals(t.restaurant, get(byIndex.id).subcategoryId)
        assertEquals(CategorySource.RULE, get(byRule.id).categorySource)
        assertEquals(t.grocery, get(byRule.id).subcategoryId)
        for (id in listOf(sure1.id, sure2.id)) {
            assertEquals(CategorySource.AI, get(id).categorySource)
            assertEquals(t.clothing, get(id).subcategoryId)
            assertEquals(0.85f, get(id).categoryConfidence)
        }
        // Below the threshold: left uncategorised, but the suggestion is reported.
        assertNull(get(vague.id).subcategoryId)
        val low = result.lowConfidence.single()
        assertEquals(listOf(vague.id), low.itemIds)
        assertEquals(t.restaurant, low.subcategoryId)
        assertEquals(0.3f, low.confidence)
        // An answer outside the offered list is ignored.
        assertNull(get(unknown.id).subcategoryId)
        // A manual choice is never overwritten, even though a rule matches.
        assertEquals(t.treats, get(manual.id).subcategoryId)
        assertEquals(CategorySource.MANUAL, get(manual.id).categorySource)

        // AI answers are cached in the index, marked AI; the low one is not.
        val cached = t.app.merchantMappings.lookup("sure thing shop")!!
        assertEquals(MappingSource.AI, cached.source)
        assertEquals(0.85f, cached.confidence)
        assertNull(t.app.merchantMappings.lookup("vague vendor"))
        assertEquals(1, t.app.merchantMappings.lookup("corner cafe")!!.hitCount)

        // The cache answers the next one without asking again.
        val later = t.put("SURE THING SHOP #7", 800, "2026-03-20")
        ai.asked.clear()
        val second = t.app.categorization.categorizeAll(useAi = false)
        assertEquals(3, second.examined)
        assertEquals(CategorySource.AI, get(later.id).categorySource)
        assertTrue(ai.asked.isEmpty())
        assertFalse(second.aiUsed)
    }

    @Test
    fun `AI not being configured or failing leaves the offline results in place`() = runBlocking<Unit> {
        val byRule = t.put("FARM BOY #36", 4_567, "2026-03-02")
        t.put("TOTALLY UNKNOWN", 900, "2026-03-07")
        val quiet = t.app.categorization.categorizeAll()
        assertEquals(1, quiet.byRule)
        assertEquals(1, quiet.stillUncategorized)
        assertFalse(quiet.aiUsed)
        assertNull(quiet.aiError)
        assertEquals(t.grocery, t.app.transactions.get(byRule.id)!!.subcategoryId)

        t.useAi(categorizer = FakeCategorizer(emptyMap()).apply { failWith = RuntimeException("Rate limited") })
        val failed = t.app.categorization.categorizeAll()
        assertEquals("Rate limited", failed.aiError)
        assertEquals(1, failed.stillUncategorized)
    }

    @Test
    fun `a manual category spreads to the merchant's other uncategorised rows only`() = runBlocking<Unit> {
        val picked = t.put("NEW PLACE #1", 1_000, "2026-03-01")
        val open = t.put("NEW PLACE #2 GUELPH ON", 1_500, "2026-03-02")
        val alreadyManual = t.put("NEW PLACE #3", 2_000, "2026-03-03")
        t.app.transactions.setCategory(alreadyManual.id, t.treats, CategorySource.MANUAL, learn = false)
        val otherMerchant = t.put("ANOTHER PLACE", 2_000, "2026-03-03")

        val result = t.app.categorization.setManualCategory(picked.id, t.restaurant)!!
        assertEquals(CategorySource.MANUAL, result.transaction.categorySource)
        assertEquals(listOf(open.id), result.alsoCategorized.map { it.id })
        assertEquals(CategorySource.INDEX, t.app.transactions.get(open.id)!!.categorySource)
        assertEquals(t.restaurant, t.app.transactions.get(open.id)!!.subcategoryId)
        assertEquals(t.treats, t.app.transactions.get(alreadyManual.id)!!.subcategoryId)
        assertNull(t.app.transactions.get(otherMerchant.id)!!.subcategoryId)
        assertEquals(MappingSource.MANUAL, t.app.merchantMappings.lookup("new place")!!.source)

        // A learned (manual) mapping outranks a rule for later rows: Farm Boy is taught to be Treats.
        val farm = t.put("FARM BOY #36", 500, "2026-03-04")
        t.app.categorization.setManualCategory(farm.id, t.treats, applyToSameMerchant = false)
        val nextFarm = t.put("FARM BOY #36", 700, "2026-03-05")
        t.app.categorization.categorizeAll(useAi = false)
        assertEquals(t.treats, t.app.transactions.get(nextFarm.id)!!.subcategoryId)
        assertEquals(CategorySource.INDEX, t.app.transactions.get(nextFarm.id)!!.categorySource)

        assertNull(t.app.categorization.setManualCategory("missing", t.treats))
    }

    // ---- exclusions --------------------------------------------------------------------------

    @Test
    fun `a manual re-include sticks through rule runs until the user hands it back to the rules`() = runBlocking<Unit> {
        val fee1 = t.put("MONTHLY ACCOUNT FEE", 1_695, "2026-02-28", t.td)
        val fee2 = t.put("MONTHLY ACCOUNT FEE", 1_695, "2026-03-31", t.td)
        val rule = t.app.exclusions.proposeFor(fee1.id)!!.rule
        assertEquals(2, t.app.exclusions.saveRule(rule).excluded)

        // The user wants the March fee in the totals after all.
        val back = t.app.exclusions.setManuallyExcluded(fee2.id, false)!!
        assertFalse(back.excluded)
        assertNull(back.excludedByRuleId)
        assertTrue(back.exclusionOverridden)

        // No rule run excludes it again: a plain re-run, an edit of the rule, off and on, a second rule.
        assertEquals(ExclusionRunResult(0, 0), t.app.exclusions.reapplyAll())
        t.app.exclusions.saveRule(rule.copy(note = "edited"))
        t.app.exclusions.setRuleEnabled(rule.id, false)
        t.app.exclusions.setRuleEnabled(rule.id, true)
        t.app.exclusions.saveRule(ExclusionRule(pattern = "account fee"))
        assertFalse(t.app.transactions.get(fee2.id)!!.excluded)
        assertTrue(t.app.transactions.get(fee1.id)!!.excluded)
        assertEquals(1_695, summary().expenseCents)
        // It is not offered as a match of a new rule either.
        assertTrue(t.app.exclusions.preview(ExclusionRule(pattern = "monthly")).none { it.id == fee2.id })

        // Excluding it by hand is still possible and clears the override.
        val out = t.app.exclusions.setManuallyExcluded(fee2.id, true)!!
        assertTrue(out.excluded)
        assertFalse(out.exclusionOverridden)
        // Re-including a hand-excluded row that a live rule matches records the override too.
        assertTrue(t.app.exclusions.setManuallyExcluded(fee2.id, false)!!.exclusionOverridden)
        assertEquals(ExclusionRunResult(0, 0), t.app.exclusions.reapplyAll())

        // "Follow the rules again" hands it back: the matching rule excludes it at once.
        val followed = t.app.exclusions.followRules(fee2.id)!!
        assertTrue(followed.excluded)
        assertFalse(followed.exclusionOverridden)
        assertNotNull(followed.excludedByRuleId)

        // A row no rule matches gets no override from a plain undo of a manual exclusion.
        val grocer = t.put("EXAMPLE GROCER", 4_210, "2026-03-02")
        t.app.exclusions.setManuallyExcluded(grocer.id, true)
        assertFalse(t.app.exclusions.setManuallyExcluded(grocer.id, false)!!.exclusionOverridden)
        assertEquals(1, t.app.exclusions.saveRule(ExclusionRule(pattern = "example grocer")).excluded)
    }

    @Test
    fun `the exclusion override travels in the sync document and merges like any field`() = runBlocking<Unit> {
        val row = t.put("MONTHLY ACCOUNT FEE", 1_695, "2026-03-31", t.td)
        val codec = t.app.transactions.codec
        // A document from before the field existed decodes with the default.
        val old = JsonObject(codec.encode(row) - "exclusionOverridden")
        assertFalse(codec.decode(old).exclusionOverridden)

        val overridden = t.app.transactions.setExcluded(row.id, false, overrideRules = true)!!
        val wire = codec.encode(overridden)
        assertEquals(JsonPrimitive(true), wire["exclusionOverridden"])
        assertTrue(codec.decode(wire).exclusionOverridden)
        assertTrue("exclusionOverridden" in FieldClocks.parse(overridden.fieldClocks))

        // The old document (no such field, older clocks) does not undo the override when it arrives.
        val merged = t.app.transactions.applyRemoteJson(old)
        assertTrue(merged.merged.exclusionOverridden)
        assertTrue(merged.remoteNeedsUpdate)
    }

    @Test
    fun `exclusion rules follow their rule and never touch manual exclusions`() = runBlocking<Unit> {
        val fee1 = t.put("MONTHLY ACCOUNT FEE", 1_695, "2026-02-28", t.td)
        val fee2 = t.put("MONTHLY ACCOUNT FEE", 1_695, "2026-03-31", t.td)
        val grocer = t.put("EXAMPLE GROCER", 4_210, "2026-03-02")
        val byHand = t.put("EMBARRASSING PURCHASE", 9_999, "2026-03-03")
        t.app.exclusions.setManuallyExcluded(byHand.id, true)
        // The user also excluded one fee by hand before the rule existed.
        t.app.exclusions.setManuallyExcluded(fee1.id, true)

        val proposal = t.app.exclusions.proposeFor(fee2.id)!!
        assertEquals("Monthly Account Fee", proposal.rule.pattern)
        assertEquals(listOf(fee2.id), proposal.matches.map { it.id })
        assertFalse(t.app.transactions.get(fee2.id)!!.excluded) // nothing saved yet

        val saved = t.app.exclusions.saveRule(proposal.rule)
        assertEquals(1, saved.excluded)
        assertEquals(proposal.rule.id, t.app.transactions.get(fee2.id)!!.excludedByRuleId)
        assertNull(t.app.transactions.get(fee1.id)!!.excludedByRuleId)
        assertFalse(t.app.transactions.get(grocer.id)!!.excluded)
        assertEquals(0, t.app.exclusions.reapplyAll().excluded)
        assertEquals(4_210, summary().expenseCents)

        // Disabling and re-enabling moves exactly the rule's rows.
        assertEquals(1, t.app.exclusions.setRuleEnabled(proposal.rule.id, false).reincluded)
        assertFalse(t.app.transactions.get(fee2.id)!!.excluded)
        assertEquals(1, t.app.exclusions.setRuleEnabled(proposal.rule.id, true).excluded)

        // Deleting the rule un-excludes its rows; both manual exclusions stay.
        val deleted = t.app.exclusions.deleteRule(proposal.rule.id)
        assertEquals(1, deleted.reincluded)
        assertFalse(t.app.transactions.get(fee2.id)!!.excluded)
        assertNull(t.app.transactions.get(fee2.id)!!.excludedByRuleId)
        assertTrue(t.app.transactions.get(fee1.id)!!.excluded)
        assertTrue(t.app.transactions.get(byHand.id)!!.excluded)

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { t.app.exclusions.saveRule(ExclusionRule(pattern = "([", isRegex = true)) }
        }
        assertNull(t.app.exclusions.proposeFor("missing"))
    }

    // ---- reconciliation ----------------------------------------------------------------------

    @Test
    fun `a confident transfer is applied automatically, logged and can be undone for good`() = runBlocking<Unit> {
        val out = t.put("TRANSFER TO SCOTIA 4411", 100_000, "2026-03-10", t.td)
        val into = t.put("TRANSFER FROM TD", 100_000, "2026-03-11", t.scotia, Direction.INCOME)
        t.put("EXAMPLE GROCER", 4_210, "2026-03-02")
        assertEquals(Summary(incomeCents = 100_000, expenseCents = 104_210), summary())

        val run = t.app.reconciliationService.runForRange(from, to)
        val link = run.autoApplied.single()
        assertTrue(run.suggested.isEmpty())
        assertEquals(LinkType.INTERNAL_TRANSFER, link.type)
        assertEquals(LinkStatus.AUTO_APPLIED, link.status)
        assertEquals(DetectedBy.RULE, link.detectedBy)
        assertTrue(link.reason.contains("TD Chequing") && link.reason.contains("Scotiabank Chequing"))
        assertEquals(setOf(out.id, into.id), t.app.reconciliationService.membersOf(link).map { it.id }.toSet())
        assertEquals(link.id, t.app.transactions.get(out.id)!!.linkGroupId)
        // Neither leg counts any more.
        assertEquals(Summary(incomeCents = 0, expenseCents = 4_210), summary())
        // Running again changes nothing.
        val again = t.app.reconciliationService.runForRange(from, to)
        assertTrue(again.autoApplied.isEmpty() && again.suggested.isEmpty())
        assertEquals(1, t.app.reconciliation.getAll().size)

        // Undo from the log: totals are back, and the pairing is never applied again.
        assertEquals(LinkStatus.UNDONE, t.app.reconciliationService.undo(link.id)!!.status)
        assertNull(t.app.transactions.get(out.id)!!.linkGroupId)
        assertEquals(Summary(incomeCents = 100_000, expenseCents = 104_210), summary())
        val afterUndo = t.app.reconciliationService.runAll()
        assertTrue(afterUndo.autoApplied.isEmpty() && afterUndo.suggested.isEmpty())
        assertEquals(1, t.app.reconciliation.getAll().size)
    }

    @Test
    fun `a reimbursement is suggested, nets the category once confirmed, and stays rejected when rejected`() = runBlocking<Unit> {
        val dentist = t.put("WESTSIDE DENTAL GROUP", 20_000, "2026-03-05", subcategoryId = t.dental)
        val claim = t.put("MANULIFE CLAIM PAYMENT", 16_000, "2026-03-19", t.td, Direction.INCOME)

        val suggestion = t.app.reconciliationService.runForRange(from, to).suggested.single()
        assertEquals(LinkType.REIMBURSEMENT, suggestion.type)
        assertEquals(LinkStatus.SUGGESTED, suggestion.status)
        assertEquals(listOf(dentist.id, claim.id), suggestion.transactionIdList)
        assertEquals(1, t.app.reconciliation.observeSuggestedCount().first())
        // A suggestion changes nothing yet.
        assertEquals(Summary(incomeCents = 16_000, expenseCents = 20_000), summary())
        // It is not suggested twice.
        assertTrue(t.app.reconciliationService.runForRange(from, to).suggested.isEmpty())

        t.app.reconciliationService.confirm(suggestion.id)
        // Expense 200 dental, reimbursed 160 -> dental spending 40 and no income.
        assertEquals(Summary(incomeCents = 0, expenseCents = 4_000), summary())
        val data = t.app.reports.load(march)
        assertEquals(4_000, data.totalsBySubcategory().single { it.key == t.dental }.amountCents)
        assertEquals("Dental", data.totalsBySubcategory().single().label)
        assertTrue(data.totalsByCategory(EntryKind.INCOME).isEmpty())

        // Undo, then the user rejects the fresh suggestion... there is none: an undone pairing is not re-proposed.
        t.app.reconciliationService.undo(suggestion.id)
        assertTrue(t.app.reconciliationService.runForRange(from, to).suggested.isEmpty())
    }

    @Test
    fun `a rejected suggestion is never proposed again`() = runBlocking<Unit> {
        t.put("WESTSIDE DENTAL GROUP", 20_000, "2026-03-05", subcategoryId = t.dental)
        t.put("MANULIFE CLAIM PAYMENT", 16_000, "2026-03-19", t.td, Direction.INCOME)
        val suggestion = t.app.reconciliationService.runForRange(from, to).suggested.single()
        assertEquals(LinkStatus.REJECTED, t.app.reconciliationService.reject(suggestion.id)!!.status)
        repeat(2) {
            val run = t.app.reconciliationService.runForRange(from, to)
            assertTrue(run.suggested.isEmpty() && run.autoApplied.isEmpty())
        }
        assertEquals(1, t.app.reconciliation.getAll().size)
        assertEquals(Summary(incomeCents = 16_000, expenseCents = 20_000), summary())

        // A different, later expense can still be matched with a new deposit.
        val visit = t.put("WESTSIDE DENTAL GROUP", 9_000, "2026-03-22", subcategoryId = t.dental)
        val second = t.put("MANULIFE CLAIM PAYMENT", 9_000, "2026-03-28", t.td, Direction.INCOME)
        val next = t.app.reconciliationService.runForRange(from, to).suggested.single()
        assertEquals(listOf(visit.id, second.id), next.transactionIdList)
    }

    @Test
    fun `insurance premiums are spending while the insurer's deposit is a reimbursement`() = runBlocking<Unit> {
        val premiums = listOf(
            t.put("MANULIFE INDIVIDUAL HE", 8_450, "2026-03-15", t.mastercard, subcategoryId = t.insurance),
            t.put("MANULIFE FINANCIAL", 8_450, "2026-03-15", t.mastercard, subcategoryId = t.insurance),
            t.put("MANULIFE INDIVIDUAL HE", 8_450, "2026-03-15", t.mastercard, subcategoryId = t.insurance),
        )
        val dentist = t.put("WESTSIDE DENTAL GROUP", 12_000, "2026-03-05", subcategoryId = t.dental)
        val claim = t.put("MANULIFE CLAIM", 8_450, "2026-03-18", t.td, Direction.INCOME)

        val run = t.app.reconciliationService.runForRange(from, to)
        assertTrue(run.autoApplied.isEmpty())
        val suggestion = run.suggested.single()
        assertEquals(listOf(dentist.id, claim.id), suggestion.transactionIdList)
        t.app.reconciliationService.confirm(suggestion.id)

        val data = t.app.reports.load(march)
        assertEquals(3 * 8_450L, data.totalsBySubcategory().single { it.key == t.insurance }.amountCents)
        assertEquals(12_000L - 8_450L, data.totalsBySubcategory().single { it.key == t.dental }.amountCents)
        assertEquals(0, data.summary().incomeCents)
        assertTrue(premiums.all { t.app.transactions.get(it.id)!!.linkGroupId == null })
    }

    @Test
    fun `a single-leg card payment is applied at once and upgraded when the card leg arrives`() = runBlocking<Unit> {
        val payment = t.put("CIBC CARD PRODUCTS", 80_000, "2026-03-20", t.scotia)
        val first = t.app.reconciliationService.runForRange(from, to)
        val single = first.autoApplied.single()
        assertEquals(LinkType.CARD_PAYMENT, single.type)
        assertEquals(listOf(payment.id), single.transactionIdList)
        assertEquals(0, summary().expenseCents)
        // Nothing new on a re-run.
        val idle = t.app.reconciliationService.runForRange(from, to)
        assertTrue(idle.autoApplied.isEmpty() && idle.upgraded.isEmpty())

        // The card statement is imported later.
        val credit = t.put("PAYMENT THANK YOU", 80_000, "2026-03-21", t.visa, Direction.INCOME)
        assertEquals(80_000, summary().incomeCents)
        val second = t.app.reconciliationService.runForRange(from, to)
        val upgraded = second.upgraded.single()
        assertTrue(second.autoApplied.isEmpty())
        assertEquals(single.id, upgraded.id)
        assertEquals(listOf(payment.id, credit.id), upgraded.transactionIdList)
        assertTrue(upgraded.confidence > single.confidence)
        assertEquals(upgraded.id, t.app.transactions.get(credit.id)!!.linkGroupId)
        assertEquals(1, t.app.reconciliation.getAll().size)
        assertEquals(Summary(0, 0), summary())

        // Undoing a single-leg link sticks as well.
        val other = t.put("BMO MC Z7J2Q5", 30_000, "2026-03-25", t.td)
        val link = t.app.reconciliationService.runForRange(from, to).autoApplied.single()
        t.app.reconciliationService.undo(link.id)
        assertTrue(t.app.reconciliationService.runForRange(from, to).autoApplied.isEmpty())
        assertNull(t.app.transactions.get(other.id)!!.linkGroupId)
    }

    @Test
    fun `a refund on the same card nets against the purchase`() = runBlocking<Unit> {
        t.put("EXAMPLE OUTFITTERS #204 GUELPH ON", 8_999, "2026-03-01", subcategoryId = t.clothing)
        t.put("EXAMPLE OUTFITTERS #204 GUELPH ON", 8_999, "2026-03-09", direction = Direction.INCOME)
        val link = t.app.reconciliationService.runForRange(from, to).autoApplied.single()
        assertEquals(LinkType.REIMBURSEMENT, link.type)
        assertEquals(Summary(0, 0), summary())
    }

    @Test
    fun `only links touching the requested dates are created`() = runBlocking<Unit> {
        t.put("TRANSFER TO SCOTIA", 100_000, "2026-01-10", t.td)
        t.put("TRANSFER FROM TD", 100_000, "2026-01-11", t.scotia, Direction.INCOME)
        val run = t.app.reconciliationService.runForRange(from, to)
        assertTrue(run.autoApplied.isEmpty() && run.suggested.isEmpty())
        assertEquals(1, t.app.reconciliationService.runAll().autoApplied.size)
    }

    @Test
    fun `the AI advisor annotates, dismisses weak candidates and can vouch for a repayment`() = runBlocking<Unit> {
        // A solid rule suggestion Claude doubts: kept as a suggestion, with the doubt shown.
        val dentist = t.put("WESTSIDE DENTAL GROUP", 20_000, "2026-03-05", subcategoryId = t.dental)
        val claim = t.put("MANULIFE CLAIM PAYMENT", 16_000, "2026-03-19", t.td, Direction.INCOME)
        // A weak one (odd fraction) Claude dismisses.
        val physio = t.put("CITY PHYSIO", 10_000, "2026-03-08", subcategoryId = t.dental)
        val odd = t.put("SUN LIFE CLAIM", 3_700, "2026-03-25", t.td, Direction.INCOME)
        // An e-transfer repayment only Claude can vouch for.
        val dinner = t.put("BISTRO EXAMPLE", 12_000, "2026-03-10")
        val friend = t.put("INTERAC E-TRANSFER FROM A FRIEND", 6_000, "2026-03-12", t.td, Direction.INCOME)
        // A confident transfer is not sent to Claude at all.
        t.put("TRANSFER TO SCOTIA", 50_000, "2026-03-14", t.td)
        t.put("TRANSFER FROM TD", 50_000, "2026-03-14", t.scotia, Direction.INCOME)

        val advisor = FakeAdvisor { c ->
            val ids = c.transactions.map { it.id }.toSet()
            when (ids) {
                setOf(dentist.id, claim.id) -> ReconciliationAdvice(c.candidateId, false, 0.9f, "Looks like a different claim.")
                setOf(physio.id, odd.id) -> ReconciliationAdvice(c.candidateId, false, 0.9f, "Amounts do not relate.")
                setOf(dinner.id, friend.id) -> ReconciliationAdvice(c.candidateId, true, 0.99f, "Half of the dinner bill.")
                else -> null
            }
        }
        t.useAi(advisor = advisor)
        val run = t.app.reconciliationService.runForRange(from, to)

        assertEquals(3, advisor.asked.size)
        assertTrue(advisor.asked.all { it.transactions.size == 2 && it.detectorReason.isNotBlank() })
        assertEquals("TD Chequing", advisor.asked.first { c -> c.transactions.any { it.id == claim.id } }.transactions.last().accountName)
        assertEquals(LinkType.INTERNAL_TRANSFER, run.autoApplied.single().type)

        val kept = run.suggested.single { it.transactionIdList == listOf(dentist.id, claim.id) }
        assertTrue(kept.reason.contains("Claude doubts this"))
        assertEquals(DetectedBy.RULE, kept.detectedBy)

        val dismissed = run.rejectedByAi.single()
        assertEquals(listOf(physio.id, odd.id), dismissed.transactionIdList)
        assertEquals(LinkStatus.REJECTED, dismissed.status)
        assertEquals(DetectedBy.AI, dismissed.detectedBy)

        // Claude can lift a candidate into the suggestions but never applies it itself.
        val repayment = run.suggested.single { it.transactionIdList == listOf(dinner.id, friend.id) }
        assertEquals(DetectedBy.AI, repayment.detectedBy)
        assertEquals(LinkStatus.SUGGESTED, repayment.status)
        assertTrue(repayment.confidence < ReconciliationConfig().autoApplyThreshold)
        assertTrue(repayment.reason.contains("Half of the dinner bill."))

        // Nothing is asked twice.
        advisor.asked.clear()
        t.app.reconciliationService.runForRange(from, to)
        assertTrue(advisor.asked.isEmpty())
    }

    @Test
    fun `without an API key or with a failing advisor the rules still run`() = runBlocking<Unit> {
        t.put("WESTSIDE DENTAL GROUP", 20_000, "2026-03-05", subcategoryId = t.dental)
        t.put("MANULIFE CLAIM PAYMENT", 16_000, "2026-03-19", t.td, Direction.INCOME)
        t.put("BISTRO EXAMPLE", 12_000, "2026-03-10")
        t.put("INTERAC E-TRANSFER FROM A FRIEND", 6_000, "2026-03-12", t.td, Direction.INCOME)
        // Not configured (the default in these tests): carries on silently; the AI-only candidate is dropped.
        val run = t.app.reconciliationService.runForRange(from, to)
        assertEquals(1, run.suggested.size)
        assertNull(run.aiError)
        assertEquals(1, t.app.reconciliation.getAll().size)

        t.put("CITY PHYSIO", 5_000, "2026-03-20", subcategoryId = t.dental)
        t.put("GREEN SHIELD CLAIM", 5_000, "2026-03-27", t.td, Direction.INCOME)
        t.useAi(advisor = FakeAdvisor { throw IllegalStateException("Service unavailable") })
        val failing = t.app.reconciliationService.runForRange(from, to)
        assertEquals("Service unavailable", failing.aiError)
        assertEquals(1, failing.suggested.size)
    }

    @Test
    fun `transactions can be linked by hand`() = runBlocking<Unit> {
        val dinner = t.put("BISTRO EXAMPLE", 12_000, "2026-03-10", subcategoryId = t.restaurant)
        val friend = t.put("INTERAC E-TRANSFER FROM A FRIEND", 6_000, "2026-03-12", t.td, Direction.INCOME)
        val link = t.app.reconciliationService.linkManually(LinkType.REIMBURSEMENT, listOf(dinner.id, friend.id))
        assertEquals(LinkStatus.CONFIRMED, link.status)
        assertEquals(1f, link.confidence)
        assertEquals("Linked by hand", link.reason)
        assertEquals(Summary(incomeCents = 0, expenseCents = 6_000), summary())
        // Detection leaves hand-made links alone.
        assertTrue(t.app.reconciliationService.runForRange(from, to).suggested.isEmpty())

        // Already linked: undo first.
        val other = t.put("BISTRO EXAMPLE", 3_000, "2026-03-13")
        assertThrows(IllegalStateException::class.java) {
            runBlocking { t.app.reconciliationService.linkManually(LinkType.REIMBURSEMENT, listOf(other.id, friend.id)) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { t.app.reconciliationService.linkManually(LinkType.INTERNAL_TRANSFER, listOf(other.id)) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { t.app.reconciliationService.linkManually(LinkType.INTERNAL_TRANSFER, listOf(other.id, "missing")) }
        }

        // A hand-made link replaces an overlapping suggestion and a single-leg card payment.
        val dentist = t.put("WESTSIDE DENTAL GROUP", 20_000, "2026-03-05", subcategoryId = t.dental)
        val claim = t.put("MANULIFE CLAIM PAYMENT", 16_000, "2026-03-19", t.td, Direction.INCOME)
        val payment = t.put("CIBC VISA", 40_000, "2026-03-22", t.td)
        val detected = t.app.reconciliationService.runForRange(from, to)
        assertEquals(1, detected.suggested.size)
        assertEquals(1, detected.autoApplied.size)
        val cardCredit = t.put("ADJUSTMENT", 40_000, "2026-03-30", t.visa, Direction.INCOME)
        t.app.reconciliationService.linkManually(LinkType.CARD_PAYMENT, listOf(payment.id, cardCredit.id), "  Paid at the branch ")
        val better = t.app.reconciliationService.linkManually(LinkType.REIMBURSEMENT, listOf(dentist.id, claim.id))
        val links = t.app.reconciliation.getAll()
        assertEquals(3, links.size)
        assertTrue(links.all { it.status == LinkStatus.CONFIRMED })
        assertEquals(better.id, t.app.transactions.get(dentist.id)!!.linkGroupId)
        assertEquals("Paid at the branch", links.single { it.type == LinkType.CARD_PAYMENT }.reason)
        assertNotNull(t.app.transactions.get(cardCredit.id)!!.linkGroupId)
    }

    @Test
    fun `the payer keyword list is configurable and shared through settings`() = runBlocking<Unit> {
        t.put("WESTSIDE DENTAL GROUP", 20_000, "2026-03-05", subcategoryId = t.dental)
        t.put("ACME BENEFITS TRUST", 20_000, "2026-03-19", t.td, Direction.INCOME)
        assertTrue(t.app.reconciliationService.runForRange(from, to).suggested.isEmpty())
        assertTrue("manulife" in t.app.reconciliationService.config().reimbursementKeywords)

        t.app.reconciliationService.setReimbursementKeywords(listOf(" Acme Benefits ", "manulife"))
        assertEquals(listOf("acme benefits", "manulife"), t.app.reconciliationService.config().reimbursementKeywords)
        assertTrue(t.app.settings.get().dirty)
        assertEquals(1, t.app.reconciliationService.runForRange(from, to).suggested.size)

        t.app.reconciliationService.setReimbursementKeywords(null)
        assertEquals(ReconciliationConfig.DEFAULT_REIMBURSEMENT_KEYWORDS, t.app.reconciliationService.config().reimbursementKeywords)
    }

    // ---- reports -----------------------------------------------------------------------------

    @Test
    fun `the report service nets reimbursements across the range boundary and observes changes`() = runBlocking<Unit> {
        // Dentist in February, claim paid in March, salary in March.
        val dentist = t.put("WESTSIDE DENTAL GROUP", 20_000, "2026-02-10", subcategoryId = t.dental)
        val claim = t.put("MANULIFE CLAIM PAYMENT", 16_000, "2026-03-03", t.td, Direction.INCOME)
        t.put("EXAMPLE CORP PAYROLL", 300_000, "2026-03-15", t.td, Direction.INCOME, subcategoryId = t.salary)
        val store = t.put("EXAMPLE SUPERSTORE", 9_000, "2026-03-07")
        t.app.transactions.setSplits(
            store.id,
            listOf(
                com.publabs.bigspender.data.repo.SplitPart(t.grocery, 7_000),
                com.publabs.bigspender.data.repo.SplitPart(t.clothing, 2_000),
            ),
        )
        t.app.reconciliationService.linkManually(LinkType.REIMBURSEMENT, listOf(dentist.id, claim.id))

        val february = DateRange.ofMonth(YearMonth.of(2026, 2))
        assertEquals(Summary(incomeCents = 0, expenseCents = 4_000), summary(february))
        assertEquals(Summary(incomeCents = 300_000, expenseCents = 9_000), summary(march))

        val data = t.app.reports.load(march)
        assertEquals(mapOf(t.grocery to 7_000L, t.clothing to 2_000L), data.totalsBySubcategory().associate { it.key to it.amountCents })
        assertEquals(listOf("Food", "Goods"), data.totalsByCategory().map { it.label })
        val groceryBudget = data.budgetVsActual().single { it.subcategoryId == t.grocery }
        assertEquals(90_000L, groceryBudget.budgetCents)
        assertEquals(7_000L, groceryBudget.actualCents)

        val comparison = t.app.reports.compare(march)
        assertEquals(february, comparison.previous.range)
        val health = comparison.current.compareTo(comparison.previous).single { it.label == "Health" }
        assertEquals(-4_000, health.deltaCents)

        val trailing = t.app.reports.loadTrailingMonths(YearMonth.of(2026, 3), 3)
        assertEquals(listOf(0L, 4_000L, 9_000L), trailing.totalsByMonth().map { it.amountCents })
        assertEquals(mapOf(3 to 4_333L), trailing.trailingAverageTotal())

        // The flow reflects the current state; excluding a row changes the next emission.
        assertEquals(9_000, t.app.reports.observe(march).first().summary().expenseCents)
        t.app.exclusions.setManuallyExcluded(store.id, true)
        assertEquals(0, t.app.reports.observe(march).first().summary().expenseCents)
    }
}
