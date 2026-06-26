package com.theveloper.pixelplay.data.database

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room entity representing a song that has been downloaded from a cloud provider
 * (Navidrome or Jellyfin) for offline playback.
 *
 * This entity is separate from [SongEntity] to keep download state and file
 * tracking concerns cleanly separated from the unified music library.
 */
@Entity(
    tableName = "cached_songs",
    indices = [
        Index(value = ["source_type", "provider_song_id"], unique = true),
        Index(value = ["source_type"]),
        Index(value = ["download_status"]),
        Index(value = ["last_accessed"])
    ]
)
data class CachedSongEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,

    // ── Provider identification ───────────────────────────────────
    @ColumnInfo(name = "source_type") val sourceType: Int,
    @ColumnInfo(name = "provider_song_id") val providerSongId: String,

    // ── Song metadata (denormalized for quick display without joins)
    @ColumnInfo(name = "title") val title: String,
    @ColumnInfo(name = "artist_name") val artistName: String,
    @ColumnInfo(name = "album_name") val albumName: String,
    @ColumnInfo(name = "album_id") val albumId: Long,
    @ColumnInfo(name = "duration") val duration: Long,
    @ColumnInfo(name = "mime_type") val mimeType: String? = null,
    @ColumnInfo(name = "bitrate") val bitrate: Int? = null,

    // ── File storage ─────────────────────────────────────────────
    @ColumnInfo(name = "file_path") val filePath: String,
    @ColumnInfo(name = "file_size") val fileSize: Long,
    @ColumnInfo(name = "artwork_path") val artworkPath: String? = null,

    // ── Download state ───────────────────────────────────────────
    @ColumnInfo(name = "download_status") val downloadStatus: DownloadStatus,
    @ColumnInfo(name = "downloaded_bytes") val downloadedBytes: Long = 0,
    @ColumnInfo(name = "downloaded_at") val downloadedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "last_accessed") val lastAccessed: Long = System.currentTimeMillis(),

    // ── Source reference (for re-download if needed) ─────────────
    @ColumnInfo(name = "content_uri_string") val contentUriString: String
)

/**
 * Represents the lifecycle state of a cached song download.
 */
enum class DownloadStatus {
    /** Queued in WorkManager but not yet started */
    PENDING,
    /** Download is actively in progress */
    DOWNLOADING,
    /** Fully downloaded and verified on disk */
    COMPLETED,
    /** Download failed (WorkManager will retry with backoff) */
    FAILED,
    /** Cancelled by the user */
    CANCELLED
}
