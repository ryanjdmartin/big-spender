package com.publabs.bigspender.ai

import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.domain.categorize.AiCategorizer
import com.publabs.bigspender.domain.categorize.AiCategoryResult
import com.publabs.bigspender.domain.categorize.CategoryOption
import com.publabs.bigspender.domain.categorize.UncategorizedItem
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A merchant the household has already categorised, shown to the model as an example. */
internal data class MerchantExample(val normalizedMerchant: String, val subcategoryId: String)

/**
 * Step 4 of categorisation: asks the fast model about merchants nothing else could place.
 *
 * Items are grouped by normalised merchant and direction so each distinct merchant is asked about
 * once, in requests of up to [batchSize] merchants. The model answers through a JSON schema with
 * short codes (S1, S2, ...) instead of the subcategory ids, so it cannot mistype an id. The
 * instructions and the category list form a cacheable prefix shared by every batch.
 *
 * If a later batch fails after an earlier one succeeded, the answers already received are
 * returned (they were paid for); a failure of the first batch is thrown.
 */
internal class ClaudeCategorizer(
    private val client: ClaudeClient,
    private val examples: suspend () -> List<MerchantExample> = { emptyList() },
    private val batchSize: Int = 50,
) : AiCategorizer {

    private class Group(val code: String, val items: List<UncategorizedItem>)

    override suspend fun categorize(
        items: List<UncategorizedItem>,
        categories: List<CategoryOption>,
    ): List<AiCategoryResult> {
        if (items.isEmpty() || categories.isEmpty()) return emptyList()
        val codeOf = categories.mapIndexed { i, c -> c.subcategoryId to "S${i + 1}" }.toMap()
        val idOf = codeOf.entries.associate { (id, code) -> code to id }
        val groups = items
            .groupBy { item -> item.normalizedMerchant.ifBlank { item.merchant.ifBlank { item.rawDescription } }.lowercase() to item.direction }
            .values.mapIndexed { i, members -> Group("M${i + 1}", members) }

        val system = listOf(SystemBlock(INSTRUCTIONS), SystemBlock(categoryList(categories, codeOf), cache = true))
        val exampleText = exampleText(runCatching { examples() }.getOrDefault(emptyList()), codeOf)

        val results = ArrayList<AiCategoryResult>()
        groups.chunked(batchSize).forEachIndexed { batchIndex, batch ->
            val answer = try {
                client.structured(
                    ClaudeRequest(
                        feature = AiFeature.CATEGORIZE,
                        tier = ModelTier.FAST,
                        system = system,
                        messages = userMessage(exampleText + merchantList(batch)),
                        effort = "low",
                        outputSchema = SCHEMA,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (batchIndex == 0) throw e
                return results
            }
            val byCode = batch.associateBy { it.code }
            val seen = HashSet<String>()
            answer.objects("results").forEach { row ->
                val group = byCode[row.str("merchant")?.trim()?.uppercase()] ?: return@forEach
                if (!seen.add(group.code)) return@forEach
                val subcategoryId = row.str("subcategory")?.trim()?.uppercase()?.let(idOf::get)
                val confidence = (row.num("confidence") ?: 0.0).coerceIn(0.0, 1.0).toFloat()
                val reason = row.str("reason")?.trim()?.takeIf(String::isNotEmpty)
                group.items.forEach { item ->
                    results += AiCategoryResult(item.id, subcategoryId, if (subcategoryId == null) 0f else confidence, reason)
                }
            }
        }
        return results
    }

    private fun categoryList(categories: List<CategoryOption>, codeOf: Map<String, String>): String = buildString {
        appendLine("The household's subcategories (code | category > subcategory | kind):")
        categories.forEach { c ->
            val kind = if (c.kind == CategoryKind.INCOME) "income" else "expense"
            appendLine("${codeOf[c.subcategoryId]} | ${c.categoryName} > ${c.subcategoryName} | $kind")
        }
    }

    private fun exampleText(examples: List<MerchantExample>, codeOf: Map<String, String>): String {
        val lines = examples.mapNotNull { e -> codeOf[e.subcategoryId]?.let { "${e.normalizedMerchant} -> $it" } }.take(MAX_EXAMPLES)
        if (lines.isEmpty()) return ""
        return "Merchants this household has already categorised by hand (follow their habits for similar merchants):\n" +
            lines.joinToString("\n") + "\n\n"
    }

    private fun merchantList(batch: List<Group>): String = buildString {
        appendLine("Categorise these merchants. Return exactly one result for each code.")
        batch.forEach { group ->
            val first = group.items.first()
            val descriptions = group.items.map { it.rawDescription.trim() }.filter(String::isNotEmpty).distinct().take(2)
            val amounts = group.items.map { it.amountCents }.sorted()
            val amount = if (amounts.first() == amounts.last()) Money.format(amounts.first()) else {
                "${Money.format(amounts.first())} to ${Money.format(amounts.last())}"
            }
            append(group.code).append(" | ").append(first.merchant.ifBlank { first.normalizedMerchant })
            append(" | bank text: ").append(descriptions.joinToString(" / ") { "\"$it\"" })
            append(" | ").append(if (first.direction == Direction.INCOME) "money in" else "money out")
            append(" | ").append(amount)
            if (group.items.size > 1) append(" | ").append(group.items.size).append(" transactions")
            group.items.mapNotNull { it.accountName }.distinct().takeIf { it.isNotEmpty() }?.let { append(" | account: ").append(it.joinToString(", ")) }
            appendLine()
        }
    }

    internal companion object {
        const val MAX_EXAMPLES = 40

        val INSTRUCTIONS = """
            You categorise bank and credit-card transactions for a two-person household in Guelph, Ontario, Canada. Amounts are in Canadian dollars. The merchants are mostly local businesses, Canadian chains and online services, and the text comes from the bank, so it is often truncated, upper-case, and padded with store numbers, city names and payment-processor prefixes (for example SQ *, TST*, PAYPAL *, AMZN Mktp).

            You are given the household's own list of subcategories, each with a short code, and a list of merchants that the app's rules could not place. For each merchant choose the one subcategory the household would most plausibly file it under, and say how sure you are.

            How to decide:
            - Work out what the business is from its name, then what was most likely bought given the amount and the account. A few dollars at a gas station is probably a snack, not fuel; several hundred at a pharmacy chain is unusual for a prescription.
            - Money out normally belongs in an expense subcategory. Money in is usually income (pay, interest, government benefits, a refund from the tax agency), but a refund from a shop belongs in the same expense subcategory the purchase would have had.
            - When the household's own past choices are listed, prefer what they did for the same or a similar merchant over your general expectation.
            - Transfers between the household's own accounts, credit-card payments and e-transfers to or from people cannot be judged from the name alone. Unless a subcategory clearly exists for them, leave them without a subcategory.

            Confidence is a number from 0 to 1: about 0.9 and up when the merchant is unambiguous and one subcategory clearly fits, around 0.6 to 0.8 when the business is clear but could reasonably fall under two subcategories, lower when you are inferring from weak clues. When you do not recognise the merchant, or it is a general retailer where the purchase could be anything and nothing points one way, return null for the subcategory instead of guessing: an honest blank costs the household one tap, a wrong guess hides in their reports.

            Keep each reason to one short phrase that a person would find useful, such as "pet supply chain" or "city water and hydro bill".
        """.trimIndent()

        val SCHEMA = Schema.obj(
            "results" to Schema.array(
                Schema.obj(
                    "merchant" to Schema.string("The merchant's code, e.g. M3"),
                    "subcategory" to Schema.nullable(Schema.string("A subcategory code such as S12, or null when unsure")),
                    "confidence" to Schema.number("0 to 1"),
                    "reason" to Schema.string("One short phrase"),
                ),
            ),
        )
    }
}

/** A single user turn holding one text block. */
internal fun userMessage(text: String) = buildJsonArray {
    add(
        buildJsonObject {
            put("role", "user")
            put("content", text)
        },
    )
}
