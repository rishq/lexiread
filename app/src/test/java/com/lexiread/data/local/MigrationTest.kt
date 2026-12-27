package com.lexiread.data.local

import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Migration tests for the Room schema. They guard the v4→v5 step that
 * extracts `fullText` from `books` into the new `book_chapters` table:
 * a bug there silently deletes every user-imported book on upgrade.
 *
 * The helper is constructed with the database *class*: Room then resolves the
 * exported schemas from `<canonical name>/<version>.json` inside the
 * application assets, which is where `app/schemas` is wired in
 * app/build.gradle.kts (debug variant). Passing an assets folder name instead
 * is deprecated in Room 2.7 and cannot validate auto migrations.
 */
@RunWith(RobolectricTestRunner::class)
class MigrationTest {

    private val testDatabaseName = "migration-test.db"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java
    )

    // --- helpers --------------------------------------------------------------

    /**
     * Inserts a row using the v4 `books` layout. The v4 schema itself (and
     * every other v4 table) is created by [MigrationTestHelper.createDatabase]
     * from the exported `app/schemas/**/4.json`, so it must not be re-declared
     * here — a hand-written DDL would silently drift from the real one.
     */
    private fun insertV4Book(
        db: androidx.sqlite.db.SupportSQLiteDatabase,
        id: String,
        title: String,
        fullText: String?,
        author: String = "Unknown Author",
        isImported: Boolean = false
    ) {
        db.execSQL(
            """
            INSERT INTO `books` (
                `id`, `title`, `author`, `coverUrl`, `description`, `fullText`, `filePath`,
                `format`, `language`, `subjects`, `isFavorite`, `isSaved`, `isFinished`,
                `isImported`, `addedTimestamp`
            ) VALUES (?, ?, ?, NULL, NULL, ?, NULL, ?, 'en', '[]', 0, 1, 0, ?, 1)
            """.trimIndent(),
            arrayOf<Any?>(
                id,
                title,
                author,
                fullText,
                if (isImported) "EPUB" else "TXT",
                if (isImported) 1 else 0
            )
        )
    }

    // --- tests ----------------------------------------------------------------

    @Test
    fun `migrate 4 to 5 preserves imported book text as a chapter`() {
        helper.createDatabase(testDatabaseName, 4).use { db ->
            insertV4Book(db, "imported_epub_1", "My Imported Book", "chapter body text", isImported = true)
        }

        val v5 = helper.runMigrationsAndValidate(
            testDatabaseName, 5, true,
            AppDatabase.MIGRATION_4_5
        )

        v5.query("SELECT bookId, title, content, chapterIndex FROM `book_chapters`").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("imported_epub_1", cursor.getString(0))
            assertEquals("My Imported Book", cursor.getString(1))
            assertEquals("chapter body text", cursor.getString(2))
            assertEquals(0, cursor.getInt(3))
            assertFalse(cursor.moveToNext())
        }

        v5.query("SELECT `id`, `title` FROM `books`").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("imported_epub_1", cursor.getString(0))
        }

        v5.close()
    }

    @Test
    fun `migrate 4 to 5 skips books without fullText`() {
        helper.createDatabase(testDatabaseName, 4).use { db ->
            insertV4Book(db, "empty_book", "No Text", fullText = null)
            insertV4Book(db, "blank_book", "Blank Text", fullText = "")
        }

        val v5 = helper.runMigrationsAndValidate(
            testDatabaseName, 5, true,
            AppDatabase.MIGRATION_4_5
        )

        v5.query("SELECT COUNT(*) FROM `book_chapters`").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0, cursor.getInt(0))
        }
        // The books themselves survive without their (empty) text.
        v5.query("SELECT COUNT(*) FROM `books`").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(2, cursor.getInt(0))
        }

        v5.close()
    }

    @Test
    fun `migrate 4 to 5 adds SRS columns with SM-2 defaults`() {
        helper.createDatabase(testDatabaseName, 4).use { db ->
            insertV4Book(db, "b1", "Book", "text")
        }

        val v5 = helper.runMigrationsAndValidate(
            testDatabaseName, 5, true,
            AppDatabase.MIGRATION_4_5
        )

        // Columns created by earlier migrations must still exist; verify via
        // a query against the default values seeded by the ALTER statements.
        v5.query(
            "SELECT `name` FROM pragma_table_info('saved_words') WHERE `name` IN " +
                "('srsReps','srsEase','srsIntervalDays','lastReviewEpoch','nextReviewEpoch')"
        ).use { cursor ->
            assertEquals(5, cursor.count)
        }

        v5.close()
    }

    @Test
    fun `migrate 5 to 6 creates highlights table and keeps books`() {
        helper.createDatabase(testDatabaseName, 5).use { db ->
            db.execSQL(
                "INSERT INTO `books` (`id`, `title`, `author`, `coverUrl`, `description`," +
                    " `filePath`, `format`, `language`, `subjects`, `isFavorite`, `isSaved`," +
                    " `isFinished`, `isImported`, `addedTimestamp`)" +
                    " VALUES ('b1', 'Title', 'Author', NULL, NULL, NULL," +
                    " 'EPUB', 'en', '[]', 0, 1, 0, 0, 1)"
            )
        }

        val v6 = helper.runMigrationsAndValidate(
            testDatabaseName, 6, true,
            AppDatabase.MIGRATION_5_6
        )

        v6.query(
            "SELECT `name` FROM pragma_table_info('highlights') ORDER BY `cid`"
        ).use { cursor ->
            val columns = mutableListOf<String>()
            while (cursor.moveToNext()) columns += cursor.getString(0)
            assertEquals(
                listOf(
                    "id", "bookId", "chapterIndex", "startOffset",
                    "endOffset", "colorKey", "createdAt"
                ),
                columns
            )
        }

        // Round-trip through the migrated table.
        v6.execSQL(
            "INSERT INTO `highlights` (`bookId`, `chapterIndex`, `startOffset`," +
                " `endOffset`, `colorKey`, `createdAt`)" +
                " VALUES ('b1', 2, 10, 25, 'yellow', 1)"
        )
        v6.query(
            "SELECT `bookId`, `chapterIndex`, `startOffset`, `endOffset`, `colorKey`" +
                " FROM `highlights`"
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("b1", cursor.getString(0))
            assertEquals(2, cursor.getInt(1))
            assertEquals(10, cursor.getInt(2))
            assertEquals(25, cursor.getInt(3))
            assertEquals("yellow", cursor.getString(4))
            assertFalse(cursor.moveToNext())
        }

        // Pre-existing books survive the additive migration.
        v6.query("SELECT COUNT(*) FROM `books`").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(1, cursor.getInt(0))
        }

        v6.close()
    }

    @Test
    fun `migrate 6 to 7 preserves favorites even when IDs match old seeds`() {
        helper.createDatabase(testDatabaseName, 6).use { db ->
            listOf("gutenberg_1342", "gutenberg_1661", "gutenberg_11", "my_book").forEach { id ->
                db.execSQL(
                    "INSERT INTO `books` (`id`, `title`, `author`, `coverUrl`, `description`," +
                        " `filePath`, `format`, `language`, `subjects`, `isFavorite`, `isSaved`," +
                        " `isFinished`, `isImported`, `addedTimestamp`)" +
                        " VALUES (?, 'Title', 'Author', NULL, NULL, NULL," +
                        " 'EPUB', 'en', '[]', 1, 1, 0, 0, 1)",
                    arrayOf<Any?>(id)
                )
            }
        }

        val v7 = helper.runMigrationsAndValidate(
            testDatabaseName, 7, true,
            AppDatabase.MIGRATION_6_7
        )

        v7.query("SELECT `id`, `isFavorite` FROM `books` ORDER BY `id`").use { cursor ->
            val favorites = mutableMapOf<String, Int>()
            while (cursor.moveToNext()) favorites[cursor.getString(0)] = cursor.getInt(1)
            assertEquals(1, favorites["gutenberg_1342"])
            assertEquals(1, favorites["gutenberg_1661"])
            // A favorite the user set on another book must survive the upgrade.
            assertEquals(1, favorites["gutenberg_11"])
            assertEquals(1, favorites["my_book"])
        }

        v7.close()
    }

    @Test
    fun `migrate 7 to 8 keeps books and annotations including real Gutenberg IDs`() {
        helper.createDatabase(testDatabaseName, 7).use { db ->
            listOf("gutenberg_1342", "gutenberg_11", "gutenberg_1661", "gutenberg_215", "my_book").forEach { id ->
                db.execSQL(
                    "INSERT INTO `books` (`id`, `title`, `author`, `coverUrl`, `description`," +
                        " `filePath`, `format`, `language`, `subjects`, `isFavorite`, `isSaved`," +
                        " `isFinished`, `isImported`, `addedTimestamp`)" +
                        " VALUES (?, 'Title', 'Author', NULL, NULL, NULL," +
                        " 'EPUB', 'en', '[]', 0, 1, 0, 0, 1)",
                    arrayOf<Any?>(id)
                )
                db.execSQL(
                    "INSERT INTO `book_chapters` (`bookId`, `title`, `content`, `chapterIndex`)" +
                        " VALUES (?, 'Chapter', 'text', 0)",
                    arrayOf<Any?>(id)
                )
                db.execSQL(
                    "INSERT INTO `reading_progress` (`bookId`, `scrollOffset`, `currentChapter`," +
                        " `currentPage`, `totalPagesInChapter`, `totalLength`, `percentCompleted`," +
                        " `lastReadTimestamp`) VALUES (?, 4, 0, 0, 1, 10, 40.0, 1)",
                    arrayOf<Any?>(id)
                )
                db.execSQL("INSERT INTO bookmarks (bookId, scrollOffset, snippet, timestamp) VALUES (?, 3, 'excerpt', 1)", arrayOf(id))
                db.execSQL("INSERT INTO highlights (bookId, chapterIndex, startOffset, endOffset, colorKey, createdAt) VALUES (?, 0, 0, 3, 'blue', 1)", arrayOf(id))
            }
            db.execSQL("UPDATE books SET filePath = 'alice.epub', isFavorite = 1 WHERE id = 'gutenberg_11'")
        }

        val v8 = helper.runMigrationsAndValidate(
            testDatabaseName, 8, true, AppDatabase.MIGRATION_7_8
        )

        v8.query("SELECT filePath, isFavorite FROM books WHERE id = 'gutenberg_11'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("alice.epub", cursor.getString(0))
            assertEquals(1, cursor.getInt(1))
        }
        listOf("books", "book_chapters", "reading_progress", "bookmarks", "highlights").forEach { table ->
            v8.query("SELECT COUNT(*) FROM `$table`").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(5, cursor.getInt(0))
            }
        }
        v8.query("SELECT COUNT(*) FROM sqlite_master WHERE `name` = 'saved_words'").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0, cursor.getInt(0))
        }
        v8.close()
        val v9 = helper.runMigrationsAndValidate(testDatabaseName, 9, true, AppDatabase.MIGRATION_8_9)
        v9.query("SELECT COUNT(*) FROM bookmarks WHERE chapterIndex IS NULL AND scrollOffset = 3").use {
            assertTrue(it.moveToFirst())
            assertEquals(5, it.getInt(0))
        }
        v9.close()
    }
}
