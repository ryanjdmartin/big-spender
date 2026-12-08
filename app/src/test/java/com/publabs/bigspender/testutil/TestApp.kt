package com.publabs.bigspender.testutil

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.ai.AccountContext
import com.publabs.bigspender.ai.AiServices
import com.publabs.bigspender.ai.DocumentExtractor
import com.publabs.bigspender.ai.DocumentInput
import com.publabs.bigspender.ai.ExtractionResult
import com.publabs.bigspender.ai.ReconciliationAdvice
import com.publabs.bigspender.ai.ReconciliationAdvisor
import com.publabs.bigspender.ai.ReconciliationCandidate
import com.publabs.bigspender.data.AppDatabase
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.data.seed.SeedData
import com.publabs.bigspender.domain.categorize.AiCategorizer
import com.publabs.bigspender.domain.categorize.AiCategoryResult
import com.publabs.bigspender.domain.categorize.CategoryOption
import com.publabs.bigspender.domain.categorize.MerchantNormalizer
import com.publabs.bigspender.domain.categorize.UncategorizedItem
import com.publabs.bigspender.ingest.CandidateTransaction
import java.time.LocalDate
import kotlinx.coroutines.runBlocking

/** Seeded in-memory app for the service-level tests of `domain/` and `ingest/`. All data is invented. */
class TestApp {
    val context: Context = ApplicationProvider.getApplicationContext()
    val db: AppDatabase = AppDatabase.inMemory(context)
    val app: AppContainer = AppContainer(context, db)

    init {
        app.ai = AiServices.notConfigured()
        runBlocking { check(app.seeder.seedIfEmpty()) }
    }

    fun close() = db.close()

    val visa = SeedData.accountId("cibc-visa")
    val mastercard = SeedData.accountId("bmo-mastercard")
    val td = SeedData.accountId("td-chequing")
    val scotia = SeedData.accountId("scotiabank-chequing")

    val grocery = SeedData.subcategoryId(CategoryKind.EXPENSE, "Food", "Grocery")
    val restaurant = SeedData.subcategoryId(CategoryKind.EXPENSE, "Food", "Restaurant")
    val treats = SeedData.subcategoryId(CategoryKind.EXPENSE, "Food", "Treats")
    val dental = SeedData.subcategoryId(CategoryKind.EXPENSE, "Health", "Dental")
    val insurance = SeedData.subcategoryId(CategoryKind.EXPENSE, "Insurance", "OPIP insurance")
    val clothing = SeedData.subcategoryId(CategoryKind.EXPENSE, "Goods", "Julie clothing")
    val salary = SeedData.subcategoryId(CategoryKind.INCOME, "Julie Income", "Work")

    fun candidate(
        description: String,
        cents: Long,
        date: String,
        account: String? = visa,
        direction: Direction = Direction.EXPENSE,
        hint: String? = null,
        provisional: Boolean = false,
    ) = CandidateTransaction(
        accountId = account, accountHint = hint, date = LocalDate.parse(date), amountCents = cents, direction = direction,
        rawDescription = description, provisional = provisional,
    )

    /** Stores a transaction directly (no pipeline), like one that has been there for a while. */
    suspend fun put(
        description: String,
        cents: Long,
        date: String,
        account: String = visa,
        direction: Direction = Direction.EXPENSE,
        subcategoryId: String? = null,
        provisional: Boolean = false,
    ): Transaction {
        val merchant = MerchantNormalizer.normalize(description)
        return app.transactions.upsert(
            Transaction(
                accountId = account, date = LocalDate.parse(date), amountCents = cents, direction = direction,
                rawDescription = description, merchant = merchant.display, normalizedMerchant = merchant.key,
                subcategoryId = subcategoryId, provisional = provisional,
            ),
        )
    }

    suspend fun all(): List<Transaction> = app.transactions.query(TransactionFilter())

    fun useAi(
        categorizer: AiCategorizer? = null,
        extractor: DocumentExtractor? = null,
        advisor: ReconciliationAdvisor? = null,
    ) {
        val none = AiServices.notConfigured()
        app.ai = AiServices(
            categorizer = categorizer ?: none.categorizer,
            documentExtractor = extractor ?: none.documentExtractor,
            receiptSplitter = none.receiptSplitter,
            reconciliationAdvisor = advisor ?: none.reconciliationAdvisor,
            spendingChat = none.spendingChat,
        )
    }
}

/** Answers by merchant key; records what it was asked. */
class FakeCategorizer(private val answers: Map<String, Pair<String, Float>>) : AiCategorizer {
    val asked = ArrayList<UncategorizedItem>()
    var failWith: Exception? = null

    override suspend fun categorize(items: List<UncategorizedItem>, categories: List<CategoryOption>): List<AiCategoryResult> {
        failWith?.let { throw it }
        asked += items
        return items.mapNotNull { item ->
            val (subcategoryId, confidence) = answers[item.normalizedMerchant] ?: return@mapNotNull null
            AiCategoryResult(item.id, subcategoryId, confidence, "because")
        }
    }
}

class FakeExtractor(var result: ExtractionResult? = null, var failWith: Exception? = null) : DocumentExtractor {
    val seen = ArrayList<DocumentInput>()

    override suspend fun extract(document: DocumentInput, accounts: List<AccountContext>): ExtractionResult {
        seen += document
        failWith?.let { throw it }
        return result!!
    }

    override suspend fun extractAll(documents: List<DocumentInput>, accounts: List<AccountContext>, today: LocalDate): ExtractionResult {
        seen += documents
        failWith?.let { throw it }
        return result!!
    }

    val seenText = ArrayList<String>()

    override suspend fun extractText(
        text: String,
        accounts: List<AccountContext>,
        today: LocalDate,
        onProgress: (done: Int, total: Int) -> Unit,
    ): ExtractionResult {
        seenText += text
        failWith?.let { throw it }
        onProgress(1, 1)
        return result!!
    }
}

class FakeAdvisor(private val judge: (ReconciliationCandidate) -> ReconciliationAdvice?) : ReconciliationAdvisor {
    val asked = ArrayList<ReconciliationCandidate>()

    override suspend fun advise(candidates: List<ReconciliationCandidate>): List<ReconciliationAdvice> {
        asked += candidates
        return candidates.mapNotNull(judge)
    }
}
