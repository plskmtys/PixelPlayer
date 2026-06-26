package com.theveloper.pixelplay.data.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * DAO for querying and managing cached (downloaded) songs.
 */
@Dao
interface OfflineCacheDao {

    // ── Status-based queries ──────────────────────────────────────

    @Query("SELECT * FROM cached_songs WHERE download_status = :status")
    fun getSongsByStatus(status: DownloadStatus): Flow<List<CachedSongEntity>>

    @Query("SELECT * FROM cached_songs WHERE download_status = 'COMPLETED'")
    fun getDownloadedSongs(): Flow<List<CachedSongEntity>>

    @Query("SELECT * FROM cached_songs WHERE download_status = 'COMPLETED'")
    suspend fun getDownloadedSongsOnce(): List<CachedSongEntity>

    @Query("SELECT * FROM cached_songs WHERE source_type = :sourceType AND download_status = 'COMPLETED'")
    suspend fun getDownloadedSongsBySource(sourceType: Int): List<CachedSongEntity>

    // ── Specific song lookups ─────────────────────────────────────

    @Query("SELECT * FROM cached_songs WHERE source_type = :sourceType AND provider_song_id = :songId")
    suspend fun getCachedSong(sourceType: Int, songId: String): CachedSongEntity?

    @Query("SELECT * FROM cached_songs WHERE download_status = 'COMPLETED' AND source_type = :sourceType AND provider_song_id IN (:songIds)")
    suspend fun getCachedSongsBatch(sourceType: Int, songIds: List<String>): List<CachedSongEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM cached_songs WHERE source_type = :sourceType AND provider_song_id = :songId AND download_status = 'COMPLETED')")
    suspend fun isSongCached(sourceType: Int, songId: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM cached_songs WHERE file_path = :filePath)")
    suspend fun isFileCached(filePath: String): Boolean

    // ── Aggregation ───────────────────────────────────────────────

    @Query("SELECT COALESCE(SUM(file_size), 0) FROM cached_songs WHERE download_status = 'COMPLETED'")
    suspend fun getTotalCachedSize(): Long

    @Query("SELECT COALESCE(SUM(file_size), 0) FROM cached_songs WHERE source_type = :sourceType AND download_status = 'COMPLETED'")
    suspend fun getCachedSizeBySource(sourceType: Int): Long

    @Query("SELECT COALESCE(COUNT(*), 0) FROM cached_songs WHERE download_status = 'COMPLETED'")
    suspend fun getCachedSongCount(): Int

    // ── Write operations ──────────────────────────────────────────

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(cachedSong: CachedSongEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(songs: List<CachedSongEntity>)

    @Query("UPDATE cached_songs SET download_status = :status, downloaded_bytes = :bytes WHERE id = :id")
    suspend fun updateProgress(id: Long, status: DownloadStatus, bytes: Long)

    @Query("UPDATE cached_songs SET download_status = :status, file_path = :filePath, file_size = :fileSize, downloaded_bytes = :fileSize, downloaded_at = :downloadedAt WHERE id = :id")
    suspend fun markCompleted(id: Long, status: DownloadStatus, filePath: String, fileSize: Long, downloadedAt: Long)

    @Query("UPDATE cached_songs SET download_status = :status WHERE id = :id")
    suspend fun updateStatus(id: Long, status: DownloadStatus)

    @Query("UPDATE cached_songs SET last_accessed = :timestamp WHERE id = :id")
    suspend fun touchLastAccessed(id: Long, timestamp: Long = System.currentTimeMillis())

    @Query("UPDATE cached_songs SET artwork_path = :artworkPath WHERE id = :id")
    suspend fun updateArtworkPath(id: Long, artworkPath: String?)

    // ── Delete operations ─────────────────────────────────────────

    @Query("DELETE FROM cached_songs WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM cached_songs WHERE source_type = :sourceType AND download_status = 'COMPLETED'")
    suspend fun deleteBySource(sourceType: Int)

    @Query("DELETE FROM cached_songs WHERE download_status = 'FAILED' OR download_status = 'CANCELLED'")
    suspend fun deleteStaleEntries()

    @Query("DELETE FROM cached_songs")
    suspend fun deleteAll()

    // ── Eviction ──────────────────────────────────────────────────

    @Query("SELECT * FROM cached_songs WHERE download_status = 'COMPLETED' ORDER BY last_accessed ASC")
    suspend fun getSongsForEviction(): List<CachedSongEntity>

    // ── Active downloads ──────────────────────────────────────────

    @Query("SELECT * FROM cached_songs WHERE download_status IN ('PENDING', 'DOWNLOADING')")
    suspend fun getInProgressDownloads(): List<CachedSongEntity>

    @Query("SELECT COUNT(*) FROM cached_songs WHERE download_status IN ('PENDING', 'DOWNLOADING')")
    fun getActiveDownloadCount(): Flow<Int>

    // ── Album aggregation ─────────────────────────────────────────

    @Query("""
        SELECT album_id AS albumId, album_name AS albumName, artist_name AS artistName,
               COUNT(*) AS songCount,
               COALESCE(SUM(file_size), 0) AS totalSize
        FROM cached_songs
        WHERE download_status = 'COMPLETED'
        GROUP BY album_id
        ORDER BY albumName
    """)
    fun getDownloadedAlbums(): Flow<List<DownloadedAlbumInfo>>
}

/**
 * Lightweight projection for album-level cache statistics.
 */
data class DownloadedAlbumInfo(
    val albumId: Long,
    val albumName: String,
    val artistName: String,
    val songCount: Int,
    val totalSize: Long
)
