package com.publabs.bigspender.ai

import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.domain.categorize.AiCategorizer
import com.publabs.bigspender.domain.categorize.AiCategoryResult
import com.publabs.bigspender.domain.categorize.CategoryOption
import com.publabs.bigspender.domain.categorize.UncategorizedItem
import com.publabs.bigspender.ingest.CandidateTransaction
import java.time.LocalDate

/*
 * Contracts for the Claude-backed features. Implementations (OkHttp + kotlinx.serialization, key
 * and model names from SettingsRepository) come from the AI work; signatures here may be refined
 * by it. `AiCategorizer` lives in domain/categorize because the pure categorisation engine uses it.
 *
 * All methods throw on failure: [AiNotConfiguredException] when no API key is set, anything else
 * for network / API errors.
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
)

/** Reads transactions out of a banking-app screenshot or a statement PDF. */
interface DocumentExtractor {
    suspend fun extract(document: DocumentInput, accounts: List<AccountContext>): ExtractionResult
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
)

/** Splits a receipt photo into category groups that can become `TransactionSplit`s. */
interface ReceiptSplitter {
    suspend fun split(receipt: DocumentInput, categories: List<CategoryOption>): ReceiptSplitResult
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

data class ChatAnswer(val text: String)

/** "Ask your data": answers questions about spending. The implementation supplies the data context. */
interface SpendingChat {
    suspend fun ask(question: String, history: List<ChatTurn>): ChatAnswer
}

/** The AI features as wired into `AppContainer`. */
class AiServices(
    val categorizer: AiCategorizer,
    val documentExtractor: DocumentExtractor,
    val receiptSplitter: ReceiptSplitter,
    val reconciliationAdvisor: ReconciliationAdvisor,
    val spendingChat: SpendingChat,
) {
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
