package com.publabs.bigspender.domain.reconcile

import com.publabs.bigspender.ai.AiNotConfiguredException
import com.publabs.bigspender.ai.ReconciliationAdvisor
import com.publabs.bigspender.ai.ReconciliationCandidate
import com.publabs.bigspender.ai.TransactionSummary
import com.publabs.bigspender.data.entity.ReconciliationLink
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.DetectedBy
import com.publabs.bigspender.data.model.LinkStatus
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.data.model.TransactionFilter
import com.publabs.bigspender.data.repo.AccountRepository
import com.publabs.bigspender.data.repo.CategoryRepository
import com.publabs.bigspender.data.repo.ReconciliationRepository
import com.publabs.bigspender.data.repo.SettingsRepository
import com.publabs.bigspender.data.repo.TransactionRepository
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

data class ReconciliationRunResult(
    /** Links applied without asking (status AUTO_APPLIED); each can be undone with [ReconciliationService.undo]. */
    val autoApplied: List<ReconciliationLink> = emptyList(),
    /** Links stored as SUGGESTED for the user to confirm or reject. */
    val suggested: List<ReconciliationLink> = emptyList(),
    /** Single-leg card payments whose other leg has now arrived. */
    val upgraded: List<ReconciliationLink> = emptyList(),
    /** Candidates Claude judged not to be links (stored REJECTED so they are not asked about again). */
    val rejectedByAi: List<ReconciliationLink> = emptyList(),
    /** Message of the API failure when the advisor was asked and failed (the rule results still stand). */
    val aiError: String? = null,
)

/**
 * Runs the detectors over stored transactions and records what they find.
 *
 *  - Transactions that already belong to an active or SUGGESTED link are left alone.
 *  - A set of transactions the user rejected (or undid) as a link is never proposed again.
 *  - Confidence at or above [ReconciliationConfig.autoApplyThreshold] applies the link at once
 *    (AUTO_APPLIED, visible in the log, undoable); anything else from
 *    [ReconciliationConfig.minSuggestConfidence] up becomes a suggestion.
 *  - Claude, when configured, gives a second opinion on the uncertain ones. It can re-rank,
 *    annotate or dismiss a candidate but never auto-applies one.
 */
class ReconciliationService(
    private val transactions: TransactionRepository,
    private val links: ReconciliationRepository,
    private val accounts: AccountRepository,
    private val categories: CategoryRepository,
    private val settings: SettingsRepository,
    /** Read on every use, because `AppContainer.ai` is swapped when a key is configured. */
    private val advisor: () -> ReconciliationAdvisor,
    private val currentUid: () -> String? = { null },
    private val baseConfig: ReconciliationConfig = ReconciliationConfig(),
) {
    private val mutex = Mutex()

    /** The configuration in force: defaults plus the household's own payer keywords, if set. */
    suspend fun config(): ReconciliationConfig {
        val custom = reimbursementKeywordsFrom(settings.get().extras) ?: return baseConfig
        return baseConfig.copy(reimbursementKeywords = custom)
    }

    /** Replaces the insurer / benefits-payer keyword list (synced to both phones). Null restores the defaults. */
    suspend fun setReimbursementKeywords(keywords: List<String>?) {
        settings.save { current ->
            val extras = runCatching { Json.parseToJsonElement(current.extras) as JsonObject }.getOrDefault(JsonObject(emptyMap()))
            val cleaned = keywords?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }?.distinct()
            val updated = if (cleaned == null) {
                extras - EXTRAS_KEY_KEYWORDS
            } else {
                extras + (EXTRAS_KEY_KEYWORDS to JsonArray(cleaned.map(::JsonPrimitive)))
            }
            current.copy(extras = JsonObject(updated).toString())
        }
    }

    /** Detection over every stored transaction. */
    suspend fun runAll(useAi: Boolean = true): ReconciliationRunResult {
        val earliest = transactions.earliestDate() ?: return ReconciliationRunResult()
        return runForRange(earliest, LocalDate.now().plusYears(1), useAi)
    }

    /**
     * Detects links that involve at least one transaction dated [from]..[to] (partners are looked
     * for up to [ReconciliationConfig.lookaroundDays] outside the range). Called after each import.
     */
    suspend fun runForRange(from: LocalDate, to: LocalDate, useAi: Boolean = true): ReconciliationRunResult = mutex.withLock {
        val config = config()
        val loadFrom = from.minusDays(config.lookaroundDays)
        val loadTo = to.plusDays(config.lookaroundDays)
        val all = transactions.query(TransactionFilter(from = loadFrom, to = loadTo, limit = Int.MAX_VALUE))
        if (all.isEmpty()) return@withLock ReconciliationRunResult()

        val existing = links.getAll()
        val singleLegLinks = HashMap<String, ReconciliationLink>()
        val blocked = HashSet<String>()
        val rejected = ArrayList<Set<String>>()
        for (link in existing) {
            val ids = link.transactionIdList
            when {
                link.status == LinkStatus.REJECTED || link.status == LinkStatus.UNDONE -> rejected += ids.toSet()
                link.type == LinkType.CARD_PAYMENT && ids.size == 1 -> singleLegLinks[ids.single()] = link
                else -> blocked += ids
            }
        }
        val available = all.filter { it.id !in blocked && (it.linkGroupId == null || it.id in singleLegLinks) }
        val tree = categories.getTree(includeArchived = true)
        val health = tree.flatMap { node ->
            node.subcategories.filter { sub ->
                node.category.kind == CategoryKind.EXPENSE && config.healthKeywords.any { k ->
                    node.category.name.contains(k, ignoreCase = true) || sub.name.contains(k, ignoreCase = true)
                }
            }.map { it.id }
        }.toSet()
        val income = tree.filter { it.category.kind == CategoryKind.INCOME }.flatMap { n -> n.subcategories.map { it.id } }.toSet()
        val accountMap = accounts.getAll(includeArchived = true).associateBy { it.id }
        val context = DetectionContext(
            accounts = accountMap,
            healthSubcategoryIds = health,
            incomeSubcategoryIds = income,
            config = config,
            singleLegIds = singleLegLinks.keys,
            isRejected = { ids -> isRejected(ids, rejected) },
            includeAiOnlyCandidates = useAi,
        )
        val byId = all.associateBy { it.id }
        var proposals = ReconciliationDetectors.detectAll(available, context).filter { p ->
            p.transactionIds.any { id -> byId[id]?.date?.let { !it.isBefore(from) && !it.isAfter(to) } == true }
        }

        // ---- second opinion ------------------------------------------------------------------
        val rejectedByAi = ArrayList<ReconciliationLink>()
        val aiJudged = HashSet<ProposedLink>()
        var aiError: String? = null
        val uncertain = proposals.filter { it.confidence < config.autoApplyThreshold && it.transactionIds.size >= 2 }
        if (useAi && uncertain.isNotEmpty()) {
            try {
                val candidates = uncertain.mapIndexed { i, p ->
                    ReconciliationCandidate(
                        candidateId = "c$i",
                        type = p.type,
                        transactions = p.transactionIds.mapNotNull(byId::get).map { t ->
                            TransactionSummary(
                                id = t.id,
                                date = t.date,
                                amountCents = t.amountCents,
                                direction = t.direction,
                                accountName = accountMap[t.accountId]?.name.orEmpty(),
                                description = t.rawDescription,
                            )
                        },
                        detectorReason = p.reason,
                    )
                }
                val advice = advisor().advise(candidates).associateBy { it.candidateId }
                val revised = HashMap<ProposedLink, ProposedLink?>()
                uncertain.forEachIndexed { i, p ->
                    val a = advice["c$i"] ?: return@forEachIndexed
                    if (a.isLink) {
                        val confidence = maxOf(p.confidence, minOf(a.confidence, config.autoApplyThreshold - 0.01f))
                        val kept = p.copy(confidence = confidence, reason = "${p.reason} Claude: ${a.reason}".trim())
                        revised[p] = kept
                        if (p.confidence < config.minSuggestConfidence) aiJudged += kept
                    } else if (p.confidence >= AI_DISMISS_MAX_DETECTOR_CONFIDENCE) {
                        // A solid rule match stays a suggestion; the user sees Claude's doubt.
                        revised[p] = p.copy(reason = "${p.reason} Claude doubts this: ${a.reason}".trim())
                    } else if (a.confidence >= AI_DISMISS_CONFIDENCE) {
                        revised[p] = null
                        rejectedByAi += links.link(
                            p.type, p.transactionIds, LinkStatus.REJECTED, a.confidence,
                            "${p.reason} Claude disagreed: ${a.reason}".trim(), DetectedBy.AI, detected = true,
                        )
                    }
                }
                proposals = proposals.mapNotNull { if (it in revised) revised[it] else it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AiNotConfiguredException) {
                // No key: rules only.
            } catch (e: Exception) {
                aiError = e.message ?: e.javaClass.simpleName
            }
        }

        // ---- store ---------------------------------------------------------------------------
        val autoApplied = ArrayList<ReconciliationLink>()
        val suggested = ArrayList<ReconciliationLink>()
        val upgraded = ArrayList<ReconciliationLink>()
        for (p in proposals) {
            if (p.confidence < config.minSuggestConfidence) continue
            val auto = p.confidence >= config.autoApplyThreshold
            val waiting = p.transactionIds.mapNotNull(singleLegLinks::get).distinctBy { it.id }
            if (p.type == LinkType.CARD_PAYMENT && p.transactionIds.size >= 2 && waiting.isNotEmpty()) {
                val keep = waiting.first()
                waiting.drop(1).forEach { extra ->
                    links.setStatus(extra.id, LinkStatus.UNDONE)
                    links.delete(extra.id)
                }
                var link = links.setMembers(keep.id, p.transactionIds, p.confidence, p.reason) ?: continue
                if (auto && !link.status.isActive) link = links.setStatus(link.id, LinkStatus.AUTO_APPLIED) ?: link
                upgraded += link
                continue
            }
            val link = links.link(
                type = p.type,
                transactionIds = p.transactionIds,
                status = if (auto) LinkStatus.AUTO_APPLIED else LinkStatus.SUGGESTED,
                confidence = p.confidence,
                reason = p.reason,
                // AI only when the rule alone would not even have suggested it.
                detectedBy = if (p in aiJudged) DetectedBy.AI else DetectedBy.RULE,
                detected = true,
            )
            if (auto) autoApplied += link else suggested += link
        }
        ReconciliationRunResult(autoApplied, suggested, upgraded, rejectedByAi, aiError)
    }

    /**
     * "Link these transactions as a transfer / card payment / reimbursement": a CONFIRMED link made
     * by hand. For a reimbursement pass the expense(s) and the inflow(s); the directions tell them apart.
     * Suggestions and single-leg card-payment links that overlap are replaced.
     *
     * @throws IllegalArgumentException with fewer than two transactions, or an unknown id.
     * @throws IllegalStateException when one of them is already in another applied link (undo that first).
     */
    suspend fun linkManually(type: LinkType, transactionIds: List<String>, reason: String? = null): ReconciliationLink =
        mutex.withLock {
            val ids = transactionIds.distinct()
            require(ids.size >= 2) { "Pick at least two transactions to link" }
            val members = transactions.getByIds(ids)
            require(members.size == ids.size) { "Some of those transactions no longer exist" }
            for (link in links.getAll()) {
                val linkIds = link.transactionIdList
                if (linkIds.none { it in ids }) continue
                when {
                    link.status == LinkStatus.SUGGESTED || (link.status.isActive && linkIds.size == 1) -> {
                        links.setStatus(link.id, LinkStatus.UNDONE)
                        links.delete(link.id)
                    }
                    link.status.isActive -> error("One of these is already linked (${link.reason}). Undo that link first.")
                }
            }
            links.link(
                type = type,
                transactionIds = ids,
                status = LinkStatus.CONFIRMED,
                confidence = 1f,
                reason = reason?.trim()?.takeIf(String::isNotEmpty) ?: "Linked by hand",
                detectedBy = DetectedBy.RULE,
                byUid = currentUid(),
            )
        }

    /** Accepts a suggestion: the link starts changing totals. */
    suspend fun confirm(linkId: String): ReconciliationLink? = links.confirm(linkId, currentUid())

    /** Rejects a suggestion; the same pairing is never proposed again. */
    suspend fun reject(linkId: String): ReconciliationLink? = links.reject(linkId, currentUid())

    /** Undoes an applied link from the log; the same pairing is never applied automatically again. */
    suspend fun undo(linkId: String): ReconciliationLink? = links.unlink(linkId, currentUid())

    /**
     * Deletes every link that involves one of [transactionIds], detaching its other members, then runs
     * [remove], which is expected to delete those transactions. Detection is held off throughout, so
     * it cannot link a row that is on its way out. The links are deleted, not just marked undone, so
     * the members that stay can be linked again.
     */
    suspend fun removeTransactions(transactionIds: Set<String>, remove: suspend () -> Unit) = mutex.withLock {
        links.getAll().filter { link -> link.transactionIdList.any { it in transactionIds } }.forEach { link ->
            if (link.status.isActive) links.setStatus(link.id, LinkStatus.UNDONE)
            links.delete(link.id)
        }
        remove()
    }

    /** The member transactions of a link, for drawing a suggestion or a log entry. */
    suspend fun membersOf(link: ReconciliationLink): List<Transaction> = transactions.getByIds(link.transactionIdList)

    private fun isRejected(ids: Set<String>, rejected: List<Set<String>>): Boolean = rejected.any { r ->
        r == ids || (r.size >= 2 && ids.size >= 2 && (r.containsAll(ids) || ids.containsAll(r)))
    }

    companion object {
        /** Claude must be at least this sure a candidate is not a link before it is dismissed. */
        const val AI_DISMISS_CONFIDENCE = 0.7f

        /** Candidates the detectors scored at or above this are never dismissed by Claude, only annotated. */
        const val AI_DISMISS_MAX_DETECTOR_CONFIDENCE = 0.6f
        const val EXTRAS_KEY_KEYWORDS = "reimbursementKeywords"

        internal fun reimbursementKeywordsFrom(extras: String): List<String>? = runCatching {
            (Json.parseToJsonElement(extras) as JsonObject)[EXTRAS_KEY_KEYWORDS]?.jsonArray
                ?.map { it.jsonPrimitive.content.trim().lowercase() }?.filter { it.isNotEmpty() }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }
}
