package com.exapps.velox.core.data.local

import androidx.room.migration.AutoMigrationSpec
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.exapps.velox.core.data.di.ALL_DATABASE_MIGRATIONS
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * H4 (data-layer review): MigrationTestHelper-driven assertions that every
 * shipped schema bump preserves the columns the user can see — favourites,
 * play statistics, tag-editor overrides, bookmarks. Run as an
 * instrumentation test (androidTest) so it executes against the real
 * SQLite-on-Android, not an in-process variant.
 *
 * The matching schema JSONs live under
 * `core/data/schemas/com.exapps.velox.core.data.local.VeloxDatabase/` — Room
 * generates them on every KSP run from the entity definitions and we commit
 * the result so this test can spin up an empty v1/v2/v3 database against
 * the same shape that the in-app code expects.
 */
@RunWith(AndroidJUnit4::class)
class VeloxDatabaseMigrationsTest {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        VeloxDatabase::class.java,
        // Room 2.8.4: the databaseClass constructor takes the provided
        // auto-migration specs as its third argument. VeloxDatabase uses
        // manual migrations only (ALL_DATABASE_MIGRATIONS), so the list is
        // empty; schema validation still runs via runMigrationsAndValidate.
        emptyList<AutoMigrationSpec>(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test
    fun migrate1To2_preservesUserMetadataColumns() {
        helper.createDatabase(TEST_DB, 1).apply {
            execSQL(
                """INSERT INTO media_items (
                       id, uri, title, mediaType, durationMs, artistName, albumId, albumTitle,
                       artworkUri, folderPath, dateAddedEpochSeconds, sizeBytes,
                       isFavorite, playCount, lastPlayedEpochSeconds
                   ) VALUES (
                       1, 'content://1', 'Song', 'AUDIO', 1000, 'Artist', NULL, NULL,
                       NULL, '/music', 1000, 1024,
                       1, 5, 1700000000
                   )""",
            )
            close()
        }
        helper.runMigrationsAndValidate(TEST_DB, 2, true, *ALL_DATABASE_MIGRATIONS).apply {
            // v1→v2 adds fileName + genre; the existing columns must round-trip.
            val cursor = query("SELECT id, isFavorite, playCount, lastPlayedEpochSeconds FROM media_items")
            cursor.use { c ->
                assert(c.moveToFirst()) { "expected the seeded row to survive 1→2" }
                assert(c.getLong(0) == 1L)
                assert(c.getInt(1) == 1)
                assert(c.getInt(2) == 5)
                assert(c.getLong(3) == 1_700_000_000L)
            }
            close()
        }
    }

    @Test
    fun migrate2To3_createsBookmarksTable() {
        helper.createDatabase(TEST_DB, 2).close()
        helper.runMigrationsAndValidate(TEST_DB, 3, true, *ALL_DATABASE_MIGRATIONS).apply {
            // The bookmarks table is brand new in v3 — write one row and read it
            // back to prove the migration succeeded end-to-end.
            execSQL(
                "INSERT INTO bookmarks (mediaItemId, positionMs, label, createdAtEpochSeconds) " +
                    "VALUES (1, 12345, 'Chorus', 1700000000)",
            )
            val cursor = query("SELECT mediaItemId, positionMs, label FROM bookmarks")
            cursor.use { c ->
                assert(c.moveToFirst()) { "bookmarks table missing after 2→3" }
                assert(c.getLong(0) == 1L)
                assert(c.getLong(1) == 12_345L)
                assert(c.getString(2) == "Chorus")
            }
            close()
        }
    }

    @Test
    fun migrate3To4_createsTrackAnalysisTables() {
        // B09 (audit v1.11): the 3→4 migration (track_intro_outro +
        // track_chapters, both FK CASCADE to media_items) previously had no
        // test. Seed a media row at v3 so the FK parent exists, migrate, then
        // prove both tables exist, accept rows for the seeded track, and the
        // seeded row itself survived with its user metadata intact.
        helper.createDatabase(TEST_DB, 3).apply {
            execSQL(
                """INSERT INTO media_items (
                       id, uri, title, mediaType, durationMs, artistName, albumId, albumTitle,
                       artworkUri, folderPath, dateAddedEpochSeconds, sizeBytes,
                       isFavorite, playCount, lastPlayedEpochSeconds
                   ) VALUES (
                       1, 'content://1', 'Song', 'AUDIO', 1000, 'Artist', NULL, NULL,
                       NULL, '/music', 1000, 1024,
                       1, 5, 1700000000
                   )""",
            )
            close()
        }
        helper.runMigrationsAndValidate(TEST_DB, 4, true, *ALL_DATABASE_MIGRATIONS).apply {
            val mediaCursor = query("SELECT id, isFavorite, playCount FROM media_items")
            mediaCursor.use { c ->
                assert(c.moveToFirst()) { "expected the seeded row to survive 3→4" }
                assert(c.getLong(0) == 1L)
                assert(c.getInt(1) == 1)
                assert(c.getInt(2) == 5)
            }
            execSQL(
                "INSERT INTO track_intro_outro (mediaItemId, kind, startMs, endMs) " +
                    "VALUES (1, 0, 100, 2000)",
            )
            execSQL(
                "INSERT INTO track_chapters (mediaItemId, `index`, positionMs, autoGenerated) " +
                    "VALUES (1, 0, 0, 1)",
            )
            query("SELECT mediaItemId, kind, startMs, endMs FROM track_intro_outro").use { c ->
                assert(c.moveToFirst()) { "track_intro_outro row missing after 3→4" }
                assert(c.getLong(0) == 1L)
                assert(c.getLong(2) == 100L)
            }
            query("SELECT mediaItemId, positionMs, autoGenerated FROM track_chapters").use { c ->
                assert(c.moveToFirst()) { "track_chapters row missing after 3→4" }
                assert(c.getLong(0) == 1L)
                assert(c.getLong(1) == 0L)
                assert(c.getInt(2) == 1)
            }
            // FK wiring: PRAGMA foreign_key_list columns are
            // (id, seq, table, from, to, on_update, on_delete, match).
            query("PRAGMA foreign_key_list(track_chapters)").use { c ->
                assert(c.moveToFirst()) { "track_chapters should declare a foreign key" }
                assert(c.getString(2) == "media_items") {
                    "track_chapters FK should reference media_items, was ${c.getString(2)}"
                }
                assert(c.getString(6) == "CASCADE") {
                    "track_chapters FK should be ON DELETE CASCADE, was ${c.getString(6)}"
                }
            }
            close()
        }
    }

    private companion object {
        const val TEST_DB = "velox-migration-test.db"
    }
}
