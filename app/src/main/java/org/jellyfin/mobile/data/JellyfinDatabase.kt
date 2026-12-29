package org.jellyfin.mobile.data

import android.net.Uri
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.DeleteTable
import androidx.room.RenameTable
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.migration.AutoMigrationSpec
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.serialization.json.Json
import org.jellyfin.mobile.data.dao.DownloadDao
import org.jellyfin.mobile.data.dao.OfflineHomeSnapshotDao
import org.jellyfin.mobile.data.dao.OfflineMetadataDao
import org.jellyfin.mobile.data.dao.OfflineReadingProgressDao
import org.jellyfin.mobile.data.dao.OfflineSyncedSettingsDao
import org.jellyfin.mobile.data.dao.ServerDao
import org.jellyfin.mobile.data.dao.UserDao
import org.jellyfin.mobile.data.entity.DownloadEntity
import org.jellyfin.mobile.data.entity.DownloadFileEntity
import org.jellyfin.mobile.data.entity.OfflineHomeSnapshotEntity
import org.jellyfin.mobile.data.entity.OfflineMetadataEntity
import org.jellyfin.mobile.data.entity.OfflineReadingProgressEntity
import org.jellyfin.mobile.data.entity.OfflineSyncedSettingsEntity
import org.jellyfin.mobile.data.entity.ServerEntity
import org.jellyfin.mobile.data.entity.UserEntity
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import timber.log.Timber
import java.util.UUID

@Database(
    entities = [
        ServerEntity::class,
        UserEntity::class,
        DownloadEntity::class,
        DownloadFileEntity::class,
        OfflineReadingProgressEntity::class,
        OfflineMetadataEntity::class,
        OfflineHomeSnapshotEntity::class,
        OfflineSyncedSettingsEntity::class,
    ],
    version = 9,
    autoMigrations = [
        AutoMigration(from = 2, to = 3),
        AutoMigration(from = 3, to = 4, spec = JellyfinDatabase.MigrateV4::class),
        AutoMigration(from = 4, to = 5, spec = JellyfinDatabase.MigrateV5::class),
        AutoMigration(from = 5, to = 6),
    ],
)
@TypeConverters(JellyfinDatabase.Converters::class)
abstract class JellyfinDatabase : RoomDatabase() {
    abstract val serverDao: ServerDao
    abstract val userDao: UserDao
    abstract val downloadDao: DownloadDao
    abstract val offlineReadingProgressDao: OfflineReadingProgressDao
    abstract val offlineMetadataDao: OfflineMetadataDao
    abstract val offlineHomeSnapshotDao: OfflineHomeSnapshotDao
    abstract val offlineSyncedSettingsDao: OfflineSyncedSettingsDao

    companion object {
        /**
         * Non-destructive migration adding the offline_metadata table.
         * Preserves all existing downloads and queued reading progress rows.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `offline_metadata` (
                        `item_id` TEXT NOT NULL,
                        `library_category` TEXT NOT NULL,
                        `item_type` TEXT NOT NULL,
                        `parent_series_id` TEXT,
                        `parent_series_name` TEXT,
                        `season_name` TEXT,
                        `season_number` INTEGER,
                        `episode_number` INTEGER,
                        `album_name` TEXT,
                        `album_artist` TEXT,
                        `sort_order` REAL,
                        `collection_names_json` TEXT NOT NULL,
                        `playlist_names_json` TEXT NOT NULL,
                        `genres_json` TEXT NOT NULL,
                        `summary` TEXT,
                        `cover_path` TEXT,
                        `updated_at` INTEGER NOT NULL,
                        PRIMARY KEY(`item_id`)
                    )
                    """.trimIndent(),
                )
            }
        }

        /**
         * Non-destructive migration adding exact server library columns to offline_metadata,
         * unified video/audio progress columns to offline_reading_progress, and the
         * offline_home_snapshot table for mirroring online My Media names and Home Screen layout.
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `offline_metadata` ADD COLUMN `library_id` TEXT")
                db.execSQL("ALTER TABLE `offline_metadata` ADD COLUMN `library_name` TEXT")
                db.execSQL("ALTER TABLE `offline_metadata` ADD COLUMN `library_collection_type` TEXT")
                db.execSQL("ALTER TABLE `offline_metadata` ADD COLUMN `library_sort_order` INTEGER")
                db.execSQL("ALTER TABLE `offline_metadata` ADD COLUMN `premiere_date` TEXT")
                db.execSQL("ALTER TABLE `offline_metadata` ADD COLUMN `date_added` TEXT")
                db.execSQL("ALTER TABLE `offline_metadata` ADD COLUMN `tags_json` TEXT NOT NULL DEFAULT '[]'")
                db.execSQL("ALTER TABLE `offline_metadata` ADD COLUMN `reading_direction` TEXT")
                db.execSQL("ALTER TABLE `offline_metadata` ADD COLUMN `is_favorite` INTEGER NOT NULL DEFAULT 0")

                db.execSQL("ALTER TABLE `offline_reading_progress` ADD COLUMN `media_type` TEXT NOT NULL DEFAULT 'Book'")
                db.execSQL("ALTER TABLE `offline_reading_progress` ADD COLUMN `position_ticks` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `offline_reading_progress` ADD COLUMN `duration_ticks` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `offline_reading_progress` ADD COLUMN `last_played_utc` INTEGER NOT NULL DEFAULT 0")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `offline_home_snapshot` (
                        `server_user_key` TEXT NOT NULL,
                        `server_id` INTEGER NOT NULL,
                        `user_id` INTEGER NOT NULL,
                        `views_json` TEXT NOT NULL,
                        `sections_json` TEXT NOT NULL,
                        `updated_at` INTEGER NOT NULL,
                        PRIMARY KEY(`server_user_key`)
                    )
                    """.trimIndent(),
                )
            }
        }

        /**
         * Non-destructive migration adding offline Favorite + sync_error columns and the
         * offline_synced_settings table for two-way portable settings sync.
         */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `offline_reading_progress` ADD COLUMN `is_favorite` INTEGER")
                db.execSQL("ALTER TABLE `offline_reading_progress` ADD COLUMN `sync_error` TEXT")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `offline_synced_settings` (
                        `server_user_key` TEXT NOT NULL,
                        `server_id` INTEGER NOT NULL,
                        `user_id` INTEGER NOT NULL,
                        `settings_json` TEXT NOT NULL,
                        `updated_at_utc` INTEGER NOT NULL,
                        `pending_sync` INTEGER NOT NULL,
                        PRIMARY KEY(`server_user_key`)
                    )
                    """.trimIndent(),
                )
            }
        }
    }

    // Converters

    class Converters {
        @TypeConverter
        fun fromUuid(uuid: UUID?): String? = uuid?.toString()

        @TypeConverter
        fun toUuid(value: String?): UUID? = value?.toUUIDOrNull()

        @TypeConverter
        fun fromBaseItemDto(baseItem: BaseItemDto?): String? = baseItem?.let(Json::encodeToString)

        @TypeConverter
        fun toBaseItemDto(json: String?): BaseItemDto? = json?.let(Json::decodeFromString)

        @TypeConverter
        fun fromUri(uri: Uri?): String? = uri?.toString()

        @TypeConverter
        fun toUri(value: String?): Uri? = value?.let { Uri.parse(it) }
    }

    // Migrations

    @RenameTable(fromTableName = "Server", toTableName = "server")
    @RenameTable(fromTableName = "User", toTableName = "user")
    class MigrateV4 : AutoMigrationSpec {
        override fun onPostMigrate(db: SupportSQLiteDatabase) {
            val cursor = db.query("SELECT user_id FROM user")
            while (cursor.moveToNext()) {
                val oldValue = cursor.getString(0)
                val newValue = oldValue.toUUIDOrNull()?.toString()

                if (newValue == null) {
                    Timber.i("Deleting user $oldValue due to invalid userId")
                    db.execSQL("DELETE FROM user WHERE user_id = ?", arrayOf(oldValue))
                } else {
                    Timber.i("Updating user $oldValue to userId $newValue")
                    db.execSQL("UPDATE user SET user_id = ? WHERE user_id = ?", arrayOf(newValue, oldValue))
                }
            }

            cursor.close()
        }
    }

    @DeleteTable(tableName = "Download")
    class MigrateV5 : AutoMigrationSpec
}
