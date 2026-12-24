@file:UseSerializers(LocalDateSerializer::class)

package com.publabs.bigspender.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.publabs.bigspender.data.model.AccountType
import com.publabs.bigspender.data.model.CategoryKind
import com.publabs.bigspender.data.model.CategorySource
import com.publabs.bigspender.data.model.DetectedBy
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.Institution
import com.publabs.bigspender.data.model.JsonLists
import com.publabs.bigspender.data.model.LinkStatus
import com.publabs.bigspender.data.model.LinkType
import com.publabs.bigspender.data.model.LocalDateSerializer
import com.publabs.bigspender.data.model.MappingSource
import com.publabs.bigspender.data.model.SourceType
import com.publabs.bigspender.domain.sync.SyncedEntity
import com.publabs.bigspender.domain.util.Uuid5
import java.time.LocalDate
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/*
 * Synced tables. Conventions:
 *  - Write these only through the repositories in data/repo, which maintain updatedAt / dirty /
 *    fieldClocks. Writing through a DAO directly bypasses sync bookkeeping (seed and applyRemote
 *    are the only intended exceptions).
 *  - No SQL foreign keys: rows arrive from the other phone in any order, and deletes are tombstones.
 *    References are plain id columns with indices; readers must tolerate a dangling id.
 *  - Every property has a default so documents from an older app version still decode.
 *  - Money is positive Long cents (CAD).
 */

fun newId(): String = UUID.randomUUID().toString()

/** A bank account or card. `ownerUid == null` means shared by the household. */
@Serializable
@Entity(tableName = "accounts")
data class Account(
    @PrimaryKey override val id: String = newId(),
    val name: String = "",
    val institution: Institution = Institution.OTHER,
    val type: AccountType = AccountType.OTHER,
    /** Firebase uid of the owner, or null for a shared account (also null until someone signs in). */
    val ownerUid: String? = null,
    /** Human label for the owner shown in the UI: "Ryan", "Julie", "Shared". */
    val ownerLabel: String = "",
    val last4: String? = null,
    /** Android package of the bank app whose notifications belong to this account. */
    val notificationPackage: String? = null,
    val sortOrder: Int = 0,
    val archived: Boolean = false,
    override val updatedAt: Long = 0,
    override val deleted: Boolean = false,
    override val fieldClocks: String = "{}",
    override val dirty: Boolean = true,
) : SyncedEntity

@Serializable
@Entity(tableName = "categories", indices = [Index("kind", "sortOrder")])
data class Category(
    @PrimaryKey override val id: String = newId(),
    val name: String = "",
    val kind: CategoryKind = CategoryKind.EXPENSE,
    val sortOrder: Int = 0,
    /** ARGB colour (0xAARRGGBB) for charts, or null to let the UI pick one. */
    val color: Long? = null,
    val archived: Boolean = false,
    override val updatedAt: Long = 0,
    override val deleted: Boolean = false,
    override val fieldClocks: String = "{}",
    override val dirty: Boolean = true,
) : SyncedEntity

@Serializable
@Entity(tableName = "subcategories", indices = [Index("categoryId", "sortOrder")])
data class Subcategory(
    @PrimaryKey override val id: String = newId(),
    val categoryId: String = "",
    val name: String = "",
    /** Monthly budget in cents, or null for no budget. */
    val monthlyBudgetCents: Long? = null,
    val sortOrder: Int = 0,
    val archived: Boolean = false,
    override val updatedAt: Long = 0,
    override val deleted: Boolean = false,
    override val fieldClocks: String = "{}",
    override val dirty: Boolean = true,
) : SyncedEntity

@Serializable
@Entity(
    tableName = "transactions",
    indices = [
        Index("date"),
        Index("accountId", "date"),
        Index("accountId", "amountCents", "date"),
        Index("subcategoryId"),
        Index("normalizedMerchant"),
        Index("importBatchId"),
        Index("linkGroupId"),
        Index("dirty"),
    ],
)
data class Transaction(
    @PrimaryKey override val id: String = newId(),
    val accountId: String = "",
    /** Transaction date (the date the purchase happened, as the bank shows it). */
    val date: LocalDate = LocalDate.EPOCH,
    val postedDate: LocalDate? = null,
    /** Always positive; [direction] says which way the money went. */
    val amountCents: Long = 0,
    val direction: Direction = Direction.EXPENSE,
    /** The bank's descriptor, untouched. Rules and exclusion patterns match against this. */
    val rawDescription: String = "",
    /** Cleaned display name from `MerchantNormalizer` (user-editable). */
    val merchant: String = "",
    /** Key into the merchant index, from `MerchantNormalizer`. */
    val normalizedMerchant: String = "",
    /** Null = uncategorised. Ignored by reports when the transaction has splits. */
    val subcategoryId: String? = null,
    val categorySource: CategorySource = CategorySource.NONE,
    /** 0..1, set for INDEX/RULE/AI sources when known. */
    val categoryConfidence: Float? = null,
    val note: String? = null,
    /** Left out of totals (shared between both phones). */
    val excluded: Boolean = false,
    /** The ExclusionRule that excluded it, or null when excluded by hand. */
    val excludedByRuleId: String? = null,
    /**
     * The user put the row back into totals by hand although an exclusion rule matches it. While
     * set, rule runs (on either phone) leave the row included. Cleared when it is excluded by hand.
     */
    @ColumnInfo(defaultValue = "0")
    val exclusionOverridden: Boolean = false,
    /**
     * Secret gift: uid of the person hiding it. While set (and not yet revealed) the sync engine
     * keeps the row in that user's private collection, so it never reaches the partner's phone.
     */
    val secretOwnerUid: String? = null,
    /** Date on which a secret transaction stops being secret automatically. */
    val secretRevealDate: LocalDate? = null,
    /** Captured from a bank notification; waiting to be matched with the statement row. */
    val provisional: Boolean = false,
    val sourceType: SourceType = SourceType.MANUAL,
    /** Local import batch that created the row (the batch itself is not synced). */
    val importBatchId: String? = null,
    /** Id of the active ReconciliationLink this transaction belongs to, or null. */
    val linkGroupId: String? = null,
    val createdByUid: String? = null,
    override val updatedAt: Long = 0,
    override val deleted: Boolean = false,
    override val fieldClocks: String = "{}",
    override val dirty: Boolean = true,
) : SyncedEntity {
    val isCategorized: Boolean get() = subcategoryId != null
    val isSecret: Boolean get() = secretOwnerUid != null
}

/**
 * One part of a split transaction. When a transaction has any (non-deleted) splits, reports use
 * the splits' subcategories and amounts instead of the parent's. The repository enforces that the
 * parts add up to the parent amount.
 */
@Serializable
@Entity(tableName = "transaction_splits", indices = [Index("transactionId"), Index("subcategoryId")])
data class TransactionSplit(
    @PrimaryKey override val id: String = newId(),
    val transactionId: String = "",
    val subcategoryId: String? = null,
    val amountCents: Long = 0,
    val label: String? = null,
    val sortOrder: Int = 0,
    override val updatedAt: Long = 0,
    override val deleted: Boolean = false,
    override val fieldClocks: String = "{}",
    override val dirty: Boolean = true,
) : SyncedEntity

/**
 * The learned merchant index: normalised merchant key -> subcategory.
 * The id is derived from the key ([idFor]) so both phones address the same row for a merchant.
 */
@Serializable
@Entity(
    tableName = "merchant_mappings",
    indices = [Index("normalizedMerchant", unique = true), Index("subcategoryId")],
)
data class MerchantMapping(
    @PrimaryKey override val id: String = "",
    val normalizedMerchant: String = "",
    val subcategoryId: String = "",
    val source: MappingSource = MappingSource.MANUAL,
    val confidence: Float? = null,
    /** How many transactions were categorised from this entry (rough popularity signal). */
    val hitCount: Int = 0,
    override val updatedAt: Long = 0,
    override val deleted: Boolean = false,
    override val fieldClocks: String = "{}",
    override val dirty: Boolean = true,
) : SyncedEntity {
    companion object {
        fun idFor(normalizedMerchant: String): String = Uuid5.of("merchant:$normalizedMerchant")
    }
}

/**
 * Keyword / regex categorisation rule. [pattern] is matched case-insensitively against the
 * transaction's raw description: as a substring when [isRegex] is false, with `containsMatchIn`
 * when true. Among matching enabled rules the highest [priority] wins; ties go to the longer pattern.
 */
@Serializable
@Entity(tableName = "category_rules", indices = [Index("subcategoryId")])
data class CategoryRule(
    @PrimaryKey override val id: String = newId(),
    val pattern: String = "",
    val isRegex: Boolean = false,
    val subcategoryId: String = "",
    /** Only apply to this direction, or null for both. */
    val direction: Direction? = null,
    /** Only apply to this account, or null for all. */
    val accountId: String? = null,
    val priority: Int = DEFAULT_PRIORITY,
    val enabled: Boolean = true,
    val note: String? = null,
    override val updatedAt: Long = 0,
    override val deleted: Boolean = false,
    override val fieldClocks: String = "{}",
    override val dirty: Boolean = true,
) : SyncedEntity {
    companion object {
        const val DEFAULT_PRIORITY = 100
        const val LOW_PRIORITY = 10
    }
}

/** Transactions whose raw description matches are excluded from totals (same matching as [CategoryRule]). */
@Serializable
@Entity(tableName = "exclusion_rules")
data class ExclusionRule(
    @PrimaryKey override val id: String = newId(),
    val pattern: String = "",
    val isRegex: Boolean = false,
    val accountId: String? = null,
    val enabled: Boolean = true,
    val note: String? = null,
    override val updatedAt: Long = 0,
    override val deleted: Boolean = false,
    override val fieldClocks: String = "{}",
    override val dirty: Boolean = true,
) : SyncedEntity

/**
 * A reconciliation link between transactions; doubles as the reconciliation log. Its [id] is the
 * `linkGroupId` written onto the member transactions while the link is active.
 *
 * Totals: both legs of an active INTERNAL_TRANSFER / CARD_PAYMENT are left out of spending and
 * income; in an active REIMBURSEMENT the INCOME leg nets against the EXPENSE leg's category.
 */
@Serializable
@Entity(tableName = "reconciliation_links", indices = [Index("status")])
data class ReconciliationLink(
    @PrimaryKey override val id: String = newId(),
    val type: LinkType = LinkType.INTERNAL_TRANSFER,
    val status: LinkStatus = LinkStatus.SUGGESTED,
    val confidence: Float = 0f,
    /** JSON array of transaction ids; use [transactionIdList]. */
    val transactionIds: String = "[]",
    /** Human-readable explanation shown in the inbox and the log. */
    val reason: String = "",
    val detectedBy: DetectedBy = DetectedBy.RULE,
    val createdAt: Long = 0,
    val resolvedAt: Long? = null,
    val resolvedByUid: String? = null,
    override val updatedAt: Long = 0,
    override val deleted: Boolean = false,
    override val fieldClocks: String = "{}",
    override val dirty: Boolean = true,
) : SyncedEntity {
    val transactionIdList: List<String> get() = JsonLists.decode(transactionIds)

    companion object {
        /** Id of a link that a detector finds, so that two phones that both find it store one link. */
        fun idFor(type: LinkType, transactionIds: List<String>): String =
            Uuid5.of("link:$type:${transactionIds.distinct().sorted().joinToString(",")}")
    }
}

/** Single-row household settings shared by both phones (row id is always [ID]). */
@Serializable
@Entity(tableName = "household_settings")
data class HouseholdSettings(
    @PrimaryKey override val id: String = ID,
    val claudeApiKey: String? = null,
    /** Model for cheap, high-volume calls (categorisation). */
    val claudeModelFast: String = DEFAULT_MODEL_FAST,
    /** Model for document extraction, receipt splitting, chat. */
    val claudeModelSmart: String = DEFAULT_MODEL_SMART,
    /** JSON object for settings added later without a schema change. Its keys sync one by one. */
    val extras: String = "{}",
    override val updatedAt: Long = 0,
    override val deleted: Boolean = false,
    override val fieldClocks: String = "{}",
    override val dirty: Boolean = true,
) : SyncedEntity {
    companion object {
        const val ID = "settings"
        const val DEFAULT_MODEL_FAST = "claude-haiku-5-5"
        const val DEFAULT_MODEL_SMART = "claude-opus-5-5"
    }
}
