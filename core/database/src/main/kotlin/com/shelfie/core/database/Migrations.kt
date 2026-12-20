package com.shelfie.core.database

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Adds explicit category ownership and classifier evidence without rewriting or
 * dropping any user content.
 *
 * Schema v4 used confidence=1.0 for both direct category choices and user-rule
 * matches. There is no durable fact that can distinguish them after the fact,
 * so both migrate to MANUAL. That conservative choice prevents a later re-index
 * from overwriting a category the user may have chosen directly.
 */
val MIGRATION_4_5: Migration = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "ALTER TABLE screenshots ADD COLUMN category_source TEXT " +
                "NOT NULL DEFAULT 'AUTOMATIC_TEXT'",
        )
        db.execSQL("ALTER TABLE screenshots ADD COLUMN matched_rule_id INTEGER")
        db.execSQL(
            "ALTER TABLE screenshots ADD COLUMN classifier_version INTEGER " +
                "NOT NULL DEFAULT 0",
        )
        db.execSQL(
            "ALTER TABLE screenshots ADD COLUMN category_score REAL NOT NULL DEFAULT 0",
        )
        db.execSQL(
            "ALTER TABLE screenshots ADD COLUMN category_margin REAL NOT NULL DEFAULT 0",
        )

        db.execSQL(
            """
            UPDATE screenshots
            SET category_source = CASE
                WHEN category_confidence = 1.0 THEN 'MANUAL'
                WHEN category = 'NOT_SORTED' THEN 'UNSORTED'
                ELSE 'AUTOMATIC_TEXT'
            END
            """.trimIndent(),
        )
    }
}

/**
 * Adds local notes, usage tracking, age-cleanup retention, and one-time reminders.
 *
 * Every change is additive. Existing rows keep all prior data and receive conservative
 * usage defaults: no note, no recorded open, not kept, and no reminder. A null
 * last_opened_at means only "not opened since tracking was introduced", never a
 * lifetime usage claim.
 */
val MIGRATION_5_6: Migration = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE screenshots ADD COLUMN user_note TEXT")
        db.execSQL("ALTER TABLE screenshots ADD COLUMN last_opened_at INTEGER")
        db.execSQL(
            "ALTER TABLE screenshots ADD COLUMN open_count INTEGER NOT NULL DEFAULT 0",
        )
        db.execSQL(
            "ALTER TABLE screenshots ADD COLUMN is_kept INTEGER NOT NULL DEFAULT 0",
        )
        db.execSQL("ALTER TABLE screenshots ADD COLUMN reminder_at INTEGER")
    }
}
