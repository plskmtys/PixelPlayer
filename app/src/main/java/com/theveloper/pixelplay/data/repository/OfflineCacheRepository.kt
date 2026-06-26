package com.theveloper.pixelplay.data.repository

import com.theveloper.pixelplay.data.database.CachedSongEntity
import com.theveloper.pixelplay.data.database.DownloadStatus
import com.theveloper.pixelplay.data.database.OfflineCacheDao
import kotlinx.coroutines.flow.Flow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Repository wrapping [OfflineCacheDao] with convenience methods
 * for the download subsystem.
 */
@Singleton
class OfflineCacheRepository @Inject constructor(
    private val dao: OfflineCacheDao
) {
    // ── Observable queries ───────────────────────────────────────

    fun observeDownloadedSongs(): Flow<List<CachedSongEntity>> =
        dao.getDownloadedSongs()

    fun observeActiveDownloads(): Flow<Int> =
        dao.getActiveDownloadCount()

    // ── Suspend queries ──────────────────────────────────────────

    suspend fun isCached(sourceType: Int, providerSongId: String): Boolean =
        dao.isSongCached(sourceType, providerSongId)

    suspend fun getCachedSong(sourceType: Int, providerSongId: String): CachedSongEntity? =
        dao.getCachedSong(sourceType, providerSongId)

    suspend fun getDownloadedSongs(): List<CachedSongEntity> =
        dao.getDownloadedSongsOnce()

    suspend fun getDownloadedSongsBySource(sourceType: Int): List<CachedSongEntity> =
        dao.getDownloadedSongsBySource(sourceType)

    suspend fun getTotalCacheSize(): Long =
        dao.getTotalCachedSize()

    suspend fun getCachedSongCount(): Int =
        dao.getCachedSongCount()

    suspend fun getInProgressDownloads(): List<CachedSongEntity> =
        dao.getInProgressDownloads()

    suspend fun getEvictionCandidates(): List<CachedSongEntity> =
        dao.getSongsForEviction()

    /**
     * Batch cache check — efficient single query that returns
     * a map of providerSongId → isCached.
     */
    suspend fun getCachedStatusBatch(
        sourceType: Int,
        songIds: List<String>
    ): Map<String, Boolean> {
        if (songIds.isEmpty()) return emptyMap()
        val cached = dao.getCachedSongsBatch(sourceType, songIds)
        val cachedIds = cached.mapTo(HashSet()) { it.providerSongId }
        return songIds.associateWith { it in cachedIds }
    }

    // ── Write operations ─────────────────────────────────────────

    suspend fun insert(entity: CachedSongEntity): Long =
        dao.upsert(entity)

    suspend fun markDownloading(id: Long) =
        dao.updateStatus(id, DownloadStatus.DOWNLOADING)

    suspend fun markFailed(id: Long) =
        dao.updateStatus(id, DownloadStatus.FAILED)

    suspend fun markCancelled(id: Long) =
        dao.updateStatus(id, DownloadStatus.CANCELLED)

    suspend fun markCompleted(id: Long, filePath: String, fileSize: Long) {
        dao.markCompleted(
            id = id,
            status = DownloadStatus.COMPLETED,
            filePath = filePath,
            fileSize = fileSize,
            downloadedAt = System.currentTimeMillis()
        )
    }

    suspend fun updateProgress(id: Long, status: DownloadStatus, bytes: Long) =
        dao.updateProgress(id, status, bytes)

    suspend fun updateArtworkPath(id: Long, artworkPath: String?) =
        dao.updateArtworkPath(id, artworkPath)

    suspend fun touchLastAccessed(id: Long) =
        dao.touchLastAccessed(id)

    // ── Delete operations ────────────────────────────────────────

    suspend fun deleteCachedSong(id: Long) =
        dao.deleteById(id)

    suspend fun deleteBySource(sourceType: Int) =
        dao.deleteBySource(sourceType)

    suspend fun deleteStaleEntries() =
        dao.deleteStaleEntries()

    suspend fun deleteAll() =
        dao.deleteAll()
}
