package com.publabs.bigspender.ai

import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkType

/**
 * Second opinion on reconciliation candidates the rule-based detectors were unsure about.
 *
 * Uses the smart model: there are only a handful of these per import, each is a judgement call
 * (is this Manulife deposit a partial repayment of that dental bill?), and a wrong link silently
 * removes real spending from the totals. Candidates are sent in requests of up to [batchSize]
 * under short codes, and answers for unknown codes are ignored.
 */
internal class ClaudeReconciliationAdvisor(
    private val client: ClaudeClient,
    private val batchSize: Int = 20,
) : ReconciliationAdvisor {

    override suspend fun advise(candidates: List<ReconciliationCandidate>): List<ReconciliationAdvice> {
        if (candidates.isEmpty()) return emptyList()
        val advice = ArrayList<ReconciliationAdvice>()
        candidates.chunked(batchSize).forEach { batch ->
            val byCode = batch.mapIndexed { i, c -> "R${i + 1}" to c }.toMap()
            val answer = client.structured(
                ClaudeRequest(
                    feature = AiFeature.RECONCILE,
                    tier = ModelTier.SMART,
                    system = listOf(SystemBlock(INSTRUCTIONS, cache = true)),
                    messages = userMessage(describe(byCode)),
                    effort = "medium",
                    outputSchema = SCHEMA,
                ),
            )
            val seen = HashSet<String>()
            answer.objects("results").forEach { row ->
                val code = row.str("candidate")?.trim()?.uppercase() ?: return@forEach
                val candidate = byCode[code] ?: return@forEach
                if (!seen.add(code)) return@forEach
                advice += ReconciliationAdvice(
                    candidateId = candidate.candidateId,
                    isLink = row.bool("is_link") == true,
                    confidence = (row.num("confidence") ?: 0.0).coerceIn(0.0, 1.0).toFloat(),
                    reason = row.str("reason")?.trim().orEmpty().ifEmpty { "No reason given." },
                )
            }
        }
        return advice
    }

    private fun describe(byCode: Map<String, ReconciliationCandidate>): String = buildString {
        appendLine("Judge each candidate. Return exactly one result per code.")
        byCode.forEach { (code, candidate) ->
            appendLine()
            appendLine("$code: proposed ${label(candidate.type)}")
            appendLine("Detector's note: ${candidate.detectorReason}")
            candidate.transactions.forEach { t ->
                val direction = if (t.direction == Direction.INCOME) "in" else "out"
                append("- ${t.date} | ${Money.format(t.amountCents)} $direction | ${t.accountName} | \"${t.description}\"")
                t.categoryPath?.let { append(" | filed under $it") }
                appendLine()
            }
        }
    }

    private fun label(type: LinkType): String = when (type) {
        LinkType.INTERNAL_TRANSFER -> "internal transfer (the same money leaving one of the household's accounts and arriving in another)"
        LinkType.CARD_PAYMENT -> "credit-card payment (money leaving a chequing account and arriving on one of the household's cards)"
        LinkType.REIMBURSEMENT -> "reimbursement (money coming in that repays an earlier expense, in full or in part)"
    }

    internal companion object {
        val INSTRUCTIONS = """
            You help a household budgeting app in Ontario, Canada decide whether groups of bank transactions belong together. The household has two credit cards (a CIBC Visa and a BMO Mastercard) and two shared chequing accounts (TD and Scotiabank). The app links related transactions so its spending and income totals are not distorted: both sides of a transfer between the household's own accounts and both sides of a credit-card payment are left out of the totals, and a reimbursement is subtracted from the expense it repays instead of being counted as income.

            Simple cases are linked automatically by rules. You see only the candidates the rules were unsure about, each with the kind of link proposed, the detector's note on why it was unsure, and the transactions involved. For each one decide whether the proposed link is real. Your reason is shown to the person reviewing it, so make it one plain sentence that names the deciding evidence.

            Internal transfer: an outgoing amount from one of the household's accounts and an incoming amount of the same size in another, on the same day or within a few business days. The bank text usually says transfer, TFR, or names the other account. An Interac e-transfer to or from a named person is a payment to someone else, not an internal transfer, even when the amounts happen to match.

            Credit-card payment: an outgoing amount from chequing whose text names a card issuer or says payment (for example a bill payment to a Visa or Mastercard), and an incoming payment of the same amount on one of the household's cards, usually one to three business days apart. If the amounts differ, or the chequing payment names a card issuer the household has no card with, it is not a match.

            Reimbursement: money coming in that repays an expense the household paid earlier.
            - Health and dental insurance (Manulife and similar insurers): the claim payment arrives days to a few weeks after the expense and is often only part of it, because plans pay a percentage (commonly 50 to 100 percent) and have limits. A deposit from the insurer that is a believable share of an earlier dental, vision, physiotherapy, massage, pharmacy or similar health expense is a likely match. One deposit can also cover several claims, and one expense can be repaid in two deposits.
            - Shared expenses: an e-transfer received from a person shortly after a restaurant bill, tickets, a trip booking or a gift bought for a group, for about half or another natural share of it, is a likely repayment. An e-transfer with no nearby expense it plausibly relates to is not.
            - Employer expense repayments and refunds from a merchant that were filed as income follow the same idea.
            A reimbursement cannot be larger than the expense it repays, and it comes after it.

            Confidence is a number from 0 to 1 for your answer as given (whether that answer is yes or no). Use 0.9 or more only when the text and the amounts both point the same way. When amounts and timing fit but the text gives no support, or there are several equally good partners for the same transaction, say so and stay near the middle: the person can decide in one tap, and an unsure answer is more useful to them than a confident wrong one.
        """.trimIndent()

        val SCHEMA = Schema.obj(
            "results" to Schema.array(
                Schema.obj(
                    "candidate" to Schema.string("The candidate's code, e.g. R2"),
                    "is_link" to Schema.boolean("True when the proposed link is real"),
                    "confidence" to Schema.number("0 to 1"),
                    "reason" to Schema.string("One sentence for the reviewer"),
                ),
            ),
        )
    }
}
