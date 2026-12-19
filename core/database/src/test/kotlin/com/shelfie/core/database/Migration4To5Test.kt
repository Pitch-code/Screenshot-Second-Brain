package com.shelfie.core.database

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.google.common.truth.Truth.assertThat
import java.util.UUID
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Data-ownership behavior of the real v4-to-v5 migration, using Android SQLite. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Migration4To5Test {

    private lateinit var helper: SupportSQLiteOpenHelper
    private lateinit var databaseName: String

    @Before
    fun setUp() {
        databaseName = "migration-4-5-${UUID.randomUUID()}.db"
        val configuration = SupportSQLiteOpenHelper.Configuration.builder(
            RuntimeEnvironment.getApplication(),
        )
            .name(databaseName)
            .callback(
                object : SupportSQLiteOpenHelper.Callback(4) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        // Only columns read or changed by MIGRATION_4_5 are needed to
                        // exercise its data rewrite; schema compatibility is checked
                        // once CI captures Room's generated schema-5 artifact.
                        db.execSQL(
                            """
                            CREATE TABLE screenshots (
                                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                category TEXT NOT NULL,
                                category_confidence REAL NOT NULL
                            )
                            """.trimIndent(),
                        )
                    }

                    override fun onUpgrade(
                        db: SupportSQLiteDatabase,
                        oldVersion: Int,
                        newVersion: Int,
                    ) = Unit
                },
            )
            .build()
        helper = FrameworkSQLiteOpenHelperFactory().create(configuration)
    }

    @After
    fun tearDown() {
        helper.close()
        RuntimeEnvironment.getApplication().deleteDatabase(databaseName)
    }

    @Test
    fun `migration conservatively protects confidence one and preserves other ownership`() {
        val db = helper.writableDatabase
        db.execSQL(
            """
            INSERT INTO screenshots (id, category, category_confidence) VALUES
                (1, 'DOCUMENTS', 1.0),
                (2, 'PAYMENTS', 0.75),
                (3, 'NOT_SORTED', 0.0)
            """.trimIndent(),
        )

        MIGRATION_4_5.migrate(db)

        val rows = mutableMapOf<Long, MigratedRow>()
        db.query(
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
