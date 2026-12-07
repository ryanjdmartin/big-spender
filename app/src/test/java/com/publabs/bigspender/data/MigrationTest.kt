package com.publabs.bigspender.data

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.publabs.bigspender.AppContainer
import com.publabs.bigspender.data.entity.Transaction
import com.publabs.bigspender.data.model.TransactionFilter
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Builds a database exactly as an exported schema in `app/schemas/` describes it, then opens it
 * with the current [AppDatabase] and its migrations. Room validates the migrated tables against
 * the entities when it opens, so a migration that does not match the entity fails here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MigrationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "migration-test.db"
    private var db: AppDatabase? = null

    @After
    fun tearDown() {
        db?.close()
        context.deleteDatabase(name)
    }

    private fun schema(version: Int): JsonObject =
        Json.parseToJsonElement(File("schemas/${AppDatabase::class.java.name}/$version.json").readText())
            .jsonObject.getValue("database").jsonObject

    /** Creates the database file at [version] from the exported schema and runs [fill] on it. */
    private fun createAt(version: Int, fill: (SupportSQLiteDatabase) -> Unit) {
        val exported = schema(version)
        val callback = object : SupportSQLiteOpenHelper.Callback(version) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                for (entity in exported.getValue("entities").jsonArray.map { it.jsonObject }) {
                    val table = entity.getValue("tableName").jsonPrimitive.content
                    db.execSQL(entity.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                    entity["indices"]?.jsonArray?.forEach { index ->
                        db.execSQL(index.jsonObject.getValue("createSql").jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                    }
                }
                exported.getValue("setupQueries").jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name).callback(callback).build(),
        )
        fill(helper.writableDatabase)
        helper.close()
    }

    @Test
    fun `the exported schema of the current version is committed`() {
        val current = schema(AppDatabase.VERSION)
        assertEquals(AppDatabase.VERSION, current.getValue("version").jsonPrimitive.content.toInt())
    }

    @Test
    fun `1 to 2 adds the exclusion override, off for existing transactions`() = runBlocking {
        createAt(1) { v1 ->
            // Only the columns without a default; every other NOT NULL column is filled per its type.
            val columns = schema(1).getValue("entities").jsonArray.map { it.jsonObject }
                .single { it.getValue("tableName").jsonPrimitive.content == "transactions" }
                .getValue("fields").jsonArray.map { it.jsonObject }
                .filter { it["notNull"]?.jsonPrimitive?.content == "true" }
            val names = columns.joinToString(",") { "`" + it.getValue("columnName").jsonPrimitive.content + "`" }
            val values = columns.joinToString(",") { column ->
                when (column.getValue("columnName").jsonPrimitive.content) {
                    "id" -> "'old-row'"
                    "excluded" -> "1"
                    else -> if (column.getValue("affinity").jsonPrimitive.content == "TEXT") "''" else "0"
                }
            }
            v1.execSQL("INSERT INTO transactions ($names) VALUES ($values)")
        }

        val migrated = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(*AppDatabase.MIGRATIONS)
            .allowMainThreadQueries()
            .build()
            .also { db = it }

        // Opening runs the migration and Room's schema validation.
        migrated.openHelper.writableDatabase.query("SELECT excluded, exclusionOverridden FROM transactions WHERE id = 'old-row'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(1, c.getInt(0))
            assertEquals(0, c.getInt(1))
        }
        assertEquals(2, migrated.openHelper.readableDatabase.version)

        // The migrated database works through the repositories, new column included.
        val app = AppContainer(context, migrated)
        val added = app.transactions.upsert(
            Transaction(accountId = "a", date = LocalDate.parse("2026-03-01"), amountCents = 100, rawDescription = "NEW ROW"),
        )
        assertFalse(added.exclusionOverridden)
        app.transactions.setExcluded(added.id, false, overrideRules = true)
        assertTrue(app.transactions.query(TransactionFilter(text = "NEW ROW")).single().exclusionOverridden)
    }
}
