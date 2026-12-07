package com.publabs.bigspender.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.publabs.bigspender.data.dao.AccountDao
import com.publabs.bigspender.data.dao.CapturedNotificationDao
import com.publabs.bigspender.data.dao.CategoryDao
import com.publabs.bigspender.data.dao.CategoryRuleDao
import com.publabs.bigspender.data.dao.ChatDao
import com.publabs.bigspender.data.dao.ExclusionRuleDao
import com.publabs.bigspender.data.dao.HouseholdSettingsDao
import com.publabs.bigspender.data.dao.ImportDao
import com.publabs.bigspender.data.dao.MerchantMappingDao
import com.publabs.bigspender.data.dao.ReconciliationLinkDao
import com.publabs.bigspender.data.dao.SubcategoryDao
import com.publabs.bigspender.data.dao.SyncMaintenanceDao
import com.publabs.bigspender.data.dao.TransactionDao
import com.publabs.bigspender.data.dao.TransactionSplitDao
import com.publabs.bigspender.data.entity.Account
import com.publabs.bigspender.data.entity.CapturedNotification
import com.publabs.bigspender.data.entity.Category
import com.publabs.bigspender.data.entity.CategoryRule
import com.publabs.bigspender.data.entity.ChatMessage
import com.publabs.bigspender.data.entity.ExclusionRule
import com.publabs.bigspender.data.entity.HouseholdSettings
import com.publabs.bigspender.data.entity.ImportBatch
import com.publabs.bigspender.data.entity.MerchantMapping
import com.publabs.bigspender.data.entity.ReconciliationLink
import com.publabs.bigspender.data.entity.StagedTransaction
import com.publabs.bigspender.data.entity.Subcategory
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.entity.TransactionSplit

/**
 * The local source of truth. Schema JSON is exported to `app/schemas/`; when changing an entity,
 * bump [version] and add a migration (or an auto-migration) rather than editing version 1.
 */
@Database(
    entities = [
        Account::class,
        Category::class,
        Subcategory::class,
        Transaction::class,
        TransactionSplit::class,
        MerchantMapping::class,
        CategoryRule::class,
        ExclusionRule::class,
        ReconciliationLink::class,
        HouseholdSettings::class,
        ImportBatch::class,
        StagedTransaction::class,
        CapturedNotification::class,
        ChatMessage::class,
    ],
    version = AppDatabase.VERSION,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun accountDao(): AccountDao
    abstract fun categoryDao(): CategoryDao
    abstract fun subcategoryDao(): SubcategoryDao
    abstract fun transactionDao(): TransactionDao
    abstract fun transactionSplitDao(): TransactionSplitDao
    abstract fun merchantMappingDao(): MerchantMappingDao
    abstract fun categoryRuleDao(): CategoryRuleDao
    abstract fun exclusionRuleDao(): ExclusionRuleDao
    abstract fun reconciliationLinkDao(): ReconciliationLinkDao
    abstract fun householdSettingsDao(): HouseholdSettingsDao
    abstract fun importDao(): ImportDao
    abstract fun capturedNotificationDao(): CapturedNotificationDao
    abstract fun chatDao(): ChatDao
    abstract fun syncMaintenanceDao(): SyncMaintenanceDao

    companion object {
        const val NAME = "bigspender.db"
        const val VERSION = 2

        /** 2: `transactions.exclusionOverridden` (a manual re-include that exclusion rules respect). */
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `transactions` ADD COLUMN `exclusionOverridden` INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATIONS: Array<Migration> = arrayOf(MIGRATION_1_2)

        fun create(context: Context): AppDatabase =
            Room.databaseBuilder(context.applicationContext, AppDatabase::class.java, NAME)
                .addMigrations(*MIGRATIONS)
                .build()

        /** For tests. */
        fun inMemory(context: Context): AppDatabase =
            Room.inMemoryDatabaseBuilder(context.applicationContext, AppDatabase::class.java)
                .allowMainThreadQueries()
                .build()
    }
}
