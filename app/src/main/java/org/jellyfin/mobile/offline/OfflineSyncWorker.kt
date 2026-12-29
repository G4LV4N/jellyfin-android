package org.jellyfin.mobile.offline

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.component.inject
import timber.log.Timber

/**
 * WorkManager job that automatically pushes queued offline reading/watching progress
 * and refreshes local progress/metadata whenever network connectivity returns.
 */
class OfflineSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params), KoinComponent {
    private val progressSyncManager: OfflineProgressSyncManager by inject()

    override suspend fun doWork(): Result {
        return try {
            val pushed = progressSyncManager.syncPending()
            val settingsDao: org.jellyfin.mobile.data.dao.OfflineSyncedSettingsDao = get()
            for (s in settingsDao.getPendingSync()) {
                runCatching { progressSyncManager.syncSettingsTwoWay(s.serverId, s.userId) }
            }
            Timber.d("OfflineSyncWorker pushed %d pending progress update(s)", pushed)
            Result.success()
        } catch (e: Exception) {
            Timber.w(e, "OfflineSyncWorker failed; will retry")
            Result.retry()
        }
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "myjellyfin_offline_progress_sync"

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = OneTimeWorkRequestBuilder<OfflineSyncWorker>()
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }
}
