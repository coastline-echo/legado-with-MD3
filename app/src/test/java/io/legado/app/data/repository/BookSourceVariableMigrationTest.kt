package io.legado.app.data.repository

import android.app.Application
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import io.legado.app.data.DatabaseMigrations
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class BookSourceVariableMigrationTest {
    @Test
    fun migrationPreservesAmbiguousKeysAndDeadlines() {
        val config = SupportSQLiteOpenHelper.Configuration.builder(RuntimeEnvironment.getApplication())
            .callback(object : SupportSQLiteOpenHelper.Callback(137) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("CREATE TABLE book_sources(bookSourceUrl TEXT PRIMARY KEY)")
                    db.execSQL("CREATE TABLE rssSources(sourceUrl TEXT PRIMARY KEY)")
                    db.execSQL("CREATE TABLE caches(key TEXT PRIMARY KEY, value TEXT, deadline INTEGER NOT NULL)")
                    db.execSQL("INSERT INTO book_sources VALUES ('a'), ('a_b')")
                    db.execSQL("INSERT INTO rssSources VALUES ('r')")
                    db.execSQL("INSERT INTO caches VALUES ('v_a_x', 'one', 5), ('v_a_b_x', 'two', 6), ('v_r_y', 'rss', 7)")
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = error("unexpected")
            }).build()
        FrameworkSQLiteOpenHelperFactory().create(config).use { helper ->
            val db = helper.writableDatabase
            DatabaseMigrations.migrations.single { it.startVersion == 137 }.migrate(db)
            val rows = db.query("SELECT key, value, deadline FROM caches ORDER BY deadline").use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(Triple(cursor.getString(0), cursor.getString(1), cursor.getInt(2)))
                }
            }
            assertEquals(listOf(Triple("v2_1_a_x", "one", 5), Triple("v_a_b_x", "two", 6), Triple("v2_1_r_y", "rss", 7)), rows)
        }
    }
}
