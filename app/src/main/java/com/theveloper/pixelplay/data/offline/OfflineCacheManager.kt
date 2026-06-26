package com.theveloper.pixelplay.data.offline

import android.content.Context
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.theveloper.pixelplay.data.database.CachedSongEntity
import com.theveloper.pixelplay.data.database.DownloadStatus
import com.theveloper.pixelplay.data.database.SourceType
import com.theveloper.pixelplay.data.model.Song
import com.theveloper.pixelplay.data.preferences.UserPreferencesRepository
import com.theveloper.pixelplay.data.repository.OfflineCacheRepository
import com.theveloper.pixelplay.data.worker.DownloadWorker
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Central facade for the offline caching subsystem.
 *
 * Responsibilities:
 * - Orchestrates downloads from Navidrome and Jellyfin via WorkManager
 * - Provides query APIs for cached song state
 * - Enforces storage quotas (LRU eviction)
 * - Manages cache cleanup and orphan detection
 * - Tracks last-accessed timestamps for eviction decisions
 *
 * This is the single entry point that UI and playback layers interact with.
 */
@Singleton
class OfflineCacheManager @Inject constructor(
    private val offlineCacheRepository: OfflineCacheRepository,
    private val downloadEngine: DownloadEngine,
    private val storageManager: OfflineStorageManager,
    private val userPreferencesRepository: UserPreferencesRepository,
    private val workManager: WorkManager,
    @ApplicationContext private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ─── Query APIs ────────────────────────────────────────────────

    /** Flow of all successfully downloaded songs. */
    fun observeDownloadedSongs(): Flow<List<CachedSongEntity>> =
        offlineCacheRepository.observeDownloadedSongs()

    /** Flow of the count of currently active downloads (PENDING + DOWNLOADING). */
    fun observeActiveDownloadCount(): Flow<Int> =
        offlineCacheRepository.observeActiveDownloads()

    /** True if the given provider's song is fully downloaded and verified. */
    suspend fun isCached(sourceType: Int, providerSongId: String): Boolean =
        offlineCacheRepository.isCached(sourceType, providerSongId)

    /** Returns a map of providerSongId → isCached for batch lookups. */
    suspend fun getCachedStatusBatch(
        sourceType: Int,
        songIds: List<String>
    ): Map<String, Boolean> = offlineCacheRepository.getCachedStatusBatch(sourceType, songIds)

    /** Total size in bytes of all cached files. */
    suspend fun getTotalCacheSize(): Long = offlineCacheRepository.getTotalCacheSize()

    /** Number of cached songs. */
    suspend fun getCacheFileCount(): Int = offlineCacheRepository.getCachedSongCount()

    /** Returns a completed cached song entity, or null if not cached. */
    suspend fun getCachedSong(sourceType: Int, providerSongId: String): CachedSongEntity? {
        val entity = offlineCacheRepository.getCachedSong(sourceType, providerSongId)
        if (entity != null && entity.downloadStatus == DownloadStatus.COMPLETED) {
            // Verify file still exists
            if (!downloadEngine.verifyFileIntegrity(entity.filePath, entity.fileSize)) {
                Timber.w("Cached file missing for ${entity.providerSongId}, cleaning up entry")
                scope.launch { offlineCacheRepository.deleteCachedSong(entity.id) }
                return null
            }
        }
        return entity
    }

    // ─── Download APIs ─────────────────────────────────────────────

    /**
     * Enqueue a single song for download via WorkManager.
     *
     * The download is tagged with a unique tag per song to prevent duplicates,
     * and a source-level tag for cancellation of all downloads from a provider.
     */
    fun enqueueDownload(song: Song, sourceType: Int) {
        val providerId = extractProviderId(song, sourceType) ?: return

        val uniqueWorkName = "download_${sourceType}_$providerId"

        val workRequest = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(
                workDataOf(
                    DownloadWorker.KEY_SOURCE_TYPE to sourceType,
                    DownloadWorker.KEY_PROVIDER_SONG_ID to providerId,
                    DownloadWorker.KEY_SONG_TITLE to song.title,
                    DownloadWorker.KEY_ARTIST_NAME to song.artist,
                    DownloadWorker.KEY_ALBUM_NAME to song.album,
                    DownloadWorker.KEY_ALBUM_ID to song.albumId,
                    DownloadWorker.KEY_DURATION to song.duration,
                    DownloadWorker.KEY_MIME_TYPE to (song.mimeType ?: ""),
                    DownloadWorker.KEY_BITRATE to (song.bitrate ?: 0),
                    DownloadWorker.KEY_CONTENT_URI to song.contentUriString
                )
            )
            .addTag("download_${sourceType}_$providerId")
            .addTag("download_source_$sourceType")
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()

        workManager.beginUniqueWork(
            uniqueWorkName,
            androidx.work.ExistingWorkPolicy.KEEP,
            workRequest
        ).enqueue()

        Timber.d("Enqueued download: sourceType=$sourceType, providerId=$providerId")
    }

    /**
     * Enqueue batch download for a list of songs (e.g. album, playlist).
     *
     * Only songs that are not already cached are enqueued.
     *
     * @return The number of songs enqueued for download.
     */
    suspend fun enqueueBatchDownload(songs: List<Song>, sourceType: Int): Int {
        if (songs.isEmpty()) return 0

        // Pre-check: get all provider IDs
        val providerIds = songs.mapNotNull { extractProviderId(it, sourceType) }
        if (providerIds.isEmpty()) return 0

        // Batch check which are already cached
        val cachedStatus = offlineCacheRepository.getCachedStatusBatch(sourceType, providerIds)

        var enqueued = 0
        for (song in songs) {
            val providerId = extractProviderId(song, sourceType) ?: continue
            if (cachedStatus[providerId] != true) {
                enqueueDownload(song, sourceType)
                enqueued++
            }
        }

        Timber.d("Batch download enqueued: $enqueued of ${songs.size} songs")
        return enqueued
    }

    /**
     * Cancel a specific download by provider and song ID.
     */
    fun cancelDownload(sourceType: Int, providerSongId: String) {
        val tag = "download_${sourceType}_$providerSongId"
        workManager.cancelAllWorkByTag(tag)
        // Also update DB status
        scope.launch {
            val entity = offlineCacheRepository.getCachedSong(sourceType, providerSongId)
            if (entity != null && entity.downloadStatus in setOf(DownloadStatus.PENDING, DownloadStatus.DOWNLOADING)) {
                offlineCacheRepository.markCancelled(entity.id)
            }
        }
    }

    /**
     * Cancel all downloads for a given source type.
     */
    fun cancelAllDownloads(sourceType: Int) {
        workManager.cancelAllWorkByTag("download_source_$sourceType")
        scope.launch {
            val inProgress = offlineCacheRepository.getInProgressDownloads()
            inProgress.filter { it.sourceType == sourceType }.forEach {
                offlineCacheRepository.markCancelled(it.id)
            }
        }
    }

    // ─── Deletion APIs ─────────────────────────────────────────────

    /**
     * Delete a single cached song (file + database entry).
     */
    suspend fun deleteCachedSong(id: Long, filePath: String) {
        storageManager.deleteFile(filePath)

        // Also delete partial file if any
        val partialFile = java.io.File("$filePath.partial")
        if (partialFile.exists()) partialFile.delete()

        offlineCacheRepository.deleteCachedSong(id)
        Timber.d("Deleted cached song id=$id")
    }

    /**
     * Delete all cached songs for a given source type.
     */
    suspend fun deleteAllForSource(sourceType: Int) {
        val songs = offlineCacheRepository.getDownloadedSongsBySource(sourceType)
        songs.forEach {
            storageManager.deleteFile(it.filePath)
            // Delete artwork too
            it.artworkPath?.let { path -> storageManager.deleteFile(path) }
        }
        offlineCacheRepository.deleteBySource(sourceType)
        storageManager.clearSourceFiles(sourceType)
        Timber.d("Deleted all cached songs for sourceType=$sourceType (${songs.size} files)")
    }

    // ─── Cache maintenance ─────────────────────────────────────────

    /**
     * Clean orphaned entries (DB entries pointing to missing files).
     * Called periodically by [com.theveloper.pixelplay.data.worker.CacheCleanupWorker].
     */
    suspend fun cleanOrphanedEntries() {
        val allCached = offlineCacheRepository.getDownloadedSongs()
        for (cached in allCached) {
            if (!downloadEngine.verifyFileIntegrity(cached.filePath, cached.fileSize)) {
                Timber.w("Orphaned DB entry: providerSongId=${cached.providerSongId}, file missing")
                offlineCacheRepository.deleteCachedSong(cached.id)
            }
        }
        // Also clean stale entries (FAILED or CANCELLED)
        offlineCacheRepository.deleteStaleEntries()
        Timber.d("Orphaned entry cleanup complete")
    }

    /**
     * Enforce storage quota by evicting the least recently accessed songs.
     *
     * @return true if space was freed, false if no eviction was possible/needed
     */
    suspend fun enforceQuota(): Boolean {
        val currentSize = offlineCacheRepository.getTotalCacheSize()
        val quotaBytes = userPreferencesRepository.getOfflineCacheQuotaBytes()

        if (currentSize <= quotaBytes) return false // Under quota, no action needed

        Timber.d("Quota exceeded: $currentSize > $quotaBytes, evicting LRU")

        val evictCandidates = offlineCacheRepository.getEvictionCandidates()
        var freed = 0L

        for (candidate in evictCandidates) {
            if (currentSize - freed <= quotaBytes * 0.9) break // Freed to 90% of quota

            if (storageManager.deleteFile(candidate.filePath)) {
                candidate.artworkPath?.let { storageManager.deleteFile(it) }
                offlineCacheRepository.deleteCachedSong(candidate.id)
                freed += candidate.fileSize
            }
        }

        Timber.d("Quota enforcement freed $freed bytes (${evictCandidates.size} candidates evaluated)")
        return freed > 0
    }

    /**
     * Mark a cached song as recently accessed (updates last_accessed for LRU eviction).
     */
    suspend fun touchLastAccessed(id: Long) {
        offlineCacheRepository.touchLastAccessed(id)
    }

    // ─── Utility ───────────────────────────────────────────────────

    private fun extractProviderId(song: Song, sourceType: Int): String? = when (sourceType) {
        SourceType.NAVIDROME -> song.navidromeId
        SourceType.JELLYFIN -> song.jellyfinId
        else -> null
    }
}
