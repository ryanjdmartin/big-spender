package com.publabs.bigspender.data.model

/*
 * Enums shared by the data layer, the domain contracts and the UI. Pure Kotlin.
 * Room stores them by name, and so does sync: never rename a constant, only
 * append new ones.
 */

enum class Institution { CIBC, BMO, TD, SCOTIABANK, OTHER }

enum class AccountType { CREDIT_CARD, CHEQUING, SAVINGS, CASH, OTHER }

enum class CategoryKind { EXPENSE, INCOME }

/** Whether money left (EXPENSE) or arrived (INCOME). Amounts are always positive cents. */
enum class Direction { EXPENSE, INCOME }

/**
 * How a transaction (or a staged candidate) got its subcategory. FILE is only ever on staged rows:
 * the imported file named the category. Commit stores it as MANUAL, without teaching the merchant.
 */
enum class CategorySource { NONE, MANUAL, INDEX, RULE, AI, FILE }

enum class SourceType { SCREENSHOT, PDF, NOTIFICATION, MANUAL, RECEIPT, OPEN_BANKING, CSV }

/** Who taught the merchant index an entry. MANUAL entries outrank AI ones. */
enum class MappingSource { MANUAL, AI }

enum class LinkType { INTERNAL_TRANSFER, CARD_PAYMENT, REIMBURSEMENT }

/**
 * SUGGESTED: waiting for the user. AUTO_APPLIED / CONFIRMED: in force (see [isActive]).
 * REJECTED: user said no to a suggestion. UNDONE: was in force, then reverted from the log.
 */
enum class LinkStatus {
    SUGGESTED, AUTO_APPLIED, CONFIRMED, REJECTED, UNDONE;

    /** True when the link changes totals (its transactions carry `linkGroupId`). */
    val isActive: Boolean get() = this == AUTO_APPLIED || this == CONFIRMED
}

enum class DetectedBy { RULE, AI }

/** UNDONE: was committed, then its rows were taken out again. */
enum class BatchStatus { STAGED, COMMITTED, DISCARDED, UNDONE }

enum class ChatRole { USER, ASSISTANT }
