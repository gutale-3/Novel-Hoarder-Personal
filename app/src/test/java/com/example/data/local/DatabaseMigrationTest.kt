package com.example.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies every single Room database migration step (v1 -> v12) preserves user novels, chapters,
 * and glossaries intact, passes Room's strict schema validator, backfills `contentLength`, and
 * lets SQLite serve library stats via the covering index without scanning chapter text blobs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DatabaseMigrationTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun allMigrationsV1ThroughV12PreserveDataAndBackfillContentLength() = runBlocking {
        val dbName = "migration_v1_to_v12_test.db"
        context.deleteDatabase(dbName)
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        // Create a real v1 SQLite database with pre-existing books, chapters, and glossaries.
        val rawDb = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        rawDb.execSQL(
            "CREATE TABLE IF NOT EXISTS `books` (" +
                "`id` TEXT NOT NULL, `url` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                "`author` TEXT NOT NULL, `synopsis` TEXT NOT NULL, `coverUrl` TEXT, " +
                "`coverLocalPath` TEXT, `lastReadChapterId` TEXT, `totalChapters` INTEGER NOT NULL, " +
                "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
        )
        rawDb.execSQL(
            "CREATE TABLE IF NOT EXISTS `chapters` (" +
                "`id` TEXT NOT NULL, `bookId` TEXT NOT NULL, `chapterId` TEXT NOT NULL, " +
                "`chapterNumber` INTEGER NOT NULL, `title` TEXT NOT NULL, `url` TEXT NOT NULL, " +
                "`content` TEXT NOT NULL, `isRead` INTEGER NOT NULL, `hash` TEXT NOT NULL, " +
                "`downloadedAt` INTEGER NOT NULL, PRIMARY KEY(`id`), " +
                "FOREIGN KEY(`bookId`) REFERENCES `books`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
        )
        rawDb.execSQL(
            "CREATE TABLE IF NOT EXISTS `glossaries` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `bookId` TEXT NOT NULL, " +
                "`originalText` TEXT NOT NULL, `replacementText` TEXT NOT NULL, " +
                "FOREIGN KEY(`bookId`) REFERENCES `books`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
        )
        rawDb.execSQL(
            "INSERT INTO books VALUES ('b1', 'https://site/b1', 'Ancient Novel', 'Author X', 'Plot', NULL, NULL, 'b1_1', 2, 1000)"
        )
        rawDb.execSQL(
            "INSERT INTO chapters VALUES ('b1_1', 'b1', '1', 1, 'Ch 1', 'https://site/b1/1', 'Read text', 1, 'h1', 1000)"
        )
        rawDb.execSQL(
            "INSERT INTO chapters VALUES ('b1_2', 'b1', '2', 2, 'Ch 2', 'https://site/b1/2', 'Unread body 12345', 0, 'h2', 2000)"
        )
        rawDb.execSQL(
            "INSERT INTO glossaries (bookId, originalText, replacementText) VALUES ('b1', 'Dao', 'Way')"
        )
        rawDb.version = 1
        rawDb.close()

        // Open via Room with ALL 11 migrations (1->2->...->12) and validate schema & data.
        val migrated = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(
                AppDatabase.MIGRATION_1_2,
                AppDatabase.MIGRATION_2_3,
                AppDatabase.MIGRATION_3_4,
                AppDatabase.MIGRATION_4_5,
                AppDatabase.MIGRATION_5_6,
                AppDatabase.MIGRATION_6_7,
                AppDatabase.MIGRATION_7_8,
                AppDatabase.MIGRATION_8_9,
                AppDatabase.MIGRATION_9_10,
                AppDatabase.MIGRATION_10_11,
                AppDatabase.MIGRATION_11_12
            )
            .allowMainThreadQueries()
            .build()

        try {
            val dao = migrated.bookDao()
            val book = dao.getBookById("b1")!!
            assertEquals("Ancient Novel", book.title)
            assertEquals("Reading", book.category)
            assertEquals(false, book.isDeleted)

            val ch1 = dao.getChapterById("b1_1")!!
            val ch2 = dao.getChapterById("b1_2")!!
            assertEquals("Read text".length, ch1.contentLength)
            assertEquals("Unread body 12345".length, ch2.contentLength)
            assertEquals(1, dao.getGlossaryForBook("b1").size)

            val stats = dao.getAllBookStats().first { it.bookId == "b1" }
            assertEquals(2, stats.downloadedCount)
            assertEquals(1, stats.downloadedUnreadCount)
            assertEquals("Unread body 12345".length.toLong(), stats.downloadedUnreadChars)

            // Verify SQLite uses the covering index for chapters in getAllBookStats (no chapter text read).
            val plan = StringBuilder()
            migrated.openHelper.readableDatabase.query(
                "EXPLAIN QUERY PLAN " +
                    "SELECT b.id, COUNT(CASE WHEN c.contentLength > 0 AND c.isDeleted = 0 THEN 1 END), " +
                    "COALESCE(SUM(CASE WHEN c.isRead = 0 AND c.contentLength > 0 AND c.isDeleted = 0 AND c.isArchived = 0 THEN c.contentLength ELSE 0 END), 0) " +
                    "FROM books b LEFT JOIN chapters c ON b.id = c.bookId WHERE b.isDeleted = 0 GROUP BY b.id"
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    plan.appendLine(cursor.getString(cursor.columnCount - 1))
                }
            }
            assertTrue(
                "Expected SQLite to use covering index on chapters, plan was:\n$plan",
                plan.toString().contains("COVERING INDEX", ignoreCase = true)
            )
        } finally {
            migrated.close()
            context.deleteDatabase(dbName)
        }
    }
}
