package com.publabs.bigspender.data.repo

import com.publabs.bigspender.data.dao.ReconciliationLinkDao
import com.publabs.bigspender.data.entity.ReconciliationLink
import com.publabs.bigspender.data.model.DetectedBy
import com.publabs.bigspender.data.model.JsonLists
import com.publabs.bigspender.data.model.LinkStatus
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.domain.sync.HlcClock
import kotlinx.coroutines.flow.Flow

/**
 * Reconciliation links and their log. Keeps `Transaction.linkGroupId` in step with the link's
 * status: member transactions point at the link only while it is active (AUTO_APPLIED / CONFIRMED).
 */
class ReconciliationRepository(
    private val dao: ReconciliationLinkDao,
    private val transactions: TransactionRepository,
    clock: HlcClock,
    tx: TransactionRunner,
    private val now: () -> Long = System::currentTimeMillis,
) : SyncedRepository<ReconciliationLink>(
    "reconciliation_links", ReconciliationLink.serializer(), dao, clock, tx,
) {
    /** Every link, newest first: the reconciliation log. */
    fun observeAll(): Flow<List<ReconciliationLink>> = dao.observeAll()
    fun observeByStatus(status: LinkStatus): Flow<List<ReconciliationLink>> = dao.observeByStatus(status)
    fun observeSuggestedCount(): Flow<Int> = dao.observeSuggestedCount()
    suspend fun getByStatus(status: LinkStatus): List<ReconciliationLink> = dao.getByStatus(status)
    suspend fun getAll(): List<ReconciliationLink> = dao.getAll()
    suspend fun get(id: String): ReconciliationLink? = dao.get(id)

    /**
     * Creates a link between [transactionIds]. With an active [status] (AUTO_APPLIED / CONFIRMED)
     * the transactions are attached immediately; SUGGESTED just records the proposal.
     */
    suspend fun link(
        type: LinkType,
        transactionIds: List<String>,
        status: LinkStatus,
        confidence: Float,
        reason: String,
        detectedBy: DetectedBy,
        byUid: String? = null,
    ): ReconciliationLink = tx.run {
        // One id is allowed for a card payment whose other leg has not been imported yet.
        require(transactionIds.distinct().size >= 2 || (type == LinkType.CARD_PAYMENT && transactionIds.size == 1)) {
            "A link needs at least two transactions"
        }
        val timestamp = now()
        val link = upsert(
            ReconciliationLink(
                type = type,
                status = status,
                confidence = confidence,
                transactionIds = JsonLists.encode(transactionIds.distinct()),
                reason = reason,
                detectedBy = detectedBy,
                createdAt = timestamp,
                resolvedAt = if (status == LinkStatus.SUGGESTED) null else timestamp,
                resolvedByUid = if (status == LinkStatus.SUGGESTED) null else byUid,
            ),
        )
        if (status.isActive) transactions.setLinkGroup(link.transactionIdList, link.id)
        link
    }

    /** Moves a link to [status] and attaches or detaches its transactions accordingly. */
    suspend fun setStatus(id: String, status: LinkStatus, byUid: String? = null): ReconciliationLink? = tx.run {
        val link = update(id) {
            it.copy(
                status = status,
                resolvedAt = if (status == LinkStatus.SUGGESTED) null else now(),
                resolvedByUid = if (status == LinkStatus.SUGGESTED) null else byUid,
            )
        } ?: return@run null
        if (status.isActive) {
            transactions.setLinkGroup(link.transactionIdList, link.id)
        } else {
            // Only detach rows still pointing at this link; they may have been re-linked since.
            val attached = transactions.getByLinkGroup(link.id).map { it.id }
            transactions.setLinkGroup(attached, null)
        }
        link
    }

    /**
     * Replaces a link's member transactions (a single-leg card payment gaining its other leg),
     * keeping its status. Rows that left the link are detached; while active, new ones are attached.
     */
    suspend fun setMembers(id: String, transactionIds: List<String>, confidence: Float, reason: String): ReconciliationLink? =
        tx.run {
            val ids = transactionIds.distinct()
            val link = update(id) {
                it.copy(transactionIds = JsonLists.encode(ids), confidence = confidence, reason = reason)
            } ?: return@run null
            val stale = transactions.getByLinkGroup(link.id).map { it.id }.filter { it !in ids }
            transactions.setLinkGroup(stale, null)
            if (link.status.isActive) transactions.setLinkGroup(ids, link.id)
            link
        }

    suspend fun confirm(id: String, byUid: String? = null): ReconciliationLink? = setStatus(id, LinkStatus.CONFIRMED, byUid)
    suspend fun reject(id: String, byUid: String? = null): ReconciliationLink? = setStatus(id, LinkStatus.REJECTED, byUid)

    /** Undoes an applied link from the log ("unlink"). The link row stays, marked UNDONE. */
    suspend fun unlink(id: String, byUid: String? = null): ReconciliationLink? = setStatus(id, LinkStatus.UNDONE, byUid)

    /** Ids of transactions that are members of any non-deleted link with one of [statuses]. */
    suspend fun transactionIdsIn(statuses: Set<LinkStatus>): Set<String> =
        dao.getAll().filter { it.status in statuses }.flatMapTo(HashSet()) { it.transactionIdList }
}
