package com.publabs.bigspender.domain.ingest

import com.publabs.bigspender.data.entity.StagedTransaction
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.SourceType
import com.publabs.bigspender.domain.categorize.MerchantNormalizer
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.abs

/** The fields duplicate detection looks at, for a staged candidate or a stored transaction. */
data class DedupeItem(
    val key: String,
    val accountId: String?,
    val date: LocalDate,
    val postedDate: LocalDate? = null,
    val amountCents: Long,
    val direction: Direction,
    val rawDescription: String,
    val normalizedMerchant: String = MerchantNormalizer.normalize(rawDescription).key,
    /**
     * True for a row from a bank's own CSV export. Two such rows are the same transaction only on
     * the same date: the next export repeats a row exactly, whereas a screenshot may show the
     * purchase date and a statement the posting date. Without this, the daily coffee of the last
     * days of one month's file would be taken for the first days of the next month's.
     */
    val exactDates: Boolean = false,
)

fun Transaction.toDedupeItem() =
    DedupeItem(id, accountId, date, postedDate, amountCents, direction, rawDescription, normalizedMerchant, sourceType == SourceType.CSV)

fun StagedTransaction.toDedupeItem(exactDates: Boolean = false) =
    DedupeItem(id, accountId, date, postedDate, amountCents, direction, rawDescription, normalizedMerchant, exactDates)

/** Pure scoring of "are these two the same bank transaction?". */
object DuplicateScorer {
    /** Statements show posted dates a few days after the purchase date a screenshot showed. */
    const val DATE_WINDOW_DAYS = 5L

    /** A pair scoring at least this is treated as the same transaction. */
    const val DUPLICATE_THRESHOLD = 0.6f

    private const val DESCRIPTION_WEIGHT = 0.6f
    private const val DATE_WEIGHT = 0.4f
    private const val MIN_PREFIX = 2

    /** Smallest distance in days between the two rows' transaction / posted dates. */
    fun daysApart(a: DedupeItem, b: DedupeItem): Long {
        val aDates = listOfNotNull(a.date, a.postedDate)
        val bDates = listOfNotNull(b.date, b.postedDate)
        return aDates.minOf { x -> bDates.minOf { y -> abs(ChronoUnit.DAYS.between(x, y)) } }
    }

    /**
     * 0..1. Identical normalised merchants score 1. Otherwise the descriptors are compared token by
     * token (a token also matches when one is a prefix of the other, because banking apps truncate
     * names): the larger of the Jaccard overlap and 0.9 x the share of the shorter one that is found
     * in the longer one.
     */
    fun descriptionSimilarity(a: DedupeItem, b: DedupeItem): Float {
        if (a.normalizedMerchant.isNotBlank() && a.normalizedMerchant == b.normalizedMerchant) return 1f
        if (a.rawDescription.trim().equals(b.rawDescription.trim(), ignoreCase = true)) return 1f
        val ta = tokens(a)
        val tb = tokens(b)
        if (ta.isEmpty() || tb.isEmpty()) return 0f
        val (small, large) = if (ta.size <= tb.size) ta to tb else tb to ta
        val shared = small.count { s -> large.any { l -> tokenMatches(s, l) } }
        if (shared == 0) return 0f
        val jaccard = shared.toFloat() / (ta.size + tb.size - shared)
        val containment = shared.toFloat() / small.size
        return maxOf(jaccard, 0.9f * containment).coerceIn(0f, 1f)
    }

    /**
     * 0 unless the rows share account, direction and exact amount and are at most
     * [DATE_WINDOW_DAYS] apart (on the same date, when both are [DedupeItem.exactDates]); otherwise 0.6 x description similarity + 0.4 x date closeness.
     */
    fun score(a: DedupeItem, b: DedupeItem): Float {
        if (a.accountId == null || a.accountId != b.accountId) return 0f
        if (a.amountCents != b.amountCents || a.direction != b.direction) return 0f
        if (a.exactDates && b.exactDates && a.date != b.date) return 0f
        val days = daysApart(a, b)
        if (days > DATE_WINDOW_DAYS) return 0f
        val closeness = 1f - days.toFloat() / (DATE_WINDOW_DAYS + 1)
        return DESCRIPTION_WEIGHT * descriptionSimilarity(a, b) + DATE_WEIGHT * closeness
    }

    private fun tokens(item: DedupeItem): Set<String> {
        val fromRaw = MerchantNormalizer.keyOf(item.rawDescription).split(' ')
        val fromKey = item.normalizedMerchant.split(' ')
        return (fromRaw + fromKey).filterTo(LinkedHashSet()) { it.length >= 2 }
    }

    private fun tokenMatches(a: String, b: String): Boolean =
        a == b || (a.length >= MIN_PREFIX && b.startsWith(a)) || (b.length >= MIN_PREFIX && a.startsWith(b))
}

data class DuplicateMatch(val candidateKey: String, val matchedKey: String, val score: Float)

/**
 * Pairs candidates with the rows they duplicate, one to one. That is what makes repeats work:
 * three identical charges in a document against two already stored gives two duplicates and one
 * new row, and identical rows inside one document are never compared with each other.
 */
object DuplicateMatcher {

    /**
     * Greedy best-score-first assignment of [candidates] to [existing]; each existing row is used
     * by at most one candidate. Only pairs scoring at least [threshold] under [scorer] count.
     *
     * @param exactAmountOnly the [scorer] gives 0 to rows of different amounts (as
     *   [DuplicateScorer.score] does): rows are then only compared with rows of their own amount,
     *   which keeps thousands of rows against thousands of stored ones from being all-pairs work.
     */
    fun matchOneToOne(
        candidates: List<DedupeItem>,
        existing: List<DedupeItem>,
        threshold: Float = DuplicateScorer.DUPLICATE_THRESHOLD,
        scorer: (DedupeItem, DedupeItem) -> Float = DuplicateScorer::score,
        exactAmountOnly: Boolean = false,
    ): Map<String, DuplicateMatch> {
        if (candidates.isEmpty() || existing.isEmpty()) return emptyMap()
        class Pair(val c: Int, val e: Int, val score: Float)

        val pairs = ArrayList<Pair>()
        val everyIndex = existing.indices.toList()
        val byAmount: Map<Long, List<Int>>? = if (exactAmountOnly) everyIndex.groupBy { existing[it].amountCents } else null
        candidates.forEachIndexed { ci, c ->
            for (ei in if (byAmount != null) byAmount[c.amountCents].orEmpty() else everyIndex) {
                val e = existing[ei]
                if (c.key != e.key) {
                    val s = scorer(c, e)
                    if (s >= threshold) pairs += Pair(ci, ei, s)
                }
            }
        }
        pairs.sortWith(compareByDescending<Pair> { it.score }.thenBy { it.c }.thenBy { it.e })
        val usedC = HashSet<Int>()
        val usedE = HashSet<Int>()
        val out = LinkedHashMap<String, DuplicateMatch>()
        for (p in pairs) {
            if (p.c in usedC || p.e in usedE) continue
            usedC += p.c
            usedE += p.e
            out[candidates[p.c].key] = DuplicateMatch(candidates[p.c].key, existing[p.e].key, p.score)
        }
        return out
    }

    /**
     * Duplicates between the documents of one import (overlapping screenshots of the same list).
     * Each document is matched one to one against the distinct rows of the documents before it, so
     * the result keeps, for every repeated row, the largest count any single document showed.
     * Returns candidate key -> the earlier row it repeats.
     */
    fun acrossDocuments(documents: List<List<DedupeItem>>): Map<String, DuplicateMatch> {
        val out = LinkedHashMap<String, DuplicateMatch>()
        val kept = ArrayList<DedupeItem>()
        for (document in documents) {
            val matches = matchOneToOne(document, kept, exactAmountOnly = true)
            out.putAll(matches)
            kept += document.filter { it.key !in matches }
        }
        return out
    }
}

/** How an incoming statement row relates to a notification-captured (provisional) transaction. */
object ProvisionalMatcher {
    /** Pre-authorisations (restaurant tips, gas pumps) differ from the final amount by up to this share. */
    const val NEAR_AMOUNT_TOLERANCE = 0.25

    const val NEAR_DATE_WINDOW_DAYS = 3L

    /** Scores at or above this merge automatically at commit; lower ones are "possible matches". */
    const val MERGE_THRESHOLD = 0.5f

    /** Score written when the user confirms a possible match in review. */
    const val CONFIRMED_SCORE = 1.0f

    private const val MAX_DETECTED_SCORE = 0.99f
    private const val MIN_MERGE_SIMILARITY = 0.3f
    private const val MIN_NEAR_SIMILARITY = 0.6f
    private const val UNSURE_EXACT_WINDOW_DAYS = 2L

    /**
     * 0 when unrelated. [MERGE_THRESHOLD]..0.99: same account, direction and exact amount within
     * [DuplicateScorer.DATE_WINDOW_DAYS] with a recognisably similar description: merge.
     * Below [MERGE_THRESHOLD] (but above 0): a possible match for the user to confirm, either the
     * same merchant within [NEAR_DATE_WINDOW_DAYS] and an amount within [NEAR_AMOUNT_TOLERANCE]
     * (tip / pre-authorisation), or the exact amount within two days under an unrecognisable name.
     */
    fun score(candidate: DedupeItem, provisional: DedupeItem): Float {
        if (candidate.accountId == null || candidate.accountId != provisional.accountId) return 0f
        if (candidate.direction != provisional.direction) return 0f
        val days = DuplicateScorer.daysApart(candidate, provisional)
        // The cheap test first: nearly every pair of a long statement and an alert fails it.
        if (days > maxOf(DuplicateScorer.DATE_WINDOW_DAYS, NEAR_DATE_WINDOW_DAYS)) return 0f
        val similarity = DuplicateScorer.descriptionSimilarity(candidate, provisional)
        if (candidate.amountCents == provisional.amountCents) {
            if (days > DuplicateScorer.DATE_WINDOW_DAYS) return 0f
            val closeness = 1f - days.toFloat() / (DuplicateScorer.DATE_WINDOW_DAYS + 1)
            return when {
                similarity >= MIN_MERGE_SIMILARITY ->
                    (MERGE_THRESHOLD + 0.3f * similarity + 0.2f * closeness).coerceAtMost(MAX_DETECTED_SCORE)
                days <= UNSURE_EXACT_WINDOW_DAYS -> 0.3f + 0.1f * closeness
                else -> 0f
            }
        }
        if (days > NEAR_DATE_WINDOW_DAYS || similarity < MIN_NEAR_SIMILARITY) return 0f
        val larger = maxOf(candidate.amountCents, provisional.amountCents).toDouble()
        if (larger <= 0) return 0f
        val difference = abs(candidate.amountCents - provisional.amountCents) / larger
        if (difference > NEAR_AMOUNT_TOLERANCE) return 0f
        return (0.1f + 0.3f * similarity * (1f - difference.toFloat())).coerceAtMost(MERGE_THRESHOLD - 0.01f)
    }
}

/** What review shows for a staged row, and what commit will do with it when it is included. */
enum class StagedMatchKind {
    /** Nothing like it exists: commit inserts it. */
    NEW,

    /** Already in the database (`duplicateOfTransactionId`): unchecked by default. */
    DUPLICATE,

    /** Repeats a row from another screenshot of the same import: unchecked by default. */
    IN_BATCH_DUPLICATE,

    /** Statement twin of a notification capture: commit updates that transaction instead of inserting. */
    PROVISIONAL_MERGE,

    /**
     * Might be the final version of a notification capture (different amount, or an unrecognisable
     * name). Commit inserts it as a new row unless the user confirms the match.
     */
    POSSIBLE_PROVISIONAL_MATCH,
}

/**
 * Decodes the duplicate columns of a [StagedTransaction] (there is no separate "kind" column):
 *  - no id, no score: NEW;  no id but a score: IN_BATCH_DUPLICATE;
 *  - id of a provisional transaction: PROVISIONAL_MERGE when the score reaches
 *    [ProvisionalMatcher.MERGE_THRESHOLD], otherwise POSSIBLE_PROVISIONAL_MATCH;
 *  - id of an ordinary transaction: DUPLICATE.
 */
object StagedMatch {
    fun kindOf(staged: StagedTransaction, matched: Transaction?): StagedMatchKind {
        val live = matched?.takeUnless { it.deleted }
        return when {
            staged.duplicateOfTransactionId == null ->
                if (staged.duplicateScore != null) StagedMatchKind.IN_BATCH_DUPLICATE else StagedMatchKind.NEW
            live == null -> StagedMatchKind.NEW
            !live.provisional -> StagedMatchKind.DUPLICATE
            (staged.duplicateScore ?: 0f) >= ProvisionalMatcher.MERGE_THRESHOLD -> StagedMatchKind.PROVISIONAL_MERGE
            else -> StagedMatchKind.POSSIBLE_PROVISIONAL_MATCH
        }
    }

    /** Whether review should start with the row checked. */
    fun defaultInclude(kind: StagedMatchKind): Boolean =
        kind != StagedMatchKind.DUPLICATE && kind != StagedMatchKind.IN_BATCH_DUPLICATE
}
