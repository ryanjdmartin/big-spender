package com.publabs.bigspender.ai

import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.domain.categorize.AiCategorizer
import com.publabs.bigspender.domain.categorize.AiCategoryResult
import com.publabs.bigspender.domain.categorize.CategoryOption
import com.publabs.bigspender.domain.categorize.UncategorizedItem
import com.publabs.bigspender.domain.csv.CsvMapping
import com.publabs.bigspender.domain.etransfer.EtransferEntry
import com.publabs.bigspender.ingest.CandidateTransaction
import java.time.LocalDate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/*
 * Contracts for the Claude-backed features. Implementations (OkHttp + kotlinx.serialization, key
 * and model names from SettingsRepository) come from the AI work; signatures here may be refined
 * by it. `AiCategorizer` lives in domain/categorize because the pure categorisation engine uses it.
 *
 * All methods throw on failure: [AiNotConfiguredException] when no API key is set, [AiException]
 * (see AiErrors.kt; its message is written for the user) for network / API errors.
 */

class AiNotConfiguredException(message: String = "Add a Claude API key in Settings to use this.") :
    IllegalStateException(message)

/** An image or PDF to send to the model. */
class DocumentInput(val bytes: ByteArray, val mimeType: String, val fileName: String? = null)

/** What the model is told about an account so it can recognise which one a document belongs to. */
data class AccountContext(
    val accountId: String,
    val name: String,
    val institution: String,
    val type: String,
    val last4: String? = null,
)

data class ExtractionResult(
    val candidates: List<CandidateTransaction>,
    /** Free-text description of the account the document shows, if visible. */
    val accountHint: String? = null,
    /** The matching [AccountContext.accountId] when the model is confident. */
    val accountId: String? = null,
    val warnings: List<String> = emptyList(),
    /** Short batch label when the document says what it is ("CIBC Visa statement, Mar 2026"). */
    val label: String? = null,
)

/**
 * Reads transactions out of a banking-app screenshot or a statement PDF. Rows the document shows
 * as pending come back with `provisional = true`.
 */
interface DocumentExtractor {
    suspend fun extract(document: DocumentInput, accounts: List<AccountContext>): ExtractionResult

    /**
     * Several documents that belong together, in order: the screenshots of one scroll (rows in the
     * overlap are reported once) or the pages of one statement. [today] anchors dates printed
     * without a year. The default handles them one at a time, without overlap removal.
     */
    suspend fun extractAll(
        documents: List<DocumentInput>,
        accounts: List<AccountContext>,
        today: LocalDate = LocalDate.now(),
    ): ExtractionResult {
        val results = documents.map { extract(it, accounts) }
        return ExtractionResult(
            candidates = results.flatMap { it.candidates },
            accountHint = results.firstNotNullOfOrNull { it.accountHint },
            accountId = results.mapNotNull { it.accountId }.distinct().singleOrNull(),
            warnings = results.flatMap { it.warnings }.distinct(),
            label = results.firstNotNullOfOrNull { it.label },
        )
    }
}

/** The first records of a CSV export (preamble, header and a handful of rows), cell by cell. */
class CsvLayoutSample(
    val records: List<List<String>>,
    /** "credit card", "bank account" or null when the account is not known yet. */
    val accountKind: String? = null,
)

data class CsvLayoutAdvice(
    /** Which column is which (unflipped; the caller settles the direction of amounts). */
    val mapping: CsvMapping,
    /** For a single amount column: whether a positive number is spending, when the sample shows it. */
    val positiveIsExpense: Boolean? = null,
)

/**
 * Says which column of a CSV export holds what, from a small sample, when `domain/csv` could not
 * tell. It never sees the whole file and never reads amounts: rows are parsed in code.
 */
interface CsvLayoutAdvisor {
    suspend fun advise(sample: CsvLayoutSample): CsvLayoutAdvice
}

/** Receipt lines that belong to one subcategory, e.g. the grocery part of a Walmart receipt. */
data class ReceiptLineGroup(
    val label: String,
    /** Positive cents, tax apportioned in. */
    val amountCents: Long,
    val suggestedSubcategoryId: String? = null,
    val confidence: Float? = null,
    val items: List<String> = emptyList(),
)

data class ReceiptSplitResult(
    val merchant: String? = null,
    val date: LocalDate? = null,
    val totalCents: Long? = null,
    val groups: List<ReceiptLineGroup> = emptyList(),
    val warnings: List<String> = emptyList(),
    /** Sales tax printed on the receipt (already apportioned into [groups]). */
    val taxCents: Long? = null,
)

/**
 * Splits a receipt photo into category groups that can become `TransactionSplit`s. When
 * [ReceiptSplitResult.totalCents] is known the group amounts add up to it exactly.
 */
interface ReceiptSplitter {
    suspend fun split(receipt: DocumentInput, categories: List<CategoryOption>): ReceiptSplitResult
}

class EtransferReadResult(val entries: List<EtransferEntry>, val warnings: List<String> = emptyList())

/** Reads screenshots of a bank's e-Transfer history into entries naming the other person. */
interface EtransferReader {
    suspend fun read(documents: List<DocumentInput>): EtransferReadResult
}

/** A transaction as shown to the model for reconciliation questions and chat. */
data class TransactionSummary(
    val id: String,
    val date: LocalDate,
    val amountCents: Long,
    val direction: Direction,
    val accountName: String,
    val description: String,
    val categoryPath: String? = null,
)

/** A possible link found by a rule-based detector that is not certain enough to auto-apply. */
data class ReconciliationCandidate(
    val candidateId: String,
    val type: LinkType,
    val transactions: List<TransactionSummary>,
    val detectorReason: String,
)

data class ReconciliationAdvice(
    val candidateId: String,
    val isLink: Boolean,
    /** 0..1. */
    val confidence: Float,
    val reason: String,
)

/** Second opinion on ambiguous reconciliation candidates. */
interface ReconciliationAdvisor {
    suspend fun advise(candidates: List<ReconciliationCandidate>): List<ReconciliationAdvice>
}

data class ChatTurn(val fromUser: Boolean, val text: String)

enum class ChartType { BAR, LINE }

data class ChartPoint(val label: String, val valueCents: Long)

data class ChartSeries(val name: String, val points: List<ChartPoint>)

/** A simple chart the chat answer wants drawn. Every series has the same labels in the same order. */
data class ChartSpec(val type: ChartType, val title: String, val series: List<ChartSeries>)

enum class ActionKind { CATEGORIZE, EXCLUDE, INCLUDE, LINK, ADD_RULE }

enum class ActionStatus { PENDING, DONE, DISMISSED, FAILED }

/**
 * A change the assistant wants to make to the household's data. It is only ever a proposal: the
 * chat shows it as a card and nothing is written until the user confirms it there.
 * [title] and [details] are written by code from the rows involved, not by the model.
 */
@Serializable
data class ProposedAction(
    val id: String,
    val kind: ActionKind,
    val title: String,
    val details: List<String> = emptyList(),
    val transactionIds: List<String> = emptyList(),
    val subcategoryId: String? = null,
    /** CATEGORIZE: also remember the category for these merchants. */
    val teach: Boolean = false,
    val linkType: LinkType? = null,
    /** ADD_RULE: the text a description must contain. */
    val pattern: String? = null,
    val status: ActionStatus = ActionStatus.PENDING,
    /** What happened when it was confirmed. */
    val outcome: String? = null,
)

data class ChatAnswer(val text: String, val chart: ChartSpec? = null, val actions: List<ProposedAction> = emptyList())

/** The assistant: answers questions about spending and proposes changes. The implementation supplies the data context. */
interface SpendingChat {
    suspend fun ask(question: String, history: List<ChatTurn>): ChatAnswer
}

enum class AiFeature { CATEGORIZE, EXTRACT, RECEIPT, RECONCILE, CHAT, CSV_LAYOUT }

/** Tokens used by one feature since the counters were last reset. */
data class AiFeatureUsage(
    val requests: Long = 0,
    /** Input tokens billed at the full rate. */
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    /** Input tokens served from the prompt cache (billed at a fraction of the input rate). */
    val cacheReadTokens: Long = 0,
    /** Input tokens written to the prompt cache (billed slightly above the input rate). */
    val cacheWriteTokens: Long = 0,
) {
    val totalInputTokens: Long get() = inputTokens + cacheReadTokens + cacheWriteTokens
}

data class AiUsageSnapshot(
    val byFeature: Map<AiFeature, AiFeatureUsage> = emptyMap(),
    /** Epoch millis of the first request counted, or null when nothing has been counted. */
    val sinceMs: Long? = null,
) {
    val total: AiFeatureUsage
        get() = byFeature.values.fold(AiFeatureUsage()) { a, b ->
            AiFeatureUsage(
                a.requests + b.requests, a.inputTokens + b.inputTokens, a.outputTokens + b.outputTokens,
                a.cacheReadTokens + b.cacheReadTokens, a.cacheWriteTokens + b.cacheWriteTokens,
            )
        }
}

/** API usage on this phone, for the Settings screen. */
interface AiUsage {
    val snapshot: StateFlow<AiUsageSnapshot>
    fun reset()

    object None : AiUsage {
        override val snapshot: StateFlow<AiUsageSnapshot> = MutableStateFlow(AiUsageSnapshot())
        override fun reset() = Unit
    }
}

/** The AI features as wired into `AppContainer`. */
class AiServices(
    val categorizer: AiCategorizer,
    val documentExtractor: DocumentExtractor,
    val receiptSplitter: ReceiptSplitter,
    val reconciliationAdvisor: ReconciliationAdvisor,
    val spendingChat: SpendingChat,
    val csvLayoutAdvisor: CsvLayoutAdvisor = object : CsvLayoutAdvisor {
        override suspend fun advise(sample: CsvLayoutSample): CsvLayoutAdvice = throw AiNotConfiguredException()
    },
    val etransferReader: EtransferReader = object : EtransferReader {
        override suspend fun read(documents: List<DocumentInput>): EtransferReadResult = throw AiNotConfiguredException()
    },
    val usage: AiUsage = AiUsage.None,
    private val connectionTest: suspend () -> Result<String> = { Result.failure(AiNotConfiguredException()) },
) {
    /**
     * Checks the saved key and model names without spending tokens. Success carries a line for
     * the Settings screen ("Connected. Fast model: ..."); failure carries the exception to show.
     */
    suspend fun testConnection(): Result<String> = connectionTest()

    companion object {
        /** Placeholder wiring used until the Claude client exists: every call fails with [AiNotConfiguredException]. */
        fun notConfigured(): AiServices = AiServices(
            categorizer = object : AiCategorizer {
                override suspend fun categorize(
                    items: List<UncategorizedItem>,
                    categories: List<CategoryOption>,
                ): List<AiCategoryResult> = throw AiNotConfiguredException()
            },
            documentExtractor = object : DocumentExtractor {
                override suspend fun extract(document: DocumentInput, accounts: List<AccountContext>): ExtractionResult =
                    throw AiNotConfiguredException()
            },
            receiptSplitter = object : ReceiptSplitter {
                override suspend fun split(receipt: DocumentInput, categories: List<CategoryOption>): ReceiptSplitResult =
                    throw AiNotConfiguredException()
            },
            reconciliationAdvisor = object : ReconciliationAdvisor {
                override suspend fun advise(candidates: List<ReconciliationCandidate>): List<ReconciliationAdvice> =
                    throw AiNotConfiguredException()
            },
            spendingChat = object : SpendingChat {
                override suspend fun ask(question: String, history: List<ChatTurn>): ChatAnswer =
                    throw AiNotConfiguredException()
            },
        )
    }
}
