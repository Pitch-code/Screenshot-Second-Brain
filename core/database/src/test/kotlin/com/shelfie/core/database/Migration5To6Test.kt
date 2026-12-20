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

/** Verifies the additive v5-to-v6 migration against the real exported v5 schema. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Migration5To6Test {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val databaseName = "migration-5-6-${UUID.randomUUID()}.db"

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
    fun `migration preserves existing data and applies conservative defaults`() = runTest {
        // Uses every table/index definition from committed schema 5. Do not replace
        // this with a reduced hand-written CREATE TABLE fixture.
        migrationHelper.createDatabase(databaseName, 5).use { database ->
            database.execSQL(
                """
                INSERT INTO screenshots (
                    id, media_store_id, uri, display_name, relative_path,
                    date_added, size_bytes, width, height, index_state,
                    category, category_confidence, primary_value,
                    attempt_count, is_deleted, source
                ) VALUES (
                    1, 501, 'content://legacy/501', 'Existing.png',
                    'Pictures/Screenshots/', 1700000001, 12345, 1080, 2400,
                    'INDEXED', 'DOCUMENTS', 0.75, 'preserve me',
                    0, 0, 'MEDIA_STORE'
                )
                """.trimIndent(),
            )
        }

        // Run the exact production migration and validate every table/index/default
        // against the compiler-generated, committed schema 6 JSON.
        migrationHelper.runMigrationsAndValidate(
            databaseName,
            6,
            true,
            MIGRATION_5_6,
        ).close()

        // Open the validated file through the generated latest Room implementation,
        // matching the production database path and proving the fields decode.
        val latest = Room.databaseBuilder(
            instrumentation.targetContext,
            ShelfieDatabase::class.java,
            databaseName,
        )
            .addMigrations(MIGRATION_4_5, MIGRATION_5_6)
            .allowMainThreadQueries()
            .build()
        try {
            val row = latest.screenshotDao().entityById(1)!!
            assertThat(row.mediaStoreId).isEqualTo(501)
            assertThat(row.displayName).isEqualTo("Existing.png")
            assertThat(row.primaryValue).isEqualTo("preserve me")
            assertThat(row.userNote).isNull()
            assertThat(row.lastOpenedAt).isNull()
            assertThat(row.openCount).isEqualTo(0)
            assertThat(row.isKept).isFalse()
            assertThat(row.reminderAt).isNull()
        } finally {
            latest.close()
        }
    }
}
