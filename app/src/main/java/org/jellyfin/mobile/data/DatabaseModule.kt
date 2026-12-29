package org.jellyfin.mobile.data

import androidx.room.Room
import org.koin.android.ext.koin.androidApplication
import org.koin.dsl.module

val databaseModule = module {
    single {
        Room.databaseBuilder(androidApplication(), JellyfinDatabase::class.java, "jellyfin")
            .addMigrations(
                JellyfinDatabase.MIGRATION_6_7,
                JellyfinDatabase.MIGRATION_7_8,
                JellyfinDatabase.MIGRATION_8_9,
            )
            .fallbackToDestructiveMigrationFrom(true, 1)
            .fallbackToDestructiveMigrationOnDowngrade(true)
            .build()
    }
    single { get<JellyfinDatabase>().serverDao }
    single { get<JellyfinDatabase>().userDao }
    single { get<JellyfinDatabase>().downloadDao }
    single { get<JellyfinDatabase>().offlineReadingProgressDao }
    single { get<JellyfinDatabase>().offlineMetadataDao }
    single { get<JellyfinDatabase>().offlineHomeSnapshotDao }
    single { get<JellyfinDatabase>().offlineSyncedSettingsDao }
}
