package com.publabs.bigspender.ai

import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.domain.categorize.CategoryOption
import kotlin.math.abs
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One printed receipt line as the model read it. */
internal data class ReceiptItem(
    val description: String,
    /** Line total in cents; negative for a discount line. */
    val cents: Long,
    val subcategoryId: String?,
    val confidence: Float,
    /** Whether sales tax applies to the line, when the receipt marks it. */
    val taxable: Boolean?,
)

/**
 * Splits a receipt photo into per-subcategory amounts with the smart model.
 *
 * The model only reads the receipt (lines, printed tax and total) and suggests a subcategory per
 * line. Grouping, sharing out the tax and making the parts add up to the printed total are done
 * here in integer cents ([buildGroups]), so the result is exact and repeatable.
 */
internal class ClaudeReceiptSplitter(
    private val client: ClaudeClient,
    private val preparer: DocumentPreparer,
) : ReceiptSplitter {

    override suspend fun split(receipt: DocumentInput, categories: List<CategoryOption>): ReceiptSplitResult {
        val prepared = preparer.prepare(listOf(receipt))
        val offered = categories.filter { it.kind == CategoryKind.EXPENSE }.ifEmpty { categories }
        val codeOf = offered.mapIndexed { i, c -> c.subcategoryId to "S${i + 1}" }.toMap()
        val idOf = codeOf.entries.associate { (id, code) -> code to id }

        val categoryText = buildString {
            appendLine("The household's expense subcategories (code | category > subcategory):")
            offered.forEach { appendLine("${codeOf[it.subcategoryId]} | ${it.categoryName} > ${it.subcategoryName}") }
        }
        val messages = buildJsonArray {
            add(
                buildJsonObject {
                    put("role", "user")
                    put(
                        "content",
                        buildJsonArray {
                            addDocumentBlocks(prepared.parts)
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", "Read this receipt.")
                                },
                            )
                        },
                    )
                },
            )
        }
        val answer = client.structured(
            ClaudeRequest(
                feature = AiFeature.RECEIPT,
                tier = ModelTier.SMART,
                system = listOf(SystemBlock(INSTRUCTIONS), SystemBlock(categoryText, cache = true)),
                messages = messages,
                effort = "medium",
                outputSchema = SCHEMA,
            ),
        )
        return toResult(answer, offered, idOf, prepared.warnings)
    }

    private fun toResult(
        answer: JsonObject,
        categories: List<CategoryOption>,
        idOf: Map<String, String>,
        preparationWarnings: List<String>,
    ): ReceiptSplitResult {
        val warnings = ArrayList(preparationWarnings)
        warnings += answer.strings("warnings")
        if (answer.bool("is_receipt") == false) {
            return ReceiptSplitResult(warnings = (warnings + "That does not look like a receipt.").distinct())
        }
        var unreadable = 0
        val items = answer.objects("items").mapNotNull { row ->
            val magnitude = Money.parseCents(row.str("amount"))
            val description = row.str("description")?.trim().orEmpty()
            if (magnitude == null || magnitude == 0L) {
                if (magnitude == null) unreadable++
                return@mapNotNull null
            }
            ReceiptItem(
                description = description.ifEmpty { "Item" },
                cents = if (row.bool("is_discount") == true) -magnitude else magnitude,
                subcategoryId = row.str("subcategory")?.trim()?.uppercase()?.let(idOf::get),
                confidence = (row.num("confidence") ?: 0.0).coerceIn(0.0, 1.0).toFloat(),
                taxable = row.bool("taxable"),
            )
        }
        if (unreadable > 0) warnings += "$unreadable line(s) could not be read; their cost is spread over the other groups."

        val tax = Money.parseCents(answer.str("tax_total"))
        val total = Money.parseCents(answer.str("total"))
        val names = categories.associate { it.subcategoryId to "${it.categoryName} > ${it.subcategoryName}" }
        val built = buildGroups(items, tax, total, names)
        return ReceiptSplitResult(
            merchant = answer.str("merchant")?.trim()?.takeIf(String::isNotEmpty),
            date = parseIsoDate(answer.str("date")),
            totalCents = built.totalCents,
            groups = built.groups,
            warnings = (warnings + built.warnings).distinct(),
            taxCents = tax,
        )
    }

    internal class Built(val groups: List<ReceiptLineGroup>, val totalCents: Long?, val warnings: List<String>)

    internal companion object {
        /**
         * Groups [items] by subcategory and shares out everything that is not an item, in cents:
         *  1. each group starts with the sum of its lines (discount lines subtract);
         *  2. the printed tax is shared in proportion to the group's taxable lines when the
         *     receipt marks them (in Ontario basic groceries carry no HST), otherwise in
         *     proportion to the groups' pre-tax sums;
         *  3. whatever still separates the parts from the printed total (a tip, a bottle deposit,
         *     cash rounding, a coupon applied at the bottom, a misread line) is shared in
         *     proportion to the pre-tax sums.
         * Shares use the largest-remainder method, so the groups add up to [totalCents] exactly.
         * Without a printed total the total is items plus tax.
         */
        fun buildGroups(
            items: List<ReceiptItem>,
            taxCents: Long?,
            totalCents: Long?,
            subcategoryNames: Map<String, String> = emptyMap(),
        ): Built {
            val warnings = ArrayList<String>()
            if (items.isEmpty()) {
                if (totalCents == null) return Built(emptyList(), null, listOf("No items could be read from the receipt."))
                return Built(
                    listOf(ReceiptLineGroup(UNCATEGORISED, totalCents)),
                    totalCents,
                    listOf("No items could be read from the receipt, so it was not split."),
                )
            }
            // Keep groups in order of first appearance; uncategorised lines form their own group.
            val keys = items.map { it.subcategoryId }.distinct()
            val members = keys.map { key -> items.filter { it.subcategoryId == key } }
            var sums = members.map { group -> group.sumOf { it.cents } }

            // A group that is negative before tax (a discount filed apart from what it discounts)
            // cannot be a split part. Fold everything into one group and let the reviewer split it.
            if (sums.any { it <= 0 }) {
                val itemSum = sums.sum()
                val total = totalCents ?: (itemSum + (taxCents ?: 0))
                val message = "The discounts on this receipt could not be matched to its items, so it was not split."
                return if (total > 0) Built(listOf(ReceiptLineGroup(UNCATEGORISED, total, items = items.map { it.description })), total, listOf(message))
                else Built(emptyList(), totalCents, listOf(message))
            }

            val itemSum = sums.sum()
            val tax = (taxCents ?: 0).coerceAtLeast(0)
            val total = totalCents ?: (itemSum + tax)

            val taxableSums = members.map { group -> group.filter { it.taxable == true }.sumOf { it.cents }.coerceAtLeast(0) }
            val flagsKnown = items.all { it.taxable != null } && taxableSums.sum() > 0
            val taxShares = allocateProportionally(tax, if (flagsKnown) taxableSums else sums)
            sums = sums.zip(taxShares) { a, b -> a + b }

            val residual = total - sums.sum()
            if (residual != 0L) {
                val shares = allocateProportionally(residual, members.map { group -> group.sumOf { it.cents } })
                sums = sums.zip(shares) { a, b -> a + b }
                if (abs(residual) > maxOf(RESIDUAL_WARNING_CENTS, total / 50)) {
                    val what = if (residual > 0) "more" else "less"
                    warnings += "The receipt total is ${Money.format(abs(residual))} $what than its items and tax; " +
                        "the difference was shared across the groups. Check the amounts."
                }
            }
            if (total <= 0 || sums.any { it <= 0 }) {
                return Built(
                    if (total > 0) listOf(ReceiptLineGroup(UNCATEGORISED, total, items = items.map { it.description })) else emptyList(),
                    totalCents,
                    warnings + "The amounts on this receipt do not add up, so it was not split.",
                )
            }
            check(sums.sum() == total) { "Receipt groups do not add up" }

            val groups = keys.indices.map { i ->
                val positive = members[i].filter { it.cents > 0 }
                val weight = positive.sumOf { it.cents }
                ReceiptLineGroup(
                    label = keys[i]?.let { subcategoryNames[it] } ?: UNCATEGORISED,
                    amountCents = sums[i],
                    suggestedSubcategoryId = keys[i],
                    // Amount-weighted, so one doubtful pack of gum does not drag down a grocery run.
                    confidence = if (keys[i] == null || weight == 0L) null else {
                        (positive.sumOf { it.confidence.toDouble() * it.cents } / weight).toFloat()
                    },
                    items = members[i].map { it.description },
                )
            }
            return Built(groups, total, warnings)
        }

        const val UNCATEGORISED = "Uncategorised"
        private const val RESIDUAL_WARNING_CENTS = 25L

        val INSTRUCTIONS = """
            You read photos of shop and restaurant receipts for a Canadian household budgeting app (Guelph, Ontario; amounts in Canadian dollars). The household wants one purchase split across its own budget categories, for example the groceries, the clothing and the toys on one department-store receipt. You read the receipt and suggest a subcategory for each line; the app does all the arithmetic, so report the figures exactly as printed and do not adjust anything to make it add up.

            Lines
            List every purchased line with its line total as printed (the extended price when a quantity is shown), digits and decimal point only. A discount, coupon or price adjustment printed as its own line is listed as its own line with "is_discount": true, its amount without a sign, and the same subcategory as the item it reduces (the line just above it, unless the receipt says otherwise). Bottle deposits and environmental fees are lines too, filed with the product they belong to. Do not list subtotal, tax, total, tender, change, loyalty-point or card-slip lines as items.

            Tax
            Give the total sales tax printed on the receipt (HST in Ontario; add the lines together if several taxes are shown), or null when none is printed. Receipts usually mark which lines are taxable with a letter or symbol beside the price, explained in a legend near the totals (for example "H" for HST). Set "taxable" per line from those marks. When the receipt has no such marks, return null for "taxable" on every line instead of inferring it from the kind of product.

            Total, merchant, date
            Give the final total the customer paid as printed, including any tip that is written in, or null if it is torn off or unreadable. Give the merchant name as printed at the top and the purchase date as YYYY-MM-DD (null if it is not shown); the app uses the merchant, date and total to find the matching card transaction.

            Subcategories
            You are given the household's expense subcategories with short codes. For each line pick the code a person in the household would most likely use, from the item text (receipt abbreviations are terse: decode them from the shop and the neighbouring lines) and the kind of shop. Give a confidence from 0 to 1. When a line is unreadable or could be anything, return null rather than a guess; the reviewer assigns those.

            Problems
            Use the warnings list, one plain sentence each, for things the reviewer should know: a receipt that is cut off or folded so lines are missing, a blurred figure, several receipts in one photo (read only the clearest one and say so). If the image is not a receipt at all, set "is_receipt" to false and return no lines.
        """.trimIndent()

        val SCHEMA = Schema.obj(
            "is_receipt" to Schema.boolean(),
            "merchant" to Schema.nullable(Schema.string()),
            "date" to Schema.nullable(Schema.string("YYYY-MM-DD")),
            "items" to Schema.array(
                Schema.obj(
                    "description" to Schema.string("The line as printed"),
                    "amount" to Schema.string("Line total as printed, digits and decimal point only, no sign"),
                    "is_discount" to Schema.boolean("True for a discount or coupon line"),
                    "taxable" to Schema.nullable(Schema.boolean("From the receipt's tax marks; null when it has none")),
                    "subcategory" to Schema.nullable(Schema.string("A subcategory code such as S4, or null")),
                    "confidence" to Schema.number("0 to 1"),
                ),
            ),
            "tax_total" to Schema.nullable(Schema.string("Total sales tax as printed")),
            "total" to Schema.nullable(Schema.string("Final total paid as printed")),
            "warnings" to Schema.array(Schema.string()),
        )
    }
}
