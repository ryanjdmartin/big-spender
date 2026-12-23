package com.publabs.bigspender.ingest

import com.publabs.bigspender.ai.AiNotConfiguredException
import com.publabs.bigspender.ai.CsvLayoutAdvisor
import com.publabs.bigspender.ai.CsvLayoutSample
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.entity.ImportBatch
import com.publabs.bigspender.data.model.AccountType
import com.publabs.bigspender.data.model.BatchStatus
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.SourceType
import com.publabs.bigspender.data.repo.AccountRepository
import com.publabs.bigspender.data.repo.CategoryRepository
import com.publabs.bigspender.data.repo.ImportRepository
import com.publabs.bigspender.domain.csv.CsvAccounts
import com.publabs.bigspender.domain.csv.CsvAnalysis
import com.publabs.bigspender.domain.csv.CsvAnalyzer
import com.publabs.bigspender.domain.csv.CsvCategoryName
import com.publabs.bigspender.domain.csv.CsvMapping
import com.publabs.bigspender.domain.csv.CsvProfiles
import com.publabs.bigspender.domain.csv.CsvReader
import com.publabs.bigspender.domain.csv.CsvRow
import com.publabs.bigspender.domain.csv.CsvRows
import com.publabs.bigspender.domain.csv.CsvSigns
import com.publabs.bigspender.domain.csv.CsvTable
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Where the column layout used for a file came from. */
enum class CsvMappingSource { INFERRED, REMEMBERED, CLAUDE, MANUAL }

/** What is kept beside the saved files of a CSV import (`csv.json` in the payload directory), one entry per file. */
@Serializable
data class CsvFileMeta(
    /** The file's own name; the saved copy is called `000.csv`. */
    val name: String,
    /** The layout in use, or null while the file waits for the user to choose columns. */
    val mapping: CsvMapping? = null,
    val source: CsvMappingSource = CsvMappingSource.INFERRED,
    val accountId: String? = null,
    /** True when the user picked [accountId] on the columns screen (it is then never re-guessed). */
    val accountChosen: Boolean = false,
    val signature: String = "",
    val header: List<String>? = null,
    /** Why the columns have to be chosen by hand, when they do. */
    val problem: String? = null,
)

@Serializable
data class CsvBatchMeta(val files: List<CsvFileMeta> = emptyList())

/** A file of a CSV import as the columns screen needs it. */
class CsvFileDraft(
    val index: Int,
    val fileCount: Int,
    val meta: CsvFileMeta,
    val table: CsvTable,
    /** The layout in use, or the best guess when none is. */
    val mapping: CsvMapping?,
)

/** The review screen's line about one file: how in and out were told apart. */
class CsvSignNote(val index: Int, val fileName: String, val text: String)

/**
 * Bank CSV exports: every row is read by `domain/csv` in code, exactly and without a network. The
 * layout of a file comes from, in this order: what the user chose for this import; a layout
 * remembered for the same file signature ([CsvMappingStore]); inference ([CsvAnalyzer]); Claude,
 * shown only the first few records, when inference is unsure and a key is set; and otherwise the
 * user, on the columns screen ([draft] / [applyMapping]), with the import parked as a failed batch.
 *
 * One file is one document of the staged batch, so rows repeated between this month's and last
 * month's file are flagged while repeats inside a file are kept.
 */
class CsvImporter(
    private val payloads: ImportPayloads,
    private val pipeline: DefaultImportPipeline,
    private val imports: ImportRepository,
    private val accounts: AccountRepository,
    private val mappings: CsvMappingStore,
    private val categories: CategoryRepository,
    /** Read on every use, because `AppContainer.ai` is swapped when a key is configured. */
    private val advisor: () -> CsvLayoutAdvisor,
) {
    /**
     * @param onProgress how many of the files have been read, of how many.
     * @throws IllegalArgumentException when a file is not a delimited text file at all.
     */
    suspend fun importDocuments(
        documents: List<SourceDocument>,
        useAiCategories: Boolean = true,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): ImportOutcome {
        require(documents.isNotEmpty()) { "Nothing to import" }
        val tables = withContext(Dispatchers.Default) { documents.map(::read) }
        val directory = withContext(Dispatchers.IO) { payloads.save(documents) }
        val meta = CsvBatchMeta(documents.mapIndexed { i, d -> CsvFileMeta(name = d.fileName?.takeIf(String::isNotBlank) ?: "File ${i + 1}") })
        return process(tables, directory, meta, replacing = null, useAiCategories, onProgress)
    }

    /** Reads a parked or failed CSV batch again from its saved files (e.g. once a Claude key is set). */
    suspend fun retry(
        batch: ImportBatch,
        useAiCategories: Boolean = true,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): ImportOutcome {
        val (directory, tables, meta) = load(batch)
        return process(tables, directory, meta, replacing = batch, useAiCategories, onProgress)
    }

    /** File [index] of a CSV batch for the columns screen, or null when its saved files are gone. */
    suspend fun draft(batchId: String, index: Int? = null): CsvFileDraft? {
        val batch = imports.getBatch(batchId)?.takeIf { it.sourceType == SourceType.CSV && it.status == BatchStatus.STAGED } ?: return null
        val (_, tables, meta) = runCatching { load(batch) }.getOrNull() ?: return null
        val i = index ?: meta.files.indexOfFirst { it.mapping == null }.takeIf { it >= 0 } ?: 0
        val file = meta.files.getOrNull(i) ?: return null
        val guess = file.mapping ?: withContext(Dispatchers.Default) { CsvAnalyzer.analyze(tables[i]).mapping }
        return CsvFileDraft(i, meta.files.size, file, tables[i], guess)
    }

    /**
     * Uses the columns (and optionally the account) the user chose for file [index] and stages the
     * import again from its saved files; the batch is replaced (see [ImportOutcome.batchId]). When
     * another file still needs columns the outcome says so again.
     */
    suspend fun applyMapping(batchId: String, index: Int, mapping: CsvMapping, accountId: String?): ImportOutcome {
        require(mapping.isComplete) { "Choose the date, description and amount columns" }
        val batch = checkNotNull(imports.getBatch(batchId)) { "No import batch $batchId" }
        val (directory, tables, meta) = load(batch)
        require(CsvRows.parse(tables[index], mapping).rows.isNotEmpty()) { "No transactions could be read with these columns" }
        val files = meta.files.mapIndexed { i, file ->
            if (i != index) {
                file
            } else {
                file.copy(
                    mapping = mapping,
                    source = CsvMappingSource.MANUAL,
                    accountId = accountId ?: file.accountId.takeIf { file.accountChosen },
                    accountChosen = accountId != null || file.accountChosen,
                    problem = null,
                )
            }
        }
        return process(tables, directory, CsvBatchMeta(files), replacing = batch, useAiCategories = true)
    }

    /** How in and out were decided for each file of a staged CSV batch (empty for other batches). */
    suspend fun signNotes(batchId: String): List<CsvSignNote> {
        val batch = imports.getBatch(batchId)?.takeIf { it.sourceType == SourceType.CSV && it.error == null } ?: return emptyList()
        val meta = withContext(Dispatchers.IO) { readMeta(batch) } ?: return emptyList()
        return meta.files.mapIndexedNotNull { i, file -> file.mapping?.let { CsvSignNote(i, file.name, it.signNote(file.header)) } }
    }

    /** Swaps money in and money out for every row of file [index] in a staged batch, and notes it for the remembered layout. */
    suspend fun flip(batchId: String, index: Int) {
        val batch = checkNotNull(imports.getBatch(batchId)) { "No import batch $batchId" }
        pipeline.flipDirections(batchId, index)
        withContext(Dispatchers.IO) {
            val meta = readMeta(batch) ?: return@withContext
            val files = meta.files.mapIndexed { i, file ->
                if (i == index && file.mapping != null) file.copy(mapping = file.mapping.copy(flipped = !file.mapping.flipped)) else file
            }
            writeMeta(File(batch.rawPayloadPath!!), CsvBatchMeta(files))
        }
    }

    /**
     * Runs [commit] for [batchId] and, when it succeeds, remembers the layout of each of its CSV
     * files for the account its rows went to. A batch that is not a CSV import is just committed.
     */
    suspend fun <T> commitRemembering(batchId: String, commit: suspend () -> T): T {
        val batch = imports.getBatch(batchId)
        val meta = batch?.takeIf { it.sourceType == SourceType.CSV }?.let { withContext(Dispatchers.IO) { readMeta(it) } }
        val entries = if (meta == null) {
            emptyList()
        } else {
            val accountOfFile = imports.getStaged(batchId).filter { it.include && it.accountId != null }
                .groupBy { it.documentIndex }
                .mapValues { (_, rows) -> rows.groupingBy { it.accountId!! }.eachCount().maxBy { it.value }.key }
            meta.files.mapIndexedNotNull { i, file ->
                val account = accountOfFile[i] ?: return@mapIndexedNotNull null
                if (file.mapping == null || file.signature.isEmpty()) null else RememberedCsvMapping(file.signature, account, file.mapping)
            }
        }
        val result = commit()
        runCatching { mappings.remember(entries) }
        return result
    }

    // ---- reading ---------------------------------------------------------------------------------

    private fun read(document: SourceDocument): CsvTable {
        val table = CsvReader.read(document.bytes)
        require(table.records.any { it.filledCells >= 2 }) {
            "${document.fileName ?: "That file"} does not look like a CSV export of transactions."
        }
        return table
    }

    private suspend fun load(batch: ImportBatch): Triple<File, List<CsvTable>, CsvBatchMeta> = withContext(Dispatchers.IO) {
        val directory = batch.rawPayloadPath?.let(::File)
        val documents = directory?.let(payloads::load).orEmpty()
        check(documents.isNotEmpty()) { "The original files are no longer available; import them again" }
        val saved = readMeta(batch)?.files.orEmpty()
        val meta = CsvBatchMeta(documents.indices.map { i -> saved.getOrNull(i) ?: CsvFileMeta(name = "File ${i + 1}") })
        Triple(directory!!, documents.map(::read), meta)
    }

    private fun readMeta(batch: ImportBatch): CsvBatchMeta? {
        val file = batch.rawPayloadPath?.let { File(it, META_FILE) }?.takeIf { it.isFile } ?: return null
        return runCatching { JSON.decodeFromString(CsvBatchMeta.serializer(), file.readText()) }.getOrNull()
    }

    private fun writeMeta(directory: File, meta: CsvBatchMeta) =
        File(directory, META_FILE).writeText(JSON.encodeToString(CsvBatchMeta.serializer(), meta))

    // ---- planning and staging --------------------------------------------------------------------

    private class Plan(val meta: CsvFileMeta, val rows: List<CsvRow>, val warnings: List<String>)

    private suspend fun process(
        tables: List<CsvTable>,
        directory: File,
        meta: CsvBatchMeta,
        replacing: ImportBatch?,
        useAiCategories: Boolean,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): ImportOutcome {
        val allAccounts = accounts.getAll()
        val remembered = mappings.all()
        val plans = tables.mapIndexed { i, table ->
            onProgress(i, tables.size)
            plan(table, meta.files[i], allAccounts, remembered)
        }
        onProgress(tables.size, tables.size)
        withContext(Dispatchers.IO) { writeMeta(directory, CsvBatchMeta(plans.map { it.meta })) }

        val several = plans.size > 1
        val fallbackLabel = if (several) "${plans.size} CSV files" else plans.single().meta.name
        val waiting = plans.firstOrNull { it.meta.mapping == null }
        if (waiting != null) {
            val message = "Big Spender could not tell which columns of ${waiting.meta.name} hold the date, the description and the amount." +
                (waiting.meta.problem?.let { " $it" } ?: "")
            val parked = if (replacing != null) {
                imports.getStaged(replacing.id).forEach { imports.deleteStaged(it.id) }
                replacing.copy(error = message).also { imports.upsertBatch(it) }
            } else {
                imports.createBatch(SourceType.CSV, fallbackLabel, emptyList(), directory.absolutePath)
                    .copy(error = message).also { imports.upsertBatch(it) }
            }
            return ImportOutcome(parked.id, 0, error = message, needsColumns = true)
        }

        val rowCount = plans.sumOf { it.rows.size }
        val categoryIds = if (plans.any { p -> p.rows.any { it.category != null } }) categoryLookup() else CategoryLookup(emptyMap())
        val batchId = pipeline.stageDocuments(
            documents = plans.map { plan ->
                plan.rows.map { row ->
                    CandidateTransaction(
                        accountId = plan.meta.accountId,
                        date = row.date,
                        amountCents = row.amountCents,
                        direction = row.direction,
                        rawDescription = row.description,
                        postedDate = row.postedDate,
                        provisional = row.pending,
                        subcategoryId = row.category?.let { categoryIds.find(it, row.direction) },
                    )
                }
            },
            sourceType = SourceType.CSV,
            label = "$fallbackLabel, $rowCount row${if (rowCount == 1) "" else "s"}",
            rawPayloadPath = directory.absolutePath,
        )
        if (replacing != null) imports.deleteBatch(replacing.id)
        if (useAiCategories) {
            try {
                imports.whilePreparing(batchId) { pipeline.suggestWithAi(batchId) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Suggestions are optional; the rows are staged either way.
            }
        }
        val warnings = plans.flatMap { plan -> (plan.warnings + listOfNotNull(categoryIds.missing(plan.rows))).map { if (several) "${plan.meta.name}: $it" else it } }
        return ImportOutcome(batchId, rowCount, warnings)
    }

    private suspend fun categoryLookup() = CategoryLookup(
        categories.getTree().flatMap { node ->
            node.subcategories.map { Triple(node.category.name.key(), it.name.key(), node.category.kind) to it.id }
        }.toMap(),
    )

    /** The household's subcategories by the names a file may use for them. */
    private class CategoryLookup(private val ids: Map<Triple<String, String, CategoryKind>, String>) {
        /** The kind matching [direction] first; the other one too, since a refund is money in on an expense category. */
        fun find(name: CsvCategoryName, direction: Direction): String? {
            val kinds = if (direction == Direction.EXPENSE) CategoryKind.entries else CategoryKind.entries.reversed()
            return kinds.firstNotNullOfOrNull { ids[Triple(name.category.key(), name.subcategory.key(), it)] }
        }

        fun missing(rows: List<CsvRow>): String? {
            val unknown = rows.filter { row -> row.category?.let { find(it, row.direction) == null } == true }
            if (unknown.isEmpty()) return null
            val names = unknown.map { "${it.category!!.category} > ${it.category.subcategory}" }.distinct()
            return "${unknown.size} row${if (unknown.size == 1) "" else "s"} name a category you do not have (${names.joinToString(", ")}). " +
                "To keep them, discard this import, add those under Categories and import the file again."
        }
    }

    private suspend fun plan(
        table: CsvTable,
        prior: CsvFileMeta,
        allAccounts: List<Account>,
        remembered: List<RememberedCsvMapping>,
    ): Plan {
        val analysis = withContext(Dispatchers.Default) { CsvAnalyzer.analyze(table) }
        val profile = CsvProfiles.match(analysis, prior.name)
        val warnings = ArrayList<String>()
        val saved = remembered.filter { it.signature == analysis.signature && fits(table, it.mapping, analysis) }

        var mapping: CsvMapping? = null
        var source = prior.source
        var signSettled = false
        var positiveIsExpense = profile?.positiveIsExpense
        var problem: String? = null
        val chosen = prior.accountId?.takeIf { prior.accountChosen && allAccounts.any { a -> a.id == it } }
        when {
            prior.mapping != null -> {
                mapping = prior.mapping
                signSettled = true
            }
            saved.isNotEmpty() -> source = CsvMappingSource.REMEMBERED
            analysis.confident -> {
                mapping = analysis.mapping
                source = CsvMappingSource.INFERRED
                warnings += analysis.warnings
            }
            else -> try {
                // Only to tell Claude what kind of account it is looking at; the account is settled below.
                val likely = chosen ?: CsvAccounts.detect(prior.name, emptySet(), profile, allAccounts)?.accountId
                val advice = advisor().advise(sample(table, analysis, allAccounts.firstOrNull { it.id == likely }?.type))
                if (fits(table, advice.mapping, analysis)) {
                    mapping = advice.mapping
                    source = CsvMappingSource.CLAUDE
                    positiveIsExpense = advice.positiveIsExpense ?: positiveIsExpense
                    warnings += "The column layout of this file was worked out by Claude from its first rows. Check a few rows."
                } else {
                    problem = "Claude's reading of the layout did not fit the file."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AiNotConfiguredException) {
                problem = null
            } catch (e: Exception) {
                problem = "Claude could not be asked (${e.message ?: "no answer"})."
            }
        }

        // ---- account
        val cardNumbers = (mapping ?: saved.firstOrNull()?.mapping ?: analysis.mapping)
            ?.let { layout -> CsvRows.parse(table, layout).rows.mapNotNullTo(HashSet()) { it.cardLast4 } }.orEmpty()
        val clear = if (chosen == null) CsvAccounts.detect(prior.name, cardNumbers, null, allAccounts) else null
        val rememberedAccount = saved.map { it.accountId }.distinct().singleOrNull()?.takeIf { id -> allAccounts.any { it.id == id } }
        val guessed = if (chosen == null && clear == null && rememberedAccount == null) {
            CsvAccounts.detect(prior.name, cardNumbers, profile, allAccounts)
        } else {
            null
        }
        val accountId = chosen ?: clear?.accountId ?: rememberedAccount ?: guessed?.accountId
        val account = allAccounts.firstOrNull { it.id == accountId }
        when {
            chosen != null || clear != null || account == null -> Unit
            rememberedAccount != null ->
                warnings += "Account taken from the last file with this layout (${account.name}). Change it at the top if that is wrong."
            guessed != null ->
                warnings += "Account guessed from ${guessed.reason} (${account.name}). Change it at the top if that is wrong."
        }

        // ---- remembered layout, and which way round in and out are
        if (source == CsvMappingSource.REMEMBERED && mapping == null) {
            val forAccount = saved.firstOrNull { it.accountId == accountId }
            mapping = (forAccount ?: saved.maxBy { it.savedAt }).mapping
            signSettled = forAccount != null
        }
        if (mapping != null && !signSettled) {
            val named = analysis.signCertain && mapping.outColumn == analysis.mapping?.outColumn && mapping.inColumn == analysis.mapping?.inColumn
            val decision = CsvSigns.decide(table, mapping, named, account?.type, positiveIsExpense)
            mapping = mapping.copy(flipped = decision.flipped)
            decision.warning?.let(warnings::add)
        }

        val parsed = mapping?.let { CsvRows.parse(table, it) }
        if (parsed != null && parsed.skippedLines.isNotEmpty()) {
            val lines = parsed.skippedLines
            warnings += "${lines.size} line${if (lines.size == 1) "" else "s"} after the first transaction " +
                "${if (lines.size == 1) "was" else "were"} not read as transactions (line${if (lines.size == 1) "" else "s"} " +
                "${lines.take(MAX_LINES_LISTED).joinToString(", ")}${if (lines.size > MAX_LINES_LISTED) ", ..." else ""})."
        }
        return Plan(
            meta = prior.copy(
                mapping = mapping,
                source = source,
                accountId = accountId,
                signature = analysis.signature,
                header = analysis.header,
                problem = if (mapping == null) problem else null,
            ),
            rows = parsed?.rows.orEmpty(),
            warnings = warnings,
        )
    }

    /** A layout fits a file when it reads (nearly) every row that looks like a transaction. */
    private fun fits(table: CsvTable, mapping: CsvMapping, analysis: CsvAnalysis): Boolean {
        if (!mapping.isComplete) return false
        val columns = listOfNotNull(mapping.dateColumn, mapping.amountColumn, mapping.outColumn, mapping.inColumn) + mapping.descriptionColumns
        if (columns.any { it !in 0 until table.width }) return false
        val rows = CsvRows.parse(table, mapping).rows.size
        return rows > 0 && rows >= FIT_SHARE * analysis.dataRows
    }

    /** What Claude is shown: the lines before the first transaction and a handful of rows, nothing more. */
    private fun sample(table: CsvTable, analysis: CsvAnalysis, accountType: AccountType?): CsvLayoutSample {
        val leading = analysis.leadingRecords
        val from = (leading - MAX_SAMPLE_LEADING).coerceAtLeast(0)
        val records = table.records.subList(from, minOf(table.records.size, leading + SAMPLE_ROWS))
        val kind = when (accountType) {
            null -> null
            AccountType.CREDIT_CARD -> "credit card"
            else -> "bank account"
        }
        return CsvLayoutSample(records.map { it.cells }, kind)
    }

    companion object {
        private fun String.key() = trim().lowercase()

        const val META_FILE = "csv.json"

        /** Rows shown to Claude when it is asked about a layout. */
        const val SAMPLE_ROWS = 8
        private const val MAX_SAMPLE_LEADING = 6
        private const val FIT_SHARE = 0.9
        private const val MAX_LINES_LISTED = 5
        private val JSON = Json { ignoreUnknownKeys = true }
    }
}
