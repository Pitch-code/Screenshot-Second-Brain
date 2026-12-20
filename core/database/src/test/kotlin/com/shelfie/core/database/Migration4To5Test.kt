package com.shelfie.core.database

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.truth.Truth.assertThat
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Validates the real exported v4 schema, v4-to-v5 migration, and data rewrite. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Migration4To5Test {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val databaseName = "migration-4-5-${UUID.randomUUID()}.db"

    @get:Rule
    val migrationHelper = MigrationTestHelper(
        instrumentation = instrumentation,
        databaseClass = ShelfieDatabase::class.java,
    )

    @After
    fun tearDown() {
        instrumentation.targetContext.deleteDatabase(databaseName)
    }

    @Test
    fun `migration validates schema and conservatively rewrites legacy ownership`() = runTest {
        // MigrationTestHelper creates every table, index, and FTS artifact from the
        // committed schema 4 JSON. A reduced hand-written table cannot exercise
        // Room's install-time schema validator.
        migrationHelper.createDatabase(databaseName, 4).use { database ->
            database.execSQL(
                """
                INSERT INTO screenshots (
                    id, media_store_id, uri, display_name, relative_path,
                    date_added, size_bytes, width, height, index_state,
                    category, category_confidence, attempt_count, is_deleted, source
                ) VALUES
                    (1, 101, 'content://legacy/1', 'Manual.png', 'Pictures/Screenshots/',
                     1700000001, 1001, 1080, 2400, 'INDEXED',
                     'DOCUMENTS', 1.0, 0, 0, 'MEDIA_STORE'),
                    (2, 102, 'content://legacy/2', 'Automatic.png', 'Pictures/Screenshots/',
                     1700000002, 1002, 1080, 2400, 'INDEXED',
                     'PAYMENTS', 0.75, 0, 0, 'MEDIA_STORE'),
                    (3, 103, 'content://legacy/3', 'Unsorted.png', 'Pictures/Screenshots/',
                     1700000003, 1003, 1080, 2400, 'PENDING',
                     'NOT_SORTED', 0.0, 0, 0, 'PICKER')
                """.trimIndent(),
            )
        }

        // This both runs MIGRATION_4_5 and compares the resulting database with
        // committed schema 5, including every table, index, and FTS definition.
        val migrated = migrationHelper.runMigrationsAndValidate(
            databaseName,
            5,
            true,
            MIGRATION_4_5,
        )
        val rows = readMigratedRows(migrated)
        migrated.close()

        assertThat(rows[1]?.category).isEqualTo("DOCUMENTS")
        assertThat(rows[1]?.source).isEqualTo("MANUAL")
        assertThat(rows[2]?.category).isEqualTo("PAYMENTS")
        assertThat(rows[2]?.source).isEqualTo("AUTOMATIC_TEXT")
        assertThat(rows[3]?.category).isEqualTo("NOT_SORTED")
        assertThat(rows[3]?.source).isEqualTo("UNSORTED")
        rows.values.forEach { row ->
            assertThat(row.matchedRuleId).isNull()
            assertThat(row.classifierVersion).isEqualTo(0)
            assertThat(row.score).isEqualTo(0f)
            assertThat(row.margin).isEqualTo(0f)
        }

        // Open the migrated file through the generated latest Room implementation,
        // matching the production open path and proving the migrated rows decode.
        val latest = Room.databaseBuilder(
            instrumentation.targetContext,
            ShelfieDatabase::class.java,
            databaseName,
        )
            .addMigrations(MIGRATION_4_5, MIGRATION_5_6)
            .allowMainThreadQueries()
            .build()
        try {
            val latestRows = latest.screenshotDao().byIds(listOf(1, 2, 3)).associateBy { it.id }
            assertThat(latestRows.keys).containsExactly(1L, 2L, 3L)
            assertThat(latestRows.getValue(1).categorySource.name).isEqualTo("MANUAL")
            assertThat(latestRows.getValue(2).categorySource.name).isEqualTo("AUTOMATIC_TEXT")
            assertThat(latestRows.getValue(3).categorySource.name).isEqualTo("UNSORTED")
            assertThat(latestRows.getValue(3).displayName).isEqualTo("Unsorted.png")
        } finally {
            latest.close()
        }
    }

    private fun readMigratedRows(
        database: androidx.sqlite.db.SupportSQLiteDatabase,
    ): Map<Long, MigratedRow> {
        val rows = mutableMapOf<Long, MigratedRow>()
        database.query(
            """
            SELECT id, category, category_source, matched_rule_id,
                   classifier_version, category_score, category_margin
            FROM screenshots ORDER BY id
            """.trimIndent(),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                rows[cursor.getLong(0)] = MigratedRow(
                    category = cursor.getString(1),
                    source = cursor.getString(2),
                    matchedRuleId = if (cursor.isNull(3)) null else cursor.getLong(3),
                    classifierVersion = cursor.getInt(4),
                    score = cursor.getFloat(5),
                    margin = cursor.getFloat(6),
                )
            }
        }
        return rows
    }

    private data class MigratedRow(
        val category: String,
        val source: String,
        val matchedRuleId: Long?,
        val classifierVersion: Int,
        val score: Float,
        val margin: Float,
    )
}
