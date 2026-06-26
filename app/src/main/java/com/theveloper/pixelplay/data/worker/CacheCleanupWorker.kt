package com.theveloper.pixelplay.data.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.theveloper.pixelplay.data.offline.OfflineCacheManager
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * Periodic maintenance worker for the offline cache.
 *
 * Runs daily (with a flex interval) to:
 * 1. Remove stale/failed download entries from the database
 * 2. Verify file integrity for all COMPLETED entries
 * 3. Enforce storage quotas (LRU eviction)
 */
@HiltWorker
class CacheCleanupWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val offlineCacheManager: OfflineCacheManager
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        Timber.d("CacheCleanupWorker: Starting periodic cleanup")

        return try {
            // 1. Clean orphaned DB entries (file missing on disk)
            offlineCacheManager.cleanOrphanedEntries()

            // 2. Enforce storage quota (evict LRU if over limit)
            offlineCacheManager.enforceQuota()

            Timber.d("CacheCleanupWorker: Cleanup complete")
            Result.success()
        } catch (e: Exception) {
            Timber.e(e, "CacheCleanupWorker: Cleanup failed")
            Result.retry()
        }
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "cache_cleanup_periodic"

        /**
         * Schedules a periodic cache cleanup that runs approximately every 24 hours.
         *
         * Uses [ExistingPeriodicWorkPolicy.KEEP] to avoid replacing an existing schedule.
         */
        fun schedule(workManager: WorkManager) {
            val request = PeriodicWorkRequestBuilder<CacheCleanupWorker>(
                24, TimeUnit.HOURS,
                4, TimeUnit.HOURS // Flex interval
            ).build()

            workManager.enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )

            Timber.d("CacheCleanupWorker: Periodic cleanup scheduled")
        }
    }
}
