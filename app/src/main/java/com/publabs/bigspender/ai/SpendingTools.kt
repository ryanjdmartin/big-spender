package com.publabs.bigspender.ai

import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.domain.report.DateRange
import com.publabs.bigspender.domain.report.EntryKind
import com.publabs.bigspender.domain.report.GroupBy
import com.publabs.bigspender.domain.report.PeriodComparison
import com.publabs.bigspender.domain.report.ReportData
import com.publabs.bigspender.domain.report.ReportEntry
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

internal data class CategoryInfo(
    val subcategoryId: String,
    val subcategoryName: String,
    val categoryId: String,
    val categoryName: String,
    val kind: CategoryKind,
    val monthlyBudgetCents: Long?,
)

internal data class AccountInfo(val id: String, val name: String)

/** A transaction as listed by the search tool (raw, before exclusions and reconciliation). */
internal data class TransactionHit(
    val date: LocalDate,
    val merchant: String,
    val description: String,
    val amountCents: Long,
    val direction: Direction,
    val accountId: String,
    val subcategoryId: String?,
    val excluded: Boolean = false,
    val linked: Boolean = false,
    val provisional: Boolean = false,
    /** The transaction's real id. It never crosses the API: the model sees a short code (T1). */
    val id: String = "",
)

/**
 * Everything the chat tools read. Implemented over the repositories; faked in tests.
 *
 * Totals come from `domain/report` ([ReportData], built by `ReportEngine` / `ReportService`), the
 * same aggregation the Overview and Budget screens show, so a chat answer cannot disagree with them.
 */
internal interface SpendingData {
    /** What counts in [range], after exclusions and reconciliation (`ReportService.load`). */
    suspend fun report(range: DateRange): ReportData

    /** Two periods side by side (`ReportService.compare`). */
    suspend fun compare(current: DateRange, previous: DateRange): PeriodComparison =
        PeriodComparison(report(current), report(previous))

    suspend fun categories(): List<CategoryInfo>
    suspend fun accounts(): List<AccountInfo>
    suspend fun search(text: String?, from: LocalDate?, to: LocalDate?, limit: Int): List<TransactionHit>
}

internal class ToolOutcome(val content: String, val isError: Boolean = false)

/**
 * The local tools of the assistant chat, for one question. The model chooses the tool and its
 * arguments; every figure it gets back is computed here from [SpendingData], formatted as dollars,
 * so the model never adds, subtracts or divides anything itself. Aggregating tools hand back a
 * `result_id`; `show_chart` turns such a result into the [chart] of the answer without the model
 * retyping numbers.
 */
internal class SpendingToolbox(private val data: SpendingData, private val today: LocalDate) {

    /** The chart requested with `show_chart`, if any. */
    var chart: ChartSpec? = null
        private set

    private class Chartable(val title: String, val type: ChartType, val series: List<ChartSeries>)

    /** Changes proposed with the `propose_*` tools, for the user to confirm. Nothing here is applied. */
    val actions = ArrayList<ProposedAction>()

    private val results = HashMap<String, Chartable>()
    private val codeById = HashMap<String, String>()
    private val rowByCode = HashMap<String, TransactionHit>()
    private var categoriesCache: List<CategoryInfo>? = null
    private var accountsCache: List<AccountInfo>? = null

    private class BadInput(message: String) : Exception(message)

    suspend fun run(name: String, input: JsonObject): ToolOutcome = try {
        val result = when (name) {
            "list_categories" -> listCategories()
            "spending_summary" -> spendingSummary(input)
            "compare_periods" -> comparePeriods(input)
            "search_transactions" -> searchTransactions(input)
            "budget_status" -> budgetStatus(input)
            "show_chart" -> showChart(input)
            "propose_categorize" -> proposeCategorize(input)
            "propose_exclusion" -> proposeExclusion(input)
            "propose_link" -> proposeLink(input)
            "propose_rule" -> proposeRule(input)
            else -> throw BadInput("Unknown tool '$name'.")
        }
        ToolOutcome(result.toString())
    } catch (e: BadInput) {
        ToolOutcome(e.message.orEmpty(), isError = true)
    }

    // ---- tools -----------------------------------------------------------------------------------

    private suspend fun listCategories(): JsonObject {
        val categories = categories()
        val accounts = accounts()
        return buildJsonObject {
        putJsonArray("categories") {
            categories.groupBy { it.categoryId }.values.forEach { subs ->
                add(
                    buildJsonObject {
                        put("category", subs.first().categoryName)
                        put("kind", subs.first().kind.name.lowercase())
                        putJsonArray("subcategories") {
                            subs.forEach { sub ->
                                add(
                                    buildJsonObject {
                                        put("name", sub.subcategoryName)
                                        sub.monthlyBudgetCents?.let { put("monthly_budget", Money.format(it)) }
                                    },
                                )
                            }
                        }
                    },
                )
            }
        }
        putJsonArray("accounts") { accounts.forEach { add(it.name) } }
        }
    }

    private suspend fun spendingSummary(input: JsonObject): JsonObject {
        val (from, to) = range(input, "from", "to")
        val kind = kind(input)
        val groupBy = input.str("group_by")?.lowercase() ?: "category"
        val filter = filter(input.obj("filters"))
        val report = data.report(DateRange(from, to)).filtered(filter::matches)
        val groups = group(report, groupBy, kind)
        val shown = top(groups, input.long("top_n")?.toInt(), keepAll = groupBy == "month")
        val total = report.total(kind)
        val counted = report.entries.filter { it.kind == kind }
        val noun = if (kind == EntryKind.INCOME) "Income" else "Spending"
        val title = "$noun by $groupBy, $from to $to" + filter.describe()
        val id = remember(
            Chartable(title, if (groupBy == "month") ChartType.LINE else ChartType.BAR, listOf(ChartSeries(noun, shown.map { ChartPoint(it.label, it.cents) }))),
        )
        return buildJsonObject {
            put("result_id", id)
            put("from", from.toString())
            put("to", to.toString())
            put("direction", kind.name.lowercase())
            put("group_by", groupBy)
            filter.describe().takeIf { it.isNotEmpty() }?.let { put("filters", it.trim().removePrefix("(").removeSuffix(")")) }
            put("total", Money.format(total))
            put("transactions", counted.distinctBy { it.transactionId }.size)
            putJsonArray("groups") {
                shown.forEach { g ->
                    add(
                        buildJsonObject {
                            put("label", g.label)
                            put("amount", Money.format(g.cents))
                            put("share_of_total", percent(g.cents, total))
                            put("transactions", g.count)
                        },
                    )
                }
            }
            if (counted.isEmpty()) put("note", "Nothing matched in this period.")
        }
    }

    private suspend fun comparePeriods(input: JsonObject): JsonObject {
        val (aFrom, aTo) = range(input, "a_from", "a_to")
        val (bFrom, bTo) = range(input, "b_from", "b_to")
        val kind = kind(input)
        val groupBy = input.str("group_by")?.lowercase() ?: "category"
        if (groupBy == "month") throw BadInput("compare_periods cannot group by month; use category, subcategory, merchant or account.")
        val filter = filter(input.obj("filters"))
        // Period B is the one being asked about; A is what it is compared with.
        val periods = data.compare(current = DateRange(bFrom, bTo), previous = DateRange(aFrom, aTo))
        val a = periods.previous.filtered(filter::matches)
        val b = periods.current.filtered(filter::matches)
        val groupsA = group(a, groupBy, kind).associateBy { it.label }
        val groupsB = group(b, groupBy, kind).associateBy { it.label }
        val labels = (groupsA.keys + groupsB.keys)
            .sortedWith(compareByDescending<String> { maxOf(groupsA[it]?.cents ?: 0, groupsB[it]?.cents ?: 0) }.thenBy { it })
            .take((input.long("top_n")?.toInt() ?: DEFAULT_TOP).coerceIn(1, MAX_TOP))
        val totalA = a.total(kind)
        val totalB = b.total(kind)
        val nameA = "$aFrom to $aTo"
        val nameB = "$bFrom to $bTo"
        val noun = if (kind == EntryKind.INCOME) "Income" else "Spending"
        val id = remember(
            Chartable(
                "$noun by $groupBy" + filter.describe(),
                ChartType.BAR,
                listOf(
                    ChartSeries(nameA, labels.map { ChartPoint(it, groupsA[it]?.cents ?: 0) }),
                    ChartSeries(nameB, labels.map { ChartPoint(it, groupsB[it]?.cents ?: 0) }),
                ),
            ),
        )
        return buildJsonObject {
            put("result_id", id)
            put("direction", kind.name.lowercase())
            put("group_by", groupBy)
            put("period_a", nameA)
            put("period_b", nameB)
            put("total_a", Money.format(totalA))
            put("total_b", Money.format(totalB))
            putChange(totalA, totalB)
            putJsonArray("groups") {
                labels.forEach { label ->
                    val ca = groupsA[label]?.cents ?: 0
                    val cb = groupsB[label]?.cents ?: 0
                    add(
                        buildJsonObject {
                            put("label", label)
                            put("a", Money.format(ca))
                            put("b", Money.format(cb))
                            putChange(ca, cb)
                        },
                    )
                }
            }
            put("note", "change is period B minus period A.")
        }
    }

    private suspend fun searchTransactions(input: JsonObject): JsonObject {
        val from = date(input, "from", required = false)
        val to = date(input, "to", required = false)
        if (from != null && to != null && to.isBefore(from)) throw BadInput("'to' is before 'from'.")
        val limit = (input.long("limit")?.toInt() ?: 20).coerceIn(1, MAX_SEARCH)
        val text = input.str("text")?.trim()?.takeIf(String::isNotEmpty)
        // One extra row tells us whether more exist than are listed.
        val uncategorisedOnly = input.bool("uncategorised_only") == true
        val hits = if (uncategorisedOnly) {
            data.search(text, from, to, SCAN_FOR_UNCATEGORISED).filter { it.subcategoryId == null }
        } else {
            data.search(text, from, to, limit + 1)
        }
        val listed = hits.take(limit)
        val names = categories().associate { it.subcategoryId to "${it.categoryName} > ${it.subcategoryName}" }
        val accountNames = accounts().associate { it.id to it.name }
        return buildJsonObject {
            put("listed", listed.size)
            put("more_exist", hits.size > limit)
            put("listed_total_out", Money.format(listed.filter { it.direction == Direction.EXPENSE }.sumOf { it.amountCents }))
            put("listed_total_in", Money.format(listed.filter { it.direction == Direction.INCOME }.sumOf { it.amountCents }))
            putJsonArray("transactions") {
                listed.forEach { hit ->
                    add(
                        buildJsonObject {
                            codeFor(hit)?.let { put("id", it) }
                            put("date", hit.date.toString())
                            put("merchant", hit.merchant.ifBlank { hit.description })
                            if (hit.description.isNotBlank() && !hit.description.equals(hit.merchant, ignoreCase = true)) put("bank_text", hit.description)
                            put("amount", Money.format(hit.amountCents))
                            put("direction", if (hit.direction == Direction.INCOME) "in" else "out")
                            put("account", accountNames[hit.accountId] ?: "Unknown account")
                            put("category", hit.subcategoryId?.let(names::get) ?: "Uncategorised")
                            val flags = listOfNotNull(
                                "excluded from totals".takeIf { hit.excluded },
                                "linked transfer, card payment or reimbursement".takeIf { hit.linked },
                                "pending".takeIf { hit.provisional },
                            )
                            if (flags.isNotEmpty()) put("flags", flags.joinToString("; "))
                        },
                    )
                }
            }
            put(
                "note",
                "Newest first. The listed totals are raw sums of the rows shown, including flagged rows; " +
                    "use spending_summary for totals that follow the household's exclusion and reconciliation rules.",
            )
        }
    }

    private suspend fun budgetStatus(input: JsonObject): JsonObject {
        val month = input.str("month")?.trim()?.let { runCatching { YearMonth.parse(it) }.getOrNull() }
            ?: throw BadInput("'month' must look like 2026-03.")
        val from = month.atDay(1)
        val to = month.atEndOfMonth()
        val report = data.report(DateRange(from, to))
        val rows = report.budgetVsActualTotals().filter { (it.budgetCents ?: 0) > 0 }
            .map { Triple("${it.categoryName} > ${it.subcategoryName}", it.budgetCents!!, it.actualCents) }
            .sortedWith(compareByDescending<Triple<String, Long, Long>> { it.third - it.second }.thenBy { it.first })
        val totalBudget = rows.sumOf { it.second }
        val totalSpent = rows.sumOf { it.third }
        // Everything else that counts as spending: subcategories without a budget and uncategorised rows.
        val unbudgeted = report.summary().expenseCents - totalSpent
        val id = remember(
            Chartable(
                "Budget and spending, $month",
                ChartType.BAR,
                listOf(
                    ChartSeries("Budget", rows.map { ChartPoint(it.first, it.second) }),
                    ChartSeries("Spent", rows.map { ChartPoint(it.first, it.third) }),
                ),
            ),
        )
        return buildJsonObject {
            put("result_id", id)
            put("month", month.toString())
            if (month == YearMonth.from(today)) {
                put("month_progress", "day ${today.dayOfMonth} of ${month.lengthOfMonth()} (${percent(today.dayOfMonth.toLong(), month.lengthOfMonth().toLong())} of the month gone)")
            } else if (from.isAfter(today)) {
                put("month_progress", "this month has not started")
            }
            put("total_budget", Money.format(totalBudget))
            put("total_spent_in_budgeted_subcategories", Money.format(totalSpent))
            put("total_remaining", signed(totalBudget - totalSpent))
            put("spent_in_subcategories_without_a_budget", Money.format(unbudgeted))
            putJsonArray("subcategories") {
                rows.forEach { (label, budget, used) ->
                    add(
                        buildJsonObject {
                            put("label", label)
                            put("budget", Money.format(budget))
                            put("spent", Money.format(used))
                            put("remaining", signed(budget - used))
                            put("used", percent(used, budget))
                            if (used > budget) put("status", "over budget")
                        },
                    )
                }
            }
            if (rows.isEmpty()) put("note", "No subcategory has a monthly budget set.")
            else put("note", "Sorted from most over budget to most under. A negative remaining amount means over budget.")
        }
    }

    // ---- proposals --------------------------------------------------------------------------------

    private suspend fun proposeCategorize(input: JsonObject): JsonObject {
        val rows = chosen(input)
        val sub = subcategory(input)
        val teach = input.bool("teach_merchant") == true
        val where = "${sub.categoryName} > ${sub.subcategoryName}"
        return propose(
            ProposedAction(
                id = nextActionId(),
                kind = ActionKind.CATEGORIZE,
                title = "File ${count(rows)} under $where" + if (teach) ", and remember it for ${if (rows.size == 1) "this merchant" else "these merchants"}" else "",
                details = rows.map(::line),
                transactionIds = rows.map { it.id },
                subcategoryId = sub.subcategoryId,
                teach = teach,
            ),
        )
    }

    private fun proposeExclusion(input: JsonObject): JsonObject {
        val rows = chosen(input)
        val exclude = input.bool("exclude") ?: true
        return propose(
            ProposedAction(
                id = nextActionId(),
                kind = if (exclude) ActionKind.EXCLUDE else ActionKind.INCLUDE,
                title = if (exclude) "Leave ${count(rows)} out of totals" else "Count ${count(rows)} in totals again",
                details = rows.map(::line),
                transactionIds = rows.map { it.id },
            ),
        )
    }

    private fun proposeLink(input: JsonObject): JsonObject {
        val rows = chosen(input)
        val type = when (input.str("type")?.lowercase()) {
            "transfer" -> LinkType.INTERNAL_TRANSFER
            "card_payment" -> LinkType.CARD_PAYMENT
            "reimbursement" -> LinkType.REIMBURSEMENT
            else -> throw BadInput("'type' must be transfer, card_payment or reimbursement.")
        }
        if (rows.size < 2 && type != LinkType.CARD_PAYMENT) throw BadInput("A ${input.str("type")} link needs both transactions.")
        if (rows.size > MAX_LINK_ROWS) throw BadInput("A link joins at most $MAX_LINK_ROWS transactions.")
        if (rows.any { it.linked }) throw BadInput("One of those transactions is already linked. Its link has to be undone first, under Transfers & payments.")
        val title = when (type) {
            LinkType.INTERNAL_TRANSFER -> "Link as a transfer between your accounts (neither side counts)"
            LinkType.CARD_PAYMENT -> "Link as a credit-card payment (left out of spending)"
            LinkType.REIMBURSEMENT -> "Link as a reimbursement (the deposit reduces the expense)"
        }
        return propose(
            ProposedAction(
                id = nextActionId(),
                kind = ActionKind.LINK,
                title = title,
                details = rows.map(::line),
                transactionIds = rows.map { it.id },
                linkType = type,
            ),
        )
    }

    private suspend fun proposeRule(input: JsonObject): JsonObject {
        val text = input.str("text")?.trim().orEmpty()
        if (text.length < MIN_RULE_TEXT) throw BadInput("'text' must be at least $MIN_RULE_TEXT characters, or the rule would match too much.")
        val sub = subcategory(input)
        return propose(
            ProposedAction(
                id = nextActionId(),
                kind = ActionKind.ADD_RULE,
                title = "Add a rule: descriptions containing \"$text\" go to ${sub.categoryName} > ${sub.subcategoryName}",
                details = listOf("It applies to uncategorised and future transactions."),
                subcategoryId = sub.subcategoryId,
                pattern = text,
            ),
        )
    }

    private fun propose(action: ProposedAction): JsonObject {
        if (actions.size >= MAX_ACTIONS) throw BadInput("That is enough proposals for one answer. Let the user decide on these first.")
        actions += action
        return buildJsonObject {
            put("status", "proposed, not applied")
            put("proposal", action.title)
            put("note", "A card with Confirm and Dismiss is shown under your answer. Nothing has changed, so do not say that it has.")
        }
    }

    private fun nextActionId(): String = "a${actions.size + 1}"

    private fun codeFor(hit: TransactionHit): String? {
        if (hit.id.isBlank()) return null
        return codeById.getOrPut(hit.id) { "T${codeById.size + 1}" }.also { rowByCode[it] = hit }
    }

    private fun chosen(input: JsonObject): List<TransactionHit> {
        val codes = input.strings("transaction_ids").map { it.uppercase() }.distinct()
        if (codes.isEmpty()) throw BadInput("'transaction_ids' is required: the ids (T1, T2, ...) that search_transactions returned.")
        if (codes.size > MAX_ACTION_ROWS) throw BadInput("At most $MAX_ACTION_ROWS transactions per proposal.")
        return codes.map {
            rowByCode[it] ?: throw BadInput("There is no transaction '$it' in this question's search results. Search again and use the ids it returns.")
        }
    }

    private suspend fun subcategory(input: JsonObject): CategoryInfo {
        val wanted = input.str("subcategory")?.trim()?.takeIf(String::isNotEmpty) ?: throw BadInput("'subcategory' is required.")
        val name = wanted.substringAfterLast('>').trim()
        val parent = wanted.substringBeforeLast('>', "").trim()
        val found = categories().filter {
            it.subcategoryName.equals(name, true) && (parent.isEmpty() || it.categoryName.equals(parent, true))
        }
        return when (found.size) {
            1 -> found.single()
            0 -> throw BadInput("No subcategory named '$wanted'. Call list_categories to see the names.")
            else -> throw BadInput("More than one subcategory is named '$wanted'. Give it as Category > Subcategory.")
        }
    }

    private fun count(rows: List<TransactionHit>): String = if (rows.size == 1) "1 transaction" else "${rows.size} transactions"

    private fun line(hit: TransactionHit): String =
        "${hit.date} · ${hit.merchant.ifBlank { hit.description }} · ${Money.format(hit.amountCents)} ${if (hit.direction == Direction.INCOME) "in" else "out"}"

    private fun showChart(input: JsonObject): JsonObject {
        val id = input.str("result_id")?.trim() ?: throw BadInput("'result_id' is required.")
        val source = results[id] ?: throw BadInput("No result '$id'. Use the result_id returned by spending_summary, compare_periods or budget_status in this conversation turn.")
        if (source.series.all { it.points.isEmpty() }) throw BadInput("That result has no rows to chart.")
        val type = when (input.str("chart_type")?.lowercase()) {
            "bar" -> ChartType.BAR
            "line" -> ChartType.LINE
            null -> source.type
            else -> throw BadInput("'chart_type' must be bar or line.")
        }
        chart = ChartSpec(type, input.str("title")?.trim()?.takeIf(String::isNotEmpty) ?: source.title, source.series)
        return buildJsonObject { put("status", "The chart will be shown under your answer.") }
    }

    // ---- helpers ---------------------------------------------------------------------------------

    private class Group(val label: String, val cents: Long, val count: Int)

    private fun ReportData.total(kind: EntryKind): Long =
        summary().let { if (kind == EntryKind.INCOME) it.incomeCents else it.expenseCents }

    /**
     * The report's own totals ([ReportData.totalsBy] / [ReportData.totalsByMonth]) under the labels
     * the model sees. Nothing is added up here except groups that end up with the same label.
     */
    private suspend fun group(report: ReportData, groupBy: String, kind: EntryKind): List<Group> {
        val by = when (groupBy) {
            "category" -> GroupBy.CATEGORY
            "subcategory" -> GroupBy.SUBCATEGORY
            "merchant" -> GroupBy.MERCHANT
            "account" -> GroupBy.ACCOUNT
            "month" -> {
                // Every month of the range in order, including empty ones, so a trend line has no gaps.
                val counts = report.entries.filter { it.kind == kind }.groupBy { it.month }
                    .mapValues { (_, members) -> members.distinctBy { it.transactionId }.size }
                return report.totalsByMonth(kind).map { Group(it.month.toString(), it.amountCents, counts[it.month] ?: 0) }
            }
            else -> throw BadInput("'group_by' must be one of category, subcategory, month, merchant, account.")
        }
        val accountNames = if (by == GroupBy.ACCOUNT) accounts().associate { it.id to it.name } else emptyMap()
        val labelled = report.totalsBy(by, kind).map { total ->
            val label = when (by) {
                GroupBy.CATEGORY -> if (total.key == null) UNCATEGORISED else total.label
                GroupBy.SUBCATEGORY -> when (val sub = report.catalog.subcategories[total.key]) {
                    null -> if (total.key == null) UNCATEGORISED else total.label
                    else -> "${sub.categoryName} > ${sub.name}"
                }
                GroupBy.MERCHANT -> total.label
                GroupBy.ACCOUNT -> accountNames[total.key] ?: "Unknown account"
            }
            Group(label, total.amountCents, total.transactionCount)
        }
        return labelled.groupBy { it.label }
            .map { (label, same) -> if (same.size == 1) same.single() else Group(label, same.sumOf { it.cents }, same.sumOf { it.count }) }
            .sortedWith(compareByDescending<Group> { it.cents }.thenBy { it.label })
    }

    private fun top(groups: List<Group>, requested: Int?, keepAll: Boolean): List<Group> {
        val n = (requested ?: DEFAULT_TOP).coerceIn(1, MAX_TOP)
        if (keepAll || groups.size <= n) return groups
        val rest = groups.drop(n)
        return groups.take(n) + Group("Other (${rest.size} more)", rest.sumOf { it.cents }, rest.sumOf { it.count })
    }

    private class Filter(
        val categoryIds: Set<String>?,
        val subcategoryIds: Set<String>?,
        val accountIds: Set<String>?,
        val merchant: String?,
        val uncategorisedOnly: Boolean,
        val labels: List<String>,
    ) {
        fun matches(f: ReportEntry): Boolean =
            (categoryIds == null || f.categoryId in categoryIds) &&
                (subcategoryIds == null || f.subcategoryId in subcategoryIds) &&
                (accountIds == null || f.accountId in accountIds) &&
                (merchant == null || f.merchant.contains(merchant, ignoreCase = true)) &&
                (!uncategorisedOnly || f.subcategoryId == null)

        fun describe(): String = if (labels.isEmpty()) "" else " (" + labels.joinToString(", ") + ")"
    }

    private suspend fun filter(input: JsonObject?): Filter {
        if (input == null) return Filter(null, null, null, null, false, emptyList())
        val labels = ArrayList<String>()
        val categories = categories()
        var uncategorised = false

        val categoryIds = input.str("category")?.trim()?.takeIf(String::isNotEmpty)?.let { wanted ->
            if (wanted.equals(UNCATEGORISED, true) || wanted.equals("uncategorized", true)) {
                uncategorised = true
                labels += UNCATEGORISED
                return@let null
            }
            categories.filter { it.categoryName.equals(wanted, true) || it.categoryId == wanted }.map { it.categoryId }.toSet()
                .ifEmpty { throw BadInput("No category named '$wanted'. Categories: ${categories.map { it.categoryName }.distinct().joinToString(", ")}.") }
                .also { labels += "category $wanted" }
        }
        val subcategoryIds = input.str("subcategory")?.trim()?.takeIf(String::isNotEmpty)?.let { wanted ->
            val name = wanted.substringAfterLast('>').trim()
            val parent = wanted.substringBeforeLast('>', "").trim()
            categories.filter {
                it.subcategoryId == wanted ||
                    (it.subcategoryName.equals(name, true) && (parent.isEmpty() || it.categoryName.equals(parent, true)))
            }.map { it.subcategoryId }.toSet()
                .ifEmpty { throw BadInput("No subcategory named '$wanted'. Call list_categories to see the names.") }
                .also { labels += "subcategory $wanted" }
        }
        val accountIds = input.str("account")?.trim()?.takeIf(String::isNotEmpty)?.let { wanted ->
            val all = accounts()
            all.filter { it.name.contains(wanted, true) || it.id == wanted }.map { it.id }.toSet()
                .ifEmpty { throw BadInput("No account matching '$wanted'. Accounts: ${all.joinToString(", ") { it.name }}.") }
                .also { labels += "account $wanted" }
        }
        val merchant = input.str("merchant")?.trim()?.takeIf(String::isNotEmpty)?.also { labels += "merchant containing \"$it\"" }
        return Filter(categoryIds, subcategoryIds, accountIds, merchant, uncategorised, labels)
    }

    private fun kind(input: JsonObject): EntryKind = when (input.str("direction")?.lowercase()) {
        null, "expense" -> EntryKind.EXPENSE
        "income" -> EntryKind.INCOME
        else -> throw BadInput("'direction' must be expense or income.")
    }

    private fun range(input: JsonObject, fromKey: String, toKey: String): Pair<LocalDate, LocalDate> {
        val from = date(input, fromKey, required = true)!!
        val to = date(input, toKey, required = true)!!
        if (to.isBefore(from)) throw BadInput("'$toKey' is before '$fromKey'.")
        if (ChronoUnit.DAYS.between(from, to) > MAX_RANGE_DAYS) throw BadInput("That range is too long; use at most ten years.")
        return from to to
    }

    private fun date(input: JsonObject, key: String, required: Boolean): LocalDate? {
        val text = input.str(key)?.trim()?.takeIf(String::isNotEmpty)
            ?: if (required) throw BadInput("'$key' is required (YYYY-MM-DD).") else return null
        return parseIsoDate(text) ?: throw BadInput("'$key' must be a date like 2026-03-31.")
    }

    private fun JsonObjectBuilder.putChange(a: Long, b: Long) {
        put("change", signed(b - a))
        put(
            "change_percent",
            if (a == 0L) (if (b == 0L) "0%" else "not applicable (nothing in period A)")
            else (if (b >= a) "+" else "-") + percent(abs(b - a), a),
        )
    }

    private fun signed(cents: Long): String = (if (cents > 0) "+" else "") + Money.format(cents)

    private fun percent(part: Long, whole: Long): String =
        if (whole == 0L) "0%" else "${(part * 100.0 / whole).roundToInt()}%"

    private fun remember(result: Chartable): String = "r${results.size + 1}".also { results[it] = result }

    private suspend fun categories(): List<CategoryInfo> = categoriesCache ?: data.categories().also { categoriesCache = it }
    private suspend fun accounts(): List<AccountInfo> = accountsCache ?: data.accounts().also { accountsCache = it }

    internal companion object {
        const val UNCATEGORISED = "Uncategorised"
        private const val DEFAULT_TOP = 15
        private const val MAX_TOP = 40
        private const val MAX_SEARCH = 50
        private const val MAX_RANGE_DAYS = 3660L
        private const val SCAN_FOR_UNCATEGORISED = 2000
        private const val MAX_ACTIONS = 6
        private const val MAX_ACTION_ROWS = 50
        private const val MAX_LINK_ROWS = 4
        private const val MIN_RULE_TEXT = 3

        private fun tool(name: String, description: String, required: List<String>, vararg properties: Pair<String, JsonObject>): JsonObject =
            buildJsonObject {
                put("name", name)
                put("description", description)
                put(
                    "input_schema",
                    buildJsonObject {
                        put("type", "object")
                        put("properties", JsonObject(properties.toMap()))
                        put("required", buildJsonArray { required.forEach { add(it) } })
                    },
                )
            }

        private val DATE = "Date as YYYY-MM-DD, inclusive."
        private val FILTERS = buildJsonObject {
            put("type", "object")
            put("description", "Optional. Only count amounts matching all of the given filters.")
            put(
                "properties",
                JsonObject(
                    mapOf(
                        "category" to Schema.string("Category name, e.g. Food. Use Uncategorised for amounts with no category."),
                        "subcategory" to Schema.string("Subcategory name, e.g. Grocery or Food > Grocery."),
                        "account" to Schema.string("Account name or part of it, e.g. Visa."),
                        "merchant" to Schema.string("Text the merchant name must contain."),
                    ),
                ),
            )
        }
        private val IDS = buildJsonObject {
            put("type", "array")
            put("items", buildJsonObject { put("type", "string") })
            put("description", "Transaction ids exactly as search_transactions returned them, e.g. [\"T1\", \"T4\"].")
        }
        private val DIRECTION = Schema.enumOf("expense (default) for spending, income for money received.", "expense", "income")
        private val TOP_N = buildJsonObject {
            put("type", "integer")
            put("description", "How many groups to return, largest first (default 15, at most 40). The rest are combined into one Other row.")
        }

        /** Tool definitions in a fixed order: they render first in the prompt, so they must not vary. */
        val DEFINITIONS: JsonArray = buildJsonArray {
            add(
                tool(
                    "list_categories",
                    "Lists the household's categories with their subcategories and monthly budgets, and the account names. " +
                        "Call it when you need the exact name of a category, subcategory or account for a filter, or the user asks what categories exist.",
                    emptyList(),
                ),
            )
            add(
                tool(
                    "spending_summary",
                    "Totals spending (or income) between two dates, grouped by category, subcategory, month, merchant or account, with the grand total. " +
                        "Call it for any question about how much was spent or received, on what, where, or how that changed month to month. " +
                        "Totals follow the household's rules: excluded transactions and transfers between their own accounts are left out, and reimbursements are subtracted from the expense they repay.",
                    listOf("from", "to", "group_by"),
                    "from" to Schema.string(DATE),
                    "to" to Schema.string(DATE),
                    "group_by" to Schema.enumOf("Use month for a trend over time.", "category", "subcategory", "month", "merchant", "account"),
                    "direction" to DIRECTION,
                    "filters" to FILTERS,
                    "top_n" to TOP_N,
                ),
            )
            add(
                tool(
                    "compare_periods",
                    "Compares spending (or income) in two date ranges, group by group, with the change in dollars and percent already worked out. " +
                        "Call it for questions such as this month against last month, or this year against the same months last year. Period A is the earlier or baseline period.",
                    listOf("a_from", "a_to", "b_from", "b_to"),
                    "a_from" to Schema.string(DATE),
                    "a_to" to Schema.string(DATE),
                    "b_from" to Schema.string(DATE),
                    "b_to" to Schema.string(DATE),
                    "group_by" to Schema.enumOf("Default category.", "category", "subcategory", "merchant", "account"),
                    "direction" to DIRECTION,
                    "filters" to FILTERS,
                    "top_n" to TOP_N,
                ),
            )
            add(
                tool(
                    "search_transactions",
                    "Lists individual transactions, newest first, whose merchant, bank text or note contains the given text. " +
                        "Call it to find specific purchases (when did we last pay the dentist, what was that charge from a shop) or to see what is behind a number. " +
                        "It lists rows; for totals use spending_summary with a merchant filter instead of adding rows up.",
                    emptyList(),
                    "text" to Schema.string("Text to look for. Leave out to list the most recent transactions in the date range."),
                    "from" to Schema.string("Optional. $DATE"),
                    "to" to Schema.string("Optional. $DATE"),
                    "limit" to buildJsonObject {
                        put("type", "integer")
                        put("description", "Rows to return (default 20, at most 50).")
                    },
                    "uncategorised_only" to buildJsonObject {
                        put("type", "boolean")
                        put("description", "Only rows with no category yet.")
                    },
                ),
            )
            add(
                tool(
                    "budget_status",
                    "Compares one month's spending with the monthly budget of each budgeted subcategory: budget, spent, remaining and percent used, plus totals. " +
                        "Call it for questions about being over or under budget or how much is left.",
                    listOf("month"),
                    "month" to Schema.string("The month as YYYY-MM."),
                ),
            )
            add(
                tool(
                    "show_chart",
                    "Attaches a chart of an earlier result to your answer. Call it at most once, after the data tool, when a picture helps: a trend over months (line) or a breakdown or comparison across groups (bar). " +
                        "The chart is drawn from the stored result, so you do not pass any numbers.",
                    listOf("result_id"),
                    "result_id" to Schema.string("The result_id returned by spending_summary, compare_periods or budget_status."),
                    "chart_type" to Schema.enumOf("Defaults to line for a month grouping and bar otherwise.", "bar", "line"),
                    "title" to Schema.string("Short chart title. Optional."),
                ),
            )
            add(
                tool(
                    "propose_categorize",
                    "Proposes filing transactions under a subcategory. The user sees a card and confirms or dismisses it; nothing changes until then. " +
                        "Call it when the user asks to categorise or recategorise particular transactions. Find them with search_transactions first.",
                    listOf("transaction_ids", "subcategory"),
                    "transaction_ids" to IDS,
                    "subcategory" to Schema.string("Subcategory name, e.g. Grocery or Food > Grocery."),
                    "teach_merchant" to buildJsonObject {
                        put("type", "boolean")
                        put("description", "True to also remember this category for the merchants involved, so their other and future purchases follow. Default false: a one-off.")
                    },
                ),
            )
            add(
                tool(
                    "propose_exclusion",
                    "Proposes leaving transactions out of all totals (or counting them again). Confirmed by the user before anything changes. " +
                        "Call it for things that are not real spending or income and are not a transfer, card payment or reimbursement.",
                    listOf("transaction_ids"),
                    "transaction_ids" to IDS,
                    "exclude" to buildJsonObject {
                        put("type", "boolean")
                        put("description", "True (default) to leave them out of totals, false to count them again.")
                    },
                ),
            )
            add(
                tool(
                    "propose_link",
                    "Proposes linking transactions that are two sides of the same money: a transfer between the household's own accounts, a credit-card payment, " +
                        "or a reimbursement with the expense it repays. Confirmed by the user before anything changes. " +
                        "A transfer or reimbursement needs both rows; a card payment may be the chequing side alone when the card's side is not imported.",
                    listOf("transaction_ids", "type"),
                    "transaction_ids" to IDS,
                    "type" to Schema.enumOf("What the link is.", "transfer", "card_payment", "reimbursement"),
                ),
            )
            add(
                tool(
                    "propose_rule",
                    "Proposes a rule that files every uncategorised and future transaction whose bank description contains some text under a subcategory. " +
                        "Confirmed by the user before anything changes. Call it when the user wants a merchant or kind of transaction always filed the same way.",
                    listOf("text", "subcategory"),
                    "text" to Schema.string("Text the bank description must contain, case-insensitive. Specific enough not to catch other merchants."),
                    "subcategory" to Schema.string("Subcategory name, e.g. Grocery or Food > Grocery."),
                ),
            )
        }
    }
}
