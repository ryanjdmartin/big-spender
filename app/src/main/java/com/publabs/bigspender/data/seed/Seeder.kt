package com.publabs.bigspender.data.seed

import com.publabs.bigspender.data.AppDatabase
import com.publabs.bigspender.data.repo.TransactionRunner

/**
 * Writes the first-run data when the database has never held accounts or categories.
 * Tombstones count as "held", so deleting everything does not bring the seed back.
 *
 * Rows go in through the DAOs with `insertIgnore`, not the repositories: they must keep their
 * empty field clocks (see [SeedData]) and must not overwrite anything already present.
 */
class Seeder(
    private val db: AppDatabase,
    private val tx: TransactionRunner,
    /** Reads a seed file by name ("expense-categories.csv") from the app's assets. */
    private val readSeedFile: (String) -> String,
) {
    /** @return true when the seed was written. */
    suspend fun seedIfEmpty(): Boolean = tx.run {
        if (db.accountDao().countAll() > 0 || db.categoryDao().countAll() > 0) return@run false
        val plan = SeedData.build(readSeedFile(EXPENSE_FILE), readSeedFile(INCOME_FILE))
        db.accountDao().insertIgnore(plan.accounts)
        db.categoryDao().insertIgnore(plan.categories)
        db.subcategoryDao().insertIgnore(plan.subcategories)
        db.categoryRuleDao().insertIgnore(plan.rules)
        true
    }

    companion object {
        const val ASSET_DIR = "seed"
        const val EXPENSE_FILE = "expense-categories.csv"
        const val INCOME_FILE = "income-categories.csv"
    }
}
