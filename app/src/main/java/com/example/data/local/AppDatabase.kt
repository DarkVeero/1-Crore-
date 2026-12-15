package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        UserProfileEntity::class, DailyCountEntity::class, CustomCounterEntity::class,
        LocalBookEntity::class, LocalQaEntity::class, LocalDataMetaEntity::class
    ],
    version = 9,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun userProfileDao(): UserProfileDao
    abstract fun dailyCountDao(): DailyCountDao
    abstract fun customCounterDao(): CustomCounterDao
    // Fix 303 (local search): Book Finder + Ask read Room now.
    abstract fun localBookDao(): LocalBookDao
    abstract fun localQaDao(): LocalQaDao
    abstract fun localDataMetaDao(): LocalDataMetaDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `custom_counters` (
                        `id` TEXT NOT NULL,
                        `userId` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `targetCount` INTEGER NOT NULL,
                        `currentCount` INTEGER NOT NULL,
                        `pendingSync` INTEGER NOT NULL,
                        `isManualEdit` INTEGER NOT NULL,
                        `isDeleted` INTEGER NOT NULL,
                        `createdAtMillis` INTEGER NOT NULL,
                        `updatedAtMillis` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `user_profiles` ADD COLUMN `startedAtMillis` INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `user_profiles` ADD COLUMN `themeMode` TEXT NOT NULL DEFAULT 'bw'"
                )
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // R4-C9: per-day target so History judges each day by the target
                // that was in force on that day. 0 = not recorded (old rows).
                db.execSQL(
                    "ALTER TABLE `daily_counts` ADD COLUMN `dailyTarget` INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Fix 144 (Round 9 L3-P1-1): delta-sync baseline per day.
                // -1 = unknown (old rows) — the first sync defaults the
                // baseline to the current cloud count, so nothing
                // double-counts.
                db.execSQL(
                    "ALTER TABLE `daily_counts` ADD COLUMN `lastSyncedCount` INTEGER NOT NULL DEFAULT -1"
                )
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Fix 186 (Lane B audit, 1 Dec): delta-sync baseline per
                // custom counter, mirroring MIGRATION_5_6 for daily
                // counts. Same shape (ADD COLUMN, DEFAULT -1), same
                // semantics: -1 = unknown, first sync defaults the
                // baseline to the current cloud count.
                db.execSQL(
                    "ALTER TABLE `custom_counters` ADD COLUMN `lastSyncedCount` INTEGER NOT NULL DEFAULT -1"
                )
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Fix 303 (local search): the search tables are new —
                // no existing user data moves. The sync manager fills
                // them from the downloaded data files on first launch.
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `local_books` (
                        `id` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `type` TEXT NOT NULL,
                        `source` TEXT NOT NULL,
                        `driveUrl` TEXT NOT NULL,
                        `downloadUrl` TEXT NOT NULL,
                        `coverUrl` TEXT NOT NULL,
                        `bookName` TEXT NOT NULL,
                        `topic` TEXT NOT NULL,
                        `darja` TEXT NOT NULL,
                        `volume` TEXT,
                        `year` TEXT,
                        `yearUr` TEXT,
                        `audience` TEXT,
                        `language` TEXT NOT NULL,
                        `sizeBytes` INTEGER NOT NULL,
                        `sizeMB` REAL NOT NULL,
                        `keywordsJson` TEXT NOT NULL,
                        `keywordsText` TEXT NOT NULL,
                        `active` INTEGER NOT NULL,
                        `createdAtMillis` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `local_qa` (
                        `id` TEXT NOT NULL,
                        `question` TEXT NOT NULL,
                        `answer` TEXT NOT NULL,
                        `answerEn` TEXT NOT NULL,
                        `answerAr` TEXT NOT NULL,
                        `questionEn` TEXT NOT NULL,
                        `questionAr` TEXT NOT NULL,
                        `questionUr` TEXT NOT NULL,
                        `referenceEn` TEXT NOT NULL,
                        `referenceAr` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `titleEn` TEXT NOT NULL,
                        `titleAr` TEXT NOT NULL,
                        `bookName` TEXT NOT NULL,
                        `reference` TEXT NOT NULL,
                        `category` TEXT NOT NULL,
                        `duroodTextAr` TEXT NOT NULL,
                        `linkedDuroodId` TEXT NOT NULL,
                        `linkedDuroodLabel` TEXT NOT NULL,
                        `bookDownloadUrl` TEXT NOT NULL,
                        `bookPageUrl` TEXT NOT NULL,
                        `keywordsNormJson` TEXT NOT NULL,
                        `keywordsNormText` TEXT NOT NULL,
                        `keywordsJson` TEXT NOT NULL,
                        `keywordsText` TEXT NOT NULL,
                        `active` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `local_data_meta` (
                        `key` TEXT NOT NULL,
                        `version` INTEGER NOT NULL,
                        `updatedAtMillis` INTEGER NOT NULL,
                        `entryCount` INTEGER NOT NULL,
                        PRIMARY KEY(`key`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_local_books_darja` ON `local_books` (`darja`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_local_qa_bookName` ON `local_qa` (`bookName`)")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Round 6 Area A P2: profile per-field stamps +
                // metadata-pending flags distinct from count
                // pending. Field stamps backfill from the row's
                // updatedAtMillis (best available evidence);
                // metadata-pending backfills from pendingSync so a
                // rename/target queued before the upgrade still
                // uploads once instead of being dropped.
                db.execSQL("ALTER TABLE `user_profiles` ADD COLUMN `displayNameUpdatedAtMillis` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `user_profiles` ADD COLUMN `dailyTargetUpdatedAtMillis` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `user_profiles` ADD COLUMN `remindersUpdatedAtMillis` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `user_profiles` ADD COLUMN `themeUpdatedAtMillis` INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "UPDATE `user_profiles` SET displayNameUpdatedAtMillis = updatedAtMillis, " +
                        "dailyTargetUpdatedAtMillis = updatedAtMillis, " +
                        "remindersUpdatedAtMillis = updatedAtMillis, " +
                        "themeUpdatedAtMillis = updatedAtMillis"
                )
                db.execSQL("ALTER TABLE `daily_counts` ADD COLUMN `metadataPendingSync` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE `daily_counts` SET metadataPendingSync = pendingSync")
                db.execSQL("ALTER TABLE `custom_counters` ADD COLUMN `metadataPendingSync` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE `custom_counters` SET metadataPendingSync = pendingSync")
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "one_crore_db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)
                    .build()
                    .also { instance = it }
            }
        }
    }
}
