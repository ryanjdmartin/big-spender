package com.publabs.bigspender.data.seed

import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.entity.Category
import com.publabs.bigspender.data.entity.CategoryRule
import com.publabs.bigspender.data.entity.Subcategory
import com.publabs.bigspender.data.model.AccountType
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.Institution
import com.publabs.bigspender.domain.util.Uuid5
import java.math.BigDecimal
import java.math.RoundingMode

/** Everything a fresh install starts with. */
data class SeedPlan(
    val accounts: List<Account>,
    val categories: List<Category>,
    val subcategories: List<Subcategory>,
    val rules: List<CategoryRule>,
)

/**
 * Builds the first-run data from the sheet-seed CSVs (pure, so it is unit-tested on the JVM).
 *
 * Ids are deterministic (UUIDv5 of a stable name), `updatedAt` is 0 and `fieldClocks` is empty, so
 * two phones that seed independently hold byte-identical rows: they merge instead of duplicating,
 * and any real edit (which carries a clock) wins over the seed value.
 *
 * CSV format: `category,subcategory,monthly_budget,keyword,keyword,...` with a header line.
 */
object SeedData {

    fun build(expenseCsv: String, incomeCsv: String): SeedPlan {
        val categories = ArrayList<Category>()
        val subcategories = ArrayList<Subcategory>()
        val rules = LinkedHashMap<String, CategoryRule>()
        parse(expenseCsv, CategoryKind.EXPENSE, categories, subcategories, rules)
        parse(incomeCsv, CategoryKind.INCOME, categories, subcategories, rules)
        return SeedPlan(accounts(), categories, subcategories, rules.values.toList())
    }

    fun categoryId(kind: CategoryKind, category: String): String = Uuid5.of("category:$kind/$category")

    fun subcategoryId(kind: CategoryKind, category: String, subcategory: String): String =
        Uuid5.of("subcategory:$kind/$category/$subcategory")

    fun accountId(slug: String): String = Uuid5.of("account:$slug")

    fun accounts(): List<Account> = listOf(
        account("cibc-visa", "CIBC Visa", Institution.CIBC, AccountType.CREDIT_CARD, "Ryan", "com.cibc.android.mobi", 0),
        account("bmo-mastercard", "BMO Mastercard", Institution.BMO, AccountType.CREDIT_CARD, "Julie", "com.bmo.mobile", 1),
        account("td-chequing", "TD Chequing", Institution.TD, AccountType.CHEQUING, "Shared", "com.td", 2),
        account(
            "scotiabank-chequing", "Scotiabank Chequing", Institution.SCOTIABANK, AccountType.CHEQUING,
            "Shared", "com.scotiabank.banking", 3,
        ),
    )

    private fun account(
        slug: String,
        name: String,
        institution: Institution,
        type: AccountType,
        ownerLabel: String,
        notificationPackage: String,
        sortOrder: Int,
    ) = Account(
        id = accountId(slug),
        name = name,
        institution = institution,
        type = type,
        ownerLabel = ownerLabel,
        notificationPackage = notificationPackage,
        sortOrder = sortOrder,
    )

    private fun parse(
        csv: String,
        kind: CategoryKind,
        categories: MutableList<Category>,
        subcategories: MutableList<Subcategory>,
        rules: MutableMap<String, CategoryRule>,
    ) {
        val direction = if (kind == CategoryKind.EXPENSE) Direction.EXPENSE else Direction.INCOME
        val seenCategories = HashMap<String, Int>()
        val lines = csv.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.drop(1)
        for (line in lines) {
            val cells = line.split(',').map { it.trim() }
            if (cells.size < 2 || cells[0].isEmpty() || cells[1].isEmpty()) continue
            val categoryName = cells[0]
            val subcategoryName = cells[1]
            val catId = categoryId(kind, categoryName)
            if (categoryName !in seenCategories) {
                seenCategories[categoryName] = 0
                categories += Category(id = catId, name = categoryName, kind = kind, sortOrder = seenCategories.size - 1)
            }
            val position = seenCategories.getValue(categoryName)
            seenCategories[categoryName] = position + 1
            val subId = subcategoryId(kind, categoryName, subcategoryName)
            subcategories += Subcategory(
                id = subId,
                categoryId = catId,
                name = subcategoryName,
                monthlyBudgetCents = parseCents(cells.getOrNull(2)),
                sortOrder = position,
            )
            for (keyword in cells.drop(3).filter { it.isNotEmpty() }) {
                for ((pattern, priority) in patternsFor(keyword)) {
                    val id = Uuid5.of("rule:$kind/${pattern.lowercase()}")
                    // First keyword wins if the sheet lists the same one twice.
                    if (id !in rules) {
                        rules[id] = CategoryRule(
                            id = id,
                            pattern = pattern,
                            isRegex = false,
                            subcategoryId = subId,
                            direction = direction,
                            priority = priority,
                            note = "From the spreadsheet's autofill keywords",
                        )
                    }
                }
            }
        }
    }

    /**
     * Keyword -> rule patterns. The sheet's "Wal-Mart Grocery" / "Wal-Mart Household" were a manual
     * split, not text that appears on statements: Walmart becomes a low-priority Grocery rule (both
     * spellings) and the household part is left to receipt splitting.
     */
    private fun patternsFor(keyword: String): List<Pair<String, Int>> {
        val lower = keyword.lowercase()
        return when {
            lower == "wal-mart grocery" ->
                listOf("wal-mart" to CategoryRule.LOW_PRIORITY, "walmart" to CategoryRule.LOW_PRIORITY)
            lower.startsWith("wal-mart") -> emptyList()
            else -> listOf(keyword to CategoryRule.DEFAULT_PRIORITY)
        }
    }

    /** "332.45" -> 33245. Blank, unparsable or zero means "no budget". */
    private fun parseCents(text: String?): Long? {
        val amount = text?.trim()?.takeIf { it.isNotEmpty() }?.toBigDecimalOrNull() ?: return null
        val cents = amount.multiply(BigDecimal(100)).setScale(0, RoundingMode.HALF_UP).toLong()
        return cents.takeIf { it > 0 }
    }
}
