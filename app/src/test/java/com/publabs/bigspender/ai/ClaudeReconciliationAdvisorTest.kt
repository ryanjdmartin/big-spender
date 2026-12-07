package com.publabs.bigspender.ai

import com.publabs.bigspender.ai.FakeClaudeApi.Companion.client
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkType
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeReconciliationAdvisorTest {
    private val api = FakeClaudeApi()

    private fun txn(id: String, date: String, cents: Long, direction: Direction, account: String, text: String, category: String? = null) =
        TransactionSummary(id, LocalDate.parse(date), cents, direction, account, text, category)

    private val dental = ReconciliationCandidate(
        "cand-dental",
        LinkType.REIMBURSEMENT,
        listOf(
            txn("t1", "2026-02-03", 24_000, Direction.EXPENSE, "CIBC Visa", "BRIGHT SMILE DENTAL GUELPH", "Health > Dental"),
            txn("t2", "2026-02-11", 19_200, Direction.INCOME, "TD chequing", "MANULIFE CLAIM PMT"),
        ),
        "Insurer deposit is 80% of a dental charge 8 days earlier; amounts differ.",
    )
    private val etransfer = ReconciliationCandidate(
        "cand-etransfer",
        LinkType.INTERNAL_TRANSFER,
        listOf(
            txn("t3", "2026-02-14", 50_000, Direction.EXPENSE, "TD chequing", "E-TRANSFER SENT J MARTIN"),
            txn("t4", "2026-02-14", 50_000, Direction.INCOME, "Scotiabank chequing", "DEPOSIT"),
        ),
        "Same amount, same day, but the outgoing text names a person.",
    )

    @Test
    fun `describes each candidate under a code and maps the verdicts back`() = runBlocking {
        api.enqueueJson(
            """{"results":[
              {"candidate":"R2","is_link":false,"confidence":0.7,"reason":"The transfer was sent to a named person, not to the other account."},
              {"candidate":"R1","is_link":true,"confidence":1.4,"reason":"The Manulife deposit is 80% of the dental charge from eight days earlier."},
              {"candidate":"R1","is_link":false,"confidence":0.1,"reason":"duplicate answer"},
              {"candidate":"R7","is_link":true,"confidence":0.9,"reason":"not a candidate"}
            ]}""",
        )

        val advice = ClaudeReconciliationAdvisor(client(api)).advise(listOf(dental, etransfer))

        val sent = api.requests.single()
        assertEquals("claude-opus-5-5", sent.body!!.str("model"))
        assertEquals("medium", sent.body!!.obj("output_config")!!.str("effort"))
        assertEquals("ephemeral", sent.systemBlocks.single().obj("cache_control")!!.str("type"))
        val prompt = sent.lastUserText
        assertTrue(prompt.contains("R1: proposed reimbursement"))
        assertTrue(prompt.contains("R2: proposed internal transfer"))
        assertTrue(prompt.contains("- 2026-02-03 | $240.00 out | CIBC Visa | \"BRIGHT SMILE DENTAL GUELPH\" | filed under Health > Dental"))
        assertTrue(prompt.contains("- 2026-02-11 | $192.00 in | TD chequing | \"MANULIFE CLAIM PMT\""))
        assertTrue(prompt.contains("Detector's note: Same amount, same day"))
        assertFalse(prompt.contains("cand-dental"))

        assertEquals(listOf("cand-etransfer", "cand-dental"), advice.map { it.candidateId })
        assertFalse(advice[0].isLink)
        assertEquals(0.7f, advice[0].confidence)
        assertTrue(advice[1].isLink)
        assertEquals(1f, advice[1].confidence)
        assertTrue(advice[1].reason.startsWith("The Manulife deposit"))
    }

    @Test
    fun `no candidates sends nothing and large sets are split into requests`() = runBlocking {
        val advisor = ClaudeReconciliationAdvisor(client(api), batchSize = 2)
        assertTrue(advisor.advise(emptyList()).isEmpty())
        assertTrue(api.requests.isEmpty())

        api.enqueueJson("""{"results":[{"candidate":"R1","is_link":true,"confidence":0.9,"reason":"a"},{"candidate":"R2","is_link":true,"confidence":0.9,"reason":"b"}]}""")
        api.enqueueJson("""{"results":[{"candidate":"R1","is_link":false,"confidence":0.6,"reason":"c"}]}""")
        val advice = advisor.advise(listOf(dental, etransfer, dental.copy(candidateId = "cand-third")))
        assertEquals(2, api.requests.size)
        assertEquals(listOf("cand-dental", "cand-etransfer", "cand-third"), advice.map { it.candidateId })
        assertEquals(listOf(true, true, false), advice.map { it.isLink })
    }
}
