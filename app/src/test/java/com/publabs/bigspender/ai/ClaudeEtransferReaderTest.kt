package com.publabs.bigspender.ai

import com.publabs.bigspender.ai.FakeClaudeApi.Companion.client
import com.publabs.bigspender.ai.FakeClaudeApi.Companion.passThroughPreparer
import com.publabs.bigspender.data.model.Direction
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClaudeEtransferReaderTest {
    private val api = FakeClaudeApi()
    private val today = LocalDate.parse("2026-03-20")

    @Test
    fun `reads transfers, drops cancelled and unreadable ones and repeats`() = runBlocking {
        api.enqueueJson(
            """{"is_history":true,"transfers":[
                {"direction":"sent","person":"Sam Example","amount":"45.00","date":"2026-03-02","memo":"Hockey fees","status":"completed"},
                {"direction":"sent","person":"Sam Example","amount":"45.00","date":"2026-03-02","memo":"Hockey fees","status":"completed"},
                {"direction":"received","person":"Pat Sample","amount":"$1,200.00","date":"2026-03-01","memo":null,"status":"completed"},
                {"direction":"sent","person":"Lee Invented","amount":"20.00","date":"2026-03-05","memo":null,"status":"cancelled"},
                {"direction":"unknown","person":"Lee Invented","amount":"20.00","date":"2026-03-06","memo":null,"status":"completed"},
                {"direction":"sent","person":"Lee Invented","amount":"20.00","date":"2026-12-06","memo":null,"status":"completed"}
              ],"warnings":[]}""",
        )
        val result = ClaudeEtransferReader(client(api), passThroughPreparer) { today }
            .read(listOf(DocumentInput(byteArrayOf(1), "image/png"), DocumentInput(byteArrayOf(2), "image/png")))

        val sent = api.requests.single()
        assertEquals("claude-opus-5-5", sent.body!!.str("model"))
        assertEquals(2, sent.messages.single().objects("content").count { it.str("type") == "image" })
        assertTrue(sent.messages.single().objects("content").last().str("text")!!.contains("2026-03-20"))

        assertEquals(2, result.entries.size)
        val first = result.entries[0]
        assertEquals(listOf(Direction.EXPENSE, 4_500L, "Sam Example", "Hockey fees"), listOf(first.direction, first.amountCents, first.person, first.memo))
        assertEquals(listOf(Direction.INCOME, 120_000L), result.entries[1].let { listOf(it.direction, it.amountCents) })
        assertTrue(result.warnings.any { it.startsWith("2 transfer(s) could not be read") })
        assertTrue(result.warnings.any { it.startsWith("1 cancelled") })
    }

    @Test
    fun `something that is not a history gives no entries`() = runBlocking {
        api.enqueueJson("""{"is_history":false,"transfers":[],"warnings":[]}""")
        val result = ClaudeEtransferReader(client(api), passThroughPreparer) { today }.read(listOf(DocumentInput(byteArrayOf(1), "image/png")))
        assertTrue(result.entries.isEmpty())
        assertEquals(listOf("That does not look like an e-Transfer history."), result.warnings)
    }
}
