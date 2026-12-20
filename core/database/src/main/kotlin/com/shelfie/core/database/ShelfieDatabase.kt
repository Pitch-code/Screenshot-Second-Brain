package com.shelfie.core.database

import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import com.shelfie.core.database.dao.ScreenshotDao
import com.shelfie.core.database.entity.FolderEntity
import com.shelfie.core.database.entity.ScreenshotEntity
import com.shelfie.core.database.entity.ScreenshotTextEntity

@Database(
    entities = [
        ScreenshotEntity::class,
        ScreenshotTextEntity::class,
        FolderEntity::class,
    ],
    version = 6,
    exportSchema = true,
    // v1-v4 were additive auto-migrations. v5 rewrites legacy ownership and v6
    // adds local usage/note/reminder state through explicit, additive migrations.
    // Never use a destructive fallback: silently wiping a user's index is worse
    // than failing loudly.
    autoMigrations = [
        AutoMigration(from = 1, to = 2),
        AutoMigration(from = 2, to = 3),
        AutoMigration(from = 3, to = 4),
    ],
)
@TypeConverters(ShelfieConverters::class)
abstract class ShelfieDatabase : RoomDatabase() {
    abstract fun screenshotDao(): ScreenshotDao

    companion object {
        const val NAME = "shelfie.db"
    }
}
