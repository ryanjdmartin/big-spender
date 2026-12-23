package com.publabs.bigspender.ai

import android.content.Context
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.data.model.MappingSource
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.domain.report.DateRange
import com.publabs.bigspender.domain.report.PeriodComparison
import com.publabs.bigspender.domain.report.ReportData
import java.time.LocalDate
import okhttp3.Call
import okhttp3.OkHttpClient

/** Builds the Claude-backed [AiServices]. */
object ClaudeAiServices {

    /**
     * The real services for [container]. Safe to build without an API key and without network:
     * nothing is read or connected until a feature is used. Each call reads the key and model
     * names from the household settings, so a key added in Settings (or synced from the other
     * phone) works straight away; until then every call throws [AiNotConfiguredException].
     */
    fun create(context: Context, container: AppContainer): AiServices {
        val appContext = context.applicationContext
        // One shared HTTP client, created on first use (building it starts a thread pool).
        val http: OkHttpClient by lazy { ClaudeClient.defaultHttpClient() }
        val usage = AiUsageTracker(UsageStore.Prefs { appContext.getSharedPreferences("ai_usage", Context.MODE_PRIVATE) })
        return create(container, Call.Factory { request -> http.newCall(request) }, usage, AndroidDocumentPreparer())
    }

    /** Same wiring with the HTTP layer, usage store and image preparation supplied (tests). */
    internal fun create(
        container: AppContainer,
        callFactory: Call.Factory,
        usage: AiUsageTracker,
        preparer: DocumentPreparer,
        today: () -> LocalDate = LocalDate::now,
    ): AiServices {
        val client = ClaudeClient(
            config = {
                val settings = container.settings.get()
                ClaudeConfig(settings.claudeApiKey, settings.claudeModelFast, settings.claudeModelSmart)
            },
            callFactory = callFactory,
            usage = usage,
        )
        return AiServices(
            categorizer = ClaudeCategorizer(client, examples = { merchantExamples(container) }),
            documentExtractor = ClaudeDocumentExtractor(client, preparer, today),
            receiptSplitter = ClaudeReceiptSplitter(client, preparer),
            reconciliationAdvisor = ClaudeReconciliationAdvisor(client),
            spendingChat = ClaudeSpendingChat(client, RepositorySpendingData(container), today),
            csvLayoutAdvisor = ClaudeCsvLayoutAdvisor(client),
            etransferReader = ClaudeEtransferReader(client, preparer, today),
            usage = usage,
            connectionTest = { client.testConnection() },
        )
    }

    /** The household's own hand-made merchant choices, most used first, as examples for the categoriser. */
    private suspend fun merchantExamples(container: AppContainer): List<MerchantExample> =
        container.merchantMappings.getAll()
            .filter { it.source == MappingSource.MANUAL && it.normalizedMerchant.isNotBlank() }
            .sortedWith(compareByDescending<com.publabs.bigspender.data.entity.MerchantMapping> { it.hitCount }.thenBy { it.normalizedMerchant })
            .take(ClaudeCategorizer.MAX_EXAMPLES)
            .map { MerchantExample(it.normalizedMerchant, it.subcategoryId) }
}

/** [SpendingData] over the app's repositories; every total comes from `container.reports`. */
internal class RepositorySpendingData(private val container: AppContainer) : SpendingData {
    override suspend fun report(range: DateRange): ReportData = container.reports.load(range)

    override suspend fun compare(current: DateRange, previous: DateRange): PeriodComparison =
        container.reports.compare(current, previous)

    override suspend fun categories(): List<CategoryInfo> = container.categories.getTree().flatMap { node ->
        node.subcategories.map { sub ->
            CategoryInfo(sub.id, sub.name, node.category.id, node.category.name, node.category.kind, sub.monthlyBudgetCents)
        }
    }

    override suspend fun accounts(): List<AccountInfo> = container.accounts.getAll().map { AccountInfo(it.id, it.name) }

    override suspend fun search(text: String?, from: LocalDate?, to: LocalDate?, limit: Int): List<TransactionHit> =
        // Hidden rows are not shown to the assistant, like the totals it reports.
        container.transactions.query(TransactionFilter(from = from, to = to, text = text, limit = limit)).filter { !it.isSecret }.map { t ->
            TransactionHit(
                date = t.date,
                merchant = t.merchant,
                description = t.rawDescription,
                amountCents = t.amountCents,
                direction = t.direction,
                accountId = t.accountId,
                subcategoryId = t.subcategoryId,
                excluded = t.excluded,
                linked = t.linkGroupId != null,
                provisional = t.provisional,
                id = t.id,
            )
        }
}
