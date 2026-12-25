package com.publabs.bigspender.ingest.notification

import com.publabs.bigspender.data.repo.TransactionRepository
import com.publabs.bigspender.domain.categorize.MerchantNormalizer
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.entity.CapturedNotification
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.AccountType
import com.publabs.bigspender.data.model.SourceType
import com.publabs.bigspender.data.repo.AccountRepository
import com.publabs.bigspender.data.repo.NotificationRepository
import com.publabs.bigspender.domain.notification.NotificationParsers
import com.publabs.bigspender.domain.notification.ParsedNotification
import com.publabs.bigspender.domain.util.Uuid5
import com.publabs.bigspender.ingest.CandidateTransaction
import com.publabs.bigspender.ingest.DefaultImportPipeline
import com.publabs.bigspender.ingest.StreamingTransactionSource
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface CaptureResult {
    /** Not from a configured bank app: nothing was stored. */
    data object NotABankApp : CaptureResult

    /** The same alert was already captured moments ago (apps re-post notifications). */
    data object Duplicate : CaptureResult

    /** Stored with `parsedOk = false` for the "teach the parser" list. */
    data class Unparsed(val notification: CapturedNotification) : CaptureResult

    /** Stored and turned into a provisional transaction. */
    data class Captured(val notification: CapturedNotification, val transaction: Transaction) : CaptureResult
}

/**
 * Turns bank-app notifications into provisional transactions. Only notifications from packages
 * configured on an account (`Account.notificationPackage`) are looked at or stored; everything
 * else is dropped unseen. Stored notifications are kept [RETENTION_DAYS] days.
 *
 * Both phones get the alerts of a shared account. They work out the same id for the transaction
 * ([idsFor]), so it exists once however many phones capture it.
 */
class NotificationIngestor(
    private val accounts: AccountRepository,
    private val notifications: NotificationRepository,
    private val pipeline: DefaultImportPipeline,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val now: () -> Long = System::currentTimeMillis,
) : StreamingTransactionSource {
    override val type: SourceType = SourceType.NOTIFICATION
    override val displayName: String = "Bank notification"

    private val emitted = MutableSharedFlow<CandidateTransaction>(extraBufferCapacity = 16)

    /** Every candidate parsed from a notification, as it happens (they are also stored directly). */
    override val candidates: Flow<CandidateTransaction> = emitted

    private val mutex = Mutex()
    private var lastPurgeAt = 0L

    suspend fun onNotification(packageName: String, title: String, text: String, postedAt: Long): CaptureResult =
        mutex.withLock {
            val bankAccounts = accounts.findByNotificationPackage(packageName)
            if (bankAccounts.isEmpty()) return@withLock CaptureResult.NotABankApp
            if (title.isBlank() && text.isBlank()) return@withLock CaptureResult.NotABankApp
            purgeIfDue()

            val repeated = notifications.observeRecent(RECENT_TO_CHECK).first().any {
                it.packageName == packageName && it.title == title && it.text == text &&
                    abs(it.postedAt - postedAt) <= REPEAT_WINDOW_MS
            }
            if (repeated) return@withLock CaptureResult.Duplicate

            val stored = CapturedNotification(packageName = packageName, title = title, text = text, postedAt = postedAt)
            val parsed = NotificationParsers.parse(bankAccounts.first().institution, title, text)
            if (parsed == null) {
                notifications.save(stored)
                return@withLock CaptureResult.Unparsed(stored)
            }
            val transaction = store(parsed, bankAccounts, title, text, postedAt)
            val done = stored.copy(parsedOk = true, transactionId = transaction.id)
            notifications.save(done)
            CaptureResult.Captured(done, transaction)
        }

    /**
     * Tries the parsers again on a stored, unparsed notification (after patterns were added).
     * Returns the transaction it created, or null when it still does not parse.
     */
    suspend fun reparse(notificationId: String): Transaction? = mutex.withLock {
        val stored = notifications.get(notificationId) ?: return@withLock null
        if (stored.parsedOk) return@withLock null
        val bankAccounts = accounts.findByNotificationPackage(stored.packageName)
        if (bankAccounts.isEmpty()) return@withLock null
        val parsed = NotificationParsers.parse(bankAccounts.first().institution, stored.title, stored.text)
            ?: return@withLock null
        val transaction = store(parsed, bankAccounts, stored.title, stored.text, stored.postedAt)
        notifications.save(stored.copy(parsedOk = true, transactionId = transaction.id))
        transaction
    }

    /**
     * Re-reads alerts that an earlier build could only parse with the generic fallback, which found
     * the amount but no merchant and so stored the whole alert text as the description. Where the
     * current patterns now find the merchant, the transaction (if it is still the untouched
     * provisional row) gets the proper description, direction and account.
     * Returns the transactions it changed.
     */
    suspend fun repairDescriptions(transactions: TransactionRepository): List<Transaction> = mutex.withLock {
        val changed = ArrayList<Transaction>()
        for (stored in notifications.observeRecent(RECENT_TO_REPAIR).first()) {
            val id = stored.transactionId ?: continue
            val wholeText = stored.text.ifBlank { stored.title }.take(MAX_DESCRIPTION).trim()
            val current = transactions.get(id) ?: continue
            if (current.deleted || !current.provisional || current.rawDescription != wholeText) continue
            val bankAccounts = accounts.findByNotificationPackage(stored.packageName)
            if (bankAccounts.isEmpty()) continue
            val parsed = NotificationParsers.parse(bankAccounts.first().institution, stored.title, stored.text) ?: continue
            val description = parsed.merchant?.trim()?.takeIf { it.isNotEmpty() && it != wholeText } ?: continue
            val merchant = MerchantNormalizer.normalize(description)
            val accountId = pickAccount(parsed, bankAccounts, "${stored.title} ${stored.text}").id
            transactions.update(id) {
                it.copy(
                    rawDescription = description,
                    merchant = merchant.display,
                    normalizedMerchant = merchant.key,
                    direction = parsed.direction,
                    amountCents = parsed.amountCents,
                    accountId = accountId,
                )
            }?.let(changed::add)
        }
        changed
    }

    /** Deletes stored notifications older than [RETENTION_DAYS]. */
    suspend fun purgeOld() {
        notifications.deleteOlderThan(now() - RETENTION_DAYS * DAY_MS)
        lastPurgeAt = now()
    }

    private suspend fun purgeIfDue() {
        if (now() - lastPurgeAt >= DAY_MS) purgeOld()
    }

    private suspend fun store(
        parsed: ParsedNotification,
        bankAccounts: List<Account>,
        title: String,
        text: String,
        postedAt: Long,
    ): Transaction {
        val candidate = CandidateTransaction(
            accountId = pickAccount(parsed, bankAccounts, "$title $text").id,
            date = Instant.ofEpochMilli(postedAt).atZone(zone()).toLocalDate(),
            amountCents = parsed.amountCents,
            direction = parsed.direction,
            rawDescription = parsed.merchant ?: text.ifBlank { title }.take(MAX_DESCRIPTION),
            provisional = true,
        )
        emitted.tryEmit(candidate)
        return pipeline.addDirect(candidate, SourceType.NOTIFICATION, sharedIds = idsFor(candidate, parsed.last4))
    }

    /**
     * The ids under which the other phone may have added this alert's transaction, the one to add
     * it under first. An id is made from what the alert says, the digits of the [card] included (two
     * people can pay the same fare on one day), plus a number that keeps equal purchases on one day
     * apart: each alert this phone captures takes the next number.
     *
     * A phone that was off can get an alert the next day and would date it a day late, so the day
     * before is looked at too, for a transaction that no alert on this phone accounts for.
     */
    private suspend fun idsFor(candidate: CandidateTransaction, card: String?): List<String> {
        val merchant = MerchantNormalizer.normalize(candidate.rawDescription).key
        val what = "${candidate.accountId}/${card.orEmpty()}/${candidate.direction}/${candidate.amountCents}/$merchant"
        return listOf(candidate.date, candidate.date.minusDays(1)).map { day ->
            var number = 0
            var id: String
            do id = Uuid5.of("alert:$what/$day/${number++}") while (notifications.hasTransaction(id))
            id
        }
    }

    companion object {
        const val RETENTION_DAYS = 90L

        /** An identical alert from the same app within this long is a re-post, not a second purchase. */
        const val REPEAT_WINDOW_MS = 2 * 60 * 1000L

        private const val RECENT_TO_CHECK = 50
        private const val RECENT_TO_REPAIR = 500
        private const val DAY_MS = 24 * 60 * 60 * 1000L
        private const val MAX_DESCRIPTION = 80

        /**
         * One bank app can serve several accounts: prefer the one whose last four digits the alert
         * shows, then the kind of account the wording implies, then the first in display order.
         */
        internal fun pickAccount(parsed: ParsedNotification, bankAccounts: List<Account>, wording: String): Account {
            if (bankAccounts.size == 1) return bankAccounts.single()
            parsed.last4?.let { digits -> bankAccounts.firstOrNull { it.last4 == digits }?.let { return it } }
            val lower = wording.lowercase()
            val wanted = when {
                Regex("credit card|visa|mastercard|\\bcard\\b").containsMatchIn(lower) &&
                    !lower.contains("debit card") -> AccountType.CREDIT_CARD
                Regex("chequing|checking|debit|account").containsMatchIn(lower) -> AccountType.CHEQUING
                else -> null
            }
            return bankAccounts.firstOrNull { it.type == wanted } ?: bankAccounts.first()
        }
    }
}
